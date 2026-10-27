// [DELTA] L3-Vulkan: pipeline del pase de DOWNSAMPLE de Dual-Kawase (glow/bloom).
// Contrato: fullscreen triangle (sin vertex format) + un UBO de un vec4 (el umbral de brillo
// de la primera pasada) + un sampler (slot 0 = origen). Mismo patron que FxaaPipeline.
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "kawase_down", vertex = "kawase_down", fragment = "kawase_down", vertexFormat = VertexFormatRef.NONE)
public final class KawaseDownPipeline implements PipelineDefinition {
    // std140: el orden DEBE reflejar el bloque GLSL de kawase_down.fsh.
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // KawaseParams = (x,y,w reservados, z = umbral de brillo; 0 => downsample puro).
        Vector4f KawaseParams;
    }

    // binding 1 = slot 0 de VTextureSelector = origen (nivel mayor o la escena).
    @Sampler(binding = 1) int Sampler0;
}
