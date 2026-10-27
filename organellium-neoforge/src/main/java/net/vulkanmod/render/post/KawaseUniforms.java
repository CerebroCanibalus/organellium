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
        PARAMS.putFloat(0, 0.0f);
        PARAMS.putFloat(4, 0.0f);
        PARAMS.putFloat(8, threshold);
        PARAMS.putFloat(12, 0.0f);
    }

    /** Escribe las ganancias y los ON/OFF del composite (una vez por present, antes del draw). */
    public static void updateComposite() {
        COMPOSITE.putFloat(0, KawaseOptions.glowGain());
        COMPOSITE.putFloat(4, KawaseOptions.bloomGain());
        COMPOSITE.putFloat(8, KawaseOptions.glow() ? 1.0f : 0.0f);
        COMPOSITE.putFloat(12, KawaseOptions.bloom() ? 1.0f : 0.0f);
    }
}
