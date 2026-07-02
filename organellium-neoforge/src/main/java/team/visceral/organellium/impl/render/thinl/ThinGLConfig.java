package team.visceral.organellium.impl.render.thinl;

/**
 * Configuration and runtime toggles for the ThinGL state-tracking layer.
 *
 * <p>ThinGL is intentionally opt-in ({@code organellium.render.thigl=false} by default) while it is
 * being validated. It can be forced on or off independently of Cauce Chunk Renderer.</p>
 */
public final class ThinGLConfig {
    private static final boolean ENABLED = Boolean.getBoolean("organellium.render.thigl");
    // Metrics are ON by default when ThinGL is enabled — tracking overhead is negligible.
    // Can be explicitly disabled with -Dorganellium.render.thigl.metrics=false.
    private static final boolean METRICS = Boolean.parseBoolean(
            System.getProperty("organellium.render.thigl.metrics", "true"));
    private static final int MAX_TEXTURE_UNITS = Integer.parseInt(
            System.getProperty("organellium.render.thigl.maxTextureUnits", "16"));

    private ThinGLConfig() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** Metrics recording is enabled by default when ThinGL is on. Explicitly set false to disable. */
    public static boolean metrics() {
        return ENABLED && METRICS;
    }

    public static int maxTextureUnits() {
        return MAX_TEXTURE_UNITS;
    }
}
