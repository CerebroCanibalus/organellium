package team.visceral.organellium.impl.render.texture.pipeline;

/**
 * Feature flags for the Texture Pipeline module.
 *
 * <p>When enabled, mipmap generation is offloaded to the GPU via
 * {@code glGenerateMipmap} and anisotropic filtering (16x) is forced.
 * CPU-side mipmap computation is skipped entirely, saving measurable
 * time during texture atlas upload.</p>
 *
 * <p>Toggle at runtime with {@code /organellium module texture_pipeline enable|disable}.</p>
 */
// [DELTA] — Módulo TexturePipeline: configuración del pipeline de texturas.
// AF16 real; GPU mipmaps (glGenerateMipmap) cuestionables — decisión pendiente
// Fase 0: probable revert a CPU vanilla para cutout (ver AGENTS.md).
public final class TexturePipelineConfig {
    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.render.texture_pipeline", "true"));
    private static final int ANISOTROPIC_LEVEL = Integer.parseInt(
            System.getProperty("organellium.render.texture_pipeline.anisotropic", "16"));

    /** Runtime override set via /organellium module texture_pipeline enable|disable */
    private static volatile boolean runtimeDisabled = false;

    private TexturePipelineConfig() {
    }

    /**
     * Returns {@code true} if the texture pipeline is active:
     * system property enabled AND runtime not disabled.
     */
    public static boolean enabled() {
        return ENABLED && !runtimeDisabled;
    }

    public static boolean gpuMipmaps() {
        return enabled();
    }

    public static boolean anisotropicFiltering() {
        return enabled() && ANISOTROPIC_LEVEL > 0;
    }

    /** The anisotropic filtering level (default 16). */
    public static int anisotropicLevel() {
        return ANISOTROPIC_LEVEL;
    }

    public static boolean isAvailable() {
        return ENABLED;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    /** Disable at runtime — falls back to vanilla behaviour. */
    public static void setRuntimeDisabled(boolean disabled) {
        runtimeDisabled = disabled;
    }
}
