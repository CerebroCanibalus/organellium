// [DELTA] DepthEdgeAA (2026-10-12): definition del pipeline del present guiado por
// profundidad. Fullscreen triangle (sin vertex format) + un UBO de params + dos
// samplers: slot 0 = color del mundo (escena resuelta), slot 1 = depth resuelta 1x.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

@GfxPipeline(basePath = "depth_edge_present", vertex = "depth_edge_present", fragment = "depth_edge_present", vertexFormat = VertexFormatRef.NONE)
public final class DepthEdgePresentPipeline implements PipelineDefinition {
    // std140: el orden de los campos DEBE reflejar el bloque GLSL (offsets acumulados
    // por declaracion, ver PipelineFactory.addUniformFields).
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // [DELTA] DepthEdgeAA v5: Params = enable/edgeBlocksLow/edgeBlocksHigh/CURV_NOISE.
        Vector4f DepthEdgeParams;
        // [DELTA] DepthEdgeAA v5: Proj = A/B de la linealizacion (dist = B/(d-A)) + debug.
        Vector4f DepthEdgeProj;
        // [DELTA] AA v6: Kernel = radio(px)/sigma/strength/reservado del filtro gaussiano
        // tangencial; lo fija el NIVEL del menu (Bajo/Medio/Alto).
        Vector4f DepthEdgeKernel;
        // [DELTA v9] TAA: matrices de reproyeccion (mismo par que usa el VSR/VTU).
        Matrix4f FogInvMVPMat;
        Matrix4f FogPrevMVP;
        Vector3f FogCameraPos;
        Vector3f FogPrevCameraPos;
    }

    // El nombre del campo solo decide el SLOT de VTextureSelector (Sampler0 -> 0).
    @Sampler(binding = 1) int Sampler0;
    @Sampler(binding = 2) int Sampler1;
    // [DELTA v10] Anillo temporal del resolve por SELECCION (docs/architecture/aa-gaussian.md):
    // slot 2 = frame actual; slots 3..5 = los 3 frames previos (muestras temporales). El
    // shader selecciona UNA por pixel (dither) => no promedia => sin estela.
    @Sampler(binding = 3) int Sampler2;
    @Sampler(binding = 4) int Sampler3;
    @Sampler(binding = 5) int Sampler4;
    @Sampler(binding = 6) int Sampler5;
}
