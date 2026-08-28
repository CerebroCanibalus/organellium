// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.scheduler;

/**
 * Unique key of a chunk-phase task in the scheduler DAG.
 *
 * <p>Value-based equality (record): {@code TaskGraph} stores nodes in a
 * {@code HashMap}, so a key rebuilt with equal fields finds the same node.</p>
 */
public record ChunkTaskKey(ChunkPosition position, String phase) {
    public static ChunkTaskKey of(ChunkPosition pos, String phase) {
        return new ChunkTaskKey(pos, phase);
    }
}
