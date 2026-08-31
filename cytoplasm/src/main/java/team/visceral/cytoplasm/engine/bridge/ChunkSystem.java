// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import java.util.List;
import java.util.Set;

/**
 * FASE 2.1 — Cytoplasm's bridge interface to vanilla execution.
 *
 * <p>This is the {@code TheChunkSystem} equivalent in C2ME-fabric (see
 * {@code c2me-rewrites-chunk-system/common/TheChunkSystem.java}). C2ME's
 * implementation is invasive: it REPLACES {@code ThreadedAnvilChunkStorage}'s
 * scheduling with a Cytoplasm-style AsyncStatus state machine. We deliberately
 * take a less invasive path:</p>
 *
 * <ul>
 *   <li><b>Cytoplasm DECIDES the order</b> of chunk scheduling (via
 *       {@link #orderChunks}).</li>
 *   <li><b>Vanilla EXECUTES</b> the actual chunk generation (zero bit-exact
 *       risk: vanilla is the single source of truth for chunk contents).</li>
 *   <li><b>Observation hooks</b> ({@link #onBeforeSchedule}, {@link #onChunkComplete})
 *       record metrics that FASE 2.2+ can use to validate the ordering decision
 *       against actual vanilla execution time.</li>
 * </ul>
 *
 * <p>This is the {@code observation-only} mode (same pattern as
 * {@code VanillaPhaseObserver} in FASE 1.F.5): we measure what Cytoplasm
 * would do, but vanilla remains in charge. FASE 2.2+ replaces observation
 * with active reordering via the same {@link #orderChunks} hook.</p>
 *
 * <p><b>Multiplayer-first design</b>: the interface is generic over the key
 * type {@code <K>} so it works for chunk positions, entity IDs, light
 * updates, or any other discrete unit of work a server coordinates. Multiple
 * implementations can coexist (e.g. one per sub-system: chunks, lights, ticks)
 * without interfering.</p>
 *
 * <p><b>Pure logic, zero Minecraft dependency</b>: lives in Cytoplasm so the
 * bridge can be tested with JUnit without booting a Minecraft client/server.
 * The vanilla-side adapter is in {@code organellium-neoforge}'s
 * {@code impl/server/} package.</p>
 */
public interface ChunkSystem<K> {

    /**
     * Returns the chunks (or other keyed units of work) ordered for the next
     * scheduling batch. The order returned by Cytoplasm is the ORDER in which
     * the host (vanilla for FASE 2.1) should execute them; the first element
     * is the highest priority.
     *
     * <p>Default implementation returns the candidates in their iteration
     * order (no-op). Implementations may reorder by region, by player position,
     * by phase-dependency depth, or by any other heuristic. The method is
     * invoked by the vanilla adapter AFTER vanilla has decided which chunks
     * need to be scheduled; the result is recorded for telemetry and
     * (FASE 2.2+) used to actively reorder vanilla execution.</p>
     *
     * <p>{@code maxBatch} is a soft cap on the returned list size (an
     * implementation may return fewer if the input set is empty or if its
     * heuristic prefers a smaller batch). Returning {@code maxBatch} chunks
     * when {@code candidates.size() > maxBatch} selects the highest-priority
     * subset.</p>
     *
     * @param candidates the set of chunk keys vanilla intends to schedule
     * @param priority   the priority bucket vanilla has assigned
     * @param maxBatch   maximum number of chunks to return (soft cap)
     * @return ordered list, possibly empty; never {@code null}
     */
    List<K> orderChunks(Set<? extends K> candidates, ChunkPriority priority, int maxBatch);

    /**
     * Hook called BEFORE vanilla schedules a chunk. Used to record telemetry
     * and to potentially inject side-effects (FASE 2.2+). Default: no-op.
     *
     * @param key       the chunk key vanilla is about to schedule
     * @param priority  the priority bucket
     * @param timestamp nanos captured at the call site
     */
    default void onBeforeSchedule(K key, ChunkPriority priority, long timestamp) {
        // no-op by default
    }

    /**
     * Hook called AFTER vanilla completes a chunk's generation. Records
     * elapsed time so Cytoplasm can correlate its ordering decisions with
     * actual vanilla execution. Default: no-op.
     *
     * @param key            the chunk key vanilla just finished
     * @param priority       the priority bucket
     * @param elapsedNanos   wall-clock time the chunk generation took
     * @param succeeded      {@code true} if vanilla succeeded; {@code false} on exception
     */
    default void onChunkComplete(K key, ChunkPriority priority, long elapsedNanos, boolean succeeded) {
        // no-op by default
    }

    /**
     * Returns {@code true} when this system is actively driving scheduling
     * (FASE 2.2+). When {@code false}, vanilla is fully in charge (FASE 2.1
     * observation-only mode).
     */
    default boolean isActive() {
        return false;
    }

    /**
     * Human-readable single-line status, surfaced by
     * {@code /organellium engine status}.
     */
    default String status() {
        return "ChunkSystem[active=" + isActive() + "]";
    }
}
