// [DELTA] L3-Vulkan: UBOs del post-proceso Dual-Kawase. Clase SEPARADA de la cadena por el
// mismo motivo que DepthEdgeUniforms: aloca MappedBuffer (LWJGL) y se registra en
// Uniforms.setupDefaultUniforms por NOMBRE de campo GLSL (KawaseParams / KawaseComposite).
//
// KawaseParams   (down): x/y/w reservados, z = umbral de brillo (0 => downsample puro).
// KawaseComposite: x = glow.gain, y = bloom.gain, z = glow ON, w = bloom ON.
package net.vulkanmod.render.post;

import net.vulkanmod.vulkan.util.MappedBuffer;

public final class KawaseUniforms {

    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer COMPOSITE = new MappedBuffer(4 * Float.BYTES);

    private KawaseUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    public static MappedBuffer composite() {
        return COMPOSITE;
    }

    /** Umbral de brillo del pase de downsample (0 => no-op: niveles siguientes de la cadena). */
    public static void setThreshold(float threshold) {
        // [DELTA] S4-decies-quinquies (2026-11-21): `x` (reservado) es el INSTRUMENTO del downsample:
        // 1 = pinta la muestra CRUDA de Sampler0 (ver `kawase_down.fsh`). (o_-)
        PARAMS.putFloat(0, KawaseOptions.DEBUG_MODE == 3 ? 1.0f : 0.0f);
        PARAMS.putFloat(4, 0.0f);
        PARAMS.putFloat(8, threshold);
        PARAMS.putFloat(12, 0.0f);
    }

    /**
     * Escritura de la ganancia y de los ON/OFF del composite (una vez por present, antes del draw).
     *
     * <p>[DELTA] S4-decies-quinquies (2026-11-21): el canal `w` lleva el MODO, no solo el ON/OFF:
     * 1 = bloom normal, 2 = instrumento "escena" (Sampler0), 3 = instrumento "atlas" (Sampler2). El
     * instrumento manda sobre el bloom normal (es para mirar, no para jugar). `debug=down` usa el 3
     * tambien: el atlas de ESE modo es la piramide de la muestra cruda del downsample. (o_-)</p>
     */
    public static void updateComposite() {
        COMPOSITE.putFloat(0, KawaseOptions.glowGain());
        COMPOSITE.putFloat(4, KawaseOptions.bloomGain());
        COMPOSITE.putFloat(8, KawaseOptions.glow() ? 1.0f : 0.0f);
        float modo = KawaseOptions.bloom() ? 1.0f : 0.0f;
        if (KawaseOptions.DEBUG_MODE == 1) {
            modo = 2.0f;
        } else if (KawaseOptions.DEBUG_MODE == 2 || KawaseOptions.DEBUG_MODE == 3) {
            modo = 3.0f;
        }
        COMPOSITE.putFloat(12, modo);
    }
}
