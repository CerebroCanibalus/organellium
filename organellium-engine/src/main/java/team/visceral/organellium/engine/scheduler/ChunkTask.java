// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.scheduler;

/**
 * A single schedulable unit: one chunk column at one worldgen phase.
 *
 * <p>{@code priority} is distance-based (lower = closer to the player = should run
 * first). The worker pool drains {@code readyTasks()} in priority order with
 * anti-starvation for far chunks (ENGINE.md 3.1).</p>
 */
public record ChunkTask(ChunkPosition position, String phase, int priority) {
}
