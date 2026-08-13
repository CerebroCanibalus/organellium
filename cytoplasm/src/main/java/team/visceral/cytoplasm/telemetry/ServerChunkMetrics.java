package team.visceral.cytoplasm.telemetry;

import java.util.Locale;

/**
 * Per-phase worldgen telemetry: how long a chunk spends in each chunk status phase
 * (EMPTY → STRUCTURE_STARTS → STRUCTURE_REFERENCES → BIOMES → NOISE → SURFACE →
 * CARVERS → FEATURES → INITIALIZE_LIGHT → LIGHT → SPAWN → FULL).
 *
 * <p>This is the server-side counterpart of the client {@code ChunkLifecycleMetrics}.
 * The Engine (F8) and any worldgen harness feed phase names and durations into
 * {@link #recordPhase(String, long)}; the report shows where worldgen time actually goes.</p>
 *
 * <p>Pure logic — phase names are opaque strings, so the library is not coupled to
 * Minecraft's {@code ChunkStatus} enum.</p>
 */
// [DELTA] — Cytoplasm: harness server (telemetría por-fase worldgen).
public class ServerChunkMetrics {
    private final LatencyTracker[] phaseTrackers;
    private final String[] phaseNames;

    private long phaseStartNanos;
    private String currentPhase;

    /** Per-thread phase state — worldgen workers run in parallel (see beginPhase). */
    private static final class PhaseState {
        String currentPhase;
        long phaseStartNanos;
    }

    private final ThreadLocal<PhaseState> currentPhaseState =
            ThreadLocal.withInitial(PhaseState::new);

    public ServerChunkMetrics(String... phaseNames) {
        this.phaseNames = phaseNames.clone();
        this.phaseTrackers = new LatencyTracker[phaseNames.length];
        for (int i = 0; i < phaseNames.length; i++) {
            this.phaseTrackers[i] = new LatencyTracker();
        }
    }

    /** Marks the start of a phase for the currently-tracked chunk. */
    public void beginPhase(String phaseName) {
        // Worldgen runs on multiple worker threads in parallel; each thread tracks
        // its own current phase via ThreadLocal so parallel chunks do not corrupt
        // each other's measurements.
        PhaseState state = currentPhaseState.get();
        if (state.currentPhase != null) {
            // Defensive: a chunk should not jump phases without an end.
            endPhase();
        }
        state.currentPhase = phaseName;
        state.phaseStartNanos = System.nanoTime();
    }

    /** Marks the end of the current phase, recording the duration in its tracker. */
    public void endPhase() {
        PhaseState state = currentPhaseState.get();
        if (state.currentPhase == null) {
            return;
        }
        long now = System.nanoTime();
        int idx = indexOf(state.currentPhase);
        if (idx >= 0) {
            phaseTrackers[idx].addNanos(state.phaseStartNanos, now);
        }
        state.currentPhase = null;
    }

    /** Records an externally-measured phase duration (nanoseconds). */
    public void recordPhase(String phaseName, long durationNanos) {
        int idx = indexOf(phaseName);
        if (idx >= 0) {
            phaseTrackers[idx].addSampleNanos(durationNanos);
        }
    }

    /** Overall latency from first phase begin to last phase end for a chunk, via explicit markers. */
    private final LatencyTracker chunkTotal = new LatencyTracker();

    public void recordChunkTotal(long durationNanos) {
        chunkTotal.addSampleNanos(durationNanos);
    }

    public double chunkTotalP50Ms() {
        return chunkTotal.p50Ms();
    }

    /** Percentage of total worldgen time spent in each phase (based on average ms). */
    public String phaseBreakdown() {
        double totalAvg = 0.0;
        for (LatencyTracker tracker : phaseTrackers) {
            totalAvg += tracker.p50Ms();
        }
        // Si no hay chunkTotal explícito (recordChunkTotal), usamos la suma de fases
        // como proxy del total — evita reportar "chunk total p50=0.00ms" cuando sí
        // hay datos de fases (caso del harness server).
        double displayedTotal = chunkTotal.isEmpty() ? totalAvg : chunkTotal.p50Ms();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "chunk total p50=%.2fms | phases:", displayedTotal));
        if (totalAvg <= 0.0) {
            sb.append(" no samples");
            return sb.toString();
        }
        for (int i = 0; i < phaseNames.length; i++) {
            double p50 = phaseTrackers[i].p50Ms();
            if (p50 <= 0.0) {
                continue;
            }
            double pct = (p50 / totalAvg) * 100.0;
            sb.append(String.format(Locale.ROOT, " %s=%.2fms(%.1f%%)", phaseNames[i], p50, pct));
        }
        return sb.toString();
    }

    public void clear() {
        for (LatencyTracker tracker : phaseTrackers) {
            tracker.clear();
        }
        chunkTotal.clear();
        currentPhaseState.remove();
    }

    private int indexOf(String phaseName) {
        for (int i = 0; i < phaseNames.length; i++) {
            if (phaseNames[i].equals(phaseName)) {
                return i;
            }
        }
        return -1;
    }

    /** Convenience: the 12 ChunkStatus phases of 1.21.1 (verified 2026-08-12). */
    public static String[] vanillaChunkStatusPhases() {
        return new String[] {
                "EMPTY", "STRUCTURE_STARTS", "STRUCTURE_REFERENCES", "BIOMES",
                "NOISE", "SURFACE", "CARVERS", "FEATURES",
                "INITIALIZE_LIGHT", "LIGHT", "SPAWN", "FULL"
        };
    }
}
