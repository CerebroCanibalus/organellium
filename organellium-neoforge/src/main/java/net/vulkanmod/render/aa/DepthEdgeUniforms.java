// [DELTA] DepthEdgeAA v5 (2026-10-12): UBO del shader depth_edge_present (DOS
// vec4 std140, registrado en Uniforms.setupDefaultUniforms como "DepthEdgeParams"
// y "DepthEdgeProj"). Clase SEPARADA de DepthEdgeAA a proposito: aloca MappedBuffer
// (LWJGL) y lee Minecraft en su update(), y los tests puros de DepthEdgeAA no
// deben cargarla.
package net.vulkanmod.render.aa;

import net.minecraft.client.Minecraft;
import net.vulkanmod.vulkan.util.MappedBuffer;

public final class DepthEdgeUniforms {

    /*
     * std140: cada vec4 => offsets 0,4,8,12 dentro de su bloque de 16 bytes; los
     * dos bloques quedan en 0 y 16. El orden DEBE reflejar el bloque GLSL de
     * depth_edge_present.fsh (ver comentario de PipelineFactory).
     * DepthEdgeParams:
     *   x = enable (1 => el shader corre la rama de borde; 0 => solo copia color)
     *   y = edgeBlocksLow, z = edgeBlocksHigh (rampa smoothstep del paso en bloques)
     *   w = CURV_NOISE (piso de ruido D32 del clasificador)
     * DepthEdgeProj:
     *   x = A, y = B (linealizacion: dist_bloques = B/(d - A); ver
     *       DepthEdgeAA.projectionTerms - matriz REAL del mundo, near 0.05 +
     *       far=chunks*64 de GameRenderer 1.21.1)
     *   z = modo debug (0 off, 1 mask, 2 delta)
     *   w = reservado (0)
     */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer PROJ = new MappedBuffer(4 * Float.BYTES);
    // [DELTA] AA v6: kernel gaussiano tangencial (radio/sigma/strength/reservado).
    private static final MappedBuffer KERNEL = new MappedBuffer(4 * Float.BYTES);

    private DepthEdgeUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    public static MappedBuffer proj() {
        return PROJ;
    }

    public static MappedBuffer kernel() {
        return KERNEL;
    }

    private static int frame;

    /** Escribe los uniforms del frame (una vez por present, antes del draw). */
    public static void update() {
        // [DELTA v10] Diseno nuevo: resolve por SELECCION (docs/architecture/aa-gaussian.md).
        // Params: x=enable, y=nT (temporales), z=nS (sub-posiciones por eje), w=fase.
        int[] st = GaussianAA.spatialTemporal();
        PARAMS.putFloat(0, 1.0f);
        PARAMS.putFloat(4, st[1]);
        PARAMS.putFloat(8, st[0]);
        PARAMS.putFloat(12, frame++);

        // Proj: x=1/width, y=1/height, z=debug, w=motion (0..1).
        int w = 0;
        int h = 0;
        try {
            var swapChain = net.vulkanmod.vulkan.Vulkan.getSwapChain();
            if (swapChain != null) {
                w = swapChain.getWidth();
                h = swapChain.getHeight();
            }
        } catch (Throwable ignored) {
        }

        PROJ.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PROJ.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        PROJ.putFloat(8, DepthEdgeAA.parseDebugMode(System.getProperty(DepthEdgeAA.DEBUG_FLAG, "off")));
        PROJ.putFloat(12, 0.0f); // motion-aware: pendiente (necesita el delta de camara)

        // [DELTA] AA v6: kernel gaussiano del nivel del menu (radio px / sigma / strength).
        float[] k = DepthEdgeAA.kernel();
        KERNEL.putFloat(0, k[0]);
        KERNEL.putFloat(4, k[1]);
        KERNEL.putFloat(8, k[2]);
        KERNEL.putFloat(12, k[3]);
    }
}
