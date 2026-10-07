// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Anatomia de la ESPERA entre fases: el gap desde que TERMINA la fase N de un
 * chunk hasta que EMPIEZA su fase N+1 (E2, mecanismo B).
 *
 * <p>Contexto (diagnostico + E1): un chunk pasa el 98.5% de su residencia
 * esperando (1.57s vs 23ms de trabajo efectivo), nadie satura CPU y la ventana
 * de pregen solo pellizca &lt;=8%. Este contador reparte ese tiempo por SALTO
 * de status para separar las causas: espera de vecinos (DAG), despacho del
 * mailbox o cola del pool.</p>
 *
 * <p>Contrato de hilos: solo {@code onPhaseEnd} ESCRIBE el ancla
 * ({@code ConcurrentHashMap.put} = happens-before para lectores);
 * {@code onPhaseBegin} solo lee y acumula. El ancla gana si la fase se
 * re-ejecuta (mismo u ordinal menor =&gt; sin gap).</p>
 *
 * <p>Solo activo durante el pregen (lo habilita {@link OrganelliumPregenDriver});
 * fuera es un read de volatile. Sin flag propio.</p>
 */
public final class PhaseGapStats {
    private static final PhaseGapStats INSTANCE = new PhaseGapStats();

    public static PhaseGapStats getInstance() {
        return INSTANCE;
    }

    /** Buckets de gap: &lt;1, &lt;5, &lt;25, &lt;100, &lt;500, &lt;2000, &gt;=2000 ms. */
    private static final long[] EDGE_NS = {
            1_000_000L, 5_000_000L, 25_000_000L, 100_000_000L, 500_000_000L, 2_000_000_000L
    };
    private static final String[] EDGE_LABEL = {"<1", "<5", "<25", "<100", "<500", "<2s", ">=2s"};

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/PhaseGap");

    private static final class Hop {
        final LongAdder count = new LongAdder();
        final LongAdder total = new LongAdder();
        final AtomicLong max = new AtomicLong();
        final AtomicLong sampleSeq = new AtomicLong();
        final LongAdder[] buckets = new LongAdder[EDGE_NS.length + 1];

        Hop() {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new LongAdder();
            }
        }
    }

    private final ConcurrentHashMap<Integer, Hop> hops = new ConcurrentHashMap<>();
    /** Descomposicion D=deps, Q=cola del mailbox, I=inline; clave "D:ord" etc. */
    private final ConcurrentHashMap<String, Hop> subHops = new ConcurrentHashMap<>();
    /** chunkKey -&gt; {lastEndNanos, lastOrdinal} (solo escribe onPhaseEnd). */
    private final ConcurrentHashMap<Long, long[]> last = new ConcurrentHashMap<>();
    /** Saltos sin tarea atribuible (offload u otro camino de scheduling). */
    private final LongAdder attribOther = new LongAdder();
    /** Saltos disparados por la tarea de OTRO chunk (A anterior al ancla). */
    private final LongAdder attribForeign = new LongAdder();

    private volatile boolean enabled;
    private volatile Map<String, Integer> ordinals;
    private volatile Map<Integer, String> names;

    private PhaseGapStats() {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void enable() {
        hops.clear();
        subHops.clear();
        last.clear();
        attribOther.reset();
        attribForeign.reset();
        buildIndexIfNeeded();
        enabled = true;
    }

    public void disable() {
        enabled = false;
        last.clear();
    }

    /** Nombre normalizado (sin prefijo de namespace, mayusculas). */
    private static String normalize(String raw) {
        int colon = raw.indexOf(':');
        return (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(Locale.ROOT);
    }

    private void buildIndexIfNeeded() {
        if (ordinals != null) {
            return;
        }
        synchronized (this) {
            if (ordinals != null) {
                return;
            }
            List<ChunkStatus> list = ChunkStatus.getStatusList();
            Map<String, Integer> o = new HashMap<>();
            Map<Integer, String> n = new HashMap<>();
            for (ChunkStatus s : list) {
                // Ordinal = cuantos status vienen ANTES (isBefore = progresion).
                int ord = 0;
                for (ChunkStatus t : list) {
                    if (t != s && t.isBefore(s)) {
                        ord++;
                    }
                }
                String name = normalize(s.getName());
                o.put(name, ord);
                n.put(ord, name);
            }
            names = n;
            ordinals = o;
        }
    }

    /**
     * Inicio de {@code phase} para (chunkX, chunkZ): si el ultimo ancla fue el
     * FIN exacto de la fase anterior, acumula el gap. No escribe anclas.
     */
    public void onPhaseBegin(int chunkX, int chunkZ, String phase) {
        if (!enabled) {
            return;
        }
        Map<String, Integer> o = ordinals;
        if (o == null) {
            buildIndexIfNeeded();
            o = ordinals;
        }
        Integer ordI = o.get(phase);
        if (ordI == null) {
            return;
        }
        int ord = ordI;
        long key = ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
        long[] prev = last.get(key);
        if (prev == null || prev[1] != ord - 1L) {
            return;
        }
        long now = System.nanoTime();
        long gap = now - prev[0];
        // Basura defensiva: >1h = clock weirdness; se ignora.
        if (gap >= 0L && gap < 3_600_000_000_000L) {
            record(ord, gap, chunkX, chunkZ, now);
            decompose(ord, prev[0], now);
        }
    }

    /**
     * E2: reparte el gap en D (deps: fin fase N -&gt; tarea lista), Q (cola del
     * mailbox: lista -&gt; servido) e I (inline: servido -&gt; apply begin, debe
     * ser ~0). Requiere tarea atribuible en este hilo (ChunkDispatchStats).
     */
    private void decompose(int ord, long prevEnd, long now) {
        long[] ts = ChunkDispatchStats.getInstance().currentStamps();
        if (ts == null) {
            attribOther.increment();
            return;
        }
        if (ts[0] < prevEnd) {
            // La tarea que dispara el paso es de OTRO chunk: A no explica este gap.
            attribForeign.increment();
            return;
        }
        recordSub("D", ord, ts[0] - prevEnd);
        recordSub("Q", ord, ts[1] - ts[0]);
        recordSub("I", ord, now - ts[1]);
    }

    private void recordSub(String type, int ord, long nanos) {
        if (nanos < 0L || nanos >= 3_600_000_000_000L) {
            return;
        }
        Hop h = subHops.computeIfAbsent(type + ":" + ord, k -> new Hop());
        h.count.increment();
        h.total.add(nanos);
        long m;
        while (nanos > (m = h.max.get()) && !h.max.compareAndSet(m, nanos)) {
            // retry del CAS
        }
        int b = EDGE_NS.length;
        for (int i = 0; i < EDGE_NS.length; i++) {
            if (nanos < EDGE_NS[i]) {
                b = i;
                break;
            }
        }
        h.buckets[b].increment();
    }

    /** Fin de {@code phase}: escribe el ancla de tiempo para el siguiente salto. */
    public void onPhaseEnd(int chunkX, int chunkZ, String phase) {
        if (!enabled) {
            return;
        }
        Map<String, Integer> o = ordinals;
        if (o == null) {
            buildIndexIfNeeded();
            o = ordinals;
        }
        Integer ordI = o.get(phase);
        if (ordI == null) {
            return;
        }
        long key = ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
        // put (no reuse del array): publica con happens-before a los lectores.
        last.put(key, new long[]{System.nanoTime(), ordI});
    }

    private void record(int ord, long gap, int chunkX, int chunkZ, long nowNanos) {
        Hop h = hops.computeIfAbsent(ord, k -> new Hop());
        h.count.increment();
        h.total.add(gap);
        long m;
        while (gap > (m = h.max.get()) && !h.max.compareAndSet(m, gap)) {
            // retry del CAS
        }
        int b = EDGE_NS.length; // >=2s
        for (int i = 0; i < EDGE_NS.length; i++) {
            if (gap < EDGE_NS[i]) {
                b = i;
                break;
            }
        }
        h.buckets[b].increment();
        // E2-debug: samples crudos (~1 de cada 257) para auditar la conservacion
        // (residencia vs suma de gaps) con timestamps derivables del log.
        long sampleSeq = h.sampleSeq.incrementAndGet();
        if (sampleSeq % 257 == 1L) {
            String prevName = names.get(ord - 1) == null ? "?" : names.get(ord - 1);
            String curName = names.get(ord) == null ? "?" : names.get(ord);
            LOGGER.info("[GapSample] {}->{} chunk=({},{}) gapMs={} tMs={}",
                    prevName, curName, chunkX, chunkZ, gap / 1_000_000L,
                    nowNanos / 1_000_000L);
        }
    }

    /**
     * Tabla de gaps por salto + gap total medio por chunk.
     * {@code chunks} = chunks completados del pregen (denominador).
     */
    public String report(long chunks) {
        StringBuilder sb = new StringBuilder();
        sb.append("[Pregen] GAP inter-fase (fin fase N -> inicio N+1, mismo chunk):")
                .append(String.format(Locale.ROOT, "%n"));
        sb.append(String.format(Locale.ROOT, "  %-24s %7s %10s %10s   ",
                "SALTO", "n", "mean_ms", "max_ms"));
        for (String lab : EDGE_LABEL) {
            sb.append(lab).append(' ');
        }
        sb.append("(%)").append(String.format(Locale.ROOT, "%n"));
        List<Integer> ords = new ArrayList<>(hops.keySet());
        ords.sort(Integer::compareTo);
        long sumTotal = 0L;
        for (int ord : ords) {
            Hop h = hops.get(ord);
            long c = h.count.sum();
            if (c == 0L) {
                continue;
            }
            long tot = h.total.sum();
            sumTotal += tot;
            String prevName = names.get(ord - 1) == null ? "?" : names.get(ord - 1);
            String curName = names.get(ord) == null ? "?" : names.get(ord);
            sb.append(String.format(Locale.ROOT, "  %-10s -> %-12s %7d %10.1f %10.1f   ",
                    prevName, curName, c, (tot / (double) c) / 1e6, h.max.get() / 1e6));
            for (int i = 0; i < h.buckets.length; i++) {
                sb.append((100L * h.buckets[i].sum()) / c).append(' ');
            }
            sb.append(String.format(Locale.ROOT, "%n"));
        }
        if (chunks > 0) {
            sb.append(String.format(Locale.ROOT,
                    "  GAP-SUM por chunk = %.1f ms (media de los gaps registrados; "
                            + "re-ejecuciones y huecos sin ancla no cuentan)%n",
                    (sumTotal / (double) chunks) / 1e6));
        }
        // E2: descomposicion del gap en las dos colas de vanilla + deps.
        java.util.TreeSet<Integer> subOrds = new java.util.TreeSet<>();
        for (String k : subHops.keySet()) {
            subOrds.add(Integer.parseInt(k.substring(2)));
        }
        if (!subOrds.isEmpty()) {
            sb.append(String.format(Locale.ROOT,
                    "  DESCOMPOSICION (D: fin fase N -> tarea lista = deps | "
                            + "Q: lista -> servido = cola mailbox | "
                            + "I: servido -> apply = inline):%n"));
            sb.append(String.format(Locale.ROOT, "  %-26s %10s %10s %8s %8s%n",
                    "SALTO", "D mean_ms", "Q mean_ms", "I mean", "n"));
            for (int ord : subOrds) {
                String prevName = names.get(ord - 1) == null ? "?" : names.get(ord - 1);
                String curName = names.get(ord) == null ? "?" : names.get(ord);
                Hop d = subHops.get("D:" + ord);
                Hop q = subHops.get("Q:" + ord);
                Hop i = subHops.get("I:" + ord);
                long n = d != null ? d.count.sum() : 0L;
                if (n == 0L) {
                    continue;
                }
                sb.append(String.format(Locale.ROOT, "  %-10s -> %-12s %10.1f %10.1f %7.2f %8d%n",
                        prevName, curName,
                        (d.total.sum() / (double) n) / 1e6,
                        (q != null ? q.total.sum() : 0L) / (double) n / 1e6,
                        (i != null ? i.total.sum() : 0L) / (double) n / 1e6,
                        n));
            }
            sb.append(String.format(Locale.ROOT,
                    "  atribucion: otros=%d (offload/sin tarea) foreign=%d (tarea de otro chunk)%n",
                    attribOther.sum(), attribForeign.sum()));
        }
        return sb.toString();
    }
}
