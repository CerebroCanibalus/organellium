// [DELTA] L3-Vulkan: pipeline del composite final de glow/bloom sobre la escena.
// Un UBO (ganancias + ON/OFF por efecto) + 3 samplers (escena, glow, bloom).
// Escribe DIRECTO al swapchain (es el present del efecto).
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "kawase_composite", vertex = "kawase_composite", fragment = "kawase_composite", vertexFormat = VertexFormatRef.NONE)
public final class KawaseCompositePipeline implements PipelineDefinition {
    // std140: el orden DEBE reflejar el bloque GLSL de kawase_composite.fsh.
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // KawaseComposite = (glow.gain, bloom.gain, glow ON, bloom ON).
        Vector4f KawaseComposite;
    }

    // binding 1 = slot 0 = escena; binding 2 = slot 1 = glow; binding 3 = slot 2 = bloom.
    @Sampler(binding = 1) int Sampler0;
    @Sampler(binding = 2) int Sampler1;
    @Sampler(binding = 3) int Sampler2;
}
