// [DELTA] Organellium (2026-09-19) - Module: neoforge
package team.visceral.organellium.worldgen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Diseccionador de throughput por PROCESO de generacion de chunk.
 *
 * <h2>Por que NO usar {@code ServerChunkMetrics}</h2>
 * <p>El telemetrista existente reporta <b>p50</b> por fase. Eso tiene dos problemas
 * graves medidos el 2026-09-19:</p>
 * <ol>
 *   <li><b>Oculta la fase mas cara.</b> NOISE salia como {@code 0.00ms} mientras la
 *       telemetria del bypass FastNoise reportaba {@code avg=88.76ms/chunk}. La razon:
 *       una fase puede anidar otra en el mismo hilo, y {@code beginPhase} hace un
 *       {@code endPhase()} defensivo que cierra la fase EXTERNA con una duracion
 *       minima. Con muchos samples falsos, la MEDIANA se va a ~0.</li>
 *   <li><b>No da totales.</b> p50 no sirve para calcular en que se va el tiempo
 *       agregado ni cuanta concurrencia real hay.</li>
 * </ol>
 *
 * <h2>Que mide esto</h2>
 * <p>Por fase: <b>count</b> y <b>nanos totales</b> (acumulados con {@link LongAdder},
 * seguro bajo el paralelismo de los workers). Ademas atribuye el trabajo por HILO,
 * que es lo que revela si el pipeline es serial o paralelo.</p>
 *
 * <p>Metricas derivadas en {@link #dissection}:</p>
 * <ul>
 *   <li>{@code parallelism = Σ phaseNanos / wallNanos} — cuantas fases corren en
 *       promedio a la vez. ~1.0 = cuello SERIAL (todo en un hilo).</li>
 *   <li>{@code cap1thread = 1000 / Σ meanPhaseMs} — chunks/s que aguantaria el
 *       pipeline si todo fuera un solo hilo con estos costos por fase.</li>
 *   <li>por fase: {@code meanMs} y {@code 1000/meanMs} = ch/s que ESA fase sola
 *       permitiria en un hilo. La mas baja es el cuello de botella del proceso.</li>
 *   <li>por hilo: segundos de trabajo acumulados — revela el serializador.</li>
 * </ul>
 *
 * <p>Solo acumula cuando esta {@code enabled} (lo activa el pregen driver); con el
 * pregen apagado es un read de volatile por fase.</p>
 */
public final class PregenPhaseStats {
    private static final PregenPhaseStats INSTANCE = new PregenPhaseStats();

    public static PregenPhaseStats getInstance() {
        return INSTANCE;
    }

    /**
     * Pila por hilo: {@code [0] = depth}; luego pares {@code (startNanos, childNanos)}
     * en {@code 1+2d} y {@code 2+2d}. El tiempo de los hijos se DESCUENTA del padre,
     * asi la descomposicion es de hojas (sin doble conteo por anidamiento).
     */
    private final ThreadLocal<long[]> stack = ThreadLocal.withInitial(() -> new long[1 + 2 * 8]);

    private final ConcurrentHashMap<String, LongAdder> phaseNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> phaseCount = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> threadNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> threadCount = new ConcurrentHashMap<>();

    private volatile boolean enabled;

    /**
     * [DELTA] (2026-10-26) CUANTOS HILOS HAY DENTRO DE UN PASO DE CHUNK, a la vez. Es la medida
     * CRUDA del paralelismo: no se deriva de duraciones (que pueden medir el dispatch y no el
     * trabajo, o romperse si `begin`/`end` no caen en el mismo hilo), se cuenta al entrar y salir.
     * `pico` es el maximo visto; si sale 1, el pipeline es de un solo carril de verdad.
     */
    private final java.util.concurrent.atomic.AtomicInteger enCurso =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger pico =
            new java.util.concurrent.atomic.AtomicInteger();

    private PregenPhaseStats() {
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Arranca una ventana limpia. */
    public void enable() {
        phaseNanos.clear();
        phaseCount.clear();
        threadNanos.clear();
        threadCount.clear();
        enabled = true;
    }

    public void disable() {
        enabled = false;
    }

    /** Drop-in del beginPhase del harness, pero acumulando count+total (hojas). */
    public void begin() {
        if (!enabled) {
            return;
        }
        pico.accumulateAndGet(enCurso.incrementAndGet(), Math::max);
        long[] s = stack.get();
        int depth = (int) s[0];
        if (1 + 2 * (depth + 1) > s.length) {
            s = java.util.Arrays.copyOf(s, Math.max(s.length * 2, 1 + 2 * (depth + 1)));
            stack.set(s);
        }
        s[1 + 2 * depth] = System.nanoTime();
        s[2 + 2 * depth] = 0L;
        s[0] = depth + 1;
    }

    /**
     * Drop-in del endPhase. {@code phase} es el nombre logico (p.ej. NOISE, SURFACE).
     * Se registra el tiempo PROPIO (total menos el de los hijos), asi las fases
     * anidadas no se cuentan dos veces.
     */
    public void end(String phase) {
        if (!enabled) {
            return;
        }
        if (enCurso.decrementAndGet() < 0) {
            enCurso.set(0);
        }
        long[] s = stack.get();
        int depth = (int) s[0];
        if (depth <= 0) {
            return;
        }
        depth--;
        long start = s[1 + 2 * depth];
        long childNanos = s[2 + 2 * depth];
        s[0] = depth;
        long total = System.nanoTime() - start;
        if (total < 0) {
            total = 0;
        }
        // El padre absorbe el tiempo total del hijo (incluye nietos).
        if (depth > 0) {
            s[2 + 2 * (depth - 1)] += total;
        }
        long self = total - childNanos;
        if (self < 0) {
            self = 0;
        }
        String name = phase != null ? phase : "?";
        phaseNanos.computeIfAbsent(name, k -> new LongAdder()).add(self);
        phaseCount.computeIfAbsent(name, k -> new LongAdder()).increment();
        String thread = Thread.currentThread().getName();
        threadNanos.computeIfAbsent(thread, k -> new LongAdder()).add(self);
        threadCount.computeIfAbsent(thread, k -> new LongAdder()).increment();
    }

    private static final class Row {
        String name;
        long count;
        long nanos;
    }

    private List<Row> rows(Map<String, LongAdder> nanos, Map<String, LongAdder> counts) {
        List<Row> out = new ArrayList<>(nanos.size());
        for (Map.Entry<String, LongAdder> e : nanos.entrySet()) {
            Row r = new Row();
            r.name = e.getKey();
            r.nanos = e.getValue().sum();
            LongAdder c = counts.get(e.getKey());
            r.count = c != null ? c.sum() : 0L;
            out.add(r);
        }
        out.sort(Comparator.comparingLong((Row r) -> r.nanos).reversed());
        return out;
    }

    /**
     * Tabla de diseccion completa. {@code wallNanos} = duracion del pregen,
     * {@code chunks} = chunks completados.
     */
    public String dissection(long wallNanos, long chunks) {
        StringBuilder sb = new StringBuilder();
        long totalPhase = 0L;
        for (LongAdder a : phaseNanos.values()) {
            totalPhase += a.sum();
        }
        double wallSec = Math.max(wallNanos / 1e9, 1e-9);
        double perChunkWallMs = chunks > 0 ? (wallNanos / 1e6) / chunks : 0.0;
        double parallelism = totalPhase / (double) Math.max(wallNanos, 1L);
        double achieved = chunks / wallSec;

        sb.append(String.format(Locale.ROOT,
                "[Pregen] DISSECTION chunks=%d wall=%.1fs achieved=%.1f chunksPerSec "
                        + "phaseWork=%.1fs parallelism=%.2f wallPerChunk=%.2fms hilosPico=%d%n",
                chunks, wallSec, achieved, totalPhase / 1e9, parallelism, perChunkWallMs,
                pico.get()));

        // --- por fase ---
        List<Row> pr = rows(phaseNanos, phaseCount);
        double sumMeanMs = 0.0;
        sb.append("  PHASE            count       total_ms    mean_ms   %work   1thr_ch/s  where%   conc%n");
        for (Row r : pr) {
            double totalMs = r.nanos / 1e6;
            double meanMs = r.count > 0 ? totalMs / r.count : 0.0;
            double pct = totalPhase > 0 ? 100.0 * r.nanos / totalPhase : 0.0;
            double oneThreadRate = meanMs > 0 ? 1000.0 / meanMs : 0.0;
            sumMeanMs += meanMs;
            // [DELTA] (2026-10-26) CONCURRENCIA MEDIA de la fase = trabajo de la fase / pared.
            // Es LA medida del LOCKSTEP: si `conc` < 1 en todas las fases y suman ~1, el pipeline
            // es una fila india (un chunk por capa a la vez) aunque haya 128 en vuelo y 7 hilos.
            // Medido (radio 8, 4 nucleos): NOISE 6292,7/8700 = 0,72 y suma 1,07.
            double conc = r.nanos / (double) Math.max(wallNanos, 1L);
            sb.append(String.format(Locale.ROOT,
                    "  %-14s %10d %12.1f %10.3f %7.1f%% %11.1f  %5.1f%% %6.2f%n",
                    r.name, r.count, totalMs, meanMs, pct, oneThreadRate,
                    perChunkWallMs > 0 ? 100.0 * meanMs / perChunkWallMs : 0.0, conc));
        }
        // El cuello: la fase con mayor mean_ms (la que mas aporta al camino serial).
        Row cap = null;
        double capMean = -1;
        for (Row r : pr) {
            double meanMs = r.count > 0 ? (r.nanos / 1e6) / r.count : 0.0;
            if (meanMs > capMean) {
                capMean = meanMs;
                cap = r;
            }
        }
        sb.append(String.format(Locale.ROOT,
                "  SERIAL-SUM     mean_ms/chunk=%.3f -> cap 1 hilo = %.1f chunksPerSec%n",
                sumMeanMs, sumMeanMs > 0 ? 1000.0 / sumMeanMs : 0.0));
        if (cap != null) {
            sb.append(String.format(Locale.ROOT,
                    "  CUELLO         %s (mean %.3f ms/chunk = %.1f%% del camino serial)%n",
                    cap.name, capMean, sumMeanMs > 0 ? 100.0 * capMean / sumMeanMs : 0.0));
        }

        // --- por hilo (revela el serializador) ---
        List<Row> tr = rows(threadNanos, threadCount);
        sb.append("  THREAD                  total_s    count%n");
        for (Row r : tr) {
            sb.append(String.format(Locale.ROOT, "  %-22s %9.2f %8d%n",
                    r.name, r.nanos / 1e9, r.count));
        }

        // --- techo paralelo ideal con los mismos costos ---
        if (sumMeanMs > 0) {
            sb.append(String.format(Locale.ROOT,
                    "  TECHO n-hilos: 1=%.1f  2=%.1f  4=%.1f  8=%.1f chunksPerSec (mismos costos por fase)%n",
                    1000.0 / sumMeanMs, 2000.0 / sumMeanMs, 4000.0 / sumMeanMs, 8000.0 / sumMeanMs));
        }
        return sb.toString();
    }
}
