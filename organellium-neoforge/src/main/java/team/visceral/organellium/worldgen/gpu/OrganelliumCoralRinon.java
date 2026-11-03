// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.worldgen.Sondas;
import team.visceral.organellium.worldgen.corazon.G0;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.OverworldBiomeBuilder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * [DELTA] EL RIÃƒÆ’Ã¢â‚¬ËœON, LA PARTE DE LA CPU: la <b>tabla</b> del acuifero (los centros y los niveles).
 *
 * <p>POR QUE EN LA CPU Y NO EN LA GPU: los centros los sortea el <b>hash posicional</b> de
 * vanilla ({@code PositionalRandomFactory.at(gx,gy,gz)} -&gt; LCG -&gt; {@code nextInt}) y el nivel
 * depende de los <b>niveles de superficie</b> (un barrido de la densidad en pasos de 8). Son
 * <b>decisiones discretas y memoizables</b> (funciones puras del seed y de la posicion) y son
 * EXACTAS en Java (la aritmetica de vanilla, en double). Portarlas a la GPU seria reimplementar
 * un hash y un barrido para obtener los MISMOS enteros =&gt; trabajo sin ganancia y con riesgo de
 * divergencia. La GPU recibe enteros y decide por bloque (la geometria y la presion): esa es la
 * parte que se paga 1,5 M de veces por celda.
 *
 * <p>LAS CACHES (y por que son legitimas): vanilla memoiza por chunk ({@code aquiferCache},
 * {@code preliminarySurfaceLevel}). Aqui se memoiza por <b>posicion de rejilla</b> y por
 * <b>columna</b> =&gt; los mismos valores, calculados menos veces (un centro lo comparten hasta 8
 * celdas del coral y una columna de superficie se reusa entre celdas). Es memoizacion de una
 * funcion pura: el resultado NO depende de quien pregunte =&gt; el mundo es el mismo.
 *
 * <p>NOTA DE COSTO: el barrido de superficie es la parte cara (49 evaluaciones exactas de
 * {@code initialDensityWithoutJaggedness} por columna). Con la cache por columna se paga UNA vez
 * por columna de mundo. Si la corrida final lo seÃƒÆ’Ã‚Â±ala, el siguiente paso es un pase de GPU sobre
 * las columnas (la tabla ya es la interfaz: no cambia el kernel).
 */
public final class OrganelliumCoralRinon {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** vanilla: los 13 desplazamientos (en CHUNKS) donde se muestrea la superficie. */
    private static final int[][] OFFSETS = {
            {0, 0}, {-2, -1}, {-1, -1}, {0, -1}, {1, -1}, {-3, 0}, {-2, 0},
            {-1, 0}, {1, 0}, {-2, 1}, {-1, 1}, {0, 1}, {1, 1}
    };

    /** vanilla: el umbral del barrido de superficie ({@code computePreliminarySurfaceLevel}). */
    public static final double UMBRAL_SUPERFICIE = 0.390625;

    /**
     * [DELTA] (2026-10-26) EL HALO DEL TABLERO: cuanto se sale de la celda al cachear superficies.
     *
     * <p>EL HUECO QUE ARREGLA (medido con la puerta de la fusion): los 13 OFFSETS del acuifero
     * llegan +-32 bloques desde el CENTRO de cada celda de rejilla, y los centros van de
     * {@code gx*16} a {@code gx*16+9} con {@code gx} hasta {@code maxGX} (que se pasa de la celda
     * hasta +11). Total: +-43 bloques. Con halo 32 esas columnas caian FUERA del tablero y la CPU
     * las resolvia con un SCAN al vuelo (~350 us cada una: los `supScan` de 133-272 ms
     * acumulados) mientras el device no podia (no tiene el arbol de densidad).
     *
     * <p>48 (multiplo de 16) cubre los 43 con margen. Los VALORES no cambian: el scan y el lote
     * calculan lo mismo (primer nivel de arriba abajo con densidad &gt; umbral) =&gt; solo
     * convierte scans en aciertos.
     */
    /**
     * [DELTA] El halo del tablero: 32 bloques (el de siempre). La cobertura de las 13 consultas
     * del acuifero (que llegan a -3 CHUNKS = -48 bloques) NO se resuelve agrandando el tablero
     * (costaba +26 ms de precarga, medido en `fusion1`, y la precarga dirigida 135-162 ms en
     * `fusion2`): se resuelve con la MESA DE FALTANTES — el host escanea las pocas columnas de
     * fuera (las mismas que ya escaneaba) y el kernel las busca por clave ordenada.
     */
    public static final int HALO = 32;

    private static final Map<NoiseRouter, OrganelliumDfClCompiler.Compiled> BARRERAS =
            new IdentityHashMap<>();
    private static OrganelliumDfClCompiler.Compiled barreraCero;

    private OrganelliumCoralRinon() {
    }

    /** [DELTA] El estado de fluido de un centro de la rejilla (vanilla: {@code FluidStatus}). */
    public record Fluido(int nivel, int tipo) {
    }

    /**
     * [DELTA] Las cachÃƒÆ’Ã‚Â©s de la tabla: la superficie por columna (snap a 4 bloques) y el centro +
     * nivel por celda de rejilla. Caches de funciones puras.
     *
     * <p><b>SE COMPARTE ENTRE HILOS</b> (la lleva el {@code Ajustes} del mundo): el worldgen
     * produce varias celdas a la vez => los accesos van sincronizados. Sin esto, dos hilos
     * insertando a la vez corrompen el {@code Long2ObjectOpenHashMap} y salta
     * {@code ArrayIndexOutOfBoundsException} dentro de su propio {@code rehash} (MEDIDO el
     * 2026-10-22: 5 celdas perdidas por esa excepcion en la corrida del coral).
     */
    /**
     * [DELTA] (2026-10-23) EL TABLERO: las superficies del acuifero como un <b>array denso
     * indexado</b> (no un mapa con clave {@code (x,z)}) mas una <b>mascara de bits</b> de lo ya
     * calculado.
     *
     * <p><b>POR QUE</b> (la correccion de fondo): la version vieja guardaba cada nivel con
     * {@code BlockPos.asLong(qx, 0, qz)} en un {@code ConcurrentHashMap} global del mundo. Eso es
     * <b>codificar la posicion</b> (8 bytes de clave + hash + caja del {@code Long}) para responder
     * a una pregunta que el tablero ya sabe contestar: <i>¿que columnas tengo y cuales he
     * rellenado?</i> El tablero es una rejilla FIJA (celda + halo) =&gt; el indice es aritmetica y
     * "esta hecho" es UN BIT.
     *
     * <p>Y de propina: al ser un tablero por celda (no una memoria global), el resultado deja de
     * depender del ORDEN en que se produjeron las celdas anteriores — que es lo que hacia que
     * {@code rejilla} oscilara entre 1 y 82 ms y que mis mediciones rebotaran.
     *
     * <p>LAS POSICIONES NO SE GUARDAN: el tablero conoce su origen y su paso ({@code lado}), asi
     * que {@code (qx, qz)} de una entrada es {@code qx0 + i*lado}. Guardar las coordenadas era
     * servir al humano, no al chunk.
     */
    public static final class Tablero implements Superficies {
        private final int qx0;
        private final int qz0;
        private final int nx;
        private final int nz;
        private final int lado;
        private final int nivelesY;
        private final int yTop;
        /** El nivel por columna (solo vale si su bit esta puesto en {@link #hechas}). */
        private final int[] niveles;
        /** Mascara de bits: 1 = esa columna ya esta calculada. */
        private final long[] hechas;
        /**
         * [DELTA] (2026-11-03) EL CAMPO DEL MUNDO (o {@code null} = tablero aislado, como antes).
         * Se LEE como respaldo y se ESCRIBE siempre: el halo de esta celda es el interior de las
         * vecinas y no se vuelve a pagar. (^o^)
         */
        private final OrganelliumCampoSuperficie campo;

        public Tablero(int bx0, int bz0, int blocksX, int blocksZ, int halo, int lado,
                       int nivelesY, int yTop) {
            this(bx0, bz0, blocksX, blocksZ, halo, lado, nivelesY, yTop, null);
        }

        public Tablero(int bx0, int bz0, int blocksX, int blocksZ, int halo, int lado,
                       int nivelesY, int yTop, OrganelliumCampoSuperficie campo) {
            this.qx0 = QuartPos.toBlock(QuartPos.fromBlock(bx0 - halo));
            this.qz0 = QuartPos.toBlock(QuartPos.fromBlock(bz0 - halo));
            this.lado = lado;
            this.nx = (blocksX + 2 * halo) / lado + 1;
            this.nz = (blocksZ + 2 * halo) / lado + 1;
            this.nivelesY = nivelesY;
            this.yTop = yTop;
            this.niveles = new int[this.nx * this.nz];
            this.hechas = new long[(this.nx * this.nz + 63) / 64];
            this.campo = campo;
        }

        /** [DELTA] El campo compartido de esta celda ({@code null} si el flag esta apagado). (o_-) */
        public OrganelliumCampoSuperficie campo() {
            return this.campo;
        }

        /** [DELTA] El indice de una columna quart, o {@code -1} si cae fuera del tablero. */
        public int indice(int qx, int qz) {
            int i = (qx - this.qx0) / this.lado;
            int k = (qz - this.qz0) / this.lado;
            if (i < 0 || k < 0 || i >= this.nx || k >= this.nz) {
                return -1;
            }
            return k * this.nx + i;
        }

        /** [DELTA] Las coordenadas de una entrada (derivadas, no guardadas). */
        public int qxDe(int idx) {
            return this.qx0 + (idx % this.nx) * this.lado;
        }

        public int qzDe(int idx) {
            return this.qz0 + (idx / this.nx) * this.lado;
        }

        public boolean esquinero(int idx) {
            return (this.hechas[idx >>> 6] & (1L << (idx & 63))) != 0L;
        }

        @Override
        public int superficie(int x, int z) {
            int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
            int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
            int idx = indice(qx, qz);
            if (idx >= 0 && esquinero(idx)) {
                return this.niveles[idx];
            }
            // [DELTA] (2026-11-03) EL HALO SE HEREDA: si esta celda no la calculo (o cae fuera de
            // su tablero), se pregunta al campo del mundo. Es la MISMA funcion pura, asi que el
            // valor no cambia; lo que desaparece es el segundo pago. (^o^)
            return this.campo == null ? Integer.MIN_VALUE : this.campo.superficie(qx, qz);
        }

        @Override
        public void marcar(int x, int z, int nivel) {
            marcarColumna(QuartPos.toBlock(QuartPos.fromBlock(x)),
                    QuartPos.toBlock(QuartPos.fromBlock(z)), nivel);
        }

        /** [DELTA] (2026-11-03) Escribe en el tablero Y en el campo (un solo dueno, dos vistas). */
        public void marcarColumna(int qx, int qz, int nivel) {
            int idx = indice(qx, qz);
            if (idx >= 0) {
                this.niveles[idx] = nivel;
                this.hechas[idx >>> 6] |= 1L << (idx & 63);
            }
            if (this.campo != null) {
                this.campo.marcar(qx, qz, nivel);
            }
        }

        /** [DELTA] (2026-10-23) Marca por INDICE (lo que devuelve el kernel del barrido). */
        public void marcarIndice(int idx, int nivel) {
            if (idx >= 0 && idx < this.niveles.length) {
                this.niveles[idx] = nivel;
                this.hechas[idx >>> 6] |= 1L << (idx & 63);
                if (this.campo != null) {
                    this.campo.marcar(qxDe(idx), qzDe(idx), nivel);
                }
            }
        }

        public int columnas() {
            return this.nx * this.nz;
        }

        /** [DELTA] (2026-10-26) B1: el tablero densificado para el device (ausente = MIN_VALUE). */
        public int[] plano() {
            int[] out = new int[this.nx * this.nz];
            for (int i = 0; i < out.length; i++) {
                if ((this.hechas[i >>> 6] & (1L << (i & 63))) != 0L) {
                    out[i] = this.niveles[i];
                } else {
                    out[i] = this.campo == null ? Integer.MIN_VALUE
                            : this.campo.superficie(qxDe(i), qzDe(i));
                }
            }
            return out;
        }

        public int listas() {
            int n = 0;
            for (long l : this.hechas) {
                n += Long.bitCount(l);
            }
            return n;
        }

        public int nx() {
            return this.nx;
        }

        public int nz() {
            return this.nz;
        }

        public int nivelesY() {
            return this.nivelesY;
        }

        public int origenX() {
            return this.qx0;
        }

        public int origenZ() {
            return this.qz0;
        }

        public int yTop() {
            return this.yTop;
        }

        public int lado() {
            return this.lado;
        }

        /** [DELTA] Los niveles crudos (para subir/bajar del buffer de la GPU). */
        public int[] niveles() {
            return this.niveles;
        }
    }

    /**
     * [DELTA] (2026-10-23) LA SUPERFICIE DE UNA COLUMNA, con dos implementaciones: el tablero
     * denso de una celda (produccion) y la memoria global (la puerta de CPU y los tests).
     */
    public interface Superficies {
        /** @return el nivel preliminar de esa columna, o {@code Integer.MIN_VALUE} si no se sabe. */
        int superficie(int x, int z);

        /** Anota el nivel de una columna (para no volver a barrerla). */
        void marcar(int x, int z, int nivel);
    }

    /** [DELTA] La memoria global del mundo como {@link Superficies} (clave {@code BlockPos.asLong}). */
    public static final class SuperficiesDeMemoria implements Superficies {
        private final Memoria mem;

        public SuperficiesDeMemoria(Memoria mem) {
            this.mem = mem;
        }

        @Override
        public int superficie(int x, int z) {
            int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
            int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
            return this.mem.superficie(BlockPos.asLong(qx, 0, qz));
        }

        @Override
        public void marcar(int x, int z, int nivel) {
            int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
            int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
            this.mem.superficie(BlockPos.asLong(qx, 0, qz), nivel);
        }
    }

    public static final class Memoria {
        // [DELTA] (2026-11-03) EL CAMPO ES EL DUENO: `superficies` deja de ser un mapa suelto sin
        // tope y pasa a ser `OrganelliumCampoSuperficie` (acotado, con desalojo por generacion).
        // La API de esta clase NO cambia (clave `BlockPos.asLong`), asi que `SuperficiesDeMemoria`
        // y los tests siguen igual; lo que cambia es que ahora el TABLERO escribe aqui tambien y
        // el halo de una celda lo paga la primera, no todas. (^o^)
        private final OrganelliumCampoSuperficie superficies;
        /** [DELTA] (2026-11-03) Las 5 hojas del acuifero por celda de rejilla (ver `CampoHojas`). */
        private final OrganelliumCampoHojas hojas;
        private final java.util.concurrent.ConcurrentHashMap<Long, int[]> rejilla =
                new java.util.concurrent.ConcurrentHashMap<>();

        public Memoria() {
            this(OrganelliumFlags.getInt("organellium.coral.tablero.campo.tope",
                    OrganelliumCampoSuperficie.TOPE_POR_DEFECTO));
        }

        public Memoria(int topeSuperficies) {
            this.superficies = new OrganelliumCampoSuperficie(topeSuperficies);
            this.hojas = new OrganelliumCampoHojas(OrganelliumFlags.getInt(
                    "organellium.coral.hojas.campo.tope", OrganelliumCampoHojas.TOPE_POR_DEFECTO));
        }

        /** [DELTA] El campo de superficies del mundo (el dueno unico). (o_-) */
        public OrganelliumCampoSuperficie campo() {
            return this.superficies;
        }

        /** [DELTA] El campo de las 5 hojas del acuifero. (o_-) */
        public OrganelliumCampoHojas hojas() {
            return this.hojas;
        }

        /** [DELTA] Lectura/escritura lock-free (la Memoria es compartida entre hilos). */
        public int superficie(long clave) {
            return this.superficies.superficieClave(clave);
        }

        public void superficie(long clave, int valor) {
            this.superficies.marcarClave(clave, valor);
        }

        public int[] rejilla(long clave) {
            return this.rejilla.get(clave);
        }

        public void rejilla(long clave, int[] valor) {
            this.rejilla.put(clave, valor);
        }

        public int columnas() {
            return this.superficies.columnas();
        }

        public int centros() {
            return this.rejilla.size();
        }

        public void limpiar() {
            this.superficies.limpiar();
            this.hojas.limpiar();
            this.rejilla.clear();
        }
    }

    /**
     * [DELTA] Los parametros del riÃƒÆ’Ã‚Â±on que salen de los ajustes de generacion del mundo.
     */
    public record Parametros(OrganelliumGpuRinon.AguaGlobal global, int minY, int altura,
                             int cellHeight) {
    }

    /** [DELTA] Los parametros del riÃƒÆ’Ã‚Â±on desde los ajustes del generador (vanilla al pie de la letra). */
    public static Parametros parametros(NoiseGeneratorSettings ajustes) {
        int nivelMar = ajustes.seaLevel();
        boolean aguaEsLava = ajustes.defaultFluid().is(Blocks.LAVA);
        OrganelliumGpuRinon.AguaGlobal global = new OrganelliumGpuRinon.AguaGlobal(
                Math.min(-54, nivelMar), nivelMar, aguaEsLava ? OrganelliumGpuRinon.LAVA
                : OrganelliumGpuRinon.AGUA);
        return new Parametros(global, ajustes.noiseSettings().minY(),
                ajustes.noiseSettings().height(),
                // [DELTA] (2026-10-26) UNA fuente: el mismo `cellH` que usa la `Cell`.
                OrganelliumCoralCuadro.cellH(ajustes.noiseSettings()));
    }

    /**
     * [DELTA] LA TABLA de la rejilla: cubre la region y sus vecinos (el kernel busca entre los 12
     * alrededores de la celda de cada bloque =&gt; se necesita +1 por arriba en X/Z y +/-1 en Y).
     */
    /** [DELTA] Un aviso por proceso de la precarga de P2. */
    private static final java.util.concurrent.atomic.AtomicBoolean SONDA_RINON =
            new java.util.concurrent.atomic.AtomicBoolean();

    public static OrganelliumGpuRinon.Tablas tablas(int bx0, int by0, int bz0,
                                                    int blocksX, int blocksY, int blocksZ,
                                                    NoiseRouter router,
                                                    PositionalRandomFactory random,
                                                    Parametros params, Memoria mem) {
        return tablas(bx0, by0, bz0, blocksX, blocksY, blocksZ, router, random, params, mem,
                Integer.MAX_VALUE);
    }

    /**
     * [DELTA] (2026-10-23) Gate de la PRECARGA de superficies en GPU
     * (`organellium.coral.rinon.precargar`).
     *
     * <p><b>POR QUE ES UN FLAG Y NO UNA VERDAD</b>: medido el 2026-10-23, precachear UNA columna
     * cuesta <b>39 us de GPU</b> (49 niveles x 0,8 us/punto) mientras que un FALLO de la memo en la
     * CPU cuesta <b>13 us</b> (48 evaluaciones x 0,28 us). Es decir: el precache solo paga si cada
     * columna se muestrea 3+ veces, y el `fluidoDe` del acuifero la muestrea 13 veces por celda de
     * rejilla... pero de columnas DISTINTAS (los 13 OFFSETS). Se mide con el flag antes de decidir.
     */
    static final boolean PRECARGAR =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.rinon.precargar", "true"));
    private static final java.util.concurrent.atomic.AtomicLong N_PRECARGAR_AVISO =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-11-03) EL CAMPO COMPARTIDO DE SUPERFICIES (`organellium.coral.tablero.campo`,
     * default ON con kill-switch).
     *
     * <p><b>POR QUE</b> (medido el 2026-11-01): la precarga del tablero pedia 14.157 puntos por
     * celda = 1089 columnas x 13 niveles, EXACTO, porque el tablero nace vacio en cada celda y su
     * halo (128x128 bloques para una celda de 64) es el INTERIOR de las vecinas. Con el campo, una
     * columna se calcula UNA vez en la vida del mundo; las demas celdas la heredan.
     *
     * <p>NO cambia ningun valor: la superficie es una funcion pura de (x,z) y la escribe el mismo
     * algoritmo (grueso+refino). Es un cambio de CANTIDAD, no de semantica, asi que la puerta es
     * `CampoSuperficieTest` (mismos valores que el tablero aislado) y el censo (`reuso`).
     * Lector canonico: con `!"false".equalsIgnoreCase` un `-D...=0` habria quedado ENCENDIDO
     * (landmine 72/84). (o_O)
     */
    public static volatile boolean CAMPO_SUPERFICIE =
            OrganelliumFlags.getBoolean("organellium.coral.tablero.campo", true);

    /**
     * [DELTA] (2026-11-03) EL CAMPO DE LAS 5 HOJAS DEL ACUIFERO (`organellium.coral.hojas.campo`,
     * default ON con kill-switch).
     *
     * <p><b>POR QUE</b>: `loteHojasTodo` evaluaba la rejilla ENTERA en cada celda ("sin mirar la
     * memo", decision del 2026-10-26 que tenia sentido cuando el lote era una onda barata). Pero la
     * rejilla de una celda de 64x64 son 6x6xgsY celdas de rejilla para un span de 4: cada centro
     * lo piden hasta 4 vecinas, y las 5 hojas son funciones puras de la posicion. (u_u)
     */
    public static volatile boolean CAMPO_HOJAS =
            OrganelliumFlags.getBoolean("organellium.coral.hojas.campo", true);

    /**
     * [DELTA] (2026-11-03) UNA SOLA SUMISION (`organellium.coral.sumision.unica`, default ON con
     * kill-switch): el lote GRUESO de la mesa de faltantes viaja en el MISMO `evalLotes` que las 5
     * hojas del acuifero, o sea una espera en vez de dos.
     *
     * <p><b>POR QUE</b>: medido (landmine 87), la espera de `rejilla` no es nuestro computo — 5
     * kernels de 216 work-items no cuestan 11 ms — sino la cola. La cola cobra por ida y vuelta, y
     * aqui habia TRES finishes por celda (grueso, refino, hojas). Con esto quedan dos.
     *
     * <p>NO cambia ningun valor: la decision usa el MISMO `decidirYRefinar` y las MISMAS coordenadas
     * (mismo orden `k*porCol + j`), solo que los valores llegan de un lote compartido. Puerta:
     * `NivelesColumnasTest.laCompaniaDaElMismoNivel`. (^o^)
     */
    public static volatile boolean SUMISION_UNICA =
            OrganelliumFlags.getBoolean("organellium.coral.sumision.unica", true);

    /**
     * [DELTA] (2026-11-03) EL TABLERO EN LA MISMA SUMISION (`organellium.coral.sumision.tablero`,
     * default ON con kill-switch).
     *
     * <p><b>POR QUE</b>: despues de la sumision unica, los dos tramos de espera que quedan son
     * `esperaTableroDensidad` (7,12 ms) y `esperaHojas` (6,33 ms) y son <b>el mismo tipo de
     * trabajo</b>: un lote de `initialDensityWithoutJaggedness` sobre columnas independientes. El
     * tablero corre ANTES de la rejilla solo por el orden en que se escribio el codigo, no por una
     * dependencia: sus columnas se conocen al empezar la celda y las hojas no lo miran.
     *
     * <p>Con el flag, `prepararBarrido` (host) se hace antes de la rejilla y su lote GRUESO viaja en
     * el `evalLotes` de las hojas: una espera en vez de dos. El cierre (decision + refino + marcar)
     * lo hace `cerrarBarrido` dentro de la rejilla, antes de `plano()`, porque el ensamblado del
     * rinon lee el tablero.
     *
     * <p>NO cambia ningun valor: es el mismo `barridoColumnas` con los mismos `nivelG` y el mismo
     * orden `k*porCol + j`. La mesa de faltantes solo cambia de PREDICADO (geometrico en vez de
     * "ya marcada"), y da el MISMO conjunto porque `marcarTodo` marca todas las columnas del
     * rectangulo. Puerta: `TableroSumisionTest`. (^o^)
     */
    public static volatile boolean SUMISION_TABLERO =
            OrganelliumFlags.getBoolean("organellium.coral.sumision.tablero", true);

    /**
     * [DELTA] (2026-10-26) FASE 2: REJILLA CON HOJAS EN GPU (`organellium.coral.rejilla.gpu`,
     * default ON con kill-switch). Las 5 hojas (erosion/depth/floodedness/spread/lava) se
     * evaluan en 5 lotes GPU y el ensamblaje usa los valores (misma rama, mismo orden que
     * el camino CPU, que queda intacto como fallback y para tests). `volatile` para tests.
     */
    public static volatile boolean REJILLA_GPU = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.rejilla.gpu", "true"));

    /**
     * [DELTA] (2026-10-26) FASE 1b: GRUESO+REFINO (`organellium.coral.batch.coarse`, default ON
     * con kill-switch). Fase 1 evalua 1 de cada 4 niveles y fase 2 refina el hueco, LAS DOS EN
     * KERNEL (~16 puntos por columna en vez de 49). La version con refino en CPU se midio PEOR
     * (`precslow`: 27-177 ms) y por eso el flag quedo OFF; con el refino en kernel la cuenta
     * cambia. `GruesoParidadTest` es la puerta: si deja de ser exacto, se apaga.
     * `volatile` para alternar en tests.
     */
    public static volatile boolean GRUESO = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.batch.coarse", "true"));

    /**
     * [DELTA] (2026-10-26) PIEZAS 2-4 del modelo de concurrencia (`organellium.coral.lote.celda`,
     * default ON con kill-switch): las 5 hojas del acuifero se evaluan en **un solo drenaje** con
     * los buffers de la arena, en vez de una onda de 3 + `spread` + `lava` sueltas y encadenadas
     * por `== null` (3 drenajes y 3 readbacks, sin dependencia real entre ellas).
     *
     * <p>El fallback (flag apagado) es el camino ANTERIOR exacto, asi que el flag aisla el cambio
     * en una sola corrida. Puerta: `HojasGpuTest.loteDeCeldaDaLoMismo`.
     */
    public static volatile boolean LOTE_CELDA = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.lote.celda", "true"));

    /**
     * [DELTA] (2026-10-23) Gate del KERNEL del barrido de superficies
     * (`organellium.coral.rinon.kernel`). <b>APAGADO por defecto</b> hasta que
     * {@code SuperficieGpuTest} de verde con numeros: es el camino que decide donde empieza el agua.
     */
    static final boolean KERNEL_SUPERFICIE =
            Boolean.getBoolean("organellium.coral.rinon.kernel");

    /**
     * [DELTA] (2026-10-23) LA REJILLA CON TOPE: no se calculan las celdas que el kernel NUNCA va a
     * consultar.
     *
     * <p><b>POR QUE ES EXACTO</b> (no es una heuristica): el kernel (y su referencia de CPU) hace
     * {@code if (sub > threshold) return AIRE} <b>antes</b> de mirar la rejilla. {@code topeY} es el
     * bloque mas alto con sustancia negativa (la corona de la monda), asi que por encima de el
     * TODOS los bloques salen por ese camino. La consulta a la rejilla llega a
     * {@code floorDiv(wy+1, 12) + 1}, de ahi el +1 de margen.
     *
     * <p><b>CUANTO AHORRA</b> (medido: `rinon` = 20-112 ms por celda de 16 chunks): en el overworld
     * la superficie esta en y~70..120 y el mundo llega a 320 =&gt; <b>~2/3 de las 33 filas de la
     * rejilla estan por encima</b> y cada una son 3 evaluaciones de densidad. La rejilla baja de 825
     * celdas a ~275.
     */
    public static OrganelliumGpuRinon.Tablas tablas(int bx0, int by0, int bz0,
                                                    int blocksX, int blocksY, int blocksZ,
                                                    NoiseRouter router,
                                                    PositionalRandomFactory random,
                                                    Parametros params, Memoria mem,
                                                    int topeY) {
        return tablas(bx0, by0, bz0, blocksX, blocksY, blocksZ, router, random, params, mem,
                topeY, new SuperficiesDeMemoria(mem));
    }

    /**
     * [DELTA] (2026-10-23) La rejilla del acuifero sobre el TABLERO de la celda: las superficies
     * salen de un array denso (indice aritmetico + un bit) en vez de un mapa con clave
     * {@code BlockPos.asLong} y una caja de {@code Long} por consulta.
     */
    public static OrganelliumGpuRinon.Tablas tablas(int bx0, int by0, int bz0,
                                                    int blocksX, int blocksY, int blocksZ,
                                                    NoiseRouter router,
                                                    PositionalRandomFactory random,
                                                    Parametros params, Memoria mem,
                                                    int topeY, Superficies donde) {
        // [DELTA] (2026-10-30, G0) La REJILLA DEL RINON en CPU: centros, niveles y tipos de cada
        // celda de acuifero mas la precarga de superficies. Es el bloque de CPU mas grande de la
        // cosecha y hasta ahora solo se veia con `gpu.profiling` (-13,5 % de tasa). (o_-)
        long g0 = G0.t0();
        int minGX = Math.floorDiv(bx0 - 5, 16);
        int maxGX = Math.floorDiv(bx0 + blocksX - 1 - 5, 16) + 1;
        int minGY = Math.floorDiv(by0 + 1, 12) - 1;
        int maxGY = Math.floorDiv(by0 + blocksY - 1 + 1, 12) + 1;
        if (topeY != Integer.MAX_VALUE) {
            int util = Math.floorDiv(Math.max(topeY, by0) + 1, 12) + 1;
            maxGY = Math.min(maxGY, Math.max(util, minGY));
        }
        int minGZ = Math.floorDiv(bz0 - 5, 16);
        int maxGZ = Math.floorDiv(bz0 + blocksZ - 1 - 5, 16) + 1;
        int gsX = maxGX - minGX + 1;
        // [DELTA] (2026-10-22) P2: las superficies de la celda se calculan en UN dispatch de
        // densidad (antes: hasta 48 evaluaciones por columna-quart en CPU = 354 ms).
        // [DELTA] (2026-10-24) F4a: si `donde` YA es el tablero de la celda, NO se llena MEM:
        // la precarga de MEM era el MISMO batch dos veces (misma geometria, mismo halo 32).
        // El tablero se precargo en `faseCosechar` (o el test); lo que falte sale por CPU
        // (correcto, mas lento) y el camino de MEM queda para `SuperficiesDeMemoria`.
        long tSuperficies = System.nanoTime();
        int precargadas = 0;
        if (PRECARGAR && !(donde instanceof Tablero)) {
            precargadas = precargarSuperficies(router, params, mem, bx0, bz0, blocksX, blocksZ);
        }
        // [DELTA] (2026-10-23) LA SONDA QUE FALTABA: `rinon` son DOS cosas muy distintas (la
        // precarga de superficies en GPU y la rejilla en CPU) y el probe las sumaba, asi que se
        // optimizaba a ciegas. Ahora cada una dice su numero. (o_O)
        long msSuperficies = (System.nanoTime() - tSuperficies) / 1_000_000L;
        long tRejilla = System.nanoTime();
        if (precargadas > 0 && SONDA_RINON.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] P2: {} superficies precargadas en GPU ({} columnas-quart, con halo)",
                    precargadas, ((blocksX + 64) / 4 + 1) * ((blocksZ + 64) / 4 + 1));
        }        int gsY = maxGY - minGY + 1;
        int gsZ = maxGZ - minGZ + 1;
        int celdas = gsX * gsY * gsZ;
        int[] centros = new int[celdas * 3];
        int[] niveles = new int[celdas];
        byte[] tipos = new byte[celdas];
        // [DELTA] (2026-10-26) FASE 2: con el flag, las hojas van en lote y el ensamblaje
        // usa los valores (null = fallback CPU integro, p. ej. si la GPU falla un lote).
        long tHojas = System.nanoTime();
        Hojas hojas = null;
        if (REJILLA_GPU) {
            hojas = loteHojas(minGX, minGY, minGZ, gsX, gsY, gsZ, router, random, mem);
        }
        long msHojas = (System.nanoTime() - tHojas) / 1_000_000L;
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    int gx = minGX + i;
                    int gy = minGY + j;
                    int gz = minGZ + k;
                    int idx = (j * gsZ + k) * gsX + i;
                    int[] estado = (hojas != null)
                            ? estadoDeHojas(gx, gy, gz, idx, hojas, router, random, params,
                                    donde, mem)
                            : estadoDe(gx, gy, gz, router, random, params, donde, mem);
                    centros[idx * 3] = estado[0];
                    centros[idx * 3 + 1] = estado[1];
                    centros[idx * 3 + 2] = estado[2];
                    niveles[idx] = estado[3];
                    tipos[idx] = (byte) estado[4];
                }
            }
        }
        long msRejilla = (System.nanoTime() - tRejilla) / 1_000_000L;
        // [DELTA] (2026-10-29) Gate de desarrollo: ver `Sondas`. (o_-)
        if (Sondas.ON && SONDA_TABLAS.incrementAndGet() <= 8) {
            long nf = N_FLUIDO.get();
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] superficies={} ms ({} precargadas, GPU) | rejilla={} ms"
                            + " ({} celdas, gsY={} de {}) | fluidoDe={} celdas, {} us/fluido,"
                            + " densidad={} us/compute ({} computes)"
                            + " | supHit={} supScan={} ({} ms) nivel={}ms lava={}ms memHit={} memMiss={}"
                            + " | hojas={}ms ({} llamadas)",
                    msSuperficies, precargadas, msRejilla, celdas, gsY,
                    Math.floorDiv(by0 + blocksY - 1 + 1, 12) + 1 - minGY + 1,
                    nf, nf == 0 ? 0 : (MS_FLUIDO.get() / nf) / 1000,
                    N_DENSIDAD.get() == 0 ? 0 : (MS_DENSIDAD.get() / N_DENSIDAD.get()) / 1000,
                    N_DENSIDAD.get(), N_SUP_HIT.get(), N_SUP_SCAN.get(),
                    MS_SUP_SCAN.get() / 1_000_000L, MS_NIVEL.get() / 1_000_000L,
                    MS_LAVA.get() / 1_000_000L, MEM_HIT.get(), MEM_MISS.get(), msHojas,
                    N_HOJAS.get());
        }
        G0.marcar("tablasRinon", g0);
        return new OrganelliumGpuRinon.Tablas(centros, niveles, tipos,
                gsX, gsY, gsZ, minGX, minGY, minGZ);
    }

    /** [DELTA] Throttle de la sonda del desglose de `tablas`. */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_TABLAS =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] El centro y el estado de UNA celda de rejilla (memoizado): el hash posicional de
     * vanilla + {@code computeFluid}.
     */
    public static int[] estadoDe(int gx, int gy, int gz, NoiseRouter router,
                                 PositionalRandomFactory random, Parametros params,
                                 Memoria mem) {
        return estadoDe(gx, gy, gz, router, random, params, new SuperficiesDeMemoria(mem), mem);
    }

    /** [DELTA] (2026-10-23) La celda de rejilla con el tablero (y la memo de rejilla del mundo). */
    public static int[] estadoDe(int gx, int gy, int gz, NoiseRouter router,
                                 PositionalRandomFactory random, Parametros params,
                                 Superficies donde, Memoria mem) {
        long clave = BlockPos.asLong(gx, gy, gz);
        int[] guardado = mem.rejilla(clave);
        if (guardado != null) {
            MEM_HIT.incrementAndGet();
            return guardado;
        }
        MEM_MISS.incrementAndGet();
        // [DELTA] (2026-10-23) SIN `random.at(...)`: 825 objetos por celda de 16 chunks solo para
        // tres `nextInt`. Con la semilla del factory (AT) la cuenta se hace a mano y es identica
        // (`RngPosicionalTest` lo comprueba en 20.000 posiciones). Si el factory no es el de
        // vanilla, se cae al camino de siempre. (^o^)
        Long semilla = OrganelliumRngPosicional.semillaDe(random);
        int cx;
        int cy;
        int cz;
        if (semilla != null) {
            OrganelliumRngPosicional.Rng r = RNG.get();
            r.reiniciar(semilla ^ net.minecraft.util.Mth.getSeed(gx, gy, gz));
            cx = gx * 16 + r.nextInt(10);
            cy = gy * 12 + r.nextInt(9);
            cz = gz * 16 + r.nextInt(10);
        } else {
            RandomSource rs = random.at(gx, gy, gz);
            cx = gx * 16 + rs.nextInt(10);
            cy = gy * 12 + rs.nextInt(9);
            cz = gz * 16 + rs.nextInt(10);
        }
        Fluido fluido = fluidoDe(cx, cy, cz, router, params, donde);
        int[] estado = new int[]{cx, cy, cz, fluido.nivel(), fluido.tipo()};
        mem.rejilla(clave, estado);
        return estado;
    }

    /** [DELTA] (2026-10-26) El rango posicional (extraido de `estadoDe`, identico). */
    private static void rango(PositionalRandomFactory random, Long semilla, int gx, int gy, int gz,
                              int[] c) {
        // (2026-10-22) SIN `random.at(...)`: ver nota en `estadoDe`.
        int cx;
        int cy;
        int cz;
        if (semilla != null) {
            OrganelliumRngPosicional.Rng r = RNG.get();
            r.reiniciar(semilla ^ net.minecraft.util.Mth.getSeed(gx, gy, gz));
            cx = gx * 16 + r.nextInt(10);
            cy = gy * 12 + r.nextInt(9);
            cz = gz * 16 + r.nextInt(10);
        } else {
            RandomSource rs = random.at(gx, gy, gz);
            cx = gx * 16 + rs.nextInt(10);
            cy = gy * 12 + rs.nextInt(9);
            cz = gz * 16 + rs.nextInt(10);
        }
        c[0] = cx;
        c[1] = cy;
        c[2] = cz;
    }

    /** [DELTA] (2026-10-26) FASE 2: las 5 hojas evaluadas en lote, alineadas a rejilla. */
    public static final class Hojas {
        public final double[] erosion;
        public final double[] depth;
        public final double[] flood;
        public final double[] spread;
        public final double[] lava;
        Hojas(int n) {
            erosion = new double[n];
            depth = new double[n];
            flood = new double[n];
            spread = new double[n];
            lava = new double[n];
        }
    }

    /**
     * [DELTA] (2026-10-26) B1: kill-switch del ensamblaje en device (<b>default ON</b> desde
     * 2026-10-26; `-Dorganellium.coral.ensamble.gpu=false` lo apaga).
     *
     * <p>QUE HACE: enciende `rejillaEnDispositivo` + `calcularEnDispositivo` (el bucle CPU de
     * `estadoDeHojas` y los 3 uploads de tablas desaparecen) y tambien las tablas de las REGLAS
     * (`tablasReglasEnDispositivo`). El fallback CPU queda intacto: si `rejillaEnDispositivo`
     * devuelve null (sin GPU, tablero incompleto, build fallido) se paga el camino de siempre.
     *
     * <p>POR QUE ON (medido, ledger 2026-10-26): `fusion1` NO paga en ms/celda (124,4 vs 114,1) y
     * `fusion2` (precarga dirigida) es PEOR (135-162 ms) =&gt; las dos descartadas CON NUMEROS.
     * Pero `fusion3`, con la mesa de faltantes EN LOTE (43 ms -&gt; ~4 ms), da <b>p50 NEUTRAL
     * (+1,8 %), p95 -10,8 % y pico -52,1 %</b>. O sea: no acelera la mediana, <b>quita el atasco</b>
     * (la GPU deja de esperar a la CPU entre kernels), que es lo que se pide al encenderla.
     *
     * <p>PARIDAD: `EnsambleGpuTest` (rejilla device == CPU, `assertArrayEquals` de centros/niveles/
     * tipos + la mesa de faltantes ejercitada) y `EnsambleTablasGpuTest` (kernel de tablas ==
     * formula Java, 4096 columnas) son <b>bit-exactos</b>. (⌒‿⌒)
     *
     * <p>`volatile` a proposito: la puerta de paridad alterna los dos caminos en el mismo JVM.
     */
    public static volatile boolean ENSAMBLE_RINON =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.ensamble.gpu", "true"));

    /** [DELTA] (2026-10-26) Columnas fuera del tablero resueltas por la mesa (sonda). */
    public static final java.util.concurrent.atomic.AtomicLong N_EXTRA =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] (2026-10-26) La clave de una columna quart (la misma que usan los mapas viejos). */
    private static long claveColumna(int qx, int qz) {
        return ((long) qx << 32) ^ (qz & 0xFFFFFFFFL);
    }

    /**
     * [DELTA] (2026-10-26) Evalua las superficies de N columnas EN LOTE (sin tocar el tablero):
     * es lo que usa la mesa de faltantes. Un scan por columna costaba 350 us (122 columnas =
     * 43 ms medidos en `fusion3`); el lote son ~6 k puntos (~4 ms) con los MISMOS valores.
     */
    public static int[] nivelesDeColumnas(NoiseRouter router, Parametros params,
                                          int[] qxs, int[] qzs, int n) {
        if (!OrganelliumCoralRuidosGpu.disponible() || router == null || n <= 0) {
            return null;
        }
        int nivelesY = (params.altura() / paramCellHeight(params)) + 1;
        int yTop = params.minY() + params.altura();
        int cellH = paramCellHeight(params);
        // [DELTA] (2026-11-03) GRUESO+REFINO, EL MISMO BARRIDO QUE EL TABLERO. Antes esta mesa hacia
        // el barrido FINO (49 niveles por columna) para responder la MISMA pregunta que el tablero
        // contesta con 13 + refino: 3x de device por el mismo numero. `GRUESO` (default ON) decide,
        // igual que en `precargarCon`; el fino queda como kill-switch y como referencia del test.
        if (GRUESO) {
            Barrido b = barridoColumnas(router, params, qxs, qzs, n, nivelesY, yTop, cellH);
            return b == null ? null : b.niveles;
        }
        return nivelesDeColumnasFino(router, params, qxs, qzs, n, nivelesY, yTop, cellH);
    }

    /** [DELTA] El barrido FINO de vanilla (49 niveles por columna): referencia y kill-switch. (o_-) */
    private static int[] nivelesDeColumnasFino(NoiseRouter router, Parametros params,
                                               int[] qxs, int[] qzs, int n,
                                               int nivelesY, int yTop, int cellH) {
        int max = n * nivelesY;
        int[] xs = buffers(0, max);
        int[] ys = buffers(1, max);
        int[] zs = buffers(2, max);
        int i = 0;
        for (int k = 0; k < n; k++) {
            for (int l = 0; l < nivelesY; l++) {
                xs[i] = qxs[k];
                ys[i] = yTop - l * cellH;
                zs[i] = qzs[k];
                i++;
            }
        }
        int[] px = java.util.Arrays.copyOf(xs, i);
        int[] py = java.util.Arrays.copyOf(ys, i);
        int[] pz = java.util.Arrays.copyOf(zs, i);
        double[] v = loteDensidad(router.initialDensityWithoutJaggedness(), px, py, pz);
        if (v == null) {
            return null;
        }
        int[] out = new int[n];
        java.util.Arrays.fill(out, Integer.MAX_VALUE);
        for (int col = 0; col < n; col++) {
            int base = col * nivelesY;
            for (int l = 0; l < nivelesY; l++) {
                if (v[base + l] > UMBRAL_SUPERFICIE) {
                    out[col] = yTop - l * cellH;
                    break;
                }
            }
        }
        return out;
    }

    /** [DELTA] (2026-11-03) Lo que devuelve un barrido: niveles + los puntos que costo (censo). (o_-) */
    public static final class Barrido {
        public final int[] niveles;
        public final int puntos;
        public final int refino;

        Barrido(int[] niveles, int puntos, int refino) {
            this.niveles = niveles;
            this.puntos = puntos;
            this.refino = refino;
        }
    }

    /**
     * [DELTA] (2026-11-03) LOS NIVELES GRUESOS que se muestrean (el ultimo SIEMPRE incluye el fondo
     * del rango). Sale de aqui y no de cada barrido para que la fase 1 y la decision no puedan
     * discrepar. (o_-)
     */
    public static int[] nivelesGruesos(int niveleY) {
        final int paso = 4;
        int porCol = 0;
        for (int l = 0; l < niveleY; l += paso) {
            porCol++;
        }
        if ((niveleY - 1) % paso != 0) {
            porCol++;
        }
        int[] nivelG = new int[porCol];
        int kk = 0;
        for (int l = 0; l < niveleY; l += paso) {
            nivelG[kk++] = l;
        }
        if (nivelG[porCol - 1] != niveleY - 1) {
            nivelG[porCol - 1] = niveleY - 1;
        }
        return nivelG;
    }

    /**
     * [DELTA] (2026-11-03) EL BARRIDO DE SUPERFICIE (grueso + refino) SOBRE UNA LISTA DE COLUMNAS.
     *
     * <p>Es la MISMA regla para el tablero (rejilla) y para la mesa de faltantes del acuifero
     * (lista). Antes eran dos copias: el tablero con 13 + refino y la mesa con 49, o sea dos
     * respuestas distintas al mismo numero segun por donde entrara la columna — la familia de la
     * landmine 85. Ahora hay una sola.
     *
     * @return niveles por columna (en el orden de la lista, {@code Integer.MAX_VALUE} si no cruza),
     *         o {@code null} si el lote de GPU fallo (el llamador cae a CPU).
     */
    private static Barrido barridoColumnas(NoiseRouter router, Parametros params,
                                           int[] qxs, int[] qzs, int n,
                                           int niveleY, int yTop, int cellH) {
        int[] nivelG = nivelesGruesos(niveleY);
        int porCol = nivelG.length;
        int nG = n * porCol;
        int[] xs = buffers(0, nG);
        int[] ys = buffers(1, nG);
        int[] zs = buffers(2, nG);
        int i = 0;
        for (int k = 0; k < n; k++) {
            for (int j = 0; j < porCol; j++) {
                xs[i] = qxs[k];
                ys[i] = yTop - nivelG[j] * cellH;
                zs[i] = qzs[k];
                i++;
            }
        }
        double[] v = loteDensidad(router.initialDensityWithoutJaggedness(),
                java.util.Arrays.copyOf(xs, i), java.util.Arrays.copyOf(ys, i),
                java.util.Arrays.copyOf(zs, i));
        if (v == null) {
            return null;
        }
        Barrido b = decidirYRefinar(router, params, qxs, qzs, n, nivelG, cellH, yTop, v);
        if (b == null) {
            return null;
        }
        return new Barrido(b.niveles, i, b.refino);
    }

    /**
     * [DELTA] (2026-11-03) LA DECISION + EL REFINO a partir de los valores GRUESOS ya calculados.
     *
     * <p>Se separa de `barridoColumnas` para que los valores gruesos puedan venir de donde sea: del
     * lote propio (tablero) o de una <b>sumision compartida</b> con las 5 hojas del acuifero (una
     * sola espera en vez de dos). (^o^)
     *
     * @param v los valores gruesos, por columna y en el orden de {@code nivelG}.
     * @return niveles + cuantos puntos costo el refino, o {@code null} si el refino fallo.
     */
    public static Barrido decidirYRefinar(NoiseRouter router, Parametros params,
                                   int[] qxs, int[] qzs, int n, int[] nivelG,
                                   int cellH, int yTop, double[] v) {
        int porCol = nivelG.length;
        final int paso = 4;
        int[] jHit = new int[n];
        java.util.Arrays.fill(jHit, -1);
        for (int k = 0; k < n; k++) {
            int base = k * porCol;
            for (int j = 0; j < porCol; j++) {
                if (v[base + j] > UMBRAL_SUPERFICIE) {
                    jHit[k] = j;
                    break;
                }
            }
        }

        // ---- FASE 2: refino del hueco, OTRO lote (solo las columnas que acertaron) ----
        int[] mejor = new int[n];
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        int maxRef = n * paso;
        int[] rx = buffers(0, maxRef);
        int[] ry = buffers(1, maxRef);
        int[] rz = buffers(2, maxRef);
        int nRef = 0;
        int[] refK = new int[maxRef];
        int[] refLvl = new int[maxRef];
        for (int k = 0; k < n; k++) {
            int j = jHit[k];
            if (j < 0) {
                continue;   // no cruza en ningun nivel grueso: MAX_VALUE (igual que el fino)
            }
            int lCur = nivelG[j];
            int lPrev = j == 0 ? -1 : nivelG[j - 1];
            for (int l2 = lPrev + 1; l2 < lCur; l2++) {
                rx[nRef] = qxs[k];
                ry[nRef] = yTop - l2 * cellH;
                rz[nRef] = qzs[k];
                refK[nRef] = k;
                refLvl[nRef] = l2;
                nRef++;
            }
            // Por defecto, el nivel grueso (si el hueco no tiene ninguno que cruce).
            mejor[k] = yTop - lCur * cellH;
        }
        if (nRef > 0) {
            double[] vr = loteDensidad(router.initialDensityWithoutJaggedness(),
                    java.util.Arrays.copyOf(rx, nRef), java.util.Arrays.copyOf(ry, nRef),
                    java.util.Arrays.copyOf(rz, nRef));
            if (vr == null) {
                return null;
            }
            boolean[] puesto = new boolean[n];
            for (int t = 0; t < nRef; t++) {
                int k = refK[t];
                if (puesto[k]) {
                    continue;
                }
                if (vr[t] > UMBRAL_SUPERFICIE) {
                    mejor[k] = yTop - refLvl[t] * cellH;
                    puesto[k] = true;
                }
            }
        }
        return new Barrido(mejor, 0, nRef);
    }

    /**
     * [DELTA] (2026-10-26) B1-FASE 1: la rejilla entera en el device. Requiere el tablero
     * COMPLETO (si falta una columna, fallback CPU: el kernel no contempla ausencias).
     * La memo de rejilla NO se consulta ni se rellena en este camino (documentado: su valor
     * era deduplicar entre celdas vecinas; el recompute en device es mas barato que un sync).
     *
     * @return buffers {niveles, tipos, centros} en VRAM + geometria, o null (fallback CPU).
     * El llamador los libera.
     */
    public static final class RejillaDev {
        public final long bufNiveles;
        public final long bufTipos;
        public final long bufCentros;
        public final int gsX;
        public final int gsY;
        public final int gsZ;
        public final int minGX;
        public final int minGY;
        public final int minGZ;
        public final int n;
        /**
         * [DELTA] (2026-11-03) Columnas que marco el TABLERO en esta llamada, o {@code -1} si no
         * habia tablero pendiente (el llamador tiene que cerrarlo por el camino de siempre). (o_-)
         */
        public final int tablero;

        RejillaDev(long bufNiveles, long bufTipos, long bufCentros,
                   int gsX, int gsY, int gsZ, int minGX, int minGY, int minGZ, int n,
                   int tablero) {
            this.bufNiveles = bufNiveles;
            this.bufTipos = bufTipos;
            this.bufCentros = bufCentros;
            this.gsX = gsX;
            this.gsY = gsY;
            this.gsZ = gsZ;
            this.minGX = minGX;
            this.minGY = minGY;
            this.minGZ = minGZ;
            this.n = n;
            this.tablero = tablero;
        }
    }

    public static RejillaDev rejillaEnDispositivo(OrganelliumGpuDevice dev, NoiseRouter router,
                                            PositionalRandomFactory random,
                                            Parametros params, Memoria mem,
                                            Superficies donde,
                                            int bx0, int by0, int bz0,
                                            int blocksX, int blocksY, int blocksZ,
                                            int topeY) {
        return rejillaEnDispositivo(dev, router, random, params, mem, donde, bx0, by0, bz0,
                blocksX, blocksY, blocksZ, topeY, null);
    }

    /**
     * [DELTA] (2026-11-03) LA MISMA REJILLA CON EL TABLERO PENDIENTE: si {@code pend} viene, su lote
     * GRUESO viaja en el MISMO `evalLotes` que las 5 hojas (una espera en vez de dos) y su cierre
     * (decision + refino + marcar) se hace aqui, ANTES de `plano()`, porque el ensamblado del rinon
     * lee el tablero. El predicado de la mesa de faltantes cambia de "ya marcada" a GEOMETRICO: da
     * el mismo conjunto porque `marcarTodo` marca todas las columnas del rectangulo. (^o^)
     */
    public static RejillaDev rejillaEnDispositivo(OrganelliumGpuDevice dev, NoiseRouter router,
                                            PositionalRandomFactory random,
                                            Parametros params, Memoria mem,
                                            Superficies donde,
                                            int bx0, int by0, int bz0,
                                            int blocksX, int blocksY, int blocksZ,
                                            int topeY, TableroPendiente pend) {
        if (!(donde instanceof Tablero tab)) {
            return null;
        }
        int minGX = Math.floorDiv(bx0 - 5, 16);
        int maxGX = Math.floorDiv(bx0 + blocksX - 1 - 5, 16) + 1;
        int minGY = Math.floorDiv(by0 + 1, 12) - 1;
        int maxGY = Math.floorDiv(by0 + blocksY - 1 + 1, 12) + 1;
        if (topeY != Integer.MAX_VALUE) {
            int util = Math.floorDiv(Math.max(topeY, by0) + 1, 12) + 1;
            maxGY = Math.min(maxGY, Math.max(util, minGY));
        }
        int minGZ = Math.floorDiv(bz0 - 5, 16);
        int maxGZ = Math.floorDiv(bz0 + blocksZ - 1 - 5, 16) + 1;
        int gsX = maxGX - minGX + 1;
        int gsY = maxGY - minGY + 1;
        int gsZ = maxGZ - minGZ + 1;
        int celdas = gsX * gsY * gsZ;
        // [DELTA] (2026-10-26) MESA DE FALTANTES: el tablero se queda en el halo de SIEMPRE (32,
        // el coste de precarga de siempre) y las columnas que la rejilla consulta y caen fuera se
        // ESCANEAN aqui (las pocas de siempre: ~6,5 ms/celda medidos) y se pasan al kernel como
        // tabla ordenada. Ensanchar el tablero costaba +26 ms (medido en `fusion1`) y la precarga
        // "dirigida" 135-162 ms (`fusion2`, los centros se hashean por gx,gy,gz).
        // [DELTA] (2026-11-01, G0) LA MESA DE FALTANTES ES UN IDA Y VUELTA A LA GPU, no un bucle
        // de CPU: `nivelesDeColumnas` lanza un lote de densidad y LEE el resultado. Va en el
        // acumulador de ESPERA porque el host se queda mirando; si sale caro, la cura es otro
        // reparto, no otro bucle. (o_O)
        long g0Fal = G0.t0();
        java.util.HashSet<Long> vistas = new java.util.HashSet<>();
        java.util.List<Long> clavesFuera = new java.util.ArrayList<>();
        java.util.List<int[]> colsFuera = new java.util.ArrayList<>();
        Long semilla = OrganelliumRngPosicional.semillaDe(random);
        int[] cPre = new int[3];
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    rango(random, semilla, minGX + i, minGY + j, minGZ + k, cPre);
                    for (int[] off : OFFSETS) {
                        int qx = QuartPos.toBlock(QuartPos.fromBlock(cPre[0] + (off[0] << 4)));
                        int qz = QuartPos.toBlock(QuartPos.fromBlock(cPre[2] + (off[1] << 4)));
                        long clave = claveColumna(qx, qz);
                        if (!vistas.add(clave)) {
                            continue;   // ya resuelta
                        }
                        // [DELTA] (2026-11-03) CON EL TABLERO PENDIENTE el predicado es
                        // GEOMETRICO: el tablero todavia no esta relleno, pero `marcarTodo`
                        // marca TODAS sus columnas, asi que "dentro del rectangulo" y "ya
                        // marcada" dan el mismo conjunto (la herencia del campo se conserva
                        // porque `superficie()` tambien la mira). (o_-)
                        boolean dentro = pend != null
                                ? (tab.indice(qx, qz) >= 0
                                        || tab.superficie(qx, qz) != Integer.MIN_VALUE)
                                : tab.superficie(qx, qz) != Integer.MIN_VALUE;
                        if (!dentro) {
                            clavesFuera.add(clave);
                            colsFuera.add(new int[]{qx, qz});
                        }
                    }
                }
            }
        }
        long[] extraKeys = null;
        int[] extraVals = null;
        // [DELTA] (2026-11-03) EL BUCLE DE HOST SE CUENTA APARTE: `esperaFaltantes` envolvia el
        // bloque ENTERO (HashSet<Long> con cajas, 122 `new int[2]`, `Integer[]` y un sort por
        // celda) y llamaba "espera" a trabajo de CPU. Son dos curas distintas (L1). (o_O)
        // [DELTA] (2026-11-03) Y AHORA LAS FALTANTES VIAJAN CON LAS HOJAS: su lote GRUESO se encola
        // en el MISMO `evalLotes` que las 5 hojas (una sola espera). Las coordenadas se preparan
        // aqui y el resultado se recoge despues. (^o^)
        int nF = clavesFuera.size();
        int[] fxs = null;
        int[] fzs = null;
        int[] nivelG = null;
        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        Compania compania = null;
        // [DELTA] (2026-11-03) EL TABLERO TAMBIEN VIAJA: si viene pendiente y su lote grueso no
        // esta evaluado, entra en la MISMA sumision que las hojas y las faltantes. (^o^)
        boolean conTablero = pend != null && pend.grueso == null;
        boolean faltantesEnCompania = false;
        if (nF > 0 || conTablero) {
            java.util.List<net.minecraft.world.level.levelgen.DensityFunction> cdfs =
                    new java.util.ArrayList<>(2);
            java.util.List<int[]> cxs = new java.util.ArrayList<>(2);
            java.util.List<int[]> cys = new java.util.ArrayList<>(2);
            java.util.List<int[]> czs = new java.util.ArrayList<>(2);
            int idxTablero = -1;
            if (nF > 0) {
                fxs = new int[nF];
                fzs = new int[nF];
                for (int m = 0; m < nF; m++) {
                    fxs[m] = colsFuera.get(m)[0];
                    fzs[m] = colsFuera.get(m)[1];
                }
                if (GRUESO && SUMISION_UNICA) {
                    nivelG = nivelesGruesos(nivelesY);
                    int porCol = nivelG.length;
                    int nG = nF * porCol;
                    int[] gx = buffers(0, nG);
                    int[] gy = buffers(1, nG);
                    int[] gz = buffers(2, nG);
                    int gi = 0;
                    for (int k = 0; k < nF; k++) {
                        for (int j = 0; j < porCol; j++) {
                            gx[gi] = fxs[k];
                            gy[gi] = yTop - nivelG[j] * cellH;
                            gz[gi] = fzs[k];
                            gi++;
                        }
                    }
                    cdfs.add(router.initialDensityWithoutJaggedness());
                    cxs.add(java.util.Arrays.copyOf(gx, gi));
                    cys.add(java.util.Arrays.copyOf(gy, gi));
                    czs.add(java.util.Arrays.copyOf(gz, gi));
                    faltantesEnCompania = true;
                }
            }
            if (conTablero) {
                idxTablero = cdfs.size();
                cdfs.add(router.initialDensityWithoutJaggedness());
                cxs.add(pend.gx);
                cys.add(pend.gy);
                czs.add(pend.gz);
            }
            if (!cdfs.isEmpty()) {
                compania = new Compania(cdfs, cxs, cys, czs);
                compania.idxTablero = idxTablero;
            }
        }
        G0.marcar("faltantesHost", g0Fal);

        // ---- LA SUMISION UNICA: 5 hojas + el lote grueso de las faltantes, UN finish ----
        long g0Hoj = G0.t0();
        long pHoj = GpuPeajes.t0();
        Hojas hojas = REJILLA_GPU ? loteHojasTodo(minGX, minGY, minGZ, gsX, gsY, gsZ,
                router, random, mem, compania) : null;
        GpuPeajes.hito(GpuPeajes.HOJAS, pHoj);   // [DELTA] 28/10 peaje: GPU + readback (x_x)
        // [DELTA] (2026-11-01, G0) Las HOJAS del DFCL: un lote de kernels + readback. Espera. (o_-)
        G0.marcarEspera("esperaHojas", g0Hoj);
        if (hojas == null) {
            return null;
        }
        // [DELTA] (2026-11-03) EL TABLERO SE CIERRA AQUI: su lote grueso ya volvio en la misma
        // espera que las hojas, y `plano()` (mas abajo) necesita el tablero relleno. (^o^)
        if (pend != null && pend.grueso == null && compania != null && compania.res != null
                && compania.idxTablero >= 0 && compania.idxTablero < compania.res.size()) {
            pend.grueso = compania.res.get(compania.idxTablero);
        }
        if (pend != null) {
            cerrarBarrido(router, params, tab, tab.origenX(), tab.origenZ(), tab.nx(), tab.nz(),
                    tab.lado(), pend);
        }

        if (nF > 0) {
            long g0Esp = G0.t0();
            int[] niveles = null;
            if (compania != null && compania.res != null && faltantesEnCompania
                    && compania.res.size() >= 1) {
                // La decision + el REFINO (que es el unico lote que queda suelto: depende del
                // grueso). Si el refino falla, se cae al camino de dos lotes.
                Barrido b = decidirYRefinar(router, params, fxs, fzs, nF, nivelG, cellH, yTop,
                        compania.res.get(0));
                niveles = b == null ? null : b.niveles;
            }
            if (niveles == null) {
                // [DELTA] (2026-10-26) EN LOTE, no scan por columna: 122 columnas x 350 us eran 43 ms
                // medidos en `fusion3` (el lote son ~6 k puntos, ~4 ms). Mismos valores: es el mismo
                // barrido (primer nivel de arriba abajo con densidad > umbral) que hace `superficie`.
                niveles = nivelesDeColumnas(router, params, fxs, fzs, nF);
            }
            G0.marcarEspera("esperaFaltantes", g0Esp);
            if (niveles == null) {
                return null;   // sin GPU para el lote: el camino CPU hace los scans
            }
            // [DELTA] (2026-11-03) AL CAMPO DEL MUNDO: estas columnas estan FUERA del tablero, asi
            // que hasta ahora se volvian a pedir en la celda siguiente (el mismo defecto del
            // tablero, una capa mas abajo). Se escriben en el campo y la vecina las hereda. (^o^)
            if (tab.campo() != null) {
                for (int m = 0; m < nF; m++) {
                    tab.marcarColumna(fxs[m], fzs[m], niveles[m]);
                }
            }
            long g0Pack = G0.t0();
            Integer[] orden = new Integer[nF];
            for (int m = 0; m < nF; m++) {
                orden[m] = m;
            }
            java.util.Arrays.sort(orden, (a, b) ->
                    Long.compare(clavesFuera.get(a), clavesFuera.get(b)));
            extraKeys = new long[nF];
            extraVals = new int[nF];
            for (int m = 0; m < nF; m++) {
                extraKeys[m] = clavesFuera.get(orden[m]);
                extraVals[m] = niveles[orden[m]];
            }
            N_EXTRA.addAndGet(nF);
            G0.marcar("faltantesHost", g0Pack);
        }
        long pRan = GpuPeajes.t0();
        int[] centros = new int[celdas * 3];
        int[] c = new int[3];
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    int gi = (j * gsZ + k) * gsX + i;
                    rango(random, semilla, minGX + i, minGY + j, minGZ + k, c);
                    centros[gi * 3] = c[0];
                    centros[gi * 3 + 1] = c[1];
                    centros[gi * 3 + 2] = c[2];
                }
            }
        }
        GpuPeajes.hito(GpuPeajes.RANGO, pRan);   // [DELTA] 28/10 peaje: RNG posicional en el HOST (x_x)
        OrganelliumGpuRinon.AguaGlobal g = params.global();
        // [DELTA] (2026-11-01, G0) El ENSAMBLADO en el device: solo ENCOLA (los buffers vuelven
        // como handles, no como datos) => es trabajo de host, barato. (o_-)
        long g0Ens = G0.t0();
        long pEns = GpuPeajes.t0();
        long[] bufs = OrganelliumGpuRinon.ensamblarEn(dev, centros,
                hojas.erosion, hojas.depth, hojas.flood, hojas.spread, hojas.lava,
                tab.plano(), tab.origenX(), tab.origenZ(), tab.lado(), tab.nx(), tab.nz(),
                extraKeys, extraVals,
                g.nivelLava(), g.nivelAgua(), g.tipoAgua(),
                net.minecraft.world.level.dimension.DimensionType.WAY_BELOW_MIN_Y,
                celdas);
        G0.marcar("ensamblar", g0Ens);
        GpuPeajes.hito(GpuPeajes.ENSAMBLAR, pEns);
        if (bufs == null) {
            return null;
        }
        return new RejillaDev(bufs[0], bufs[1], bufs[2],
                gsX, gsY, gsZ, minGX, minGY, minGZ, celdas,
                pend == null ? -1 : (pend.cerrado ? pend.cargadas : -1));
    }

    /**
     * [DELTA] (2026-10-26) B1: `loteHojas` sobre TODAS las celdas (sin mirar la memo). El camino
     * device no usa la memo (ver `rejillaEnDispositivo`); pedir solo fallos dejaria huecos.
     */
    public static Hojas loteHojasTodo(int minGX, int minGY, int minGZ, int gsX, int gsY,
                                       int gsZ, NoiseRouter router,
                                       PositionalRandomFactory random, Memoria mem) {
        return loteHojasTodo(minGX, minGY, minGZ, gsX, gsY, gsZ, router, random, mem, null);
    }

    /**
     * [DELTA] (2026-11-03) LA MISMA REJILLA, CON COMPANIA: los arboles de {@code compania} viajan en
     * el MISMO `evalLotes` que las 5 hojas (una espera en vez de dos). La compania es el lote grueso
     * de la mesa de faltantes del acuifero, que hasta hoy pagaba su propia ida y vuelta. (^o^)
     */
    public static Hojas loteHojasTodo(int minGX, int minGY, int minGZ, int gsX, int gsY,
                               int gsZ, NoiseRouter router,
                               PositionalRandomFactory random, Memoria mem, Compania compania) {
        int celdas = gsX * gsY * gsZ;
        int[] mx = new int[celdas];
        int[] my = new int[celdas];
        int[] mz = new int[celdas];
        Long semilla = OrganelliumRngPosicional.semillaDe(random);
        int[] c = new int[3];
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    int gi = (j * gsZ + k) * gsX + i;
                    rango(random, semilla, minGX + i, minGY + j, minGZ + k, c);
                    mx[gi] = c[0];
                    my[gi] = c[1];
                    mz[gi] = c[2];
                }
            }
        }
        OrganelliumCampoHojas campo = (CAMPO_HOJAS && mem != null) ? mem.hojas() : null;
        if (campo == null) {
            return ondaHojas(router, mx, my, mz, celdas, compania);
        }
        // [DELTA] (2026-11-03) SOLO LO QUE FALTA. La rejilla de una celda de 64x64 abarca 6x6xgsY
        // celdas de rejilla para un span de 4: cada centro lo piden hasta 4 celdas vecinas, y las
        // 5 hojas son funciones puras de la posicion. Se evalua lo que no esta en el campo y el
        // resto se lee de ahi. (^o^)
        int[] fx = new int[celdas];
        int[] fy = new int[celdas];
        int[] fz = new int[celdas];
        int[] fgi = new int[celdas];
        int nf = 0;
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    if (campo.celda(minGX + i, minGY + j, minGZ + k) != null) {
                        continue;
                    }
                    int gi = (j * gsZ + k) * gsX + i;
                    fgi[nf] = gi;
                    fx[nf] = mx[gi];
                    fy[nf] = my[gi];
                    fz[nf] = mz[gi];
                    nf++;
                }
            }
        }
        Hojas sub;
        if (nf > 0) {
            sub = ondaHojas(router, java.util.Arrays.copyOf(fx, nf),
                    java.util.Arrays.copyOf(fy, nf), java.util.Arrays.copyOf(fz, nf), nf,
                    compania);
            if (sub == null) {
                return null;
            }
            for (int m = 0; m < nf; m++) {
                int gi = fgi[m];
                int i = gi % gsX;
                int k = (gi / gsX) % gsZ;
                int j = gi / (gsX * gsZ);
                campo.guardar(minGX + i, minGY + j, minGZ + k, new double[]{
                        sub.erosion[m], sub.depth[m], sub.flood[m], sub.spread[m], sub.lava[m]});
            }
            N_HOJAS_NUEVAS.addAndGet(nf);
        } else if (compania != null) {
            // [DELTA] (2026-11-03) Todo heredado, pero la compania sigue necesitando su lote: se
            // evalua SOLA en la misma llamada (n = 0 hojas) para no perder la sumision. (o_-)
            ondaHojas(router, new int[0], new int[0], new int[0], 0, compania);
        }
        N_HOJAS_REUSO.addAndGet(celdas - nf);
        if (nf < celdas && N_HOJAS_AVISO.incrementAndGet() <= 6) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU hojas] {} de {} celdas de rejilla HEREDADAS del campo ({} evaluadas)",
                    celdas - nf, celdas, nf);
        }
        // El resto (y los recien calculados) se leen del campo: un solo camino, sin dos verdades.
        Hojas h = new Hojas(celdas);
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    double[] v = campo.celda(minGX + i, minGY + j, minGZ + k);
                    if (v == null) {
                        return null;   // el campo se desalojo a media celda: fallback CPU
                    }
                    int gi = (j * gsZ + k) * gsX + i;
                    h.erosion[gi] = v[0];
                    h.depth[gi] = v[1];
                    h.flood[gi] = v[2];
                    h.spread[gi] = v[3];
                    h.lava[gi] = v[4];
                }
            }
        }
        return h;
    }

    /** [DELTA] (2026-11-03) Celdas de rejilla que el campo se ahorro (censo de `esperaHojas`). (o_-) */
    private static final java.util.concurrent.atomic.AtomicLong N_HOJAS_REUSO =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong N_HOJAS_NUEVAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong N_HOJAS_AVISO =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-11-03) LA COMPANIA DE UNA SUMISION: arboles y coordenadas que viajan en el
     * MISMO `evalLotes` que las 5 hojas, para pagar UNA espera en vez de dos. `res` lo rellena
     * quien evalua (null = no se pudo, el llamador hace su propio lote).
     */
    public static final class Compania {
        public final java.util.List<net.minecraft.world.level.levelgen.DensityFunction> dfs;
        public final java.util.List<int[]> xs;
        public final java.util.List<int[]> ys;
        public final java.util.List<int[]> zs;
        public java.util.List<double[]> res;
        /**
         * [DELTA] (2026-11-03) El indice del lote del TABLERO dentro de {@code res}, o {@code -1}
         * si esta sumision no lleva tablero. Sin este indice el llamador tendria que suponer el
         * orden, y el orden cambia segun haya o no faltantes. (o_-)
         */
        public int idxTablero = -1;

        public Compania(java.util.List<net.minecraft.world.level.levelgen.DensityFunction> dfs,
                 java.util.List<int[]> xs, java.util.List<int[]> ys,
                 java.util.List<int[]> zs) {
            this.dfs = dfs;
            this.xs = xs;
            this.ys = ys;
            this.zs = zs;
        }
    }

    /**
     * [DELTA] (2026-10-26) B1: la onda de las 5 hojas para N puntos COMPLETOS (centros ya
     * resueltos, un punto por celda de rejilla). Comun a `loteHojasTodo` (device) y a los
     * tests. Null = algun lote fallo (fallback CPU).
     */
    private static Hojas ondaHojas(NoiseRouter router, int[] mx, int[] my, int[] mz, int n) {
        return ondaHojas(router, mx, my, mz, n, null);
    }

    /**
     * [DELTA] (2026-11-03) LA MISMA ONDA, con compania: si se pasa, sus arboles van en el MISMO
     * `evalLotes` (6 en vez de 5) y sus resultados salen por {@code compania.res}. Es la "una sola
     * sumision": la espera es de la cola, y la cola cobra por ida y vuelta (landmine 87).
     */
    private static Hojas ondaHojas(NoiseRouter router, int[] mx, int[] my, int[] mz, int n,
                                   Compania compania) {
        if (compania != null) {
            compania.res = null;
        }
        if (n <= 0 && compania == null) {
            return null;
        }
        long t0 = System.nanoTime();
        int[] sx = new int[Math.max(0, n)];
        int[] sy = new int[Math.max(0, n)];
        int[] sz = new int[Math.max(0, n)];
        int[] lx = new int[Math.max(0, n)];
        int[] ly = new int[Math.max(0, n)];
        int[] lz = new int[Math.max(0, n)];
        for (int m = 0; m < n; m++) {
            int x = mx[m];
            int y = my[m];
            int z = mz[m];
            sx[m] = Math.floorDiv(x, 16);
            sy[m] = Math.floorDiv(y, 40);
            sz[m] = Math.floorDiv(z, 16);
            lx[m] = Math.floorDiv(x, 64);
            ly[m] = Math.floorDiv(y, 40);
            lz[m] = Math.floorDiv(z, 64);
        }
        double[] e = null;
        double[] d = null;
        double[] f = null;
        double[] s = null;
        double[] l = null;
        // [DELTA] (2026-10-26) LAS 5 HOJAS EN UN DRENAJE (piezas 2-4 del modelo de concurrencia).
        // Antes: una onda de 3 + `spread` + `lava` sueltas = 3 drenajes y 3 readbacks, encadenados
        // por `== null` sin dependencia real. `lotes()` encola los 5 kernels y espera UNA vez, con
        // los buffers de la arena. El camino viejo queda como fallback exacto.
        java.util.List<net.minecraft.world.level.levelgen.DensityFunction> dfs =
                new java.util.ArrayList<>(6);
        java.util.List<int[]> xss = new java.util.ArrayList<>(6);
        java.util.List<int[]> yss = new java.util.ArrayList<>(6);
        java.util.List<int[]> zss = new java.util.ArrayList<>(6);
        if (n > 0) {
            dfs.add(router.erosion());
            dfs.add(router.depth());
            dfs.add(router.fluidLevelFloodednessNoise());
            dfs.add(router.fluidLevelSpreadNoise());
            dfs.add(router.lavaNoise());
            xss.add(mx);
            xss.add(mx);
            xss.add(mx);
            xss.add(sx);
            xss.add(lx);
            yss.add(my);
            yss.add(my);
            yss.add(my);
            yss.add(sy);
            yss.add(ly);
            zss.add(mz);
            zss.add(mz);
            zss.add(mz);
            zss.add(sz);
            zss.add(lz);
        }
        final int nHojas = dfs.size();
        if (compania != null) {
            dfs.addAll(compania.dfs);
            xss.addAll(compania.xs);
            yss.addAll(compania.ys);
            zss.addAll(compania.zs);
        }
        java.util.List<double[]> lote = LOTE_CELDA ? OrganelliumCoralRuidosGpu.lotes(dfs, xss, yss, zss)
                : null;
        if (lote != null && lote.size() == dfs.size()) {
            if (nHojas == 5) {
                e = lote.get(0);
                d = lote.get(1);
                f = lote.get(2);
                s = lote.get(3);
                l = lote.get(4);
            }
            if (compania != null) {
                compania.res = lote.subList(nHojas, lote.size());
            }
        } else if (n > 0) {
            java.util.List<double[]> onda3 = OrganelliumCoralRuidosGpu.onda(
                    java.util.Arrays.asList(router.erosion(), router.depth(),
                            router.fluidLevelFloodednessNoise()),
                    mx, my, mz);
            if (onda3 != null) {
                e = onda3.get(0);
                d = onda3.get(1);
                f = onda3.get(2);
            } else {
                e = loteDensidad(router.erosion(), mx, my, mz);
                d = e == null ? null : loteDensidad(router.depth(), mx, my, mz);
                f = d == null ? null
                        : loteDensidad(router.fluidLevelFloodednessNoise(), mx, my, mz);
            }
            s = f == null ? null
                    : loteDensidad(router.fluidLevelSpreadNoise(), sx, sy, sz);
            l = s == null ? null : loteDensidad(router.lavaNoise(), lx, ly, lz);
        }
        if (n <= 0) {
            // Todo heredado: la compania se evaluo sola (o no se pudo) y no hay hojas que armar.
            MS_HOJAS.addAndGet(System.nanoTime() - t0);
            N_HOJAS.incrementAndGet();
            return new Hojas(0);
        }
        if (e == null || d == null || f == null || s == null || l == null) {
            return null;
        }
        Hojas h = new Hojas(n);
        for (int m = 0; m < n; m++) {
            h.erosion[m] = e[m];
            h.depth[m] = d[m];
            h.flood[m] = f[m];
            h.spread[m] = s[m];
            h.lava[m] = l[m];
        }
        MS_HOJAS.addAndGet(System.nanoTime() - t0);
        N_HOJAS.incrementAndGet();
        return h;
    }

    public static final java.util.concurrent.atomic.AtomicLong MS_HOJAS =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong N_HOJAS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26) FASE 2: recoge los puntos de las 5 hojas (solo fallos de memo,
     * en orden de rejilla) y los evalua en 5 lotes. Null = fallback CPU integro (algun lote
     * fallo o no habia nada que evaluar): llamar con CPU es siempre correcto.
     */
    private static Hojas loteHojas(int minGX, int minGY, int minGZ, int gsX, int gsY, int gsZ,
                                   NoiseRouter router, PositionalRandomFactory random,
                                   Memoria mem) {
        int celdas = gsX * gsY * gsZ;
        int[] mx = new int[celdas];
        int[] my = new int[celdas];
        int[] mz = new int[celdas];
        int[] missGi = new int[celdas];
        int nMiss = 0;
        Long semilla = OrganelliumRngPosicional.semillaDe(random);
        int[] c = new int[3];
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    int gx = minGX + i;
                    int gy = minGY + j;
                    int gz = minGZ + k;
                    if (mem.rejilla(BlockPos.asLong(gx, gy, gz)) != null) {
                        continue;
                    }
                    rango(random, semilla, gx, gy, gz, c);
                    mx[nMiss] = c[0];
                    my[nMiss] = c[1];
                    mz[nMiss] = c[2];
                    missGi[nMiss] = (j * gsZ + k) * gsX + i;
                    nMiss++;
                }
            }
        }
        if (nMiss == 0) {
            return null;
        }
        long t0 = System.nanoTime();
        int[] ex = new int[nMiss];
        int[] ey = new int[nMiss];
        int[] ez = new int[nMiss];
        int[] sx = new int[nMiss];
        int[] sy = new int[nMiss];
        int[] sz = new int[nMiss];
        int[] lx = new int[nMiss];
        int[] ly = new int[nMiss];
        int[] lz = new int[nMiss];
        for (int m = 0; m < nMiss; m++) {
            int x = mx[m];
            int y = my[m];
            int z = mz[m];
            ex[m] = x;
            ey[m] = y;
            ez[m] = z;
            sx[m] = Math.floorDiv(x, 16);
            sy[m] = Math.floorDiv(y, 40);
            sz[m] = Math.floorDiv(z, 16);
            lx[m] = Math.floorDiv(x, 64);
            ly[m] = Math.floorDiv(y, 40);
            lz[m] = Math.floorDiv(z, 64);
        }
        // [DELTA] (2026-10-24) F3': erosion/depth/flood comparten coordenadas => UNA onda
        // (1 upload + 1 finish en vez de 3). spread/lava usan otro mallado y van sueltas.
        // Si la onda no puede (slots de columna, fallo), el camino por lote de siempre.
        double[] e;
        double[] d;
        double[] f;
        double[] s;
        double[] l;
        // [DELTA] (2026-10-26) LAS 5 HOJAS EN UN DRENAJE (ver el otro sitio de hojas).
        java.util.List<double[]> lote5 = LOTE_CELDA ? OrganelliumCoralRuidosGpu.lotes(
                java.util.Arrays.asList(router.erosion(), router.depth(),
                        router.fluidLevelFloodednessNoise(),
                        router.fluidLevelSpreadNoise(), router.lavaNoise()),
                java.util.Arrays.asList(ex, ex, ex, sx, lx),
                java.util.Arrays.asList(ey, ey, ey, sy, ly),
                java.util.Arrays.asList(ez, ez, ez, sz, lz)) : null;
        if (lote5 != null) {
            e = lote5.get(0);
            d = lote5.get(1);
            f = lote5.get(2);
            s = lote5.get(3);
            l = lote5.get(4);
        } else {
            java.util.List<double[]> onda3 = OrganelliumCoralRuidosGpu.onda(
                    java.util.Arrays.asList(router.erosion(), router.depth(),
                            router.fluidLevelFloodednessNoise()),
                    ex, ey, ez);
            if (onda3 != null) {
                e = onda3.get(0);
                d = onda3.get(1);
                f = onda3.get(2);
            } else {
                e = loteDensidad(router.erosion(), ex, ey, ez);
                d = e == null ? null : loteDensidad(router.depth(), ex, ey, ez);
                f = d == null ? null
                        : loteDensidad(router.fluidLevelFloodednessNoise(), ex, ey, ez);
            }
            s = f == null ? null
                    : loteDensidad(router.fluidLevelSpreadNoise(), sx, sy, sz);
            l = s == null ? null : loteDensidad(router.lavaNoise(), lx, ly, lz);
        }
        if (e == null || d == null || f == null || s == null || l == null) {
            return null;
        }
        Hojas h = new Hojas(celdas);
        for (int m = 0; m < nMiss; m++) {
            int gi = missGi[m];
            h.erosion[gi] = e[m];
            h.depth[gi] = d[m];
            h.flood[gi] = f[m];
            h.spread[gi] = s[m];
            h.lava[gi] = l[m];
        }
        MS_HOJAS.addAndGet(System.nanoTime() - t0);
        N_HOJAS.incrementAndGet();
        return h;
    }

    /**
     * [DELTA] (2026-10-26) FASE 2: `estadoDe` con hojas precomputadas (misma rama, mismo orden;
     * re-chequea la memo como el original). El camino CPU queda intacto como fallback.
     */
    private static int[] estadoDeHojas(int gx, int gy, int gz, int gi, Hojas hojas,
                                       NoiseRouter router, PositionalRandomFactory random,
                                       Parametros params, Superficies donde, Memoria mem) {
        long clave = BlockPos.asLong(gx, gy, gz);
        int[] guardado = mem.rejilla(clave);
        if (guardado != null) {
            MEM_HIT.incrementAndGet();
            return guardado;
        }
        MEM_MISS.incrementAndGet();
        int[] c = new int[3];
        rango(random, OrganelliumRngPosicional.semillaDe(random), gx, gy, gz, c);
        Fluido fluido = fluidoDeHojas(c[0], c[1], c[2], gi, hojas, router, params, donde);
        int[] estado = new int[]{c[0], c[1], c[2], fluido.nivel(), fluido.tipo()};
        mem.rejilla(clave, estado);
        return estado;
    }

    /**
     * [DELTA] (2026-10-26) FASE 2: espejo de `fluidoDe` con hojas (formulas de vanilla al pie;
     * ver `isDeepDarkRegion`, `computeSurfaceLevel`, `computeRandomizedFluidSurfaceLevel` y
     * `computeFluidType`). Difiere del CPU solo en fp32-vs-fp64 de las hojas (regla del coral).
     */
    private static Fluido fluidoDeHojas(int x, int y, int z, int gi, Hojas hojas,
                                        NoiseRouter router, Parametros params,
                                        Superficies donde) {
        Fluido global = globalEn(y, params);
        int i = Integer.MAX_VALUE;
        int j = y + 12;
        int k = y - 12;
        boolean fluidoPresente = false;
        for (int[] off : OFFSETS) {
            int l = x + (off[0] << 4);
            int i1 = z + (off[1] << 4);
            int j1 = superficie(l, i1, router, params, donde);
            int k1 = j1 + 8;
            boolean esCentral = off[0] == 0 && off[1] == 0;
            if (esCentral && k > k1) {
                return global;
            }
            boolean arriba = j > k1;
            if (arriba || esCentral) {
                Fluido s = globalEn(k1, params);
                if (en(s, k1) != OrganelliumGpuRinon.AIRE) {
                    if (esCentral) {
                        fluidoPresente = true;
                    }
                    if (arriba) {
                        return s;
                    }
                }
            }
            i = Math.min(i, j1);
        }
        boolean profundo = hojas.erosion[gi] < -0.225F && hojas.depth[gi] > 0.9F;
        int nivel;
        {
            double d0;
            double d1;
            if (profundo) {
                d0 = -1.0;
                d1 = -1.0;
            } else {
                int ii = i + 8 - y;
                double d2 = fluidoPresente ? Mth.clampedMap((double) ii, 0.0, 64.0, 1.0, 0.0)
                        : 0.0;
                double d3 = Mth.clamp(hojas.flood[gi], -1.0, 1.0);
                double d4 = Mth.map(d2, 1.0, 0.0, -0.3, 0.8);
                double d5 = Mth.map(d2, 1.0, 0.0, -0.8, 0.4);
                d0 = d3 - d5;
                d1 = d3 - d4;
            }
            if (d1 > 0.0) {
                nivel = global.nivel();
            } else if (d0 > 0.0) {
                int kk = Math.floorDiv(x, 16);
                int ll = Math.floorDiv(y, 40);
                int i1 = Math.floorDiv(z, 16);
                int j1 = ll * 40 + 20;
                double d0b = hojas.spread[gi] * 10.0;
                int l1 = Mth.quantize(d0b, 3);
                int i2 = j1 + l1;
                nivel = Math.min(i, i2);
            } else {
                nivel = DimensionType.WAY_BELOW_MIN_Y;
            }
        }
        int tipo = global.tipo();
        if (nivel <= -10 && nivel != DimensionType.WAY_BELOW_MIN_Y
                && global.tipo() != OrganelliumGpuRinon.LAVA) {
            double d0 = hojas.lava[gi];
            if (Math.abs(d0) > 0.3) {
                tipo = OrganelliumGpuRinon.LAVA;
            }
        }
        return new Fluido(nivel, tipo);
    }

    /**
     * [DELTA] vanilla: {@code Aquifer.NoiseBasedAquifer.computeFluid} al pie de la letra: el
     * fluido global, los 13 muestreos de la superficie y el nivel (floodedness/spread) + el tipo
     * (lavaNoise).
     */
    public static Fluido fluidoDe(int x, int y, int z, NoiseRouter router, Parametros params,
                                  Memoria mem) {
        return fluidoDe(x, y, z, router, params, new SuperficiesDeMemoria(mem));
    }

    /** [DELTA] (2026-10-23) El fluido con las superficies del TABLERO (sin claves ni cajas). */
    public static Fluido fluidoDe(int x, int y, int z, NoiseRouter router, Parametros params,
                                  Superficies donde) {
        long t0 = SONDA ? System.nanoTime() : 0L;
        Fluido global = globalEn(y, params);
        int i = Integer.MAX_VALUE;
        int j = y + 12;
        int k = y - 12;
        boolean fluidoPresente = false;
        for (int[] off : OFFSETS) {
            int l = x + (off[0] << 4);
            int i1 = z + (off[1] << 4);
            int j1 = superficie(l, i1, router, params, donde);
            int k1 = j1 + 8;
            boolean esCentral = off[0] == 0 && off[1] == 0;
            if (esCentral && k > k1) {
                return global;
            }
            boolean arriba = j > k1;
            if (arriba || esCentral) {
                Fluido s = globalEn(k1, params);
                if (en(s, k1) != OrganelliumGpuRinon.AIRE) {
                    if (esCentral) {
                        fluidoPresente = true;
                    }
                    if (arriba) {
                        return s;
                    }
                }
            }
            i = Math.min(i, j1);
        }
        long tNivel = System.nanoTime();
        int nivel = nivelSuperficie(x, y, z, global, i, fluidoPresente, router);
        MS_NIVEL.addAndGet(System.nanoTime() - tNivel);
        long tLava = System.nanoTime();
        int tipo = tipoFluido(x, y, z, global, nivel, router);
        MS_LAVA.addAndGet(System.nanoTime() - tLava);
        if (SONDA) {
            long ns = System.nanoTime() - t0;
            MS_FLUIDO.addAndGet(ns);
            N_FLUIDO.incrementAndGet();
        }
        return new Fluido(nivel, tipo);
    }

    /** [DELTA] (2026-10-23) LA SONDA del acuifero: cuanto se va en la geometria (barata) y cuanto
     * en las 2-4 densidades de `nivelSuperficie`/`tipoFluido`. */
    private static final boolean SONDA = true;
    public static final java.util.concurrent.atomic.AtomicLong MS_FLUIDO =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MS_DENSIDAD =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong N_FLUIDO =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong N_DENSIDAD =
            new java.util.concurrent.atomic.AtomicLong();
    // [DELTA] (2026-10-26) FASE 0: desglose de `estadoDe` (hits del tablero vs scans de CPU
    // vs nivel vs lava vs memo). Sin esto se optimizaba a ciegas (el `fluidoDe=360 us`
    // no decia donde). Contadores siempre (baratos), log con throttle.
    public static final java.util.concurrent.atomic.AtomicLong N_SUP_HIT =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MS_SUP_SCAN =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong N_SUP_SCAN =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] (2026-10-26) Cuantas veces el barrido devuelve el centinela MAX_VALUE (throttle). */
    public static final java.util.concurrent.atomic.AtomicInteger SONDA_CENTINELA =
            new java.util.concurrent.atomic.AtomicInteger();
    public static final java.util.concurrent.atomic.AtomicLong MS_NIVEL =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MS_LAVA =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MEM_HIT =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MEM_MISS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-23) UN contexto de densidad MUTABLE por hilo, en vez de un
     * {@code SinglePointContext} por evaluacion.
     *
     * <p>POR QUE: cada {@code compute} del acuifero creaba un record, y `superficie` hace hasta 48
     * por columna-quart: en una celda son MILES de objetos solo para LEER tres enteros. El
     * contrato de {@code FunctionContext} es de solo lectura, asi que reusar la instancia es
     * exacto (se fijan los tres campos justo antes de cada {@code compute}).
     */
    private static final ThreadLocal<Ctx> CTX = ThreadLocal.withInitial(Ctx::new);

    private static DensityFunction.FunctionContext ctxDe(int x, int y, int z) {
        return CTX.get().fijar(x, y, z);
    }

    private static final class Ctx implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        Ctx fijar(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }

        @Override
        public int blockX() {
            return this.x;
        }

        @Override
        public int blockY() {
            return this.y;
        }

        @Override
        public int blockZ() {
            return this.z;
        }
    }

    /**
     * [DELTA] (2026-10-23) El azar posicional por hilo (cero objetos): ver
     * {@link OrganelliumRngPosicional}.
     */
    private static final ThreadLocal<OrganelliumRngPosicional.Rng> RNG =
            ThreadLocal.withInitial(OrganelliumRngPosicional.Rng::new);

    /** [DELTA] vanilla: {@code preliminarySurfaceLevel} (snap a 4 bloques + barrido de 8 en 8). */
    public static int superficie(int x, int z, NoiseRouter router, Parametros params,
                                 Memoria mem) {
        return superficie(x, z, router, params, new SuperficiesDeMemoria(mem));
    }

    /**
     * [DELTA] (2026-10-23) El barrido sobre un {@link Superficies} (el tablero denso en produccion).
     *
     * <p>EL ALGORITMO ES EL DE VANILLA, punto por punto: de arriba abajo de 8 en 8, el primer nivel
     * con densidad {@code > UMBRAL_SUPERFICIE}. Y mira: los puntos que consulta caen EXACTAMENTE en
     * las esquinas de la celda de interpolacion 4x8x4 (columnas alineadas a quart, Y de 8 en 8)
     * =&gt; no es "ruido continuo", es la RETICULA. (^o^)
     */
    public static int superficie(int x, int z, NoiseRouter router, Parametros params,
                                 Superficies donde) {
        int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
        int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
        int guardado = donde.superficie(qx, qz);
        if (guardado != Integer.MIN_VALUE) {
            N_SUP_HIT.incrementAndGet();
            return guardado;
        }
        long tScan = System.nanoTime();
        DensityFunction densidad = router.initialDensityWithoutJaggedness();
        int nivel = Integer.MAX_VALUE;
        for (int l = params.minY() + params.altura(); l >= params.minY(); l -= params.cellHeight()) {
            if (densidad.compute(ctxDe(qx, l, qz))
                    > UMBRAL_SUPERFICIE) {
                nivel = l;
                break;
            }
        }
        donde.marcar(qx, qz, nivel);
        // [DELTA] (2026-10-26) SONDA DEL CENTINELA. `Integer.MAX_VALUE` significa "el barrido no
        // encontro densidad > 0.390625 en NINGUNA Y". Es el centinela de vanilla, pero el acuifero
        // lo usa como TOPE (`i = Math.min(i, j1)`) y `nivelAleatorio` hace
        // `Math.min(maxSuperficie, i2)`: sin tope, el nivel sale de la Y de la celda (~300) y el
        // agua sube al cielo. Ese es el unico camino que produce un pilar de agua por encima del
        // terreno. Esta sonda dice si ocurre y DONDE, antes de tocar nada. (o_O)
        if (nivel == Integer.MAX_VALUE && SONDA_CENTINELA.incrementAndGet() <= 12) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                    "[W-GPU centinela] superficie({},{}) = MAX_VALUE (sin densidad > {} en ninguna"
                            + " Y): el acuifero se queda SIN TOPE aqui", qx, qz, UMBRAL_SUPERFICIE);
        }
        MS_SUP_SCAN.addAndGet(System.nanoTime() - tScan);
        N_SUP_SCAN.incrementAndGet();
        return nivel;
    }

    /**
     * [DELTA] P2: precarga las superficies de una celda (y su halo) en UN dispatch. */
    public static int precargarSuperficies(NoiseRouter router, Parametros params, Memoria mem,
                                            int baseX, int baseZ, int blocksX, int blocksZ) {
        int lado = 4;    // QuartPos: la superficie se cachea por quart
        int halo = HALO;   // ver HALO: los OFFSETS del acuifero llegan a +-43 bloques desde el centro
        int niv = (params.altura() / paramCellHeight(params)) + 1;
        return precargarCon(router, params, new SuperficiesDeMemoria(mem),
                QuartPos.toBlock(QuartPos.fromBlock(baseX - halo)),
                QuartPos.toBlock(QuartPos.fromBlock(baseZ - halo)),
                (blocksX + 2 * halo) / lado + 1, (blocksZ + 2 * halo) / lado + 1,
                lado, niv, params.minY() + params.altura());
    }

    /**
     * [DELTA] (2026-10-23) LA PRECARGA SOBRE EL TABLERO DE LA CELDA: usa LA GEOMETRIA DEL TABLERO
     * (asi el indice denso del tablero y el de la precarga no pueden discrepar) y escribe por
     * INDICE, sin claves {@code BlockPos.asLong}.
     */
    public static int precargarSuperficies(NoiseRouter router, Parametros params, Tablero tablero) {
        // [DELTA] (2026-10-23) PRIMERO EL KERNEL DEL BARRIDO: una columna por work-item, con SALIDA
        // TEMPRANA y sin subir coordenadas (las deduce del indice del tablero). Si no hay GPU (o el
        // programa no compila), se cae al camino por lotes de `precargarCon`.
        //
        // OJO: APAGADO POR DEFECTO (`organellium.coral.rinon.kernel`) hasta que `SuperficieGpuTest`
        // de verde CON NUMEROS. Regla del proyecto: ningun camino nuevo va ON sin su puerta.
        int porKernel = KERNEL_SUPERFICIE
                ? OrganelliumCoralSuperficieGpu.barrido(OrganelliumGpuDevice.get(),
                        OrganelliumCoralSuperficieGpu.funcion(router), tablero,
                        params.minY() + params.altura(), paramCellHeight(params),
                        (float) UMBRAL_SUPERFICIE)
                : 0;
        if (porKernel > 0) {
            return porKernel;
        }
        return precargarCon(router, params, tablero, tablero.origenX(), tablero.origenZ(),
                tablero.nx(), tablero.nz(), tablero.lado(), tablero.nivelesY(), tablero.yTop());
    }

    private static int paramCellHeight(Parametros params) {
        return Math.max(1, params.cellHeight());
    }

    private static int precargarCon(NoiseRouter router, Parametros params, Superficies donde,
                                    int qx0, int qz0, int nx, int nz, int lado, int niveleY,
                                    int yTop) {
        if (!OrganelliumCoralRuidosGpu.disponible() || router == null) {
            return 0;
        }
        if (GRUESO) {
            return grueso(router, params, donde, qx0, qz0, nx, nz, lado, niveleY, yTop);
        }
        int n = nx * nz * niveleY;
        // [DELTA] (2026-10-26) FASE 0: splits del batch (llenar vs densidad vs mejor+marcar).
        long tLlenar = System.nanoTime();
        // [DELTA] (2026-10-23) LAS POSICIONES NO SE GUARDAN: se derivan del indice
        // (`col = i / niveles`). Asi sobraban `colDe[]` y `colY[]` (2 x 53.361 ints = 427 KB por
        // celda) y los tres arrays de coordenadas se reusan por hilo.
        int[] xs = buffers(0, n);
        int[] ys = buffers(1, n);
        int[] zs = buffers(2, n);
        int i = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int qx = qx0 + cx * lado;
                int qz = qz0 + cz * lado;
                if (donde.superficie(qx, qz) != Integer.MIN_VALUE) {
                    continue;   // ya esta en el tablero
                }
                for (int k = 0; k < niveleY; k++) {
                    xs[i] = qx;
                    ys[i] = yTop - k * params.cellHeight();
                    zs[i] = qz;
                    i++;
                }
            }
        }
        if (i == 0) {
            return 0;
        }
        int[] px = java.util.Arrays.copyOf(xs, i);
        int[] py = java.util.Arrays.copyOf(ys, i);
        int[] pz = java.util.Arrays.copyOf(zs, i);
        long tDensidad = System.nanoTime();
        double[] v = loteDensidad(router.initialDensityWithoutJaggedness(), px, py, pz);
        long msDensidad = (System.nanoTime() - tDensidad) / 1_000_000L;
        long msLlenar = (System.nanoTime() - tLlenar) / 1_000_000L - msDensidad;
        if (v == null) {
            return 0;
        }
        long tMejor = System.nanoTime();
        // El bucle de vanilla: el PRIMER y (de arriba abajo) con densidad > UMBRAL.
        int[] mejor = mejor(nx * nz);
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        refinarFino(mejor, v, ys, i, niveleY);
        int cargadas = marcarTodo(donde, qx0, qz0, nx, nz, lado, mejor);
        long msMejor = (System.nanoTime() - tMejor) / 1_000_000L;
        if (SONDA_TABLAS.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] superficies: {} puntos, densidad(GPU)={} ms"
                            + " (llenar={} mejor+marcar={})",
                    i, msDensidad, msLlenar, msMejor);
        }
        // [DELTA] (2026-10-24) Sin throttle: el muro (28-139 ms) esta en celdas tardias que la
        // sonda nunca ve. Si el batch fino tarda, que diga donde (el dispatch ya probo 2 ms).
        if (msLlenar + msDensidad + msMejor >= 40 && N_PRECARGAR_AVISO.incrementAndGet() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] precarga LENTA (fino): {} puntos llenar={}ms densidad={}ms"
                            + " mejor+marcar={}ms",
                    i, msLlenar, msDensidad, msMejor);
        }
        return cargadas;
    }

    /** [DELTA] (2026-10-26) El lote por la via que diga el flag (comun a fino y grueso). */
    private static double[] loteDensidad(net.minecraft.world.level.levelgen.DensityFunction df,
                                         int[] px, int[] py, int[] pz) {
        // FASE 1a: via directa (sin la cola Java) por default.
        return OrganelliumCoralRuidosGpu.DIRECTO
                ? OrganelliumCoralRuidosGpu.densidadDirecta(df, px, py, pz)
                : OrganelliumCoralRuidosGpu.densidad(df, px, py, pz);
    }

    /** [DELTA] (2026-10-26) El bucle fino de vanilla (primer y de arriba abajo), extraido. */
    private static void refinarFino(int[] mejor, double[] v, int[] ys, int i, int niveleY) {
        for (int k = 0; k < i; k++) {
            int col = k / niveleY;
            if (v[k] > UMBRAL_SUPERFICIE && mejor[col] == Integer.MAX_VALUE) {
                mejor[col] = ys[k];
            }
        }
    }

    /** [DELTA] (2026-10-26) Marcar lo hallado en el tablero (comun a fino y grueso). */
    private static int marcarTodo(Superficies donde, int qx0, int qz0, int nx, int nz, int lado,
                                  int[] mejor) {
        int cargadas = 0;
        for (int col = 0; col < nx * nz; col++) {
            int qx = qx0 + (col % nx) * lado;
            int qz = qz0 + (col / nx) * lado;
            if (donde.superficie(qx, qz) != Integer.MIN_VALUE) {
                continue;
            }
            donde.marcar(qx, qz, mejor[col]);
            cargadas++;
        }
        return cargadas;
    }

    /**
     * [DELTA] (2026-10-26) GRUESO + REFINO, **los dos en KERNEL**.
     *
     * <p>POR QUE (medido): la version anterior hacia el refino en CPU
     * (`arbol.compute` por hueco) y costaba 27-177 ms — mas que el dispatch que el grueso
     * ahorraba (`precslow`), asi que el flag quedo OFF. La idea del grueso es buena (evaluar
     * 1 de cada 4 niveles basta para localizar la superficie); lo que sobraba era el refino
     * en Java.
     *
     * <p>COMO: fase 1 evalua los niveles gruesos (l = 0, 4, 8...) en UN lote; se busca el
     * primer j que cruza el umbral. Fase 2 evalua SOLO los niveles intermedios del hueco
     * (<=3 por columna que acerto) en OTRO lote y se queda el primero que cruza. Total:
     * ~13 + 3 = 16 puntos por columna en vez de 49 (un 33 %), con los MISMOS valores que el
     * barrido fino (T1' lo exige: exacto en celdas reales).
     */
    /**
     * [DELTA] (2026-11-03) EL BARRIDO DEL TABLERO, PARTIDO EN DOS MITADES.
     *
     * <p><b>POR QUE</b>: el barrido tiene dos lotes de GPU (grueso y refino) y el segundo depende
     * del primero, pero el PRIMERO no depende de nada de la celda. Partirlo permite encolar el
     * grueso junto al de las hojas del acuifero (una sola espera) y dejar el refino donde toca.
     *
     * <p>Lo que viaja aqui es todo lo de HOST: las columnas que faltan, los indices para volver a
     * colocarlas y las coordenadas del lote grueso. {@code grueso} lo rellena quien evalua (el
     * `evalLotes` compartido o el lote propio de `grueso`). (^o^)
     */
    public static final class TableroPendiente {
        public final int[] px;
        public final int[] pz;
        /** Indice de cada columna dentro del tablero (para volver a colocarlas). (o_-) */
        public final int[] colIdx;
        public final int total;
        public final int[] nivelG;
        public final int cellH;
        public final int yTop;
        /** Coordenadas del lote GRUESO, en el orden {@code k*porCol + j}. (o_-) */
        public final int[] gx;
        public final int[] gy;
        public final int[] gz;
        /** Lo rellena quien evalua; null = todavia no hay valores. (o_-) */
        public double[] grueso;
        public int puntos;
        public int refino;
        public int cargadas;
        public boolean cerrado;

        TableroPendiente(int[] px, int[] pz, int[] colIdx, int total, int[] nivelG, int cellH,
                         int yTop, int[] gx, int[] gy, int[] gz) {
            this.px = px;
            this.pz = pz;
            this.colIdx = colIdx;
            this.total = total;
            this.nivelG = nivelG;
            this.cellH = cellH;
            this.yTop = yTop;
            this.gx = gx;
            this.gy = gy;
            this.gz = gz;
        }

        public int columnas() {
            return this.px.length;
        }

        public int puntos() {
            return this.gx.length;
        }
    }

    /** [DELTA] (2026-11-03) La geometria del tablero como parametros del barrido. (o_-) */
    public static TableroPendiente prepararBarrido(Parametros params, Tablero tablero) {
        return prepararBarrido(params, tablero, tablero.origenX(), tablero.origenZ(),
                tablero.nx(), tablero.nz(), tablero.lado(), tablero.nivelesY(), tablero.yTop());
    }

    /**
     * [DELTA] (2026-11-03) LA MITAD DE HOST del barrido: que columnas faltan y con que coordenadas
     * se muestrean sus niveles gruesos. No toca la GPU.
     *
     * @return {@code null} si no falta ninguna columna (todo heredado del campo).
     */
    public static TableroPendiente prepararBarrido(Parametros params, Superficies donde,
                                                   int qx0, int qz0, int nx, int nz, int lado,
                                                   int niveleY, int yTop) {
        long g0 = G0.t0();
        int total = nx * nz;
        // [DELTA] (2026-11-03) UNA SOLA PASADA: antes cada uno de los 4 bucles volvia a preguntar
        // `donde.superficie()` (4 x 1089 consultas al campo, y con el campo son de verdad). Ahora
        // se decide una vez y los otros tres leen un bit. (o_-)
        boolean[] falta = new boolean[total];
        int nCols = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                if (donde.superficie(qx0 + cx * lado, qz0 + cz * lado) != Integer.MIN_VALUE) {
                    continue;
                }
                falta[cz * nx + cx] = true;
                nCols++;
            }
        }
        if (nCols == 0) {
            G0.marcar("tableroLlenar", g0);
            return null;
        }
        int[] px = new int[nCols];
        int[] pz = new int[nCols];
        int[] colIdx = new int[nCols];
        int m = 0;
        for (int col = 0; col < total; col++) {
            if (!falta[col]) {
                continue;
            }
            px[m] = qx0 + (col % nx) * lado;
            pz[m] = qz0 + (col / nx) * lado;
            colIdx[m] = col;
            m++;
        }
        G0.marcar("tableroLlenar", g0);
        int cellH = Math.max(1, params.cellHeight());
        int[] nivelG = nivelesGruesos(niveleY);
        int porCol = nivelG.length;
        int nG = nCols * porCol;
        int[] gx = new int[nG];
        int[] gy = new int[nG];
        int[] gz = new int[nG];
        int gi = 0;
        for (int k = 0; k < nCols; k++) {
            for (int j = 0; j < porCol; j++) {
                gx[gi] = px[k];
                gy[gi] = yTop - nivelG[j] * cellH;
                gz[gi] = pz[k];
                gi++;
            }
        }
        return new TableroPendiente(px, pz, colIdx, total, nivelG, cellH, yTop, gx, gy, gz);
    }

    /**
     * [DELTA] (2026-11-03) LA MITAD DE GPU del barrido: decision + REFINO + marcar. Consume los
     * valores gruesos que dejo quien evaluo ({@code p.grueso}).
     *
     * @return columnas marcadas, o 0 si el refino fallo (el llamador cae a su respaldo).
     */
    public static int cerrarBarrido(NoiseRouter router, Parametros params, Superficies donde,
                                    int qx0, int qz0, int nx, int nz, int lado,
                                    TableroPendiente p) {
        if (p == null) {
            return 0;
        }
        if (p.grueso == null) {
            // [DELTA] (2026-11-03) SIN LOTE COMPARTIDO: se evalua aqui mismo. Es el camino de
            // siempre (un lote propio) y el respaldo cuando la sumision compartida no corrio.
            long g0Lote = G0.t0();
            p.grueso = loteDensidad(router.initialDensityWithoutJaggedness(), p.gx, p.gy, p.gz);
            G0.marcarEspera("esperaTableroDensidad", g0Lote);
            if (p.grueso == null) {
                return 0;
            }
        }
        long g0Esp = G0.t0();
        int nCols = p.px.length;
        Barrido b = decidirYRefinar(router, params, p.px, p.pz, nCols, p.nivelG, p.cellH,
                p.yTop, p.grueso);
        G0.marcarEspera("esperaTableroRefino", g0Esp);
        p.grueso = null;
        if (b == null) {
            return 0;
        }
        p.puntos = b.puntos;
        p.refino = b.refino;
        int[] mejor = mejor(p.total);
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        for (int m = 0; m < nCols; m++) {
            mejor[p.colIdx[m]] = b.niveles[m];
        }
        long g0Mar = G0.t0();
        int cargadas = marcarTodo(donde, qx0, qz0, nx, nz, lado, mejor);
        G0.marcar("tableroMarcar", g0Mar);
        p.cargadas = cargadas;
        p.cerrado = true;
        return cargadas;
    }

    private static int grueso(NoiseRouter router, Parametros params, Superficies donde,
                              int qx0, int qz0, int nx, int nz, int lado, int niveleY,
                              int yTop) {
        long t0 = System.nanoTime();
        // [DELTA] (2026-11-01, G0) `precargarTablero` era UNA etiqueta de 16,5 ms/celda (81-119 en
        // frio) y no decia si el tiempo era el HOST rellenando coordenadas, la GPU haciendo el lote
        // o el host decidiendo cual cruza. Tres curas distintas (L1, landmine 80). (o_O)
        TableroPendiente p = prepararBarrido(params, donde, qx0, qz0, nx, nz, lado,
                niveleY, yTop);
        if (p == null) {
            return 0;
        }
        long msFase1 = (System.nanoTime() - t0) / 1_000_000L;
        // [DELTA] (2026-11-03) EL BARRIDO ES UNO SOLO (ver `barridoColumnas`): la mesa de faltantes
        // del acuifero usa exactamente esta misma regla. Antes eran DOS copias con numeros
        // distintos (13+refino aqui, 49 alli) para la misma pregunta (familia de la landmine 85).
        // (^o^)
        int cargadas = cerrarBarrido(router, params, donde, qx0, qz0, nx, nz, lado, p);
        long msTotal = (System.nanoTime() - t0) / 1_000_000L;
        if (SONDA_TABLAS.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] superficies grueso+kernel: {} cols ({} heredadas del campo de {}),"
                            + " {} puntos gruesos + {} de refino (fase1={} ms, total={} ms)",
                    p.columnas(), p.total - p.columnas(), p.total, p.puntos, p.refino,
                    msFase1, msTotal);
        }
        if (msTotal >= 40 && N_PRECARGAR_AVISO.incrementAndGet() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] precarga LENTA (grueso+kernel): {} cols {}ms", p.columnas(),
                    msTotal);
        }
        return cargadas;
    }
    /** [DELTA] Los buffers de posiciones reusados por hilo (no ~1 MB de allocacion por celda). */
    private static final ThreadLocal<int[][]> BUFFERS = ThreadLocal.withInitial(() -> new int[3][]);

    private static int[] buffers(int cual, int n) {
        int[][] b = BUFFERS.get();
        if (b[cual] == null || b[cual].length < n) {
            b[cual] = new int[n];
        }
        return b[cual];
    }

    /** [DELTA] El array de "mejor nivel por columna" reusado por hilo. */
    private static final ThreadLocal<int[]> MEJOR = ThreadLocal.withInitial(() -> new int[0]);

    private static int[] mejor(int n) {
        int[] m = MEJOR.get();
        if (m.length != n) {
            m = new int[n];
            MEJOR.set(m);
        }
        return m;
    }

    /** [DELTA] vanilla: el fluido GLOBAL de la dimension (el picker de
     * {@code NoiseBasedChunkGenerator.createFluidPicker}). */
    private static Fluido globalEn(int y, Parametros params) {
        OrganelliumGpuRinon.AguaGlobal g = params.global();
        return y < g.nivelLava() ? new Fluido(-54, OrganelliumGpuRinon.LAVA)
                : new Fluido(g.nivelAgua(), g.tipoAgua());
    }

    /** [DELTA] vanilla: {@code FluidStatus.at}. */
    private static int en(Fluido f, int y) {
        return y < f.nivel() ? f.tipo() : OrganelliumGpuRinon.AIRE;
    }

    /** [DELTA] vanilla: {@code computeSurfaceLevel}. */
    private static int nivelSuperficie(int x, int y, int z, Fluido global, int maxSuperficie,
                                       boolean fluidoPresente, NoiseRouter router) {
        DensityFunction.FunctionContext ctx = ctxDe(x, y, z);
        double d0;
        double d1;
        long td = SONDA ? System.nanoTime() : 0L;
        boolean profundo = OverworldBiomeBuilder.isDeepDarkRegion(router.erosion(), router.depth(),
                ctx);
        if (SONDA) {
            MS_DENSIDAD.addAndGet(System.nanoTime() - td);
            N_DENSIDAD.addAndGet(2);
        }
        if (profundo) {
            d0 = -1.0;
            d1 = -1.0;
        } else {
            int i = maxSuperficie + 8 - y;
            double d2 = fluidoPresente ? Mth.clampedMap((double) i, 0.0, 64.0, 1.0, 0.0) : 0.0;
            td = SONDA ? System.nanoTime() : 0L;
            double d3 = Mth.clamp(router.fluidLevelFloodednessNoise().compute(ctx), -1.0, 1.0);
            if (SONDA) {
                MS_DENSIDAD.addAndGet(System.nanoTime() - td);
                N_DENSIDAD.incrementAndGet();
            }
            double d4 = Mth.map(d2, 1.0, 0.0, -0.3, 0.8);
            double d5 = Mth.map(d2, 1.0, 0.0, -0.8, 0.4);
            d0 = d3 - d5;
            d1 = d3 - d4;
        }
        if (d1 > 0.0) {
            return global.nivel();
        }
        if (d0 > 0.0) {
            return nivelAleatorio(x, y, z, maxSuperficie, router);
        }
        return DimensionType.WAY_BELOW_MIN_Y;
    }

    /** [DELTA] vanilla: {@code computeRandomizedFluidSurfaceLevel}. */
    private static int nivelAleatorio(int x, int y, int z, int maxSuperficie, NoiseRouter router) {
        int k = Math.floorDiv(x, 16);
        int l = Math.floorDiv(y, 40);
        int i1 = Math.floorDiv(z, 16);
        int j1 = l * 40 + 20;
        double d0 = router.fluidLevelSpreadNoise()
                .compute(ctxDe(k, l, i1)) * 10.0;
        int l1 = Mth.quantize(d0, 3);
        int i2 = j1 + l1;
        return Math.min(maxSuperficie, i2);
    }

    /** [DELTA] vanilla: {@code computeFluidType} (el agua profunda puede ser lava). */
    private static int tipoFluido(int x, int y, int z, Fluido global, int nivel,
                                  NoiseRouter router) {
        int tipo = global.tipo();
        if (nivel <= -10 && nivel != DimensionType.WAY_BELOW_MIN_Y
                && global.tipo() != OrganelliumGpuRinon.LAVA) {
            int k = Math.floorDiv(x, 64);
            int l = Math.floorDiv(y, 40);
            int i1 = Math.floorDiv(z, 64);
            double d0 = router.lavaNoise().compute(ctxDe(k, l, i1));
            if (Math.abs(d0) > 0.3) {
                tipo = OrganelliumGpuRinon.LAVA;
            }
        }
        return tipo;
    }

    /**
     * [DELTA] La funcion de dispositivo del {@code barrierNoise} de este router (memoizada por
     * router: el ruido es estable durante la vida del mundo).
     */
    public static OrganelliumDfClCompiler.Compiled barrera(NoiseRouter router) {
        synchronized (BARRERAS) {
            OrganelliumDfClCompiler.Compiled c = BARRERAS.get(router);
            if (c == null) {
                DensityFunction ruido = router.barrierNoise();
                c = OrganelliumDfClCompiler.compileDeviceFunction(ruido,
                        OrganelliumGpuRinon.FN_BARRERA, true);
                BARRERAS.put(router, c);
            }
            return c;
        }
    }

    /** [DELTA] La barrera NULA (constante 0): para las puertas y para cuando no hay ruido. */
    public static synchronized OrganelliumDfClCompiler.Compiled barreraCero() {
        if (barreraCero == null) {
            barreraCero = OrganelliumDfClCompiler.compileDeviceFunction(
                    DensityFunctions.constant(0.0), OrganelliumGpuRinon.FN_BARRERA, true);
        }
        return barreraCero;
    }
}
