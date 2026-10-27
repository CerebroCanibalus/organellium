// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.config;

public final class RenderScale {
    public static final int MIN = 50;
    // [DELTA v11] 400 = 4x (supermuestreo puro). Habilita grid 4x4 espacial (16 muestras del
    // mismo instante). Default 100 => inerte.
    public static final int MAX = 400;
    public static final int STEP = 1;
    public static final int DEFAULT = 100;

    private RenderScale() {
    }

    public static int clamp(int scale) {
        return Math.max(MIN, Math.min(MAX, scale));
    }

    /** true si el target offscreen se usa (downscale < 100 O supersampling > 100). */
    public static boolean isScaled(int scale) {
        return clamp(scale) != DEFAULT;
    }

    /** true solo con supersampling (> 100): el mundo se renderiza a Sx. */
    public static boolean isSupersampling(int scale) {
        return clamp(scale) > DEFAULT;
    }

    public static int scaleDimension(int dimension, int scale) {
        return Math.max(1, Math.round(dimension * (clamp(scale) / 100.0f)));
    }
}
