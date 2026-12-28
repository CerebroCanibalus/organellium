// [DELTA] GRANO (2026-12-19) - Module: neoforge
//
// EL PIPELINE DEL PASE DE GRANO. Fullscreen triangle (sin vertex format) + un UBO + un sampler:
//   slot 0 = la ESCENA (el color ya resuelto, en RGBA16F cuando hdr esta encendido)
// El UBO espeja `Grano.FragUbo` en `grano.fsh` (std140: un vec4). El nombre `GranoParams` lo
// resuelve `Uniforms.vec4f_uniformMap` al CONSTRUIR el pipeline (mismo contrato que la niebla).
package team.visceral.organellium.render.post;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

/**
 * [DELTA] GRANO (2026-12-19) El pipeline del pase de grano. (^o^)
 */
@GfxPipeline(basePath = "grano", vertex = "grano", fragment = "grano",
        vertexFormat = VertexFormatRef.NONE)
public final class GranoPipeline implements PipelineDefinition {

    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        /** x = 1/ancho, y = 1/alto, z = fuerza (LSB; 0 = identidad), w = reservado. */
        Vector4f GranoParams;
    }

    /** El nombre del campo decide el SLOT de la textura (Sampler0 -> 0). */
    @Sampler(binding = 1) int Sampler0;
}
