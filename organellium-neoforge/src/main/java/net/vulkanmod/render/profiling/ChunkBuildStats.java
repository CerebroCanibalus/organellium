// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.render.profiling;

import net.vulkanmod.Initializer;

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

    private static final LongAdder BUILD_COUNT = new LongAdder();
    private static final LongAdder BUILD_TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray BUILD_HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    private static final LongAdder SORT_PASSES = new LongAdder();
    private static final LongAdder SORT_ACCEPTED = new LongAdder();
    private static final LongAdder SORT_INSPECTED = new LongAdder();

    private static long windowStart = System.nanoTime();
    private static volatile boolean announced;

    private ChunkBuildStats() {
    }

    /** Una seccion compilada. La llama el hilo worker, asi que todo lo de aqui tiene que ser atomico. (o_O) */
    public static void recordBuild(long nanos) {
        if (!ENABLED)
            return;

        BUILD_COUNT.increment();
        BUILD_TOTAL_NANOS.add(nanos);

        int bucket = (int) (nanos / BUCKET_NANOS);

        if (bucket >= BUCKETS)
            bucket = BUCKETS - 1;

        BUILD_HISTOGRAM.incrementAndGet(bucket);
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

        long passes = SORT_PASSES.sumThenReset();
        long accepted = SORT_ACCEPTED.sumThenReset();
        long inspected = SORT_INSPECTED.sumThenReset();

        if (builds > 0) {
            Initializer.LOGGER.info(String.format(
                    "[build] n=%d secciones_s=%.1f ms_media=%.2f p50=%.2f p99=%.2f max=%.2f",
                    builds, builds / seconds,
                    (total / (double) builds) / 1_000_000.0d,
                    percentile(histogram, builds, 0.50d) / 1_000_000.0d,
                    percentile(histogram, builds, 0.99d) / 1_000_000.0d,
                    lastNonEmpty(histogram) / 1_000_000.0d));
        }

        if (passes > 0) {
            Initializer.LOGGER.info(String.format(
                    "[sort] pasadas=%d aceptadas=%d inspeccionadas=%d por_pasada=%.1f",
                    passes, accepted, inspected, inspected / (double) passes));
        }
    }

    private static long percentile(int[] histogram, long total, double fraction) {
        long target = (long) Math.ceil(total * fraction);
        long seen = 0;

        for (int i = 0; i < BUCKETS; i++) {
            if (histogram[i] == 0)
                continue;

            seen += histogram[i];

            if (seen >= target)
                return bucketNanos(i) + BUCKET_NANOS / 2L;
        }

        return 0L;
    }

    private static long lastNonEmpty(int[] histogram) {
        for (int i = BUCKETS - 1; i >= 0; i--) {
            if (histogram[i] != 0)
                return bucketNanos(i) + BUCKET_NANOS;
        }

        return 0L;
    }

    private static long bucketNanos(int bucket) {
        return bucket * BUCKET_NANOS;
    }
}