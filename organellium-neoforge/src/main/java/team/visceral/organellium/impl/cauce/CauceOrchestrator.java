package team.visceral.organellium.impl.cauce;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.cauce.compat.CauceCompatibilityManager;
import team.visceral.organellium.impl.cauce.scheduler.CauceScheduler;

public final class CauceOrchestrator {
    private static volatile CauceOrchestrator INSTANCE;
    private static final Object LOCK = new Object();

    private final CauceScheduler scheduler;

    private CauceOrchestrator() {
        this.scheduler = new CauceScheduler();
        this.scheduler.start();
    }

    public static CauceOrchestrator getInstance() {
        return INSTANCE;
    }

    public static CauceOrchestrator initialize() {
        if (!CauceConfig.enabled()) {
            return null;
        }

        if (INSTANCE != null) {
            return INSTANCE;
        }

        var compatibility = new CauceCompatibilityManager();
        compatibility.logIssues();

        if (!compatibility.isCompatible()) {
            CauceConfig.setRuntimeDisabled(true);
            Organellium.logger().warn("Cauce Chunk Renderer will remain disabled due to incompatible mods.");
            return null;
        }

        synchronized (LOCK) {
            if (INSTANCE != null) {
                return INSTANCE;
            }

            INSTANCE = new CauceOrchestrator();
            Organellium.logger().info("Cauce Chunk Renderer initialized");

            return INSTANCE;
        }
    }

    public static void shutdown() {
        CauceOrchestrator instance = INSTANCE;

        if (instance == null) {
            return;
        }

        synchronized (LOCK) {
            instance = INSTANCE;

            if (instance == null) {
                return;
            }

            instance.scheduler.shutdown();
            INSTANCE = null;
            Organellium.logger().info("Cauce Chunk Renderer shut down");
        }
    }

    public CauceScheduler scheduler() {
        return this.scheduler;
    }
}
