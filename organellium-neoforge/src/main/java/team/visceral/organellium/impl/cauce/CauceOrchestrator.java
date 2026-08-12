package team.visceral.organellium.impl.cauce;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.cauce.scheduler.CauceScheduler;

// [DELTA] — Módulo Cauce: orquestador singleton del scheduler asíncrono de chunks.
// Punto de entrada único de Cauce: inicializa el scheduler, aplica compat checks y
// expone los toggles de runtime (/organellium module cauce).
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
        // Punto de entrada: NO inicializa si el módulo está desactivado o si los
        // compat checks fallan (CauceCompatibilityManager). Double-checked locking
        // con volatile INSTANCE + LOCK para arrancar el scheduler una sola vez.
        if (!CauceConfig.enabled()) {
            return null;
        }

        if (INSTANCE != null) {
            return INSTANCE;
        }

        var compatibility = team.visceral.organellium.impl.compat.OrganelliumCompat.manager();
        if (!compatibility.isModuleCompatible("cauce")) {
            CauceConfig.setRuntimeDisabled(true);
            Organellium.logger().warn("Cauce Chunk Renderer will remain disabled due to incompatible mods. " +
                    "Run /organellium compat for details. Override with -Dorganellium.compat.force=true.");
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
