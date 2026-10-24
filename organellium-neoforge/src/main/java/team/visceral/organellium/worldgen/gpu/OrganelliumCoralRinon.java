// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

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
     * [DELTA] El halo del tablero del camino CPU: 32 bloques, **sin cambios** (mismo numero de
     * columnas que siempre: cambiarlo moveria el coste del lote sin tocar los valores).
     * La fusion (device) usa el asimetrico de abajo, que si cubre las 13 consultas del acuifero.
     */
    public static final int HALO = 32;

    /**
     * [DELTA] (2026-10-26) EL HALO REAL DEL ACUIFERO (medido con la puerta de la fusion): los 13
     * OFFSETS se miden en CHUNKS (-3..+1 => -48..+16 bloques) desde el CENTRO de cada celda de
     * rejilla, y los centros se salen de la celda hasta +10. Total: -59..+27. Con el 32 del camino
     * CPU esas columnas caen fuera del tablero y la CPU las resuelve con un SCAN al vuelo (~350 us
     * cada una) — lo que el device no puede hacer (no tiene el arbol de densidad).
     * 64/32 (multiplos de 16) cubren los dos lados con margen.
     */
    public static final int HALO_NEG = 64;
    public static final int HALO_POS = 32;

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

        public Tablero(int bx0, int bz0, int blocksX, int blocksZ, int halo, int lado,
                       int nivelesY, int yTop) {
            this(bx0, bz0, blocksX, blocksZ, halo, halo, lado, nivelesY, yTop);
        }

        /**
         * [DELTA] (2026-10-26) Halo ASIMETRICO: el acuifero consulta hasta -3 CHUNKS (-48 bloques)
         * desde el centro, y los centros se salen de la celda hasta +10 => el lado negativo
         * necesita 59 bloques y el positivo 27. Un halo simetrico de 64 derrocha columnas (y
         * con la precarga dirigida ya no se rellenan, solo se reservan).
         */
        public Tablero(int bx0, int bz0, int blocksX, int blocksZ, int haloNeg, int haloPos,
                       int lado, int nivelesY, int yTop) {
            this.qx0 = QuartPos.toBlock(QuartPos.fromBlock(bx0 - haloNeg));
            this.qz0 = QuartPos.toBlock(QuartPos.fromBlock(bz0 - haloNeg));
            this.lado = lado;
            this.nx = (blocksX + haloNeg + haloPos) / lado + 1;
            this.nz = (blocksZ + haloNeg + haloPos) / lado + 1;
            this.nivelesY = nivelesY;
            this.yTop = yTop;
            this.niveles = new int[this.nx * this.nz];
            this.hechas = new long[(this.nx * this.nz + 63) / 64];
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
            int idx = indice(QuartPos.toBlock(QuartPos.fromBlock(x)),
                    QuartPos.toBlock(QuartPos.fromBlock(z)));
            return idx >= 0 && esquinero(idx) ? this.niveles[idx] : Integer.MIN_VALUE;
        }

        @Override
        public void marcar(int x, int z, int nivel) {
            int idx = indice(QuartPos.toBlock(QuartPos.fromBlock(x)),
                    QuartPos.toBlock(QuartPos.fromBlock(z)));
            if (idx >= 0) {
                this.niveles[idx] = nivel;
                this.hechas[idx >>> 6] |= 1L << (idx & 63);
            }
        }

        /** [DELTA] (2026-10-23) Marca por INDICE (lo que devuelve el kernel del barrido). */
        public void marcarIndice(int idx, int nivel) {
            if (idx >= 0 && idx < this.niveles.length) {
                this.niveles[idx] = nivel;
                this.hechas[idx >>> 6] |= 1L << (idx & 63);
            }
        }

        public int columnas() {
            return this.nx * this.nz;
        }

        /** [DELTA] (2026-10-26) B1: el tablero densificado para el device (ausente = MIN_VALUE). */
        public int[] plano() {
            int[] out = new int[this.nx * this.nz];
            for (int i = 0; i < out.length; i++) {
                out[i] = (this.hechas[i >>> 6] & (1L << (i & 63))) != 0L
                        ? this.niveles[i] : Integer.MIN_VALUE;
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
        // [DELTA] (2026-10-22) B2: CONCURRENTES, no sincronizadas.
        // POR QUE (medido): la Memoria viaja en los Ajustes = es UNA para todo el worldgen, y el
        // bucle de columnas le hace 16.384+ accesos por celda; con 4 celdas en vuelo, los
        // `synchronized` serializaban a los 4 hilos (`tablas` 41-231 ms segun cuantas celdas
        // coincidian). Un ConcurrentHashMap lee SIN cerrojo.
        private final java.util.concurrent.ConcurrentHashMap<Long, Integer> superficies =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.ConcurrentHashMap<Long, int[]> rejilla =
                new java.util.concurrent.ConcurrentHashMap<>();

        public Memoria() {
        }

        /** [DELTA] Lectura/escritura lock-free (la Memoria es compartida entre hilos). */
        public int superficie(long clave) {
            Integer v = this.superficies.get(clave);
            return v == null ? Integer.MIN_VALUE : v;
        }

        public void superficie(long clave, int valor) {
            this.superficies.put(clave, valor);
        }

        public int[] rejilla(long clave) {
            return this.rejilla.get(clave);
        }

        public void rejilla(long clave, int[] valor) {
            this.rejilla.put(clave, valor);
        }

        public int columnas() {
            return this.superficies.size();
        }

        public int centros() {
            return this.rejilla.size();
        }

        public void limpiar() {
            this.superficies.clear();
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
                ajustes.noiseSettings().height(), ajustes.noiseSettings().getCellHeight());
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
     * [DELTA] (2026-10-26) FASE 2: REJILLA CON HOJAS EN GPU (`organellium.coral.rejilla.gpu`,
     * default ON con kill-switch). Las 5 hojas (erosion/depth/floodedness/spread/lava) se
     * evaluan en 5 lotes GPU y el ensamblaje usa los valores (misma rama, mismo orden que
     * el camino CPU, que queda intacto como fallback y para tests). `volatile` para tests.
     */
    public static volatile boolean REJILLA_GPU = !"false".equalsIgnoreCase(
            System.getProperty("organellium.coral.rejilla.gpu", "true"));

    /**
     * [DELTA] (2026-10-26) FASE 1b: GRUESO+REFINO (`organellium.coral.batch.coarse`, default ON
     * con kill-switch). El batch evalua 49 niveles por columna; el grueso evalua 1 de cada 4
     * en GPU (~4x menos puntos) y refina en CPU los <=3 niveles del hueco bajo el primer
     * hallazgo (0,3 us/eval). EXACTO salvo lente fina flotando entre muestras gruesas (sin
     * ningun grueso que la toque): lo decide T1' en roca real (si falla, OFF). `volatile`
     * para alternar en tests.
     *
     * <p>[DELTA] (2026-10-24) DEFAULT OFF (medido `finovs` vs `precslow`, N=1 c/u): el refino
     * CPU (27-177 ms) cuesta mas que el dispatch que ahorra (fino 21-34 ms por el mismo
     * tablero). T1' queda como guardian del flag para cuando el refino vaya a la GPU.
     */
    public static volatile boolean GRUESO = Boolean.getBoolean("organellium.coral.batch.coarse");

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
        if (SONDA_TABLAS.incrementAndGet() <= 8) {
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
    private static final class Hojas {
        final double[] erosion;
        final double[] depth;
        final double[] flood;
        final double[] spread;
        final double[] lava;
        Hojas(int n) {
            erosion = new double[n];
            depth = new double[n];
            flood = new double[n];
            spread = new double[n];
            lava = new double[n];
        }
    }

    /**
     * [DELTA] (2026-10-26) B1: kill-switch del ensamblaje en device (default OFF).
     * Enciende el camino `rejillaEnDispositivo` + `calcularEnDispositivo` (el bucle CPU de
     * `estadoDeHojas` y los 3 uploads de tablas desaparecen; el fallback CPU queda intacto).
     * `volatile` a proposito: la puerta de paridad alterna los dos caminos en el mismo JVM.
     */
    public static volatile boolean ENSAMBLE_RINON =
            Boolean.getBoolean("organellium.coral.ensamble.gpu");

    /** [DELTA] (2026-10-26) La clave de una columna quart (la misma que usan los mapas viejos). */
    private static long claveColumna(int qx, int qz) {
        return ((long) qx << 32) ^ (qz & 0xFFFFFFFFL);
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

        RejillaDev(long bufNiveles, long bufTipos, long bufCentros,
                   int gsX, int gsY, int gsZ, int minGX, int minGY, int minGZ, int n) {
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
        }
    }

    public static RejillaDev rejillaEnDispositivo(OrganelliumGpuDevice dev, NoiseRouter router,
                                            PositionalRandomFactory random,
                                            Parametros params, Memoria mem,
                                            Superficies donde,
                                            int bx0, int by0, int bz0,
                                            int blocksX, int blocksY, int blocksZ,
                                            int topeY) {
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
        // [DELTA] (2026-10-26) PRECARGA DIRIGIDA (no el rectangulo): la superficie depende solo de
        // (x,z) => las 1260 celdas de rejilla colapsan a ~400 columnas quart. Se piden esas (mas
        // las esquinas que usan las reglas) y se evaluan en UN lote. Medido en `fusion1`: el
        // rectangulo de 1681 columnas costaba 40 ms; lo que se usa, ~10.
        java.util.LinkedHashSet<Long> cols = new java.util.LinkedHashSet<>();
        Long semillaPre = OrganelliumRngPosicional.semillaDe(random);
        int[] cPre = new int[3];
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    rango(random, semillaPre, minGX + i, minGY + j, minGZ + k, cPre);
                    for (int[] off : OFFSETS) {
                        cols.add(claveColumna(cPre[0] + (off[0] << 4), cPre[2] + (off[1] << 4)));
                    }
                }
            }
        }
        // Las esquinas de `minSurfaceLevel` de las reglas (cada 16 bloques dentro de la celda):
        // si no, se resuelven con scan y se paga el mismo coste por otra puerta.
        for (int cz = 0; cz <= blocksZ / 16; cz++) {
            for (int cx = 0; cx <= blocksX / 16; cx++) {
                cols.add(claveColumna(QuartPos.toBlock(QuartPos.fromBlock(bx0 + cx * 16)),
                        QuartPos.toBlock(QuartPos.fromBlock(bz0 + cz * 16))));
            }
        }
        int nCol = cols.size();
        int[] qxs = new int[nCol];
        int[] qzs = new int[nCol];
        int idxCol = 0;
        for (long clave : cols) {
            qxs[idxCol] = (int) (clave >> 32);
            qzs[idxCol] = (int) clave;
            idxCol++;
        }
        precargarColumnas(router, params, tab, qxs, qzs, nCol);
        for (int m = 0; m < nCol; m++) {
            if (tab.superficie(qxs[m], qzs[m]) == Integer.MIN_VALUE) {
                return null;   // columna fuera del tablero: CPU (no se inventa un valor)
            }
        }
        Hojas hojas = REJILLA_GPU ? loteHojasTodo(minGX, minGY, minGZ, gsX, gsY, gsZ,
                router, random) : null;
        if (hojas == null) {
            return null;
        }
        Long semilla = OrganelliumRngPosicional.semillaDe(random);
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
        OrganelliumGpuRinon.AguaGlobal g = params.global();
        long[] bufs = OrganelliumGpuRinon.ensamblarEn(dev, centros,
                hojas.erosion, hojas.depth, hojas.flood, hojas.spread, hojas.lava,
                tab.plano(), tab.origenX(), tab.origenZ(), tab.lado(), tab.nx(), tab.nz(),
                g.nivelLava(), g.nivelAgua(), g.tipoAgua(),
                net.minecraft.world.level.dimension.DimensionType.WAY_BELOW_MIN_Y,
                celdas);
        if (bufs == null) {
            return null;
        }
        return new RejillaDev(bufs[0], bufs[1], bufs[2],
                gsX, gsY, gsZ, minGX, minGY, minGZ, celdas);
    }

    /**
     * [DELTA] (2026-10-26) B1: `loteHojas` sobre TODAS las celdas (sin mirar la memo). El camino
     * device no usa la memo (ver `rejillaEnDispositivo`); pedir solo fallos dejaria huecos.
     */
    private static Hojas loteHojasTodo(int minGX, int minGY, int minGZ, int gsX, int gsY,
                                       int gsZ, NoiseRouter router,
                                       PositionalRandomFactory random) {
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
        return ondaHojas(router, mx, my, mz, celdas);
    }

    /**
     * [DELTA] (2026-10-26) B1: la onda de las 5 hojas para N puntos COMPLETOS (centros ya
     * resueltos, un punto por celda de rejilla). Comun a `loteHojasTodo` (device) y a los
     * tests. Null = algun lote fallo (fallback CPU).
     */
    private static Hojas ondaHojas(NoiseRouter router, int[] mx, int[] my, int[] mz, int n) {
        if (n <= 0) {
            return null;
        }
        long t0 = System.nanoTime();
        int[] sx = new int[n];
        int[] sy = new int[n];
        int[] sz = new int[n];
        int[] lx = new int[n];
        int[] ly = new int[n];
        int[] lz = new int[n];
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
        double[] e;
        double[] d;
        double[] f;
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
        double[] s = f == null ? null
                : loteDensidad(router.fluidLevelSpreadNoise(), sx, sy, sz);
        double[] l = s == null ? null : loteDensidad(router.lavaNoise(), lx, ly, lz);
        if (l == null) {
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
        double[] s = f == null ? null
                : loteDensidad(router.fluidLevelSpreadNoise(), sx, sy, sz);
        double[] l = s == null ? null : loteDensidad(router.lavaNoise(), lx, ly, lz);
        if (l == null) {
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
        MS_SUP_SCAN.addAndGet(System.nanoTime() - tScan);
        N_SUP_SCAN.incrementAndGet();
        return nivel;
    }

    /**
     * [DELTA] (2026-10-26) PRECARGA DIRIGIDA: rellena SOLO las columnas pedidas, en un lote de GPU.
     *
     * <p>POR QUE (medido en `fusion1`): la superficie depende de (x,z) — NO de la altura — asi que
     * las 1260 celdas de rejilla de una celda de 64x64 colapsan a unas ~400 columnas quart
     * distintas (los centros solo aportan 6 x 10 bloques por eje, y el tablero va por quart). El
     * rectangulo entero metia 53-82 k puntos (14-40 ms) para servir esas ~400. Aqui se evalua lo
     * que se usa y lo que no, se resuelve con el scan de siempre (`superficie`), que da el MISMO
     * numero (primer nivel de arriba abajo con densidad &gt; umbral).
     */
    public static int precargarColumnas(NoiseRouter router, Parametros params, Tablero tablero,
                                        int[] qxs, int[] qzs, int n) {
        if (!OrganelliumCoralRuidosGpu.disponible() || router == null || n <= 0) {
            return 0;
        }
        int nivelesY = tablero.nivelesY();
        int yTop = tablero.yTop();
        int cellH = Math.max(1, params.cellHeight());
        int max = n * nivelesY;
        int[] xs = buffers(0, max);
        int[] ys = buffers(1, max);
        int[] zs = buffers(2, max);
        int i = 0;
        for (int k = 0; k < n; k++) {
            int qx = qxs[k];
            int qz = qzs[k];
            for (int l = 0; l < nivelesY; l++) {
                xs[i] = qx;
                ys[i] = yTop - l * cellH;
                zs[i] = qz;
                i++;
            }
        }
        if (i == 0) {
            return 0;
        }
        int[] px = java.util.Arrays.copyOf(xs, i);
        int[] py = java.util.Arrays.copyOf(ys, i);
        int[] pz = java.util.Arrays.copyOf(zs, i);
        double[] v = loteDensidad(router.initialDensityWithoutJaggedness(), px, py, pz);
        if (v == null) {
            return 0;
        }
        int[] mejor = mejor(n);
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        for (int col = 0; col < n; col++) {
            int base = col * nivelesY;
            for (int l = 0; l < nivelesY; l++) {
                if (v[base + l] > UMBRAL_SUPERFICIE) {
                    mejor[col] = yTop - l * cellH;
                    break;
                }
            }
        }
        int cargadas = 0;
        for (int col = 0; col < n; col++) {
            if (tablero.superficie(qxs[col], qzs[col]) == Integer.MIN_VALUE) {
                tablero.marcar(qxs[col], qzs[col], mejor[col]);
                cargadas++;
            }
        }
        return cargadas;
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
     * [DELTA] (2026-10-26) FASE 1b: GRUESO+REFINO. 1 de cada 4 niveles en GPU + los <=3 del
     * hueco en CPU. Mismo contrato que `precargarCon`. EXACTO salvo lente fina flotando
     * entre dos muestras gruesas sin tocar ninguna (lo decide T1').
     */
    private static int grueso(NoiseRouter router, Parametros params, Superficies donde,
                              int qx0, int qz0, int nx, int nz, int lado, int niveleY,
                              int yTop) {
        final int paso = 4;
        long tGrueso0 = System.nanoTime();
        int cellH = Math.max(1, params.cellHeight());
        int n = nx * nz * niveleY;
        int[] xs = buffers(0, n);
        int[] ys = buffers(1, n);
        int[] zs = buffers(2, n);
        net.minecraft.world.level.levelgen.DensityFunction arbol =
                router.initialDensityWithoutJaggedness();
        int i = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int qx = qx0 + cx * lado;
                int qz = qz0 + cz * lado;
                if (donde.superficie(qx, qz) != Integer.MIN_VALUE) {
                    continue;
                }
                for (int l = 0; l < niveleY; l += paso) {
                    xs[i] = qx;
                    ys[i] = yTop - l * cellH;
                    zs[i] = qz;
                    i++;
                }
                if ((niveleY - 1) % paso != 0) {
                    int l = niveleY - 1;
                    xs[i] = qx;
                    ys[i] = yTop - l * cellH;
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
        long msLlenarG = (System.nanoTime() - tGrueso0) / 1_000_000L;
        long tDensG = System.nanoTime();
        double[] v = loteDensidad(arbol, px, py, pz);
        long msDensG = (System.nanoTime() - tDensG) / 1_000_000L;
        if (v == null) {
            return 0;
        }
        int porCol = 0;
        for (int l = 0; l < niveleY; l += paso) {
            porCol++;
        }
        if ((niveleY - 1) % paso != 0) {
            porCol++;
        }
        int[] mejor = mejor(nx * nz);
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        int p = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int col = cz * nx + cx;
                int qx = qx0 + cx * lado;
                int qz = qz0 + cz * lado;
                if (donde.superficie(qx, qz) != Integer.MIN_VALUE) {
                    continue;
                }
                int prevL = -1;
                for (int j = 0; j < porCol; j++) {
                    int l = Math.min(j * paso, niveleY - 1);
                    if (v[p + j] > UMBRAL_SUPERFICIE) {
                        int hallado = Integer.MAX_VALUE;
                        for (int l2 = prevL + 1; l2 < l; l2++) {
                            int y2 = yTop - l2 * cellH;
                            if (arbol.compute(ctxDe(qx, y2, qz)) > UMBRAL_SUPERFICIE) {
                                hallado = y2;
                                break;
                            }
                        }
                        mejor[col] = hallado == Integer.MAX_VALUE ? yTop - l * cellH : hallado;
                        break;
                    }
                    prevL = l;
                }
                p += porCol;
            }
        }
        int cargadas = marcarTodo(donde, qx0, qz0, nx, nz, lado, mejor);
        long msRefinoG = (System.nanoTime() - tGrueso0) / 1_000_000L - msLlenarG - msDensG;
        if (SONDA_TABLAS.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] superficies grueso: {} puntos ({} cols)", i, nx * nz);
        }
        // [DELTA] (2026-10-24) Sin throttle: el refino CPU (arbol.compute por hueco) es el
        // sospechoso que queda si el dispatch ya probo 2 ms.
        if (msLlenarG + msDensG + msRefinoG >= 40 && N_PRECARGAR_AVISO.incrementAndGet() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] precarga LENTA (grueso): {} puntos llenar={}ms densidad={}ms"
                            + " refino+marcar={}ms",
                    i, msLlenarG, msDensG, msRefinoG);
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
