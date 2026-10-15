// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] W4.0 - sonda de luz: cuantifica el trabajo REAL del light engine.
 *
 * <p><b>Por que existe</b>: el dispatch de fases mide INITIALIZE_LIGHT=0.103ms +
 * LIGHT=0.015ms por chunk (0.4% del trabajo) PERO eso es solo el encolado - el BFS
 * real corre asincrono en el mailbox "light" via {@code ThreadedLevelLightEngine.runUpdate()}
 * -> {@code super.runLightUpdates()}, fuera de la instrumentacion del harness
 * (PregenPhaseStats solo ve hilos del harness). El "88% de INITIALIZE_LIGHT" de F8
 * era dispatch, no trabajo (artefacto ya sospechado en ENGINE-BENCHMARK #5). Esta
 * sonda cierra la pregunta: cuanto cuesta la luz de verdad y donde corre.</p>
 *
 * <p><b>Medicion</b>:</p>
 * <ul>
 *   <li><b>PROPAGATION</b> = {@code LightEngine.runLightUpdates}: checkNode + colas
 *       increase/decrease + {@code storage.swapSectionMap()} (el clon O(area) del muro
 *       de luz L1) - TODO el cuerpo, en un solo timer.</li>
 *   <li><b>BATCH</b> = {@code ThreadedLevelLightEngine.runUpdate}: tareas PRE
 *       (propagateLightSources, setLightEnabled, ...) + propagacion + tareas POST.
 *       <b>En servidor la propagacion corre DENTRO del batch</b> (no sumar los dos
 *       como si fueran independientes).</li>
 *   <li><b>POR HILO</b> = donde se ejecuto la propagacion (hilo "light" en servidor,
 *       "Render thread" en cliente; el batch tambien puede correr en el hilo del
 *       sorter cuando se llena la cola a 1000 tareas - vanilla, ver extract).</li>
 * </ul>
 *
 * <p><b>Kill switch</b>: {@code -Dorganellium.light.stats=true} (default OFF). El gate
 * vive en {@code MixinPlugin.FLAG_GATED_MIXINS}: con el flag OFF los mixins NI se
 * aplican (baseline vanilla puro) y la JVM ni carga esta clase en el camino caliente
 * (los mixins chequean el flag antes de llamar).</p>
 *
 * <p>Seguro bajo concurrencia: LongAdder/AtomicLong + ThreadLocal para el timer de
 * cada mixin (runUpdate y runLightUpdates pueden correr en hilos distintos y anidarse,
 * por eso un ThreadLocal distinto por mixin y nunca estado compartido).</p>
 */
public final class LightUpdateStats {

    /** Flag de runtime. REGLA: reforward en organellium-neoforge/build.gradle.kts. */
    public static final String FLAG = "organellium.light.stats";

    public static final int KIND_SKY = 0;
    public static final int KIND_BLOCK = 1;
    public static final int KIND_OTHER = 2;

    private static final String[] KIND_NAMES = {"sky", "block", "other"};
    private static final int KIND_COUNT = 3;

    private static final Logger LOGGER = LogManager.getLogger("Organellium/LightStats");
    private static final long WINDOW_NANOS = 10_000_000_000L;

    private static final LongAdder[] PROP_CALLS = new LongAdder[KIND_COUNT];
    private static final LongAdder[] PROP_NANOS = new LongAdder[KIND_COUNT];
    private static final LongAdder[] PROP_NODES = new LongAdder[KIND_COUNT];
    private static final AtomicLong[] PROP_MAX = new AtomicLong[KIND_COUNT];

    private static final LongAdder BATCH_CALLS = new LongAdder();
    private static final LongAdder BATCH_NANOS = new LongAdder();
    private static final AtomicLong BATCH_MAX = new AtomicLong();

    /**
     * Histograma de duracion de batch (W4.1 ataque 3): la metrica del corte es el
     * TAIL (max 234ms vanilla), y un conteo por buckets da p99 aproximado sin
     * almacenar reservoir. Bounds en ns; el ultimo bucket es &gt;= el ultimo bound.
     */
    private static final long[] BATCH_BOUNDS_NANOS = {
            1_000_000L, 5_000_000L, 10_000_000L, 50_000_000L, 100_000_000L, 250_000_000L
    };
    private static final LongAdder[] BATCH_BUCKETS = new LongAdder[BATCH_BOUNDS_NANOS.length + 1];

    /** Atribucion de la propagacion por nombre de hilo (delta en cada ventana). */
    private static final ConcurrentHashMap<String, LongAdder> PROP_NANOS_BY_THREAD = new ConcurrentHashMap<>();

    // --- ventana de log periodico (guardado por la clase, synchronized) ---
    /** Ventana logueada (volatile: lectura rapida sin lock en el camino caliente). */
    private static volatile long lastWindowNanos = System.nanoTime();
    private static final long[] PREV_PROP_CALLS = new long[KIND_COUNT];
    private static final long[] PREV_PROP_NANOS = new long[KIND_COUNT];
    private static long prevPropNodes;
    private static long prevBatchCalls;
    private static long prevBatchNanos;

    static {
        for (int i = 0; i < KIND_COUNT; i++) {
            PROP_CALLS[i] = new LongAdder();
            PROP_NANOS[i] = new LongAdder();
            PROP_NODES[i] = new LongAdder();
            PROP_MAX[i] = new AtomicLong();
        }
        for (int i = 0; i < BATCH_BUCKETS.length; i++) {
            BATCH_BUCKETS[i] = new LongAdder();
        }
    }

    private LightUpdateStats() {
    }

    public static boolean isEnabled() {
        return Boolean.getBoolean(FLAG);
    }

    /**
     * Registra una ejecucion de {@code LightEngine.runLightUpdates}.
     *
     * @param kind       KIND_SKY / KIND_BLOCK / KIND_OTHER (clase runtime del engine)
     * @param startNanos nanoTime al entrar (tomado por el mixin en HEAD)
     * @param endNanos   nanoTime al salir (RETURN)
     * @param nodes      valor de retorno del vanilla = nodos procesados por las colas
     */
    public static void recordPropagation(int kind, long startNanos, long endNanos, int nodes) {
        long d = endNanos - startNanos;
        if (d < 0L) {
            d = 0L;
        }
        int k = (kind >= 0 && kind < KIND_COUNT) ? kind : KIND_OTHER;
        PROP_CALLS[k].increment();
        PROP_NANOS[k].add(d);
        PROP_NODES[k].add(nodes);
        PROP_MAX[k].accumulateAndGet(d, Math::max);
        PROP_NANOS_BY_THREAD.computeIfAbsent(Thread.currentThread().getName(), n -> new LongAdder()).add(d);
        maybeWindowLog(endNanos);
    }

    /**
     * Registra una ejecucion de {@code ThreadedLevelLightEngine.runUpdate} (batch de
     * hasta 1000 tareas: PRE + runLightUpdates + POST).
     */
    public static void recordBatch(long startNanos, long endNanos) {
        long d = endNanos - startNanos;
        if (d < 0L) {
            d = 0L;
        }
        BATCH_CALLS.increment();
        BATCH_NANOS.add(d);
        BATCH_MAX.accumulateAndGet(d, Math::max);
        BATCH_BUCKETS[batchBucket(d)].increment();
        maybeWindowLog(endNanos);
    }

    /** Bucket de histograma para duracion d (ns). */
    private static int batchBucket(long d) {
        int i = 0;
        while (i < BATCH_BOUNDS_NANOS.length && d >= BATCH_BOUNDS_NANOS[i]) {
            i++;
        }
        return i;
    }

    /** Limpia todo (arranque de pregen + tests). */
    public static synchronized void reset() {
        for (int i = 0; i < KIND_COUNT; i++) {
            PROP_CALLS[i].reset();
            PROP_NANOS[i].reset();
            PROP_NODES[i].reset();
            PROP_MAX[i].set(0L);
            PREV_PROP_CALLS[i] = 0L;
            PREV_PROP_NANOS[i] = 0L;
        }
        BATCH_CALLS.reset();
        BATCH_NANOS.reset();
        BATCH_MAX.set(0L);
        for (LongAdder b : BATCH_BUCKETS) {
            b.reset();
        }
        // Familia de sondas de luz: el probe de la cache comparte ciclo de vida.
        LightLayerProbe.reset();
        LightProvenance.reset();
        PROP_NANOS_BY_THREAD.clear();
        prevPropNodes = 0L;
        prevBatchCalls = 0L;
        prevBatchNanos = 0L;
        lastWindowNanos = System.nanoTime();
    }

    /**
     * Linea de ventana cada ~10s SOLO con actividad (delta desde la ventana anterior).
     * En pregen da la senal en vivo; en gameplay (sin pregen) es la unica salida:
     * ms de luz por 10s = ms/tick ~ valor/200. Camino caliente SIN lock: solo lee un
     * volatile; el lock se toma una vez por ventana.
     */
    private static void maybeWindowLog(long nowNanos) {
        if (nowNanos - lastWindowNanos < WINDOW_NANOS) {
            return;
        }
        windowLog(nowNanos);
    }

    private static synchronized void windowLog(long nowNanos) {
        // Doble chequeo bajo lock: otra hebra pudo abrir la ventana mientras esperabamos.
        long elapsed = nowNanos - lastWindowNanos;
        if (elapsed < WINDOW_NANOS) {
            return;
        }
        long[] calls = new long[KIND_COUNT];
        long[] nanos = new long[KIND_COUNT];
        long nodes = 0L;
        for (int i = 0; i < KIND_COUNT; i++) {
            calls[i] = PROP_CALLS[i].sum();
            nanos[i] = PROP_NANOS[i].sum();
            nodes += PROP_NODES[i].sum();
        }
        long batchCalls = BATCH_CALLS.sum();
        long batchNanos = BATCH_NANOS.sum();

        long dCalls = 0L;
        long dNanos = 0L;
        for (int i = 0; i < KIND_COUNT; i++) {
            dCalls += calls[i] - PREV_PROP_CALLS[i];
            dNanos += nanos[i] - PREV_PROP_NANOS[i];
        }
        long dSky = nanos[0] - PREV_PROP_NANOS[0];
        long dBlock = nanos[1] - PREV_PROP_NANOS[1];
        long dOther = nanos[2] - PREV_PROP_NANOS[2];
        long dNodes = nodes - prevPropNodes;
        long dBatchCalls = batchCalls - prevBatchCalls;
        long dBatchNanos = batchNanos - prevBatchNanos;

        for (int i = 0; i < KIND_COUNT; i++) {
            PREV_PROP_CALLS[i] = calls[i];
            PREV_PROP_NANOS[i] = nanos[i];
        }
        prevPropNodes = nodes;
        prevBatchCalls = batchCalls;
        prevBatchNanos = batchNanos;
        lastWindowNanos = nowNanos;

        if (dCalls == 0L && dBatchCalls == 0L) {
            return;
        }
        LOGGER.info("[LightStats] win={}s prop={}ms (sky={} block={} other={}) calls={} nodes={} | batch={}ms calls={}",
                fmtSec(elapsed), ms(dNanos), ms(dSky), ms(dBlock), ms(dOther),
                dCalls, dNodes, ms(dBatchNanos), dBatchCalls);
    }

    /**
     * Reporte final acumulado. Llamado por {@code OrganelliumPregenDriver.finish()}
     * con el wall del pregen; las lineas las imprime el driver con su propio logger.
     */
    public static synchronized String report(long wallNanos) {
        StringBuilder sb = new StringBuilder();
        double wallSec = Math.max(wallNanos / 1e9, 1e-9);
        sb.append(String.format(Locale.ROOT,
                "[LightStats] W4.0 - trabajo REAL del light engine (flag %s=true)", FLAG));

        sb.append("\n  PROPAGATION LightEngine.runLightUpdates (checkNode + colas + swapSectionMap)");
        long propTotal = 0L;
        long propCallsTotal = 0L;
        long propNodesTotal = 0L;
        for (int i = 0; i < KIND_COUNT; i++) {
            long n = PROP_NANOS[i].sum();
            long c = PROP_CALLS[i].sum();
            long nd = PROP_NODES[i].sum();
            propTotal += n;
            propCallsTotal += c;
            propNodesTotal += nd;
            sb.append(String.format(Locale.ROOT,
                    "%n    %-6s calls=%d nodes=%d total=%.3fms mean=%.1fus max=%.3fms",
                    KIND_NAMES[i], c, nd, ms(n),
                    c > 0 ? n / 1e3 / c : 0.0, PROP_MAX[i].get() / 1e6));
        }
        sb.append(String.format(Locale.ROOT,
                "%n    SUBTOTAL prop=%.3fms -> %.4f%% del wall (wall=%.1fs, calls=%d, nodes=%d)",
                ms(propTotal), pct(propTotal, wallNanos), wallSec, propCallsTotal, propNodesTotal));

        long batchNanos = BATCH_NANOS.sum();
        long batchCalls = BATCH_CALLS.sum();
        sb.append(String.format(Locale.ROOT,
                "%n  BATCH ThreadedLevelLightEngine.runUpdate (PRE + propagacion + POST)"));
        sb.append(String.format(Locale.ROOT,
                "%n    calls=%d total=%.3fms mean=%.1fus max=%.3fms -> %.4f%% del wall",
                batchCalls, ms(batchNanos),
                batchCalls > 0 ? batchNanos / 1e3 / batchCalls : 0.0,
                BATCH_MAX.get() / 1e6, pct(batchNanos, wallNanos)));
        sb.append(String.format(Locale.ROOT,
                "%n    (en servidor la propagacion corre DENTRO del batch: self ~= batch - prop del mismo hilo)"));
        sb.append(String.format(Locale.ROOT, "%n    BATCH hist (ms):"));
        String[] labels = {"<1", "<5", "<10", "<50", "<100", "<250", ">=250"};
        for (int i = 0; i < BATCH_BUCKETS.length; i++) {
            sb.append(String.format(Locale.ROOT, " %s=%d", labels[i], BATCH_BUCKETS[i].sum()));
        }

        sb.append("\n  POR HILO (propagacion)");
        for (Map.Entry<String, LongAdder> e : PROP_NANOS_BY_THREAD.entrySet()) {
            sb.append(String.format(Locale.ROOT, "%n    %-24s %9.2fms",
                    e.getKey(), ms(e.getValue().sum())));
        }
        // Probe de la cache de getLayer (W4.1 gate 2a): solo si su flag esta ON.
        if (LightLayerProbe.isEnabled()) {
            String probe = LightLayerProbe.report();
            if (!probe.isEmpty()) {
                sb.append('\n').append(probe);
            }
        }
        // Procedencia de enqueues (LUX-1.G0): solo con su flag ON (corrida diagnostica).
        if (LightProvenance.isEnabled()) {
            String prov = LightProvenance.report();
            if (!prov.isEmpty()) {
                sb.append('\n').append(prov);
            }
        }
        return sb.toString();
    }

    // --- accesores para tests (mismo paquete) ---

    static long propCalls(int kind) {
        return PROP_CALLS[kind].sum();
    }

    static long propNanos(int kind) {
        return PROP_NANOS[kind].sum();
    }

    static long propNodes(int kind) {
        return PROP_NODES[kind].sum();
    }

    static long propMax(int kind) {
        return PROP_MAX[kind].get();
    }

    static long batchCalls() {
        return BATCH_CALLS.sum();
    }

    static long batchNanos() {
        return BATCH_NANOS.sum();
    }

    static long batchBucketCount(int bucket) {
        return BATCH_BUCKETS[bucket].sum();
    }

    private static double ms(long nanos) {
        return nanos / 1e6;
    }

    private static double pct(long part, long whole) {
        return whole > 0L ? 100.0 * part / whole : 0.0;
    }

    private static double fmtSec(long nanos) {
        return nanos / 1e9;
    }
}
