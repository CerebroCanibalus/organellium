// [DELTA] L3-Vulkan: pipeline del pase de UPSAMPLE de Dual-Kawase (glow/bloom).
// Sin UBO: la media texel se deriva en el shader con textureSize del nivel menor.
// Sampler0 (slot 0) = nivel menor (ya difuminado); Sampler1 (slot 1) = nivel actual.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;

@GfxPipeline(basePath = "kawase_up", vertex = "kawase_up", fragment = "kawase_up", vertexFormat = VertexFormatRef.NONE)
public final class KawaseUpPipeline implements PipelineDefinition {
    // OJO: Pipeline.createDescriptorSetLayout indexa los bindings POR NUMERO (densos desde 0).
    // Sin UBO en este pase, los samplers van en 0 y 1 (no en 1 y 2: indexaria fuera del array).
    // binding 0 = slot 0 = nivel menor (ya difuminado); binding 1 = slot 1 = nivel actual.
    @Sampler(binding = 0) int Sampler0;
    @Sampler(binding = 1) int Sampler1;
}
