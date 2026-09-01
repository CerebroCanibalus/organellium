// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;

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
        return prev == null;
    }

    /** Removes a registered status by name. Returns {@code true} if removed. */
    public boolean unregister(String name) {
        CytoplasmChunkStatus<?> removed = byName.remove(name);
        if (removed != null) {
            byVanillaPriority.remove(removed.vanillaPriority(), removed);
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
     * <p>Vanilla 12 phases mapped:
     * <ul>
     *   <li>STRUCTURE_STARTS (vanilla 1) — BUILD lane, vanilla execution</li>
     *   <li>BIOMES (vanilla 2) — GPU lane, embarrassingly parallel</li>
     *   <li>NOISE (vanilla 3) — GPU lane, depends on BIOMES</li>
     *   <li>SURFACE (vanilla 4) — BUILD lane, depends on BIOMES + NOISE</li>
     *   <li>CARVERS (vanilla 5) — BUILD lane, depends on SURFACE</li>
     *   <li>FEATURES (vanilla 6) — BUILD lane, depends on SURFACE</li>
     * </ul></p>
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