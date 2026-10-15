// [DELTA 2026-10-14] HQAA pase 3: mezcla de vecindario (SMAA). Cierra la cadena.
// Doc completa en el header de smaa_blend.fsh.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "smaa_blend", vertex = "smaa_blend", fragment = "smaa_blend", vertexFormat = VertexFormatRef.NONE)
public final class SmaaBlendPipeline implements PipelineDefinition {
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // Params = 1/width, 1/height, enable, reservado.
        Vector4f DepthEdgeParams;
        // Kernel = noiseControl (0..100), reservados.
        Vector4f DepthEdgeKernel;
    }

    // binding 1 = slot 0 = color (salida del FXAA en la cadena de HQAA).
    @Sampler(binding = 1) int Sampler0;
    // binding 2 = slot 1 = pesos (salida del pase 2).
    @Sampler(binding = 2) int Sampler1;
}
