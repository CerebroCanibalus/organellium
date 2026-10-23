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
        long tSuperficies = System.nanoTime();
        int precargadas = PRECARGAR
                ? precargarSuperficies(router, params, mem, bx0, bz0, blocksX, blocksZ) : 0;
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
        for (int j = 0; j < gsY; j++) {
            for (int k = 0; k < gsZ; k++) {
                for (int i = 0; i < gsX; i++) {
                    int gx = minGX + i;
                    int gy = minGY + j;
                    int gz = minGZ + k;
                    int idx = (j * gsZ + k) * gsX + i;
                    int[] estado = estadoDe(gx, gy, gz, router, random, params, mem);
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
                            + " densidad={} us/compute ({} computes)",
                    msSuperficies, precargadas, msRejilla, celdas, gsY,
                    Math.floorDiv(by0 + blocksY - 1 + 1, 12) + 1 - minGY + 1,
                    nf, nf == 0 ? 0 : (MS_FLUIDO.get() / nf) / 1000,
                    N_DENSIDAD.get() == 0 ? 0 : (MS_DENSIDAD.get() / N_DENSIDAD.get()) / 1000,
                    N_DENSIDAD.get());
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
        long clave = BlockPos.asLong(gx, gy, gz);
        int[] guardado = mem.rejilla(clave);
        if (guardado != null) {
            return guardado;
        }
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
        Fluido fluido = fluidoDe(cx, cy, cz, router, params, mem);
        int[] estado = new int[]{cx, cy, cz, fluido.nivel(), fluido.tipo()};
        mem.rejilla(clave, estado);
        return estado;
    }

    /**
     * [DELTA] vanilla: {@code Aquifer.NoiseBasedAquifer.computeFluid} al pie de la letra: el
     * fluido global, los 13 muestreos de la superficie y el nivel (floodedness/spread) + el tipo
     * (lavaNoise).
     */
    public static Fluido fluidoDe(int x, int y, int z, NoiseRouter router, Parametros params,
                                  Memoria mem) {
        long t0 = SONDA ? System.nanoTime() : 0L;
        Fluido global = globalEn(y, params);
        int i = Integer.MAX_VALUE;
        int j = y + 12;
        int k = y - 12;
        boolean fluidoPresente = false;
        for (int[] off : OFFSETS) {
            int l = x + (off[0] << 4);
            int i1 = z + (off[1] << 4);
            int j1 = superficie(l, i1, router, params, mem);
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
        int nivel = nivelSuperficie(x, y, z, global, i, fluidoPresente, router);
        int tipo = tipoFluido(x, y, z, global, nivel, router);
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
        int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
        int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
        long clave = BlockPos.asLong(qx, 0, qz);
        int guardado = mem.superficie(clave);
        if (guardado != Integer.MIN_VALUE) {
            return guardado;
        }
        DensityFunction densidad = router.initialDensityWithoutJaggedness();
        int nivel = Integer.MAX_VALUE;
        for (int l = params.minY() + params.altura(); l >= params.minY(); l -= params.cellHeight()) {
            if (densidad.compute(ctxDe(qx, l, qz))
                    > UMBRAL_SUPERFICIE) {
                nivel = l;
                break;
            }
        }
        mem.superficie(clave, nivel);
        return nivel;
    }

    /** [DELTA] P2: precarga las superficies de una celda (y su halo) en UN dispatch. */
    public static int precargarSuperficies(NoiseRouter router, Parametros params, Memoria mem,
                                            int baseX, int baseZ, int blocksX, int blocksZ) {
        if (!OrganelliumCoralRuidosGpu.disponible() || router == null) {
            return 0;
        }
        // Las columnas-quart de la celda (+1 por el borde) y, por cada una, los niveles de Y que
        // puede recorrer el bucle de `superficie` (de arriba abajo, paso cellHeight).
        int lado = 4;   // QuartPos: el cache de `superficie` es por quart
        // [DELTA] (2026-10-22) HALO: `fluidoDe` muestrea los OFFSETS del acuifero, que llegan a
        // +-2 chunks (32 bloques) FUERA de la celda => sin halo, esos muestreos se pierden del
        // cache y vuelven a la CPU (48 evaluaciones de densidad cada uno).
        int halo = 32;
        int nx = (blocksX + 2 * halo) / lado + 1;
        int nz = (blocksZ + 2 * halo) / lado + 1;
        int qx0 = QuartPos.toBlock(QuartPos.fromBlock(baseX - halo));
        int qz0 = QuartPos.toBlock(QuartPos.fromBlock(baseZ - halo));
        int yTop = params.minY() + params.altura();
        int niveleY = (params.altura() / Math.max(1, params.cellHeight())) + 1;
        int n = nx * nz * niveleY;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        int[] colDe = new int[n];
        int[] colY = new int[n];
        int i = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int qx = qx0 + cx * lado;
                int qz = qz0 + cz * lado;
                long clave = BlockPos.asLong(qx, 0, qz);
                if (mem.superficie(clave) != Integer.MIN_VALUE) {
                    continue;   // ya cacheada de otra celda
                }
                for (int k = 0; k < niveleY; k++) {
                    xs[i] = qx;
                    ys[i] = yTop - k * params.cellHeight();
                    zs[i] = qz;
                    colDe[i] = cz * nx + cx;
                    colY[i] = k;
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
        double[] v = OrganelliumCoralRuidosGpu.densidad(
                router.initialDensityWithoutJaggedness(), px, py, pz);
        long msDensidad = (System.nanoTime() - tDensidad) / 1_000_000L;
        if (v == null) {
            return 0;
        }
        if (SONDA_TABLAS.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU rinon] superficies: {} puntos, densidad(GPU)={} ms",
                    i, msDensidad);
        }
        // El bucle de vanilla: el PRIMER y (de arriba abajo) con densidad > UMBRAL.
        int[] mejor = new int[nx * nz];
        java.util.Arrays.fill(mejor, Integer.MAX_VALUE);
        for (int k = 0; k < i; k++) {
            int col = colDe[k];
            if (v[k] > UMBRAL_SUPERFICIE && mejor[col] == Integer.MAX_VALUE) {
                mejor[col] = py[k];
            }
        }
        int cargadas = 0;
        for (int cz = 0; cz < nz; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int col = cz * nx + cx;
                int qx = qx0 + cx * lado;
                int qz = qz0 + cz * lado;
                long clave = BlockPos.asLong(qx, 0, qz);
                if (mem.superficie(clave) != Integer.MIN_VALUE) {
                    continue;
                }
                mem.superficie(clave, mejor[col]);
                cargadas++;
            }
        }
        return cargadas;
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
