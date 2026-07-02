package team.visceral.organellium.impl.render.thinl;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Configuration and runtime toggles for the ThinGL state-tracking layer.
 *
 * <p>ThinGL is opt-in ({@code organellium.render.thigl=false} by default). When enabled,
 * the state tracker can eliminate redundant GL state changes. Metrics collection can be
 * toggled at runtime with {@code /organellium thigl metrics on|off}.</p>
 */
public final class ThinGLConfig {
    private static final boolean ENABLED = Boolean.getBoolean("organellium.render.thigl");
    private static final boolean METRICS_DEFAULT = true;
    private static final int MAX_TEXTURE_UNITS = Integer.parseInt(
            System.getProperty("organellium.render.thigl.maxTextureUnits", "16"));

    /** Runtime override: allows toggling metrics in-game without JVM restart. */
    private static final AtomicBoolean metricsEnabled = new AtomicBoolean(METRICS_DEFAULT);

    private ThinGLConfig() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** Metrics are ON by default when ThinGL is enabled, and can be toggled at runtime. */
    public static boolean metrics() {
        return ENABLED && metricsEnabled.get();
    }

    /**
     * Toggles metrics collection at runtime. Use {@code /organellium thigl metrics on|off}.
     * @return the new state
     */
    public static boolean setMetricsEnabled(boolean enabled) {
        metricsEnabled.set(enabled);
        return enabled;
    }

    public static int maxTextureUnits() {
        return MAX_TEXTURE_UNITS;
    }
}
