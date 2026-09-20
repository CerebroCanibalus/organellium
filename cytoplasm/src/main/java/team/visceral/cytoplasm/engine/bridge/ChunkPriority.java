// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

/**
 * FASE 2.1 — priority bucket for chunk scheduling, Cytoplasm-typed.
 *
 * <p>Vanilla MC assigns each chunk a priority based on distance to the
 * nearest player. C2ME's {@code SchedulingManager} replaces this with a
 * player-region-weighted scheme. For FASE 2.1 (observation-only), we map
 * vanilla's numeric priority into a small enum so implementations can switch
 * on it without leaking MC numeric types into the Cytoplasm API.</p>
 *
 * <p>Order in the enum matters: {@link #LOW} &lt; {@link #NORMAL} &lt; {@link #HIGH}
 * &lt; {@link #URGENT} — implementations may rely on {@link #ordinal()} for
 * ordering comparisons.</p>
 *
 * <p>Future FASE 2.2+ may introduce per-player priority classes (each player
 * has their own URGENT bucket based on view distance); for now, a single
 * ordinal captures vanilla's coarse priority.</p>
 */
public enum ChunkPriority {
    /** Background work — chunks far from any player. May be deferred indefinitely. */
    LOW,
    /** Default priority — chunks within the player's view distance but not currently visible. */
    NORMAL,
    /** High priority — chunks in the player's render distance. */
    HIGH,
    /** URGENT — chunks the player is about to step into (teleport, sprint, etc). */
    URGENT
}
