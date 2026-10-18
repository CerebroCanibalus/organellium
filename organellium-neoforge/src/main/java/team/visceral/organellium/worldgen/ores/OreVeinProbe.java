// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.ores;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] Sonda de atribucion del filler de VETAS de ruido ({@code OreVeinifier}).
 *
 * <p><b>POR QUE EXISTE</b>: el presupuesto del fill dejo un <b>~29% sin dueno</b>
 * ("estructura externa"), y el candidato con nombre es {@code OreVeinifier}: >=1
 * {@code DensityFunction.compute()} <b>INCONDICIONAL por bloque</b> dentro de un
 * {@code BlockStateFiller} que ninguna sonda del proyecto toca. Antes de optimizar hay
 * que saber CUANTO cuesta (regla del proyecto: calcular el techo ANTES de escribir el
 * optimizador).</p>
 *
 * <p><b>Mide</b>: llamadas, salidas por rango Y, no-null, y <b>ns totales del filler</b>
 * = la atribucion directa contra los 43-47 ms/chunk medidos del fill. Ademas imprime la
 * <b>ANATOMIA</b> de {@code NoiseChunk.wrapNew} (que funcion del router se envuelve en
 * que): si {@code vein_toggle} sale {@code NoiseInterpolator}, su {@code compute} es un
 * TRILERP de esquinas (barato) y el premio de D2 esta en otro lado; si NO, es el arbol de
 * ruido entero (caro) y el early-out por Y es oro puro. (o^_^o)</p>
 *
 * <p>Gate: {@code -Dorganellium.ores.probe=true} (default OFF; con OFF la sonda NO se
 * instala y el camino es vanilla exacto).</p>
 */
public final class OreVeinProbe {

    public static final String FLAG = "organellium.ores.probe";

    private static final Logger LOGGER = LogManager.getLogger("Organellium/OreProbe");
    private static final boolean ON = Boolean.getBoolean(FLAG);

    /** Cada cuantas chunks se imprime una linea viva (el pregen no tiene "finish" propio). */
    private static final int REPORT_EVERY_CHUNKS = 512;
    /** Cap de lineas de anatomia: el router tiene ~30 funciones y no queremos spam. */
    private static final int ANATOMY_CAP = 24;

    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder OUT_OF_Y = new LongAdder();
    private static final LongAdder NON_NULL = new LongAdder();
    private static final LongAdder NANOS = new LongAdder();
    private static final AtomicLong CHUNKS = new AtomicLong();
    private static final AtomicLong ANATOMY_LINES = new AtomicLong();
    private static final Set<String> ANATOMY_SEEN = ConcurrentHashMap.newKeySet();
    private static final AtomicLong HOOKED = new AtomicLong();

    private OreVeinProbe() {
    }

    public static boolean on() {
        return ON;
    }

    /** Una vez por {@code NoiseChunk} construido (lo llama el mixin). */
    public static void onChunk() {
        if (!ON) {
            return;
        }
        ensureShutdownHook();
        long n = CHUNKS.incrementAndGet();
        if (n % REPORT_EVERY_CHUNKS == 0L) {
            LOGGER.info(report("live"));
        }
    }

    public static void record(long nanos, Object result) {
        CALLS.increment();
        NANOS.add(nanos);
        if (result != null) {
            NON_NULL.increment();
        }
    }

    public static void recordOutOfY() {
        CALLS.increment();
        OUT_OF_Y.increment();
    }

    /**
     * Anatomia del wrap: que clase ENTRA y que clase SALE. Es LA pregunta que decide el
     * diseno de D2 (interpolado => compute barato; no interpolado => arbol de ruido).
     */
    public static void anatomy(DensityFunction in, DensityFunction out) {
        if (!ON || in == null || out == null) {
            return;
        }
        String key = shortName(in.getClass()) + " => " + shortName(out.getClass());
        if (!ANATOMY_SEEN.add(key)) {
            return;
        }
        if (ANATOMY_LINES.incrementAndGet() > ANATOMY_CAP) {
            return;
        }
        LOGGER.info("[OreProbe] wrap {} => {}", shortName(in.getClass()), shortName(out.getClass()));
    }

    /** Linea unica de reporte (mismo formato en vivo y en finish: se parsea igual). */
    public static String report(String tag) {
        long calls = CALLS.sum();
        long nanos = NANOS.sum();
        long outY = OUT_OF_Y.sum();
        long nonNull = NON_NULL.sum();
        long chunks = CHUNKS.get();
        double perChunk = chunks == 0L ? 0.0 : (double) calls / chunks;
        double outPct = calls == 0L ? 0.0 : 100.0 * outY / calls;
        double nonNullPct = calls == 0L ? 0.0 : 100.0 * nonNull / calls;
        double nsPerCall = calls == 0L ? 0.0 : (double) nanos / calls;
        double msPerChunk = chunks == 0L ? 0.0 : nanos / 1.0e6 / chunks;
        // Locale.ROOT: el reporte lo parsean scripts; una coma decimal lo rompe en silencio.
        return String.format(Locale.ROOT,
                "[OreProbe:%s] chunks=%d calls=%d (%.1f/chunk) outOfY=%.1f%% nonNull=%.2f%% | "
                        + "nsTotal=%d nsPerCall=%.1f filler=%.3f ms/chunk",
                tag, chunks, calls, perChunk, outPct, nonNullPct, nanos, nsPerCall, msPerChunk);
    }

    private static void ensureShutdownHook() {
        if (HOOKED.compareAndSet(0L, 1L)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    LOGGER.info(report("finish"));
                } catch (Throwable t) {
                    // Un hook de apagado que tira esconde el reporte entero: se traga y sigue (mu_mu)
                }
            }, "organellium-oreprobe-report"));
        }
    }

    private static String shortName(Class<?> c) {
        String n = c.getName();
        int i = n.lastIndexOf('.');
        return i >= 0 ? n.substring(i + 1) : n;
    }
}
