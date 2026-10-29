// [DELTA] (2026-10-29) - Module: neoforge
package net.vulkanmod.render.profiling;

import net.vulkanmod.Initializer;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Sonda del TRABAJO DE CPU que cuesta construir los comandos indirectos del terreno.
 *
 * <p><b>Que mide y por que asi.</b> F4-B borra el bucle que recorre la cola de secciones y escribe un
 * comando por cada una. Para saber cuanto ahorra no hace falta comparar FPS entre escenas distintas
 * (que cambian y meten mas ruido que la senal): basta medir ESE trabajo. Con B apagado la sonda dice
 * cuanto cuesta; con B encendido dice ~0. Lo que desaparece es el ahorro, y el numero viene de la
 * MISMA escena y del MISMO reloj.</p>
 *
 * <p>La cifra cabecera es {@code total_ms_s}: milisegundos de CPU por segundo de reloj gastados en
 * construir comandos. Es lo unico que hay que mirar.</p>
 *
 * <p>Sonda con bandera propia ({@code organellium.render.drawstats}), nace APAGADA: el efecto de
 * medir no puede estar dentro de lo medido (L5).</p>
 */
public final class DrawStats {

    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.render.drawstats", "false"));

    private static final long WINDOW_NANOS = 1_000_000_000L;
    private static final long BUCKET_NANOS = 10_000L;
    private static final int BUCKETS = 2048;

    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder COMMANDS = new LongAdder();
    private static final LongAdder TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    private static long windowStartNanos;
    private static boolean announced;

    private DrawStats() {
    }

    /** Marca de inicio. Devuelve 0 si la sonda esta apagada, y entonces no cuesta nada. (o_o) */
    public static long begin() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    public static void end(long startNanos) {
        if (startNanos == 0L) {
            return;
        }

        long elapsed = System.nanoTime() - startNanos;

        CALLS.increment();
        TOTAL_NANOS.add(elapsed);
        HISTOGRAM.incrementAndGet(bucket(elapsed));

        flushIfDue();
    }

    /** Comandos que la CPU acaba de escribir (0 cuando el camino es el de la GPU). (o_o) */
    public static void addCommands(int commands) {
        if (ENABLED && commands > 0) {
            COMMANDS.add(commands);
        }
    }

    private static int bucket(long nanos) {
        long index = nanos / BUCKET_NANOS;

        return index < BUCKETS ? (int) index : BUCKETS - 1;
    }

    private static void flushIfDue() {
        long now = System.nanoTime();

        if (windowStartNanos == 0L) {
            windowStartNanos = now;
        }

        if (now - windowStartNanos < WINDOW_NANOS) {
            return;
        }

        double seconds = (now - windowStartNanos) / 1_000_000_000.0d;
        windowStartNanos = now;

        if (!announced) {
            announced = true;
            Initializer.LOGGER.info("[draw] sonda on (organellium.render.drawstats=true) "
                    + "ventana=1000ms cubo=0.01ms");
        }

        long calls = CALLS.sumThenReset();
        long commands = COMMANDS.sumThenReset();
        long total = TOTAL_NANOS.sumThenReset();

        int[] histogram = new int[BUCKETS];

        for (int i = 0; i < BUCKETS; i++) {
            int value = HISTOGRAM.getAndSet(i, 0);

            if (value != 0) {
                histogram[i] = value;
            }
        }

        double msTotal = total / 1_000_000.0d;
        double perCall = calls == 0 ? 0.0d : (total / (double) calls) / 1_000_000.0d;
        double nsPerCommand = commands == 0 ? 0.0d : total / (double) commands;

        // [DELTA] (2026-10-29) Las cuatro cifras que hacen falta, en una linea:
        //   n/s       llamadas por segundo (areas x tipos)
        //   cmds/s    comandos que escribio la CPU (0 con F4-B en opacos)
        //   ms_ms     media por llamada, y p50/p99 para ver la cola
        //   total     LA CIFRA: ms de CPU por segundo de reloj
        Initializer.LOGGER.info(String.format(
                "[draw] n=%.0f/s cmds=%.0f/s ms_media=%.3f p50=%.3f p99=%.3f max=%.3f "
                        + "ns_por_comando=%.0f total=%.1fms/s",
                calls / seconds, commands / seconds, perCall,
                percentile(histogram, calls, 0.50d) / 1_000_000.0d,
                percentile(histogram, calls, 0.99d) / 1_000_000.0d,
                lastNonEmpty(histogram) / 1_000_000.0d,
                nsPerCommand, msTotal));
    }

    private static double percentile(int[] histogram, long count, double quantile) {
        if (count == 0) {
            return 0.0d;
        }

        long target = (long) Math.ceil(count * quantile);
        long seen = 0;

        for (int i = 0; i < histogram.length; i++) {
            seen += histogram[i];

            if (seen >= target) {
                return i * (double) BUCKET_NANOS;
            }
        }

        return lastNonEmpty(histogram);
    }

    private static long lastNonEmpty(int[] histogram) {
        for (int i = histogram.length - 1; i >= 0; i--) {
            if (histogram[i] != 0) {
                return i * BUCKET_NANOS;
            }
        }

        return 0L;
    }
}
