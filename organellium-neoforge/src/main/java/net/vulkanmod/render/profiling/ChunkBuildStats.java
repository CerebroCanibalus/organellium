// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.render.profiling;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.buffer.AreaBuffer;
import net.vulkanmod.render.optimization.AdaptiveChunkUploadBudget;
import team.visceral.organellium.render.chunk.compile.executor.PresupuestoMallas;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] (2026-10-28) PUERTA 1 del track de render: cuanto cuesta de VERDAD una seccion.
 *
 * <p><b>Por que existe</b>: el mesher ya media ( {@code ChunkTask.BENCH} y {@code BuildTask}
 * acumulan ms en {@code BuilderResources} ) y el dato no servia para decidir, por dos motivos
 * medidos: solo se veia en el overlay de debug, sin linea de log que un arnes pueda cosechar, y el
 * "avg" del overlay divide por numero de HILOS, no por numero de construcciones. Sin esto,
 * cualquier cambio en el mesher se juzga por intuicion.</p>
 *
 * <p><b>Es una sonda, y las sondas se comportan</b> (ley L5): por seccion cuesta una suma en un
 * {@link LongAdder} y un incremento en un {@link AtomicIntegerArray} de 1024 cubos de 0,1 ms. La
 * linea se arma a 1 Hz y SOLO si hubo trabajo, asi que un mundo quieto no ensucia el log.</p>
 *
 * <p><b>Formato</b>: {@code [build] n= secciones_s= ms_media= p50= p99= max=} y
 * {@code [sort] pasadas= aceptadas= inspeccionadas= secciones_por_pasada=}.</p>
 */
public final class ChunkBuildStats {

    /** Interruptor del track de render: se lee UNA vez y se publica en el log (ley L9). (^_^) */
    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.render.buildstats", "true"));

    /** Ventana de la linea. 1 Hz es lo que usan las demas sondas de la casa. (o_o) */
    private static final long WINDOW_NANOS = 1_000_000_000L;

    /** Cubo de 0,1 ms: 1024 cubos cubren 0..102,3 ms y lo que pase cae en el ultimo. */
    private static final long BUCKET_NANOS = 100_000L;
    private static final int BUCKETS = 1024;

    // [DELTA] (2026-10-29) Cubo propio para [region]: medido que armar una region cuesta ~68 MICRO
    // segundos, o sea que con cubos de 0,1 ms la mediana caia en el primero y el p50 salia un
    // "0,050" que es el CENTRO del cubo, no un valor. Una sonda que no discrimina es una sonda que
    // no mide: 10 us por cubo dan 0..10,24 ms con resolucion util para esta serie. (μ_μ)
    private static final long REGION_BUCKET_NANOS = 10_000L;

    // [DELTA] (2026-10-29) Paso 6 (H3): latencia "seccion marcada sucia -> geometria aplicada", que
    // es literalmente lo que el jugador siente al poner un bloque. Cubos de 10 ms => 0..10,24 s. (μ_μ)
    private static final long LATENCY_BUCKET_NANOS = 10_000_000L;
    private static final LongAdder REBUILD_COUNT = new LongAdder();
    private static final LongAdder REBUILD_FROM_PLAYER = new LongAdder();
    private static final LongAdder REBUILD_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray REBUILD_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    // [DELTA] (2026-10-29) Tuberia (encolada -> aplicada) y presupuestos efectivos del frame. (o_O)
    private static final LongAdder PIPE_COUNT = new LongAdder();
    private static final LongAdder PIPE_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray PIPE_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    private static volatile int lastUploadBudget;
    private static volatile int lastPending;
    private static volatile int lastRebuildBudget;
    private static volatile float lastFrameMs;
    private static volatile long lastUploadDeadlineNanos;

    private static final LongAdder BUILD_COUNT = new LongAdder();
    private static final LongAdder BUILD_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray BUILD_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    // [DELTA] (2026-10-29) Seccion VACIA (region nula: no hay nada que meshear) aparte de la REAL.
    // Medido en la primera corrida: el p50 salia 0,05 ms porque MAS DE LA MITAD de las
    // construcciones son secciones vacias que salen por el early-return; metidas en la misma
    // media, el coste por seccion real se vuelve invisible. Un termometro que mezcla las dos
    // poblaciones miente justo en el numero que se quiere vigilar. (μ_μ)
    private static final LongAdder EMPTY_COUNT = new LongAdder();
    private static final LongAdder EMPTY_TOTAL_NANOS = new LongAdder();
    private static final LongAdder REAL_COUNT = new LongAdder();
    private static final LongAdder REAL_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray REAL_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    private static final LongAdder SORT_PASSES = new LongAdder();
    private static final LongAdder SORT_ACCEPTED = new LongAdder();
    private static final LongAdder SORT_INSPECTED = new LongAdder();

    // [DELTA] (2026-10-29) Paso 4: el coste de ARMAR LA REGION (las 27 copias de paleta + las
    // consultas al motor de luz) NO lo ve [build], porque createRegion corre en el HILO DE RENDER
    // y el cronometro de BuildTask empieza despues, ya dentro del worker. Sin esta serie, encender
    // C1b (snapshots) seria a ciegas: su ahorro no aparece en ninguna otra linea. (o_O)
    private static final LongAdder REGION_COUNT = new LongAdder();
    private static final LongAdder REGION_EMPTY_COUNT = new LongAdder();
    private static final LongAdder REGION_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray REGION_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    private static long windowStart = System.nanoTime();
    private static volatile boolean announced;

    private ChunkBuildStats() {
    }

    /** Una seccion compilada. La llama el hilo worker, asi que todo lo de aqui tiene que ser atomico. (o_O) */
    public static void recordBuild(long nanos, boolean empty) {
        if (!ENABLED)
            return;

        BUILD_COUNT.increment();
        BUILD_TOTAL_NANOS.add(nanos);

        int bucket = (int) (nanos / BUCKET_NANOS);

        if (bucket >= BUCKETS)
            bucket = BUCKETS - 1;

        BUILD_HISTOGRAM.incrementAndGet(bucket);

        if (empty) {
            EMPTY_COUNT.increment();
            EMPTY_TOTAL_NANOS.add(nanos);
        } else {
            REAL_COUNT.increment();
            REAL_TOTAL_NANOS.add(nanos);
            REAL_HISTOGRAM.incrementAndGet(bucket);
        }
    }

    /**
     * Una pasada de orden de translucidos.
     *
     * @param accepted  secciones que SI se reordenaron (solo las DYNAMIC lo hacen)
     * @param inspected secciones que se miraron antes de agotar el presupuesto
     */
    public static void recordSort(int accepted, int inspected) {
        if (!ENABLED)
            return;

        SORT_PASSES.increment();
        SORT_ACCEPTED.add(accepted);
        SORT_INSPECTED.add(inspected);
    }

    /**
     * [DELTA] (2026-10-29) Una llamada a {@code RenderRegionBuilder.createRegion}: el trabajo que el
     * hilo de render paga ANTES de que exista una tarea. {@code empty} = la seccion no tenia nada y
     * salio por el early-return (sin copias). (μ_μ)
     */
    public static void recordRegion(long nanos, boolean empty) {
        if (!ENABLED)
            return;

        REGION_COUNT.increment();

        if (empty) {
            REGION_EMPTY_COUNT.increment();
            return;
        }

        REGION_TOTAL_NANOS.add(nanos);

        int bucket = (int) (nanos / REGION_BUCKET_NANOS);

        if (bucket >= BUCKETS)
            bucket = BUCKETS - 1;

        REGION_HISTOGRAM.incrementAndGet(bucket);
    }

    /**
     * [DELTA] (2026-10-29) Paso 6 (H3): latencia percibida, de "seccion sucia" a "geometria
     * aplicada". Es el numero del sintoma ("puse un bloque y tarda"), no un proxy. (μ_μ)
     */
    public static void recordRebuildLatency(long nanos, boolean fromPlayer) {
        if (!ENABLED)
            return;

        REBUILD_COUNT.increment();
        REBUILD_TOTAL_NANOS.add(nanos);

        if (fromPlayer)
            REBUILD_FROM_PLAYER.increment();

        int bucket = (int) (nanos / LATENCY_BUCKET_NANOS);

        if (bucket >= BUCKETS)
            bucket = BUCKETS - 1;

        REBUILD_HISTOGRAM.incrementAndGet(bucket);
    }

    /**
     * [DELTA] (2026-10-29) LATENCIA DE TUBERIA: de encolada a aplicada. Es la que mide el ATASCO de
     * verdad; la otra ("desde sucia") incluye el tiempo que la seccion espero por no hacer falta
     * todavia, y por eso puede dar minutos sin que nada este atascado. (o_O)
     */
    public static void recordPipelineLatency(long nanos) {
        if (!ENABLED)
            return;

        PIPE_COUNT.increment();
        PIPE_TOTAL_NANOS.add(nanos);

        int bucket = (int) (nanos / LATENCY_BUCKET_NANOS);

        if (bucket >= BUCKETS)
            bucket = BUCKETS - 1;

        PIPE_HISTOGRAM.incrementAndGet(bucket);
    }

    /** [DELTA] (2026-10-29) Presupuestos efectivos del frame: la realimentacion que se sospecha. (o_o) */
    public static void noteBudgets(int uploadBudget, int pending, int rebuildBudget, float frameMs) {
        if (!ENABLED)
            return;

        lastUploadBudget = uploadBudget;
        lastPending = pending;
        lastRebuildBudget = rebuildBudget;
        lastFrameMs = frameMs;
        lastUploadDeadlineNanos = AdaptiveChunkUploadBudget.lastUploadDeadlineNanos();
    }

    /**
     * Cierra la ventana si toca y publica. La llama el hilo de render: si no ha pasado 1 s cuesta
     * una resta. La ventana es de ESE hilo, asi que no hace falta sincronizarla. (⌒‿⌒)
     */
    public static void maybeLog() {
        if (!ENABLED)
            return;

        long now = System.nanoTime();

        if (now - windowStart < WINDOW_NANOS)
            return;

        double seconds = (now - windowStart) / 1_000_000_000.0d;
        windowStart = now;

        // El flag se publica UNA vez aunque no haya trabajo: una bandera que no sale en el log no
        // existe para el A/B, y una sonda callada es indistinguible de una sonda rota. (￣ε￣＠)
        if (!announced) {
            announced = true;
            Initializer.LOGGER.info("[build] sonda on (organellium.render.buildstats=true) "
                    + "ventana=1000ms cubo=0.1ms");
        }

        long builds = BUILD_COUNT.sumThenReset();
        long total = BUILD_TOTAL_NANOS.sumThenReset();

        int[] histogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int v = BUILD_HISTOGRAM.getAndSet(i, 0);

            if (v != 0)
                histogram[i] = v;
        }

        long empties = EMPTY_COUNT.sumThenReset();
        EMPTY_TOTAL_NANOS.sumThenReset();
        long reals = REAL_COUNT.sumThenReset();
        long realTotal = REAL_TOTAL_NANOS.sumThenReset();

        int[] realHistogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int v = REAL_HISTOGRAM.getAndSet(i, 0);

            if (v != 0)
                realHistogram[i] = v;
        }

        long passes = SORT_PASSES.sumThenReset();
        long accepted = SORT_ACCEPTED.sumThenReset();
        long inspected = SORT_INSPECTED.sumThenReset();

        if (builds > 0) {
            Initializer.LOGGER.info(String.format(
                    "[build] n=%d vacias=%d reales=%d total_s=%.0f reales_s=%.1f "
                            + "real_ms_media=%.2f p50=%.2f p99=%.2f max=%.2f todas_ms_media=%.2f",
                    builds, empties, reals, builds / seconds, reals / seconds,
                    reals == 0 ? 0.0d : (realTotal / (double) reals) / 1_000_000.0d,
                    reals == 0 ? 0.0d : percentile(realHistogram, reals, 0.50d) / 1_000_000.0d,
                    reals == 0 ? 0.0d : percentile(realHistogram, reals, 0.99d) / 1_000_000.0d,
                    reals == 0 ? 0.0d : lastNonEmpty(realHistogram) / 1_000_000.0d,
                    (total / (double) builds) / 1_000_000.0d));
        }

        // [DELTA] FASE A TAMIZ (2026-12-24): sonda del mesher greedy de secciones (OFF por defecto;
        // solo sale si hubo fusion en la ventana). (o_-)
        String greedy = net.vulkanmod.render.chunk.build.GreedySeccion.consumirResumen();
        if (greedy != null) {
            Initializer.LOGGER.info("[greedy] " + greedy);
        }

        if (passes > 0) {
            Initializer.LOGGER.info(String.format(
                    "[sort] pasadas=%d aceptadas=%d inspeccionadas=%d por_pasada=%.1f",
                    passes, accepted, inspected, inspected / (double) passes));
        }

        long regions = REGION_COUNT.sumThenReset();
        long regionEmpty = REGION_EMPTY_COUNT.sumThenReset();
        long regionTotal = REGION_TOTAL_NANOS.sumThenReset();

        int[] regionHistogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int v = REGION_HISTOGRAM.getAndSet(i, 0);

            if (v != 0)
                regionHistogram[i] = v;
        }

        long regionReal = regions - regionEmpty;

        if (regionReal > 0) {
            Initializer.LOGGER.info(String.format(
                    "[region] n=%d vacias=%d reales=%d ms_media=%.3f p50=%.3f p99=%.3f max=%.3f",
                    regions, regionEmpty, regionReal,
                    (regionTotal / (double) regionReal) / 1_000_000.0d,
                    percentile(regionHistogram, regionReal, 0.50d, REGION_BUCKET_NANOS) / 1_000_000.0d,
                    percentile(regionHistogram, regionReal, 0.99d, REGION_BUCKET_NANOS) / 1_000_000.0d,
                    lastNonEmpty(regionHistogram, REGION_BUCKET_NANOS) / 1_000_000.0d));
        }

        long rebuilds = REBUILD_COUNT.sumThenReset();
        long fromPlayer = REBUILD_FROM_PLAYER.sumThenReset();
        long rebuildTotal = REBUILD_TOTAL_NANOS.sumThenReset();

        int[] rebuildHistogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int v = REBUILD_HISTOGRAM.getAndSet(i, 0);

            if (v != 0)
                rebuildHistogram[i] = v;
        }

        if (rebuilds > 0) {
            Initializer.LOGGER.info(String.format(
                    "[rebuild] n=%d jugador=%d ms_media=%.1f p50=%.1f p99=%.1f max=%.1f",
                    rebuilds, fromPlayer,
                    (rebuildTotal / (double) rebuilds) / 1_000_000.0d,
                    percentile(rebuildHistogram, rebuilds, 0.50d, LATENCY_BUCKET_NANOS) / 1_000_000.0d,
                    percentile(rebuildHistogram, rebuilds, 0.99d, LATENCY_BUCKET_NANOS) / 1_000_000.0d,
                    lastNonEmpty(rebuildHistogram, LATENCY_BUCKET_NANOS) / 1_000_000.0d));
        }

        long pipes = PIPE_COUNT.sumThenReset();
        long pipeTotal = PIPE_TOTAL_NANOS.sumThenReset();

        int[] pipeHistogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int v = PIPE_HISTOGRAM.getAndSet(i, 0);

            if (v != 0)
                pipeHistogram[i] = v;
        }

        if (pipes > 0) {
            Initializer.LOGGER.info(String.format(
                    "[pipe] n=%d ms_media=%.1f p50=%.1f p99=%.1f max=%.1f "
                            + "| deadline_ms=%.1f uploads=%d pendientes=%d mallas=%d rebuild=%d frame_ms=%.1f",
                    pipes, (pipeTotal / (double) pipes) / 1_000_000.0d,
                    percentile(pipeHistogram, pipes, 0.50d, LATENCY_BUCKET_NANOS) / 1_000_000.0d,
                    percentile(pipeHistogram, pipes, 0.99d, LATENCY_BUCKET_NANOS) / 1_000_000.0d,
                    lastNonEmpty(pipeHistogram, LATENCY_BUCKET_NANOS) / 1_000_000.0d,
                    lastUploadDeadlineNanos / 1_000_000.0d,
                    lastUploadBudget, lastPending,
                    // [DELTA] MEMORIA (2026-12-12): el techo adaptativo vigente (chunks), para que
                    // su decision se pueda auditar en cada corrida. (o_-)
                    PresupuestoMallas.limiteChunks(), lastRebuildBudget, lastFrameMs));
        }

        // [DELTA] (2026-10-29) Sonda de C: si el asignador realloca en regimen, cada reallocacion
        // copia el buffer entero y el coste escala con la CAPACIDAD, no con lo editado. (o_O)
        long reallocations = AreaBuffer.drainReallocations();
        long reallocBytes = AreaBuffer.drainReallocBytes();

        if (reallocations > 0) {
            Initializer.LOGGER.info(String.format(
                    "[arena] realloc=%d copiado_mb=%.2f peor_mb=%.2f",
                    reallocations, reallocBytes / 1_048_576.0d, AreaBuffer.peakReallocBytes() / 1_048_576.0d));
        }

        // [DELTA] TAMIZ T3 (2026-12-25): la arena dispersa no copia; su sonda va en la misma linea. (o_-)
        String sparse = net.vulkanmod.vulkan.memory.SparseBuffer.consumirResumen();
        if (sparse != null) {
            Initializer.LOGGER.info("[arena] " + sparse);
        }
    }

    private static long percentile(int[] histogram, long total, double fraction) {
        return percentile(histogram, total, fraction, BUCKET_NANOS);
    }

    private static long percentile(int[] histogram, long total, double fraction, long bucketNanos) {
        long target = (long) Math.ceil(total * fraction);
        long seen = 0;

        for (int i = 0; i < BUCKETS; i++) {
            if (histogram[i] == 0)
                continue;

            seen += histogram[i];

            if (seen >= target)
                return bucketNanos(i, bucketNanos) + bucketNanos / 2L;
        }

        return 0L;
    }

    private static long lastNonEmpty(int[] histogram) {
        return lastNonEmpty(histogram, BUCKET_NANOS);
    }

    private static long lastNonEmpty(int[] histogram, long bucketNanos) {
        for (int i = BUCKETS - 1; i >= 0; i--) {
            if (histogram[i] != 0)
                return bucketNanos(i, bucketNanos) + bucketNanos;
        }

        return 0L;
    }

    private static long bucketNanos(int bucket, long bucketNanos) {
        return bucket * bucketNanos;
    }

    private static long bucketNanos(int bucket) {
        return bucket * BUCKET_NANOS;
    }
}