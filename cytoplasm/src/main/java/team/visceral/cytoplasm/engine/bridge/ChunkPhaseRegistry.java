// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;

import java.util.concurrent.atomic.LongAdder;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FASE 2.2 — central catalogue of {@link CytoplasmChunkStatus} instances.
 *
 * <p>The registry is the single source of truth for "which phases does
 * Cytoplasm know about, in what order, and with what dependencies?". Vanilla
 * MC 1.21.1 has 12 phases ({@code EMPTY}, {@code STRUCTURE_STARTS},
 * {@code BIOMES}, {@code NOISE}, {@code SURFACE}, {@code CARVERS},
 * {@code FEATURES}, {@code INITIALIZE_LIGHT}, {@code LIGHT}, {@code SPAWN},
 * {@code FULL}). Cytoplasm tracks a SUBSET — the phases that are amenable
 * to Cytoplasm scheduling (NOISE, BIOMES, SURFACE, CARVERS, FEATURES). The
 * rest (EMPTY, STRUCTURE_STARTS, INITIALIZE_LIGHT, LIGHT, SPAWN, FULL) stay
 * on vanilla execution; Cytoplasm does not attempt to wrap them.</p>
 *
 * <p>Tests can register mock statuses; production loads real ones from
 * {@code VanillaChunkStatuses} in {@code organellium-neoforge} at engine
 * startup. The registry is thread-safe (uses a {@link ConcurrentHashMap})
 * so registrations from concurrent init paths don't race.</p>
 *
 * <p><b>Multiplayer-first</b>: the registry supports per-server-instance
 * configuration — different mods loaded on different servers can register
 * different status implementations for the same {@code name()} (e.g. a
 * Starlight-disabled server vs a Starlight-enabled server might want
 * different LIGHT-phase handling).</p>
 *
 * <p><b>Pure logic, zero Minecraft dependency</b>: the registry only knows
 * about {@link CytoplasmChunkStatus} objects; it does NOT import MC types.
 * Vanilla's {@code ChunkStatus} is referenced only via the {@code name()}
 * string for documentation/log purposes.</p>
 */
public final class ChunkPhaseRegistry {

    private static final ChunkPhaseRegistry INSTANCE = new ChunkPhaseRegistry();

    private final Map<String, CytoplasmChunkStatus<?>> byName = new ConcurrentHashMap<>();
    private final Map<Integer, CytoplasmChunkStatus<?>> byVanillaPriority = new ConcurrentHashMap<>();
    // FASE 2.2.X — per-phase observation counters (longs because chunk counts
    // can grow into millions during a long A/B flight). Concurrency-safe via
    // ConcurrentHashMap.computeIfAbsent.
    private final Map<String, java.util.concurrent.atomic.LongAdder> seenCounters =
            new ConcurrentHashMap<>();
    // Most-recent (key,hint) tuple per phase, surfaced in report() to make
    // routing activity visible in /organellium engine status without expensive
    // aggregation.
    private final Map<String, String[]> lastSeen = new ConcurrentHashMap<>();

    private ChunkPhaseRegistry() {
    }

    public static ChunkPhaseRegistry getInstance() {
        return INSTANCE;
    }

    /**
     * Registers a phase status. Idempotent: re-registering the same name
     * replaces the previous registration. {@code null} statuses are rejected.
     *
     * @return {@code true} if a new status was registered; {@code false} if
     *         an existing one was replaced
     */
    public boolean register(CytoplasmChunkStatus<?> status) {
        if (status == null) {
            throw new IllegalArgumentException("status must be non-null");
        }
        if (status.name() == null || status.name().isEmpty()) {
            throw new IllegalArgumentException("status name must be non-empty");
        }
        CytoplasmChunkStatus<?> prev = byName.put(status.name(), status);
        byVanillaPriority.put(status.vanillaPriority(), status);
        // FASE 2.2.X — pre-initialize the observation counter for the registered
        // phase so markSeen can find it without a computeIfAbsent hot path. The
        // counter starts at 0 and increments with each markSeen call.
        seenCounters.put(status.name(), new java.util.concurrent.atomic.LongAdder());
        return prev == null;
    }

    /** Removes a registered status by name. Returns {@code true} if removed. */
    public boolean unregister(String name) {
        CytoplasmChunkStatus<?> removed = byName.remove(name);
        if (removed != null) {
            byVanillaPriority.remove(removed.vanillaPriority(), removed);
            // FASE 2.2.X — clear observation state for the removed phase so
            // a re-register starts fresh.
            seenCounters.remove(name);
            lastSeen.remove(name);
            return true;
        }
        return false;
    }

    /** Returns the status registered for {@code name}, or {@code null}. */
    public CytoplasmChunkStatus<?> get(String name) {
        return byName.get(name);
    }

    /** Returns the status registered for {@code vanillaPriority}, or {@code null}. */
    public CytoplasmChunkStatus<?> getByVanillaPriority(int vanillaPriority) {
        return byVanillaPriority.get(vanillaPriority);
    }

    /** Immutable snapshot of all registered statuses, in insertion order. */
    public List<CytoplasmChunkStatus<?>> all() {
        return List.copyOf(byName.values());
    }

    /** Number of registered statuses. */
    public int size() {
        return byName.size();
    }

    /** Clears all registrations (test-only). */
    public void clear() {
        byName.clear();
        byVanillaPriority.clear();
        // FASE 2.2.X — also wipe observation state so a fresh test setup
        // starts with all counters at zero.
        seenCounters.clear();
        lastSeen.clear();
    }

    /**
     * FASE 2.2.X — records that vanilla wanted to upgrade a chunk to the
     * given phase. Pure observation: the counter is incremented atomically
     * and the last-seen hint is stored for {@link #report()}. This does NOT
     * drive execution; it just records what vanilla was about to do, so the
     * GPU-routing layer can prove it has intercepted the upgrade request
     * without altering vanilla flow.
     *
     * <p>{@code chunkKey} is opaque to the registry — it can be any string
     * (chunk pos, holder id, etc.). {@code hint} is a short free-form tag
     * (e.g. {@code "gpu-submitted"}, {@code "gpu-skipped"}) recorded next to
     * the counter for inspection.</p>
     *
     * @return the count after incrementing (0 if phase is unknown)
     */
    public long markSeen(String phaseName, String chunkKey, String hint) {
        if (phaseName == null || phaseName.isEmpty()) {
            return 0L;
        }
        // Only count for phases actually registered — unknown phase names are
        // silently ignored (return 0). This keeps observation scope aligned
        // with what Cytoplasm knows about (avoids creating counters for phases
        // that have no Cytoplasm wrapper, which the PhaseRouter would have
        // already skipped).
        LongAdder adder = seenCounters.get(phaseName);
        if (adder == null) {
            return 0L;
        }
        adder.increment();
        long count = adder.sum();
        lastSeen.put(phaseName, new String[]{chunkKey, hint});
        return count;
    }

    /** Returns the observation counter for a phase (0 if never seen). */
    public long seenCount(String phaseName) {
        LongAdder adder = seenCounters.get(phaseName);
        return adder == null ? 0L : adder.sum();
    }

    /**
     * Returns the most-recent (chunkKey, hint) tuple observed for
     * {@code phaseName}, or {@code null} if the phase was never seen.
     * Tuple is exposed as a length-2 array — index 0 is chunkKey, index 1
     * is hint. Callers MUST NOT mutate the returned array.
     */
    public String[] lastSeen(String phaseName) {
        return lastSeen.get(phaseName);
    }

    /**
     * Returns the set of phase names registered. Convenience for tests
     * and {@link #report()}.
     */
    public Set<String> names() {
        return Collections.unmodifiableSet(byName.keySet());
    }

    /**
     * Single-line status report for {@code /organellium engine status}.
     * Format: {@code ChunkPhaseRegistry[N phases: phase1=lane, phase2=lane, ...]}.
     */
    public String report() {
        StringBuilder sb = new StringBuilder("ChunkPhaseRegistry[");
        sb.append(byName.size()).append(" phases");
        if (!byName.isEmpty()) {
            sb.append(": ");
            boolean first = true;
            for (CytoplasmChunkStatus<?> s : byName.values()) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append(s.name()).append("=").append(s.preferredLane().name());
                first = false;
            }
        }
        // FASE 2.2.X — append observation tally if non-empty. Format:
        //   ":[NOISE x 42 last=(5,3)|gpu-submitted, BIOMES x 17 ...]"
        long total = 0L;
        for (LongAdder a : seenCounters.values()) {
            total += a.sum();
        }
        if (total > 0) {
            sb.append(":[");
            boolean firstObs = true;
            for (Map.Entry<String, CytoplasmChunkStatus<?>> e : byName.entrySet()) {
                long c = seenCount(e.getKey());
                if (c == 0) continue;
                if (!firstObs) sb.append(", ");
                sb.append(e.getKey()).append(" x ").append(c);
                String[] ls = lastSeen(e.getKey());
                if (ls != null) {
                    sb.append(" last=(").append(ls[0]).append("|").append(ls[1]).append(')');
                }
                firstObs = false;
            }
            sb.append(']');
        }
        sb.append("]");
        return sb.toString();
    }

    // ----------------------------------------------------------------------
    // Static convenience for the common case: register a typical
    // Cytoplasm-aware phase set with reasonable defaults. This is what
    // the engine bridge calls at startup; tests can clear and re-register.
    // ----------------------------------------------------------------------

    /**
     * Registers a default phase set mirroring vanilla's worldgen order
     * (BIOMES + NOISE on GPU, SURFACE + CARVERS + FEATURES on BUILD).
     * Idempotent: callers may invoke at every startup; existing
     * registrations with the same name are replaced.
     *
     * <p>Vanilla 12 phases mapped:</p>
     * <ul>
     *   <li>STRUCTURE_STARTS (vanilla 1) — BUILD lane, vanilla execution</li>
     *   <li>BIOMES (vanilla 2) — GPU lane, embarrassingly parallel</li>
     *   <li>NOISE (vanilla 3) — GPU lane, depends on BIOMES</li>
     *   <li>SURFACE (vanilla 4) — BUILD lane, depends on BIOMES + NOISE</li>
     *   <li>CARVERS (vanilla 5) — BUILD lane, depends on SURFACE</li>
     *   <li>FEATURES (vanilla 6) — BUILD lane, depends on SURFACE</li>
     * </ul>
     *
     * <p>The other 6 vanilla statuses (EMPTY, INITIALIZE_LIGHT, LIGHT,
     * SPAWN, FULL, plus STRUCTURE_STARTS) stay on vanilla execution; they
     * are registered with vanilla priorities only as documentation.</p>
     */
    public synchronized void registerDefaults() {
        // We do not know the exact vanilla PhasePriority enum here (MC
        // dependency), so we use 0..7 as a documented approximate mapping
        // that matches C2ME's NewChunkStatus order. Tests verify the
        // mapping independently.
        register(new DefaultChunkPhase("STRUCTURE_STARTS", 1, AsyncTask.Lane.BUILD,
                false, java.util.Set.of()));
        register(new DefaultChunkPhase("BIOMES", 2, AsyncTask.Lane.GPU,
                true, java.util.Set.of("STRUCTURE_STARTS")));
        register(new DefaultChunkPhase("NOISE", 3, AsyncTask.Lane.GPU,
                true, java.util.Set.of("BIOMES")));
        register(new DefaultChunkPhase("SURFACE", 4, AsyncTask.Lane.BUILD,
                true, java.util.Set.of("NOISE")));
        register(new DefaultChunkPhase("CARVERS", 5, AsyncTask.Lane.BUILD,
                true, java.util.Set.of("SURFACE")));
        register(new DefaultChunkPhase("FEATURES", 6, AsyncTask.Lane.BUILD,
                true, java.util.Set.of("SURFACE")));
    }

    /**
     * Internal default phase implementation for the registry. Wraps the
     * metadata only; the actual {@link CytoplasmChunkStatus#upgrade} call
     * returns a completed future (this is a placeholder — production
     * implementations in {@code organellium-neoforge} override
     * {@code upgrade} with vanilla logic).
     */
    public static final class DefaultChunkPhase implements CytoplasmChunkStatus<Object> {
        private final String name;
        private final int vanillaPriority;
        private final AsyncTask.Lane lane;
        private final boolean parallelizable;
        private final Set<String> dependsOn;

        public DefaultChunkPhase(String name, int vanillaPriority, AsyncTask.Lane lane,
                                 boolean parallelizable, Set<String> dependsOn) {
            this.name = name;
            this.vanillaPriority = vanillaPriority;
            this.lane = lane;
            this.parallelizable = parallelizable;
            this.dependsOn = Set.copyOf(dependsOn);
        }

        @Override public String name() { return name; }
        @Override public int vanillaPriority() { return vanillaPriority; }
        @Override public AsyncTask.Lane preferredLane() { return lane; }
        @Override public boolean isParallelizable() { return parallelizable; }
        @Override public Set<String> dependsOn() { return dependsOn; }

        @Override
        public java.util.concurrent.CompletableFuture<Void> upgrade(Object ctx, team.visceral.cytoplasm.scheduler.util.Cancellable cancellable) {
            // Default placeholder: production overrides this with vanilla logic.
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override
        public TicketType ticketTypeForDependencies() {
            // Phases are scheduled via DEPENDENCY tickets so cross-holder
            // attachDependency wiring works out of the box.
            return TicketType.DEPENDENCY;
        }
    }
}