package team.visceral.organellium.impl.render.thinl;

/**
 * Configuration and runtime toggles for the ThinGL state-tracking layer.
 *
 * <p>ThinGL is intentionally opt-in ({@code organellium.render.thigl=false} by default) while it is
 * being validated. It can be forced on or off independently of Cauce Chunk Renderer.</p>
 */
public final class ThinGLConfig {
    private static final boolean ENABLED = Boolean.getBoolean("organellium.render.thigl");
    private static final boolean METRICS = Boolean.getBoolean("organellium.render.thigl.metrics");
    private static final int MAX_TEXTURE_UNITS = Integer.parseInt(
            System.getProperty("organellium.render.thigl.maxTextureUnits", "16"));

    private ThinGLConfig() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    public static boolean metrics() {
        return METRICS;
    }

    public static int maxTextureUnits() {
        return MAX_TEXTURE_UNITS;
    }
}
