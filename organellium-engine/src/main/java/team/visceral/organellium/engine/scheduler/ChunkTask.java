package team.visceral.organellium.engine.scheduler;

/**
 * A single schedulable unit: one chunk column at one worldgen phase.
 *
 * <p>{@code priority} is distance-based (lower = closer to the player = should run
 * first). The worker pool drains {@code readyTasks()} in priority order with
 * anti-starvation for far chunks (ENGINE.md 3.1).</p>
 */
// [DELTA] — Organellium Engine (F8): tarea de worldgen.
public record ChunkTask(ChunkPosition position, String phase, int priority) {
}
