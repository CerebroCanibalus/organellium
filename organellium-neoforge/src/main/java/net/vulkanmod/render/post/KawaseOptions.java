// [DELTA] L3-Vulkan: flags y parametros de glow/bloom (post-proceso Dual-Kawase sobre el
// backend VULKAN, canonico). Ambos efectos van DETRAS de flag con default OFF: con los flags
// apagados el present queda BYTE-IDENTICO a hoy (no se corre ningun pase de mas).
//
// Convencion del proyecto (AGENTS.md): kill-switch boolean + perillas float para CALIBRAR
// sin recompilar (la iteracion visual cuesta una corrida entera por captura). TODO flag de
// aca DEBE reenviarse en organellium-neoforge/build.gradle.kts (bloque de reforward).
package net.vulkanmod.render.post;

import java.util.Locale;

public final class KawaseOptions {

    // Kill-switch de cada efecto (default OFF => camino vanilla byte-identico).
    public static final String GLOW_FLAG = "organellium.render.glow";
    public static final String BLOOM_FLAG = "organellium.render.bloom";

    // Perillas de calibracion (float). Ganancia = intensidad; umbral = brillo minimo que entra.
    public static final String GLOW_GAIN_FLAG = "organellium.render.glow.gain";
    public static final String BLOOM_GAIN_FLAG = "organellium.render.bloom.gain";
    public static final String GLOW_THRESHOLD_FLAG = "organellium.render.glow.threshold";
    public static final String BLOOM_THRESHOLD_FLAG = "organellium.render.bloom.threshold";

    // Niveles de la cadena de Dual-Kawase => RADIO del blur (~2^niveles texeles del nivel 0).
    // GLOW = radio CHICO (nucleo brillante cerca de la fuente); BLOOM = radio MAYOR (halo suave).
    // Constantes de compilacion: cambiarlas reasigna los render targets (no se calibra en vivo).
    public static final int GLOW_LEVELS = 3;
    public static final int BLOOM_LEVELS = 5;

    // Defaults suaves. GLOW: umbral ALTO (solo lo realmente brillante) + ganancia media.
    // BLOOM: umbral BAJO (casi todo entra) + ganancia MUY baja (halo sutil).
    public static final float DEFAULT_GLOW_GAIN = 0.60f;
    public static final float DEFAULT_BLOOM_GAIN = 0.30f;
    public static final float DEFAULT_GLOW_THRESHOLD = 0.75f;
    public static final float DEFAULT_BLOOM_THRESHOLD = 0.35f;

    private KawaseOptions() {
    }

    public static boolean glow() {
        return parseFlag(System.getProperty(GLOW_FLAG, "false"));
    }

    public static boolean bloom() {
        return parseFlag(System.getProperty(BLOOM_FLAG, "false"));
    }

    /** Gate unico: alguno de los dos efectos encendido => hay trabajo de post. */
    public static boolean active() {
        return glow() || bloom();
    }

    public static float glowGain() {
        return clampGain(parseFloat(System.getProperty(GLOW_GAIN_FLAG), DEFAULT_GLOW_GAIN));
    }

    public static float bloomGain() {
        return clampGain(parseFloat(System.getProperty(BLOOM_GAIN_FLAG), DEFAULT_BLOOM_GAIN));
    }

    public static float glowThreshold() {
        return clampThreshold(parseFloat(System.getProperty(GLOW_THRESHOLD_FLAG), DEFAULT_GLOW_THRESHOLD));
    }

    public static float bloomThreshold() {
        return clampThreshold(parseFloat(System.getProperty(BLOOM_THRESHOLD_FLAG), DEFAULT_BLOOM_THRESHOLD));
    }

    /** true si el string es "true" (sin importar mayusculas ni espacios). */
    public static boolean parseFlag(String raw) {
        return "true".equalsIgnoreCase(raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT));
    }

    private static float parseFloat(String raw, float def) {
        if (raw == null) {
            return def;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Ganancia acotada a [0, 4] (fuera de rango = error de tipeo, no una intencion). */
    private static float clampGain(float v) {
        if (!(v >= 0.0f)) {
            return 0.0f;
        }
        return Math.min(v, 4.0f);
    }

    /** Umbral acotado a [0, 1] (la escena es LDR; un umbral >= 1 apaga el efecto). */
    private static float clampThreshold(float v) {
        if (!(v >= 0.0f)) {
            return 0.0f;
        }
        return Math.min(v, 1.0f);
    }
}
