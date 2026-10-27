// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.observer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * FASE 1.F.5 — observation-only registry for vanilla worldgen phases.
 *
 * <p>Single-instance global registry (singleton). The integration glue in
 * {@code organellium-neoforge} calls {@link #recordNanos} from
 * {@code ChunkStepMixin}'s {@code @At("RETURN")} injection point, passing
 * the elapsed nanos of the synchronous phase dispatch. This observer
 * does NOT execute any phase itself — vanilla continues to be the single
 * source of truth for chunk generation.</p>
 *
 * <p><b>Zero overhead when disabled</b>: {@link #recordNanos} returns
 * immediately if {@link #isEnabled()} is false. There is no allocation,
 * no map lookup, no synchronization in the disabled path — just a single
 * volatile-read.</p>
 *
 * <p><b>Zero MC dependency</b>: lives in Cytoplasm (java-library) so the
 * same observer can be reused by mods, server tools, or future GPU paths.
 * Phases are auto-registered on first observation, so no boilerplate is
 * needed by the integration glue.</p>
 *
 * <p><b>Thread-safety</b>: uses {@link ConcurrentHashMap} for the registry
 * and {@link PhaseStats} synchronises on its own internal lock (which is
 * a {@link team.visceral.cytoplasm.telemetry.LatencyTracker}). Multiple
 * worldgen workers can record samples concurrently without contention
 * beyond the per-phase lock.</p>
 */
public final class VanillaPhaseObserver {

    private static final VanillaPhaseObserver INSTANCE = new VanillaPhaseObserver();

    private final ConcurrentMap<String, PhaseStats> phases = new ConcurrentHashMap<>();
    private volatile boolean enabled = false;

    private VanillaPhaseObserver() {
    }

    public static VanillaPhaseObserver getInstance() {
        return INSTANCE;
    }

    /** Enables observation. Idempotent. */
    public void enable() {
        this.enabled = true;
    }

    /** Disables observation. Idempotent. Future {@link #recordNanos} are no-ops. */
    public void disable() {
        this.enabled = false;
    }

    /** Whether observation is currently enabled. */
    public boolean isEnabled() {
        return this.enabled;
    }

    /**
     * Records one observation of {@code phaseName} lasting {@code nanos}
     * nanoseconds. Negative or zero values are ignored. Returns immediately
     * if observation is disabled.
     *
     * @param phaseName canonical phase name (caller responsibility to
     *                  canonicalise, e.g. upper-case).
     * @param nanos    elapsed nanos (must be {@code > 0}).
     */
    public void recordNanos(String phaseName, long nanos) {
        if (!this.enabled || phaseName == null || phaseName.isEmpty() || nanos <= 0L) {
            return;
        }
        PhaseStats stats = this.phases.computeIfAbsent(phaseName, PhaseStats::new);
        stats.recordNanos(nanos);
    }

    /**
     * Returns the {@link PhaseStats} for {@code phaseName}. If the phase has
     * been observed (i.e. registered via {@link #recordNanos}), the
     * <i>live</i> stats holder is returned so callers can read
     * up-to-the-moment counts and percentiles. If the phase has NOT been
     * observed, a fresh empty holder is returned — <b>but not registered</b>,
     * so the registry stays clean. This means an "unobserved" stats holder is
     * a transient snapshot, not a live registration.
     *
     * <p>Never returns null.</p>
     */
    public PhaseStats statsFor(String phaseName) {
        if (phaseName == null || phaseName.isEmpty()) {
            return new PhaseStats("UNKNOWN");
        }
        PhaseStats live = this.phases.get(phaseName);
        if (live != null) {
            return live;
        }
        // Not observed yet — return a transient (unregistered) holder.
        return new PhaseStats(phaseName);
    }

    /**
     * Immutable snapshot of all observed phases. Order is by name (lexicographic)
     * for stable output regardless of registration order.
     */
    public List<PhaseStats> allStats() {
        List<String> names = new ArrayList<>(this.phases.keySet());
        Collections.sort(names);
        List<PhaseStats> result = new ArrayList<>(names.size());
        for (String name : names) {
            result.add(this.phases.get(name));
        }
        return result;
    }

    /** Number of distinct phases observed so far. */
    public int phaseCount() {
        return this.phases.size();
    }

    /**
     * Resets all per-phase samples AND clears the phase registry. Used by
     * the harness for fresh per-flight runs. After {@code reset()}, the
     * observer behaves as if it had just been constructed — no phases,
     * zero samples.
     */
    public void reset() {
        for (PhaseStats stats : this.phases.values()) {
            stats.reset();
        }
        this.phases.clear();
    }

    /**
     * Compact multi-line report: one {@code phase=… p50=… p95=… p99=… mean=… n=…}
     * line per phase, sorted by name. Returns {@code "(observer disabled)"}
     * when disabled, {@code "(no phases observed)"} when enabled but empty.
     */
    public String report() {
        if (!this.enabled) {
            return "(observer disabled)";
        }
        List<PhaseStats> all = allStats();
        if (all.isEmpty()) {
            return "(no phases observed)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("VanillaPhaseObserver[");
        sb.append(all.size()).append(" phases]:");
        for (PhaseStats stats : all) {
            sb.append(String.format(Locale.ROOT, "%n  %s", stats.format()));
        }
        return sb.toString();
    }
}
