// [DELTA] Organellium (2026-10-21) - vendor Volcanic: espejo Java del UBO del texto.
// Los 2 Vector4f (u_DynLight / u_DynLightParams) van AL FINAL del FragmentUbo, en el MISMO orden
// que el GLSL, y el valor entra POR NOMBRE desde Uniforms.vec4f_uniformMap. Marcador en la
// CABECERA a proposito: gen_modules.py lo busca en el header, no en el cuerpo del archivo.
package net.vulkanmod.rendergraph.core.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.CoreGfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import org.joml.Matrix4f;
import org.joml.Vector4f;

@CoreGfxPipeline(name = "rendertype_text")
public final class TextPipeline implements PipelineDefinition {
    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f ColorModulator;
        Vector4f FogColor;
        float FogStart;
        float FogEnd;
        // [DELTA] LUMINA (2026-10-21): LUZ DINAMICA PARA EL ITEM EN LA MANO. Sin esto, el item en la
        // mano se veia GRIS en la oscuridad (el lightmap 2D no sabe de la antorcha que llevas en la
        // mano: el pixel llega al modelo HSV casi negro => sin tono ni saturacion => gris). Los DOS
        // vec4 van AL FINAL y en este orden (layout FIJO, no reordenar): el bloque pasa de 40 a 80
        // bytes (u_DynLight en el offset 48 y u_DynLightParams en el 64), IGUAL que el de las
        // entidades. El GLSL (`rendertype_text.fsh`) declara el par IGUAL y AL FINAL.
        Vector4f u_DynLight;
        Vector4f u_DynLightParams;
    }

    @Sampler(binding = 2) int Sampler0;
    @Sampler(binding = 3) int Sampler2;
}
