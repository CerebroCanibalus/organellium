// [DELTA] (2026-10-28) CARVERS/G2 - LA MASCARA DE CARVE COMO PRODUCTO DE LA CELDA.
//
// LA ARITMETICA QUE OBLIGA A ESTO (medida, no opinion): despachar el carver POR CHUNK cuesta
// ~3,2 ms de latencia y el pipeline NUNCA tiene mas de un chunk dentro de CARVERS (loteMedio
// maximo medido 1,16), asi que con lote 1 el carver GPU no puede ganar a los 5,1 ms del CPU.
// Tres intentos de arreglarlo por prioridad/arbitraje dieron 16,6 / 21,8 / 13,9 ms.
// La unica salida que respeta L19: producir la geometria donde el lote SI es de 16 chunks (la
// celda 4x4 del coral) y dejar en la fase CARVERS solo la APLICACION. (o_O)
//
// POR QUE SE PUEDE PARTIR EN DOS (verificado en el fuente de vanilla, ver el informe):
//   * la MASCARA es geometria pura: `WorldCarver.carveEllipsoid` marca el bit ANTES de llamar a
//     `carveBlock` y `shouldSkip` solo hace aritmetica => no lee ni un bloque. (^o^)
//   * la APLICACION si depende del mundo: `carveBlock` lee `getBlockState` y lo compara con el
//     tag `replaceable` (que SURFACE reescribe), y `getCarveState` consulta el acuifero. Por eso
//     la aplicacion se queda en CARVERS, en el mismo hilo y en el mismo orden que vanilla.
//     (mu_mu)
//
// EL RADIO NO ES UN PROBLEMA DE DATOS: el bucle -8..8 de vanilla solo usa el vecino para
// `chunk.carverBiome(supplier)`, que es un MEMO de `getBiomeGenerationSettings(getNoiseBiome(
// pos))`. O sea: el valor sale de la posicion, no del chunk. Esta clase lo calcula directo (por
// `FuenteCarvers`) y por eso la celda entera se puede producir fuera del hilo de worldgen, sin
// `WorldGenRegion` y sin tocar el ticket. (o_-)
//
// CONCURRENCIA: un hilo propio (`organellium-carve-celda`), una cola, un cache acotado. El hilo
// de worldgen NUNCA espera: si la celda no esta, devuelve null y vanilla hace ese chunk (coste =
// el de siempre, 1 de cada 16 con LADO=4). Todo despacho pasa por `OrganelliumGpuDispatcher`
// dentro de `CarveGpu` (prioridad ESQUELETO). (x_x)
package team.visceral.organellium.worldgen.carver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;

/**
 * La mascara de tallado de UNA CELDA (LADO x LADO chunks) en UN despacho de GPU. (o_O)
 *
 * <p>No sabe de bloques: produce la lista ORDENADA de posiciones candidatas por chunk, que es
 * exactamente lo que `CarveGraph.posiciones` produce para un chunk suelto y lo que el aplicador
 * de CARVERS consume.</p>
 */
public final class CarveCelda {

    /** Interruptor del camino. Default APAGADO: no cambia nada si no se enciende. (o_-) */
    public static final String FLAG = "organellium.carvers.gpu.celda";

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Radio del bucle de vecinos de `applyCarvers` (vanilla: 8). (mu_mu) */
    public static final int RADIO = 8;

    /** Presupuesto de celdas vivas en el cache. 16 chunks x ~1000 posiciones x 8 B = ~128 KB. */
    private static final int MAX_CELDAS = Math.max(4, Integer.getInteger(
            "organellium.carvers.gpu.celda.cache", 48));

    /** Techo de encargos en la cola: un pregen no puede inundar al productor. (x_x) */
    private static final int MAX_COLA = Math.max(1, Integer.getInteger(
            "organellium.carvers.gpu.celda.cola", 64));

    public static final AtomicLong CELDAS = new AtomicLong();
    /** Chunks producidos, por cualquier camino (GPU u oraculo de CPU). (o_-) */
    public static final AtomicLong CHUNKS = new AtomicLong();
    /** Chunks DESPACHADOS a la GPU: es el numerador del lote medio de verdad. (o_-) */
    public static final AtomicLong CHUNKS_GPU = new AtomicLong();
    public static final AtomicLong UNIDADES = new AtomicLong();
    public static final AtomicLong LOTES = new AtomicLong();
    public static final AtomicLong NS = new AtomicLong();
    public static final AtomicLong ACIERTOS = new AtomicLong();
    public static final AtomicLong FALLOS = new AtomicLong();
    public static final AtomicLong POR_GPU = new AtomicLong();
    public static final AtomicLong POR_CPU = new AtomicLong();
    public static final AtomicLong FALLIDAS = new AtomicLong();
    public static final AtomicLong INCOMPATIBLES = new AtomicLong();

    /** Avisos ya escritos (throttle del log). (o_-) */
    private static final AtomicLong AVISOS = new AtomicLong();
    private static final long AVISOS_INICIALES = 8L;
    private static final long AVISOS_CADA = 16L;

    private CarveCelda() {
    }

    /** true = el producto de la mascara sale de la celda y no de CARVERS. Se LEE VIGENTE (L18). (o_O) */
    public static boolean activo() {
        return Boolean.parseBoolean(System.getProperty(FLAG, "false"));
    }

    /**
     * Los carvers de un chunk, por POSICION. En el juego sale del bioma
     * (`getBiomeGenerationSettings(getNoiseBiome(...))`); en un test, de una lambda. (^o^)
     */
    @FunctionalInterface
    public interface FuenteCarvers {
        Iterable<Holder<ConfiguredWorldCarver<?>>> en(ChunkPos pos);
    }

    /**
     * Todo lo que hace falta para producir una celda. Es INMUTABLE y se puede llevar a otro hilo:
     * ni `ChunkAccess` ni `WorldGenRegion` ni `NoiseChunk` viajan aqui. (mu_mu)
     */
    public record Peticion(long semilla, int celdaX, int celdaZ, int lado, int minY, int genDepth,
                           GenerationStep.Carving paso, FuenteCarvers fuente,
                           WorldGenerationContext alturas) {
    }

    /** Lo producido: posiciones ORDENADAS por chunk (indice `dx * lado + dz`) y la config comun. */
    public record Mascara(long[][] posiciones, CarverConfiguration cfg, int lado) {

        /** Posiciones de un chunk de la celda, o {@code null} si no es de esta celda / no esta. */
        public long[] de(int chunkX, int chunkZ) {
            int dx = Math.floorMod(chunkX, this.lado);
            int dz = Math.floorMod(chunkZ, this.lado);
            return this.posiciones[dx * this.lado + dz];
        }
    }

    /** Clave de cache: TODO lo que cambia la geometria. Un record, para no colisionar por hash. */
    private record Clave(long semilla, int celdaX, int celdaZ, int lado, int minY, int depth,
                         int paso) {
    }

    private static Clave clave(Peticion p, int chunkX, int chunkZ) {
        return new Clave(p.semilla(), Math.floorDiv(chunkX, p.lado()), Math.floorDiv(chunkZ, p.lado()),
                p.lado(), p.minY(), p.genDepth(), p.paso().ordinal());
    }

    // ================================================================== cache (o_-)

    private static final Map<Clave, Mascara> CACHE = new LinkedHashMap<>(64, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Clave, Mascara> mayor) {
            return size() > MAX_CELDAS;
        }
    };

    private static final java.util.Set<Clave> EN_VUELO =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final LinkedBlockingQueue<Encargo> COLA = new LinkedBlockingQueue<>();
    private static volatile boolean arrancado;

    private record Encargo(Clave clave, Peticion peticion) {
    }

    /**
     * LO QUE LLAMA LA FASE: la mascara de la celda del chunk, o {@code null}. Nunca espera.
     *
     * <p>Un {@code null} significa "este chunk lo hace vanilla" y a la vez dispara la produccion
     * de la celda entera: con LADO=4 eso es 1 chunk de 16 por celda y, cuando el productor llega,
     * los otros 15 son una lectura de array. (o_O)</p>
     */
    public static Mascara servir(Peticion p, int chunkX, int chunkZ) {
        if (!activo()) {
            return null;
        }
        Clave k = clave(p, chunkX, chunkZ);
        Mascara m;
        synchronized (CACHE) {
            m = CACHE.get(k);
        }
        if (m != null) {
            ACIERTOS.incrementAndGet();
            return m;
        }
        FALLOS.incrementAndGet();
        pedir(k, p);
        return null;
    }

    /** Encola la celda si no esta ya en vuelo. Fire-and-forget: el que llama NO espera. (mu_mu) */
    private static void pedir(Clave k, Peticion p) {
        if (!EN_VUELO.add(k)) {
            return; // otro chunk de la misma celda ya la pidio (o_-)
        }
        arrancar();
        if (COLA.size() >= MAX_COLA || !COLA.offer(new Encargo(k, p))) {
            EN_VUELO.remove(k);
        }
    }

    private static synchronized void arrancar() {
        if (arrancado) {
            return;
        }
        arrancado = true;
        Thread t = new Thread(CarveCelda::bucle, "organellium-carve-celda");
        t.setDaemon(true);
        t.start();
    }

    private static void bucle() {
        while (true) {
            Encargo e;
            try {
                e = COLA.take();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Mascara m = construir(e.peticion());
                if (m == null) {
                    FALLIDAS.incrementAndGet();
                } else {
                    synchronized (CACHE) {
                        CACHE.put(e.clave(), m);
                    }
                }
            } catch (Throwable t) {
                FALLIDAS.incrementAndGet();
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[carvers-celda] celda({},{}) fallo ({}); esos chunks van por vanilla",
                        e.peticion().celdaX(), e.peticion().celdaZ(), t.toString());
            } finally {
                EN_VUELO.remove(e.clave());
            }
        }
    }

    // ================================================================== produccion (o_O)

    /**
     * PRODUCE la celda entera. Es una funcion (sin estado compartido): mismo `Peticion` =&gt; misma
     * mascara, y es lo que usa el test. {@code null} = no se pudo (carver desconocido o configs
     * incompatibles o kernel roto).
     *
     * <p>Sale por GPU (`CarveGpu.grafoDeLote`, UN despacho para los LADO*LADO chunks) o, si el
     * device no esta, por el oraculo de CPU (`CarveGraph.posiciones`, que es la referencia). Los
     * dos caminos dan lo mismo en fp64; en fp32 la divergencia esta acotada por `CarveGpuTest`.
     * (x_x)</p>
     */
    public static Mascara construir(Peticion p) {
        long t0 = System.nanoTime();
        int lado = p.lado();
        int n = lado * lado;
        int x0 = p.celdaX() * lado;
        int z0 = p.celdaZ() * lado;
        double[][] elip = new double[n][];
        double[][] anch = new double[n][];
        int[] coords = new int[n * 2];
        CarverConfiguration cfg = null;
        WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));
        int unidades = 0;
        for (int dx = 0; dx < lado; dx++) {
            for (int dz = 0; dz < lado; dz++) {
                int c = dx * lado + dz;
                int cx = x0 + dx;
                int cz = z0 + dz;
                coords[2 * c] = cx;
                coords[2 * c + 1] = cz;
                CarveGraph.Acumulador acumulador = new CarveGraph.Acumulador();
                for (int j = -RADIO; j <= RADIO; j++) {
                    for (int k = -RADIO; k <= RADIO; k++) {
                        ChunkPos pos = new ChunkPos(cx + j, cz + k);
                        int indice = 0;
                        for (Holder<ConfiguredWorldCarver<?>> holder : p.fuente().en(pos)) {
                            ConfiguredWorldCarver<?> carver = holder.value();
                            // [DELTA] el RNG se RE-SIEMBRA por (vecino, carver): la secuencia es
                            // de la POSICION, no del recorrido. Por eso se puede reusar un solo
                            // `rng` entre chunks y celdas sin cambiar la geometria. (mu_mu)
                            rng.setLargeFeatureSeed(p.semilla() + (long) indice, pos.x, pos.z);
                            if (carver.isStartChunk(rng)) {
                                CarverConfiguration suya = carver.config();
                                if (cfg == null) {
                                    cfg = suya;
                                } else if (!compatible(cfg, suya)) {
                                    INCOMPATIBLES.incrementAndGet();
                                    return null; // replaceable/lava distintos: lo hace vanilla (o_-)
                                }
                                if (carver.worldCarver() instanceof CaveWorldCarver) {
                                    CaveCarverConfiguration cc = (CaveCarverConfiguration) suya;
                                    acumulador.anexarCueva(CarveGraph.elipsoidesConRng(cc, rng, pos.x,
                                            pos.z, p.minY(), p.genDepth(),
                                            r -> cc.y.sample(r, p.alturas())));
                                } else if (carver.worldCarver() instanceof CanyonWorldCarver) {
                                    CanyonCarverConfiguration cc = (CanyonCarverConfiguration) suya;
                                    acumulador.anexarCanon(CarveGraph.canonConRng(cc, rng, pos.x,
                                            pos.z, p.minY(), p.genDepth(),
                                            r -> cc.y.sample(r, p.alturas())));
                                } else {
                                    return null; // carver desconocido: lo hace vanilla (x_x)
                                }
                            }
                            indice++;
                        }
                    }
                }
                elip[c] = acumulador.elipsoides();
                anch[c] = acumulador.anchuras();
                unidades += elip[c].length / CarveGraph.CAMPOS;
            }
        }

        long[][] posiciones;
        if (unidades == 0) {
            // [DELTA] celda sin elipsoides: el producto es "nada que tallar", no un fallo. Se
            // publica igual para que sus 16 chunks no vuelvan a pedirla. (o_-)
            posiciones = vacias(n);
            LOTES.incrementAndGet();
            CHUNKS_GPU.addAndGet(n);
        } else if (CarveGpu.disponible()) {
            posiciones = CarveGpu.grafoDeLote(elip, anch, coords, p.minY(), p.genDepth());
            if (posiciones != null) {
                POR_GPU.incrementAndGet();
                LOTES.incrementAndGet();
                CHUNKS_GPU.addAndGet(n);
            }
        } else {
            posiciones = null;
        }
        if (posiciones == null) {
            // [DELTA] sin device (o con el kernel roto) el ORACULO DE CPU da exactamente la misma
            // geometria: la celda sigue siendo un producto fuera de la fase, solo que sin GPU.
            // (o_O)
            posiciones = new long[n][];
            for (int c = 0; c < n; c++) {
                posiciones[c] = CarveGraph.posiciones(elip[c], anch[c], coords[2 * c],
                        coords[2 * c + 1], p.minY(), p.genDepth());
            }
            POR_CPU.incrementAndGet();
        }

        long ns = System.nanoTime() - t0;
        CELDAS.incrementAndGet();
        CHUNKS.addAndGet(n);
        UNIDADES.addAndGet(unidades);
        NS.addAndGet(ns);
        aviso(p, unidades, ns);
        return new Mascara(posiciones, cfg, lado);
    }

    /** Salida vacia por chunk. (mu_mu) */
    private static long[][] vacias(int n) {
        long[][] v = new long[n][];
        for (int i = 0; i < n; i++) {
            v[i] = new long[0];
        }
        return v;
    }

    /** Dos configs son intercambiables para el aplicador si comparten replaceable y lava. (o_-) */
    private static boolean compatible(CarverConfiguration a, CarverConfiguration b) {
        return a.replaceable.equals(b.replaceable) && a.lavaLevel.equals(b.lavaLevel);
    }

    /** La linea del gate: `[carvers-celda] celdas= unidades= lotes= ms=`. (^o^) */
    private static void aviso(Peticion p, int unidades, long ns) {
        long aviso = AVISOS.incrementAndGet();
        if (aviso > AVISOS_INICIALES && aviso % AVISOS_CADA != 0L) {
            return;
        }
        long celdas = CELDAS.get();
        long lotes = LOTES.get();
        long ms = celdas == 0L ? 0L : NS.get() / celdas / 1_000_000L;
        long loteMedio = lotes == 0L ? 0L : CHUNKS_GPU.get() / lotes;
        LOGGER.info("[carvers-celda] celdas={} unidades={} lotes={} ms={} lado={} chunks={}"
                        + " chunkGpu={} loteMedio={} gpu={} cpu={} aciertos={} fallos={} incompat={}"
                        + " enVuelo={} cola={}",
                celdas, UNIDADES.get(), lotes, ms, p.lado(), CHUNKS.get(), CHUNKS_GPU.get(),
                loteMedio, POR_GPU.get(), POR_CPU.get(), ACIERTOS.get(), FALLOS.get(),
                INCOMPATIBLES.get(), EN_VUELO.size(), COLA.size());
    }

    /** Resumen de una linea (para el volcado de fin de corrida). (o_-) */
    public static String resumen() {
        long lotes = LOTES.get();
        return "carversCelda celdas=" + CELDAS.get() + " chunks=" + CHUNKS.get()
                + " chunkGpu=" + CHUNKS_GPU.get() + " unidades=" + UNIDADES.get()
                + " lotes=" + lotes
                + " loteMedio=" + (lotes == 0L ? 0L : CHUNKS_GPU.get() / lotes)
                + " gpu=" + POR_GPU.get() + " cpu=" + POR_CPU.get()
                + " aciertos=" + ACIERTOS.get() + " fallos=" + FALLOS.get()
                + " incompat=" + INCOMPATIBLES.get() + " fallidas=" + FALLIDAS.get();
    }

    /**
     * PASE POR DELANTE: pide TODAS las celdas que cubren el area antes de la ola.
     *
     * <p>POR QUE (medido en G48): con la GPU encendida, producir una celda cuesta **2,1 ms** para 16
     * chunks, pero el productor iba por detras: `aciertos=889 fallos=480` => **64,9 % de servicio**,
     * o sea un tercio de los chunks seguia haciendo los carvers de vanilla enteros. La mascara es
     * geometria pura (`WorldCarver:105-106` marca ANTES de tocar el mundo), asi que no hay nada que
     * impida pedirlas todas por delante. (^o^)</p>
     *
     * <p>Fire-and-forget a proposito: NO se espera. El productor las va sacando mientras la ola
     * arranca, y el chunk que llegue antes de tiempo cae a vanilla, que es lo mismo que pasaba antes
     * de existir esto. (o_-)</p>
     */
    public static int prefetch(ServerLevel nivel, int centroX, int centroZ, int radio,
                               GenerationStep.Carving paso) {
        if (!activo()) {
            return 0;
        }
        if (!(nivel.getChunkSource().getGenerator()
                instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator gen)) {
            return 0;
        }
        RandomState azar = nivel.getChunkSource().randomState();
        int lado = team.visceral.organellium.worldgen.corazon.CorazonCeldas.LADO;
        int minY = nivel.getMinBuildHeight();
        int depth = nivel.getHeight();
        FuenteCarvers fuente = pos -> gen.getBiomeGenerationSettings(gen.getBiomeSource()
                .getNoiseBiome(net.minecraft.core.QuartPos.fromBlock(pos.getMinBlockX()), 0,
                        net.minecraft.core.QuartPos.fromBlock(pos.getMinBlockZ()), azar.sampler()))
                .getCarvers(paso);
        WorldGenerationContext alturas = alturas(gen, minY, depth);
        int c0x = Math.floorDiv(centroX - radio, lado);
        int c1x = Math.floorDiv(centroX + radio, lado);
        int c0z = Math.floorDiv(centroZ - radio, lado);
        int c1z = Math.floorDiv(centroZ + radio, lado);
        int pedidas = 0;
        for (int cx = c0x; cx <= c1x; cx++) {
            for (int cz = c0z; cz <= c1z; cz++) {
                Peticion p = new Peticion(nivel.getSeed(), cx, cz, lado, minY, depth, paso, fuente,
                        alturas);
                pedir(clave(p, cx * lado, cz * lado), p);
                pedidas++;
            }
        }
        LOGGER.info("[carvers-celda] PREFETCH celdas={} radio={} lado={} paso={}",
                pedidas, radio, lado, paso);
        return pedidas;
    }

    /** Solo para tests: vacia cache y contadores. (x_x) */
    static void reiniciarParaTest() {
        synchronized (CACHE) {
            CACHE.clear();
        }
        EN_VUELO.clear();
        CELDAS.set(0L);
        CHUNKS.set(0L);
        CHUNKS_GPU.set(0L);
        UNIDADES.set(0L);
        LOTES.set(0L);
        NS.set(0L);
        ACIERTOS.set(0L);
        FALLOS.set(0L);
        POR_GPU.set(0L);
        POR_CPU.set(0L);
        FALLIDAS.set(0L);
        INCOMPATIBLES.set(0L);
        AVISOS.set(0L);
    }

    /** Solo para tests: contexto de altura con dos enteros (no arrastra ChunkAccess). (o_-) */
    public static WorldGenerationContext alturas(net.minecraft.world.level.chunk.ChunkGenerator gen,
                                                 int minY, int depth) {
        return new WorldGenerationContext(gen,
                net.minecraft.world.level.LevelHeightAccessor.create(minY, depth));
    }

    /** Cuantos chunks tiene una celda de `lado` (16 con LADO=4). (mu_mu) */
    public static int chunksDe(int lado) {
        return Math.max(1, lado) * Math.max(1, lado);
    }
}