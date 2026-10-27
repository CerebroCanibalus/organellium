// [DELTA 2026-10-14] HQAA pase 1: deteccion de bordes (SMAA hybrid de HQAA).
// Doc completa en el header de smaa_edge.fsh.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "smaa_edge", vertex = "smaa_edge", fragment = "smaa_edge", vertexFormat = VertexFormatRef.NONE)
public final class SmaaEdgePipeline implements PipelineDefinition {
    // std140: mismo orden que el bloque GLSL. Se reusan los nombres del UBO del AA.
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // Params = 1/width, 1/height, enable, edgeThreshold base.
        Vector4f DepthEdgeParams;
        // Kernel = dynamicRange, lowLumaThreshold, smallestColorStep, reservado.
        Vector4f DepthEdgeKernel;
    }

    // binding 1 = slot 0 = color del mundo.
    @Sampler(binding = 1) int Sampler0;
}
