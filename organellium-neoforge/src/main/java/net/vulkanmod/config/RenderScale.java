package net.vulkanmod.config;

public final class RenderScale {
    public static final int MIN = 50;
    // [DELTA v10] 200 = supersampling (>100): el mundo se renderiza a Sx y el resolve
    // baja con SELECCION (dither), no con un promedio. Default 100 => inerte.
    public static final int MAX = 200;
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
