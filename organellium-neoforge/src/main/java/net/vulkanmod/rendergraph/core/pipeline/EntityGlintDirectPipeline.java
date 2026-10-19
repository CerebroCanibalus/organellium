// [DELTA] Organellium (2026-10-19) - vendor Volcanic: espejo Java del UBO de la luz.
// Los 2 Vector4f (u_DynLight / u_DynLightParams) van AL FINAL del FragmentUbo, en el MISMO orden
// que el GLSL, y el valor entra POR NOMBRE desde Uniforms.vec4f_uniformMap. Marcador en la
// CABECERA a proposito: gen_modules.py lo busca en el header, no en el cuerpo del archivo.
package net.vulkanmod.rendergraph.core.pipeline;

import net.vulkanmod.vulkan.shader.pipeline.CoreGfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.Uniform;
import org.joml.Matrix4f;
import org.joml.Vector4f;

@CoreGfxPipeline(name = "rendertype_entity_glint_direct")
public final class EntityGlintDirectPipeline implements PipelineDefinition {
    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
        Matrix4f TextureMat;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f ColorModulator;
        float FogStart;
        float FogEnd;
        float GlintAlpha;
        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA. Los DOS vec4 van AL FINAL y en este
        // orden (layout FIJO, no reordenar): el bloque pasa de 28 a 64 bytes (u_DynLight en el offset
        // 32 y u_DynLightParams en el 48). El GLSL del fragment (rendertype_entity_glint_direct.fsh)
        // declara el par IGUAL y AL FINAL del `layout(binding = 1) uniform UBO`. Sin estos campos el
        // `range` del descriptor queda MENOR que el bloque del shader => indefinido. El valor entra
        // por NOMBRE desde `Uniforms.vec4f_uniformMap` (no hace falta nada mas).
        Vector4f u_DynLight;
        Vector4f u_DynLightParams;
        // [DELTA] L2-Vulkan multi-fuente (2026-10-19): K = 8 fuentes mas cercanas como DOS arrays
        // paralelos de vec4, AL FINAL y DESPUES del par. `float[]` + `@Uniform(count = 32)` =>
        // `AlignedStruct` los ve como un bloque `float_array` (align 16 B, 128 B) = `vec4[8]` std140.
        // El valor entra por NOMBRE desde `Uniforms.floatArr_uniformMap` (no hace falta nada mas).
        @Uniform(count = 32)
        float[] u_DynLightArray;
        @Uniform(count = 32)
        float[] u_DynLightParamsArray;
    }

    @Sampler(binding = 2) int Sampler0;
}
