package team.visceral.organellium.impl.server;

/**
 * Worldgen core configuration (plan v3 "Organellium Core").
 *
 * <p>Sigue el patrón de {@code CauceConfig}: system properties con override en
 * caliente (compatibility manager). Tras el W0 solo sobrevive el patrón de
 * runtime-disable del compatibility manager; los flags del fill propio
 * ({@code fill}, {@code noiseParallel}, {@code parallel}, {@code parallelPhases})
 * murieron con el port funcional de F8.</p>
 *
 * <p>El módulo threading (W2) añadirá aquí sus propios flags cuando llegue.</p>
 */
// [DELTA] — plan v3: configuración mínima del núcleo worldgen.
public final class EngineConfig {

    private static final boolean FORCE = Boolean.getBoolean("organellium.engine.force");

    private static volatile boolean runtimeDisabled = false;

    private EngineConfig() {
    }

    /** Runtime disable from the compatibility manager (overridable with force). */
    public static boolean enabled() {
        return FORCE || !runtimeDisabled;
    }

    public static void setRuntimeDisabled(boolean disabled) {
        EngineConfig.runtimeDisabled = disabled;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    /** Human-readable status (for /organellium engine status). */
    public static String report() {
        return "force=" + FORCE
                + " | runtimeDisabled=" + runtimeDisabled;
    }
}
