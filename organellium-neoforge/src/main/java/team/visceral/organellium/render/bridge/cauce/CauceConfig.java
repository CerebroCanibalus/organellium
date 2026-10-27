// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce;

import team.visceral.organellium.render.bridge.cauce.scheduler.CauceLane;
// Lee system properties (-Dorganellium.cauce.*) y soporta override en caliente.
public final class CauceConfig {
    private static final boolean ENABLED = Boolean.getBoolean("organellium.cauce.enabled");
    private static final boolean FORCE = Boolean.getBoolean("organellium.cauce.force");
    private static final boolean USE_SNAPSHOTS = Boolean.getBoolean("organellium.cauce.use_snapshots");
    private static final double CPU_TARGET = Double.parseDouble(System.getProperty("organellium.cauce.cpuTarget", "0.75"));
    private static final int HEAP_PRESSURE_TARGET = Integer.parseInt(System.getProperty("organellium.cauce.heapPressureTarget", "85"));
    private static final int MAX_PREFETCH_DISTANCE = Integer.parseInt(System.getProperty("organellium.cauce.maxPrefetchDistance", "4"));

    private static volatile boolean runtimeDisabled = false;

    private CauceConfig() {
    }

    /**
     * Returns {@code true} if Cauce is enabled by system property and has not been
     * disabled at runtime (e.g. by the compatibility manager).
     */
    public static boolean enabled() {
        if (FORCE) {
            return ENABLED;
        }

        return ENABLED && !runtimeDisabled;
    }

    /**
     * Disables Cauce at runtime. Used by the compatibility manager when blocking
     * mod conflicts are detected. Can be overridden with {@code -Dorganellium.cauce.force=true}.
     */
    public static void setRuntimeDisabled(boolean disabled) {
        CauceConfig.runtimeDisabled = disabled;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    public static boolean useSnapshots() {
        return USE_SNAPSHOTS;
    }

    public static double cpuTarget() {
        return CPU_TARGET;
    }

    public static int heapPressureTarget() {
        return HEAP_PRESSURE_TARGET;
    }

    public static int maxPrefetchDistance() {
        return MAX_PREFETCH_DISTANCE;
    }

    public static int workersFor(CauceLane lane) {
        String property = System.getProperty("organellium.cauce.lane." + lane.name() + ".workers");

        if (property != null) {
            return Math.max(1, Integer.parseInt(property));
        }

        int processors = Runtime.getRuntime().availableProcessors();

        return switch (lane) {
            case PREPARE -> Math.max(2, processors / 4);
            case BUILD -> Math.max(2, processors);
            case SORT -> Math.max(1, processors / 2);
            case UPLOAD, SERIAL, COMMIT -> 1;
        };
    }

    public static int capacityFor(CauceLane lane) {
        String property = System.getProperty("organellium.cauce.lane." + lane.name() + ".capacity");

        if (property != null) {
            return Math.max(1, Integer.parseInt(property));
        }

        // 2026-08-27 W7 VEREDICTO: BUILD 512→2048 para absorber ráfagas de chunks.
        // Root cause: con threading OFF default, vanilla sigue generando chunks en
        // ráfagas radiales (~1315 chunks/seg durante flight), BUILD lane saturaba y
        // rechazaba trabajo → ready→sched p99=16s. 2048 da 4× margen.
        return switch (lane) {
            case PREPARE -> 128;
            case BUILD -> 2048;
            case SORT -> 256;
            case UPLOAD -> 128;
            case SERIAL -> 64;
            case COMMIT -> 64;
        };
    }
}
