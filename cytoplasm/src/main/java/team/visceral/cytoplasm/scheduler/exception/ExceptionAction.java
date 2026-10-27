// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.exception;

/**
 * Policy for handling exceptions raised by an {@code AsyncStatus.upgrade}
 * or {@code AsyncStatus.downgrade} operation in the FASE 1.C scheduler.
 *
 * <p>Inspired by FlowSched's {@code ExceptionHandlingAction} but simplified
 * to three cases — we don't need complex combinations when every status
 * operation runs in a single {@link java.util.concurrent.CompletableFuture}
 * chain that already provides its own error propagation.</p>
 */
public enum ExceptionAction {

    /**
     * Log the failure and let the scheduler continue with the next item.
     * The holder stays at its current status (the upgrade is rolled back).
     */
    PROCEED,

    /**
     * Mark the holder as permanently broken (no further upgrades will be
     * attempted). The scheduler will skip it forever. Use for unrecoverable
     * failures (corrupt chunk state, missing dependency that will never
     * resolve).
     */
    MARK_BROKEN,

    /**
     * Retry the failed operation after a short backoff. Maximum retry count
     * is bounded by the scheduler's per-holder retry budget.
     */
    RETRY
}