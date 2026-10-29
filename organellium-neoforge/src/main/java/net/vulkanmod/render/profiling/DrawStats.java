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
    // [DELTA] (2026-10-29) Cubo de 1 us: con 10 us el p50 salia 0.000 porque la mitad de las
    // llamadas caen por debajo, y una mediana que no se puede leer no es una mediana. (x_x)
    private static final long BUCKET_NANOS = 1_000L;
    private static final int BUCKETS = 4096;

    /** Pase principal: el que puede pasar a la tabla. (o_o) */
    public static final int MAIN = 0;
    /** Pase de sombras: usa el MVP de la LUZ; hoy es de CPU a proposito. (o_o) */
    public static final int SHADOW = 1;

    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder COMMANDS = new LongAdder();
    private static final LongAdder TOTAL_NANOS = new LongAdder();
    private static final AtomicIntegerArray HISTOGRAM = new AtomicIntegerArray(BUCKETS);

    // [DELTA] (2026-10-29) POR PASE. Sumar los dos en un solo numero esconde justo lo que interesa: el
    // pase de sombras recorre TODAS las secciones contra la luz, y su bucle puede pesar mas que el del
    // pase principal que F4-B borra. Medido sin separar: 0,095 ms/frame total y el ahorro parecia
    // CERO porque el residual tapaba lo que se habia quitado. (x_x)
    private static final LongAdder[] PASS_NANOS = {new LongAdder(), new LongAdder()};
    private static final LongAdder[] PASS_CALLS = {new LongAdder(), new LongAdder()};
    private static final LongAdder[] PASS_COMMANDS = {new LongAdder(), new LongAdder()};

    // [DELTA] (2026-10-29) El coste del PROPIO camino de la tabla. Sin esto el ahorro reportado seria
    // bruto: se diria "el bucle desaparece" escondiendo lo que cuesta el camino que lo sustituye. (o_o)
    private static final LongAdder TABLE_TOTAL_NANOS = new LongAdder();

    // [DELTA] (2026-10-29) Cuantas llamadas ATENDIO el camino de la tabla y cuantas cayeron al bucle.
    // Sin esto, "B esta encendido" y "B esta sustituyendo el bucle" se ven igual en el log, y medido
    // pasaba lo segundo a medias: de 13 llamadas del pase principal solo se llevaba media. (x_x)
    private static final LongAdder TABLE_DRAWS = new LongAdder();
    private static final LongAdder TABLE_TRIES = new LongAdder();

    // [DELTA] (2026-10-29) Los FRAMES de la ventana. Sin esto la cifra depende del tope de FPS y del
    // FOCO de la ventana: minimizar el cliente multiplica por 6 el "ahorro" sin tocar una linea. (x_x)
    private static final LongAdder FRAMES = new LongAdder();

    private static long windowStartNanos;
    private static boolean announced;

    private DrawStats() {
    }

    /** Un frame mas. Se llama UNA vez por frame, en el pase de subida. (o_o) */
    public static void frame() {
        if (ENABLED) {
            FRAMES.increment();
        }
    }

    /** Marca de inicio. Devuelve 0 si la sonda esta apagada, y entonces no cuesta nada. (o_o) */
    public static long begin() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    /** @param pass {@link #MAIN} o {@link #SHADOW} (o_o) */
    public static void end(long startNanos, int pass) {
        if (startNanos == 0L) {
            return;
        }

        long elapsed = System.nanoTime() - startNanos;

        CALLS.increment();
        TOTAL_NANOS.add(elapsed);
        HISTOGRAM.incrementAndGet(bucket(elapsed));
        PASS_NANOS[pass].add(elapsed);
        PASS_CALLS[pass].increment();

        flushIfDue();
    }

    /** Marca de inicio del camino de la TABLA (F4-B). (o_o) */
    public static long beginTable() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    public static void endTable(long startNanos, boolean drew) {
        if (startNanos == 0L) {
            return;
        }

        TABLE_TOTAL_NANOS.add(System.nanoTime() - startNanos);
        TABLE_TRIES.increment();

        if (drew) {
            TABLE_DRAWS.increment();
        }
    }

    /** Comandos que la CPU acaba de escribir (0 cuando el camino es el de la GPU). (o_o) */
    public static void addCommands(int commands) {
        if (ENABLED && commands > 0) {
            COMMANDS.add(commands);
            PASS_COMMANDS[COMMANDS_PASS.get()].add(commands);
        }
    }

    /**
     * El pase al que pertenecen los comandos que se van a escribir. Es un campo por hilo, no un
     * parametro mas en cinco sitios: el llamante lo fija una vez y los dos puntos de escritura de
     * comandos lo leen. (o_o)
     */
    private static final ThreadLocal<Integer> COMMANDS_PASS = ThreadLocal.withInitial(() -> MAIN);

    public static void commandsPass(int pass) {
        if (ENABLED) {
            COMMANDS_PASS.set(pass);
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

        long tableDraws = TABLE_DRAWS.sumThenReset();
        long tableTries = TABLE_TRIES.sumThenReset();
        long mainNanos = PASS_NANOS[MAIN].sumThenReset();
        long shadowNanos = PASS_NANOS[SHADOW].sumThenReset();
        long mainCalls = PASS_CALLS[MAIN].sumThenReset();
        long shadowCalls = PASS_CALLS[SHADOW].sumThenReset();
        long mainCommands = PASS_COMMANDS[MAIN].sumThenReset();
        long shadowCommands = PASS_COMMANDS[SHADOW].sumThenReset();
        long frames = FRAMES.sumThenReset();
        long tableNanos = TABLE_TOTAL_NANOS.sumThenReset();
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
                "[draw] fps=%.0f n=%.0f/s cmds=%.0f/s ms_media=%.3f p50=%.3f p99=%.3f max=%.3f "
                        + "ns_por_comando=%.0f total=%.1fms/s tabla=%.1fms/s "
                        + "ms_frame=%.3f cmds_frame=%.1f tabla_frame=%.3f "
                        + "main_ms_frame=%.3f main_cmds_frame=%.1f main_calls_frame=%.1f "
                        + "sombra_ms_frame=%.3f sombra_cmds_frame=%.1f sombra_calls_frame=%.1f "
                        + "tabla_ok_frame=%.1f tabla_intentos_frame=%.1f",
                frames / seconds, calls / seconds, commands / seconds, perCall,
                percentile(histogram, calls, 0.50d) / 1_000_000.0d,
                percentile(histogram, calls, 0.99d) / 1_000_000.0d,
                lastNonEmpty(histogram) / 1_000_000.0d,
                nsPerCommand, msTotal, tableNanos / 1_000_000.0d,
                frames == 0 ? 0.0d : msTotal / frames,
                frames == 0 ? 0.0d : commands / (double) frames,
                frames == 0 ? 0.0d : (tableNanos / 1_000_000.0d) / frames,
                frames == 0 ? 0.0d : (mainNanos / 1_000_000.0d) / frames,
                frames == 0 ? 0.0d : mainCommands / (double) frames,
                frames == 0 ? 0.0d : mainCalls / (double) frames,
                frames == 0 ? 0.0d : (shadowNanos / 1_000_000.0d) / frames,
                frames == 0 ? 0.0d : shadowCommands / (double) frames,
                frames == 0 ? 0.0d : shadowCalls / (double) frames,
                frames == 0 ? 0.0d : tableDraws / (double) frames,
                frames == 0 ? 0.0d : tableTries / (double) frames));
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
