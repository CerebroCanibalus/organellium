// [DELTA] DepthEdgeAA (2026-10-12): UBO del shader depth_edge_present (un solo
// vec4 std140, registrado en Uniforms.setupDefaultUniforms como "DepthEdgeParams").
// Clase SEPARADA de DepthEdgeAA a proposito: aloca MappedBuffer (LWJGL) en su
// <clinit>, y los tests puros de DepthEdgeAA no deben cargarla.
package net.vulkanmod.render.aa;

import net.vulkanmod.vulkan.util.MappedBuffer;

public final class DepthEdgeUniforms {

    /*
     * std140: un vec4 => offsets 0,4,8,12 (16 bytes). El orden DEBE reflejar el
     * bloque GLSL de depth_edge_present.fsh (ver comentario de PipelineFactory).
     *   x = enable (1 => el shader corre la rama de borde; 0 => solo copia color)
     *   y = t0, z = t1 (rampeo del smoothstep)
     *   w = piso de ruido del ratio (evita mascara por precision del depth)
     */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);

    private DepthEdgeUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    /** Escribe los uniforms del frame (una vez por present, antes del draw). */
    public static void update() {
        float[] t = DepthEdgeAA.thresholds();
        PARAMS.putFloat(0, 1.0f);
        PARAMS.putFloat(4, t[0]);
        PARAMS.putFloat(8, t[1]);
        PARAMS.putFloat(12, DepthEdgeAA.NOISE_FLOOR);
    }
}
