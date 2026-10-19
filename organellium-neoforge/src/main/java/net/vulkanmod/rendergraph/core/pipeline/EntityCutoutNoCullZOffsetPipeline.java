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
import org.joml.Vector3f;
import org.joml.Vector4f;

@CoreGfxPipeline(name = "rendertype_entity_cutout_no_cull_z_offset")
public final class EntityCutoutNoCullZOffsetPipeline implements PipelineDefinition {
    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
        Vector3f Light0_Direction;
        Vector3f Light1_Direction;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f ColorModulator;
        Vector4f FogColor;
        float FogStart;
        float FogEnd;
        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA. Los DOS vec4 van AL FINAL y en este
        // orden (layout FIJO, no reordenar): el bloque pasa de 40 a 80 bytes (u_DynLight en el offset
        // 48 y u_DynLightParams en el 64). El GLSL del fragment
        // (rendertype_entity_cutout_no_cull_z_offset.fsh) declara el par IGUAL y AL FINAL del
        // `layout(binding = 1) uniform UBO`. Sin estos campos el `range` del descriptor queda MENOR
        // que el bloque del shader => indefinido. El valor entra por NOMBRE desde
        // `Uniforms.vec4f_uniformMap` (no hace falta nada mas).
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
    @Sampler(binding = 3) int Sampler1;
    @Sampler(binding = 4) int Sampler2;
}
