// [DELTA 2026-10-14] HQAA pase 2: calculo de pesos de mezcla (SMAA + las 2 LUTs).
// Doc completa en el header de smaa_weights.fsh.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "smaa_weights", vertex = "smaa_weights", fragment = "smaa_weights", vertexFormat = VertexFormatRef.NONE)
public final class SmaaWeightsPipeline implements PipelineDefinition {
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // Params = 1/width, 1/height, enable, reservado.
        Vector4f DepthEdgeParams;
        // Kernel = searchRadius, corners, areaRange, reservado.
        Vector4f DepthEdgeKernel;
        // Offsets de SMAA (los arma el CPU igual que el VS de HQAA, lineas 1336-1343).
        Vector4f Offsets0;
        Vector4f Offsets1;
        // Offsets2.xyz = offset[2]; .w libre.
        Vector4f Offsets2;
    }

    // binding 1 = slot 0 = mapa de bordes (salida del pase 1).
    @Sampler(binding = 1) int Sampler0;
    // binding 2 = slot 1 = AreaTex (160x560).
    @Sampler(binding = 2) int Sampler1;
    // binding 3 = slot 2 = SearchTex (64x16).
    @Sampler(binding = 3) int Sampler2;
}
