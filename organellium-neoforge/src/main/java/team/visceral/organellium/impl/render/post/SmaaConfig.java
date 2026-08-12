package team.visceral.organellium.impl.render.post;

/**
 * Configuration for SMAA (Subpixel Morphological Anti-Aliasing).
 * <p>
 * Presets control edge detection threshold and search step counts.
 * OFF disables SMAA entirely — rendering passes through unmodified.
 * </p>
 */
// [DELTA] — Módulo SMAA: configuración del anti-aliasing morfológico (SMAA 3-pass).
public final class SmaaConfig {

    public enum Preset {
        OFF(0),
        SMAA_LOW(1),
        SMAA_MEDIUM(2),
        SMAA_HIGH(3),
        SMAA_ULTRA(4);

        public final int id;

        Preset(int id) {
            this.id = id;
        }

        public boolean isEnabled() {
            return this != OFF;
        }
    }

    private static volatile Preset preset = Preset.SMAA_MEDIUM;

    private SmaaConfig() {}

    public static Preset preset() {
        return preset;
    }

    public static boolean enabled() {
        return preset.isEnabled();
    }

    public static void setPreset(Preset p) {
        preset = p;
    }
}
