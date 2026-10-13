// [DELTA] Organellium (2026-10-13): nivel de AA del renderer unificado, expuesto en el
// menu de opciones graficas. Fuente unica que leen los tres gates del AA.
package net.vulkanmod.render.aa;

public final class AaOptions {

    /** 0 = Off, 1 = DepthEdge (selectivo por grupos de bloques), 2 = MSAA 2x, 3 = MSAA 4x. */
    public static final int OFF = 0;
    public static final int DEPTH_EDGE = 1;
    public static final int MSAA2 = 2;
    public static final int MSAA4 = 3;

    private AaOptions() {
    }

    /**
     * Nivel de AA elegido en el menu. Null-safe: durante el arranque del device el
     * CONFIG puede no estar cargado todavia -> 0 (Off).
     */
    public static int mode() {
        try {
            net.vulkanmod.config.Config cfg = net.vulkanmod.Initializer.CONFIG;
            return cfg != null ? cfg.aaLevel : OFF;
        } catch (Throwable t) {
            return OFF;
        }
    }
}
