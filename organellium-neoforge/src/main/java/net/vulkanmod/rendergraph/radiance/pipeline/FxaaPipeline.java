// [DELTA 2026-10-14] FXAA (tier BAJO de la escalera): post-proceso ESPACIAL.
// Port de HQAA / lordbean (funcion HQAALFXPS de HQAALite.fx:1530-1671) = FXAA 3.11
// (Timothy Lottes, NVIDIA 2010-2011) con dos mejoras de HQAA: luma por CANAL DOMINANTE y
// spans DIAGONALES. Doc/alcance en el header de fxaa.fsh.
//
// Mismo contrato que DepthEdgePresentPipeline/MsaaSelectPipeline: fullscreen triangle (sin
// vertex format) + UBO de dos vec4 + un sampler (slot 0 = color del mundo).
package net.vulkanmod.rendergraph.radiance.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

@GfxPipeline(basePath = "fxaa", vertex = "fxaa", fragment = "fxaa", vertexFormat = VertexFormatRef.NONE)
public final class FxaaPipeline implements PipelineDefinition {
    // std140: el orden DEBE reflejar el bloque GLSL de fxaa.fsh. Se REUSAN los nombres del UBO
    // del AA (DepthEdgeParams/DepthEdgeKernel): los caminos son excluyentes por frame y asi no
    // hace falta registrar buffers nuevos en Uniforms.setupDefaultUniforms.
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        // Params = 1/width, 1/height, enable, edgeThreshold.
        Vector4f DepthEdgeParams;
        // Kernel = blend, quality (iteraciones), texelScale, noiseControl.
        Vector4f DepthEdgeKernel;
        // [DELTA 2026-10-14] Flags = x = usar el alfa del mapa de SMAA como umbral (fusion HQAA).
        Vector4f FxaaFlags;
    }

    // binding 1 = slot 0 de VTextureSelector = color del mundo.
    @Sampler(binding = 1) int Sampler0;
    // [DELTA 2026-10-14] binding 2 = slot 1 = mapa de bordes de SMAA (cadena HQAA).
    @Sampler(binding = 2) int Sampler1;
}
