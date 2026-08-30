// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

import team.visceral.cytoplasm.scheduler.gpu.GpuCapability;

/**
 * FASE 1.D — concrete {@link GpuCapability} for the Organellium GPU stack.
 *
 * <p>Detection is split into two stages:</p>
 * <ol>
 *   <li><b>Kill switch</b> ({@link OrganelliumGpuConfig}): if the operator
 *       passed {@code -Dorganellium.gpu=off}, GPU is unavailable immediately.</li>
 *   <li><b>Self-test gate</b>: {@link OrganelliumGpuSelfTest_G3c#markPassed()}
 *       is called when the GPU kernel smoke test finishes successfully. Until
 *       then, the capability reports "false" so we never dispatch to a kernel
 *       that we have not proven to load.</li>
 * </ol>
 *
 * <p>Use {@link #init()} at mod startup and {@link #markSelfTestPassed()}
 * from the GPU self-test command. Tests can call {@link #reset()} to
 * re-arm the capability without restarting.</p>
 */
public final class OrganelliumGpuCapability implements GpuCapability {

    private static volatile boolean cached;
    private static volatile boolean initialised;
    private static volatile boolean selfTestPassed;

    private OrganelliumGpuCapability() {
    }

    /** Singleton instance — there is no per-instance state. */
    public static final OrganelliumGpuCapability INSTANCE = new OrganelliumGpuCapability();

    /**
     * Initialises the cached capability. Called from mod constructor.
     * Safe to call multiple times.
     */
    public static void init() {
        if (initialised) {
            return;
        }
        recompute();
        initialised = true;
    }

    /** Called by {@link OrganelliumGpuSelfTest_G3c} when the smoke test passes. */
    public static void markSelfTestPassed() {
        selfTestPassed = true;
        recompute();
    }

    /** Force re-detection on next query. */
    public static void reset() {
        initialised = false;
        cached = false;
        // NOTE: selfTestPassed is sticky — only reset by JVM restart or
        // explicit {@link #resetSelfTestPassed()}.
    }

    /** Clears the self-test gate. Tests only. */
    public static void resetSelfTestPassed() {
        selfTestPassed = false;
        cached = false;
    }

    private static void recompute() {
        OrganelliumGpuConfig.Mode mode = OrganelliumGpuConfig.mode();
        if (mode == OrganelliumGpuConfig.Mode.OFF) {
            cached = false;
            return;
        }
        // For AUTO mode, we need both: config enabled AND self-test passed.
        // For ON mode (forced), we skip the self-test gate and trust the
        // operator's judgement (matches C2ME's behaviour).
        if (mode == OrganelliumGpuConfig.Mode.ON) {
            cached = true;
            return;
        }
        cached = selfTestPassed;
    }

    @Override
    public boolean isGpuAvailable() {
        if (!initialised) {
            init();
        }
        return cached;
    }
}