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

    /** Escribe los uniforms del frame (una vez por present, antes del draw). */
    public static void update() {
        float[] t = DepthEdgeAA.edgeBlocks();

        // near/far del MUNDO: GameRenderer 1.21.1 usa PROJECTION_Z_NEAR=0.05 y
        // far=renderDistance*4 con renderDistance=effectiveRenderDistance*16
        // (verificado en build/_extract/.../GameRenderer.java:981-990). La matriz
        // en VRenderSystem.projectionMatrix NO sirve aqui: en el present ya es la
        // ortho del GUI (setProjectionMatrix corre despues del nivel).
        Minecraft minecraft = Minecraft.getInstance();
        int renderDistanceChunks = minecraft != null && minecraft.options != null
                ? minecraft.options.getEffectiveRenderDistance() : 8;
        float[] ab = DepthEdgeAA.projectionTerms(DepthEdgeAA.PROJECTION_NEAR,
                DepthEdgeAA.farDistance(renderDistanceChunks));

        PARAMS.putFloat(0, 1.0f);
        PARAMS.putFloat(4, t[0]);
        PARAMS.putFloat(8, t[1]);
        PARAMS.putFloat(12, DepthEdgeAA.CURV_NOISE);

        PROJ.putFloat(0, ab[0]);
        PROJ.putFloat(4, ab[1]);
        PROJ.putFloat(8, DepthEdgeAA.parseDebugMode(System.getProperty(DepthEdgeAA.DEBUG_FLAG, "off")));
        // w = umbral de CIELO como depth real: el domo de cielo vive a distancia
        // FINITA (su depth queda por debajo de 1.0 => el viejo test "d>=0.9999999"
        // fallaba y el cielo se clasificaba como terreno a ~500 bloques => banda
        // naranja en el horizonte). Se clasifica sky en el borde REAL del terreno
        // (renderDistanceChunks*16) via la misma linealizacion: dSky = A + B/zTerreno.
        float zTerreno = renderDistanceChunks * 16.0f;
        PROJ.putFloat(12, ab[0] + ab[1] / zTerreno);

        // [DELTA] AA v6: kernel gaussiano del nivel del menu (radio px / sigma / strength).
        float[] k = DepthEdgeAA.kernel();
        KERNEL.putFloat(0, k[0]);
        KERNEL.putFloat(4, k[1]);
        KERNEL.putFloat(8, k[2]);
        KERNEL.putFloat(12, k[3]);
    }
}
