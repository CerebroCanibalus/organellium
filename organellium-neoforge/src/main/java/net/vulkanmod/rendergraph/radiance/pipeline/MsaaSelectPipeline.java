// [DELTA v13] MSAA + seleccion: pipeline del resolve que lee las N muestras del color
// multi-sampled (sampler2DMS) y SELECCIONA una por pixel (dither), en vez del AVERAGE.
// Espejo de DepthEdgePresentPipeline (mismo UBO + un sampler).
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

@GfxPipeline(basePath = "msaa_select", vertex = "msaa_select", fragment = "msaa_select", vertexFormat = VertexFormatRef.NONE)
public final class MsaaSelectPipeline implements PipelineDefinition {
    // std140: el orden de los campos DEBE reflejar el bloque GLSL (offsets acumulados
    // por declaracion, ver PipelineFactory.addUniformFields).
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // Params = enable / nSamples / reservado / fase.
        Vector4f DepthEdgeParams;
        // Proj = 1/width, 1/height, debug, reservado.
        Vector4f DepthEdgeProj;
        // Kernel = reservados + w = dither (0 = ruido blanco, 1 = IGN).
        Vector4f DepthEdgeKernel;
        // [DELTA PlaneEdgeAA 2026-10-14] PlaneEdgeParams = enable / umbral de escalon
        // (bloques) / perpendiculares AA / debug. DEBE ir en el MISMO orden que el bloque
        // GLSL de msaa_select.fsh (offsets acumulados por declaracion).
        Vector4f PlaneEdgeParams;
        Matrix4f FogInvMVPMat;
        Matrix4f FogPrevMVP;
        Vector3f FogCameraPos;
        Vector3f FogPrevCameraPos;
    }

    // binding 1 = slot 0 de VTextureSelector = msaaColor (imagen multi-sampled).
    @Sampler(binding = 1) int Sampler0;
    // binding 2 = slot 1 = MUESTRAS de profundidad del msaaDepth (discriminador de spread).
    @Sampler(binding = 2) int Sampler1;
    // binding 3 = slot 2 = depth resuelta 1x: solo para textureSize.
    @Sampler(binding = 3) int Sampler2;
    // [DELTA PlaneEdgeAA 2026-10-14] binding 4 = slot 3 = MUESTRAS de la identidad de
    // plano (msaaColor2, RGBA16F, sampleable por sampler2DMS). El clasificador nuevo lee
    // el plano de cada pixel y de sus 4 vecinos.
    @Sampler(binding = 4) int Sampler3;
}
