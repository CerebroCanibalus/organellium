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

@CoreGfxPipeline(name = "particle")
public final class ParticlePipeline implements PipelineDefinition {
    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
        // [DELTA] R3-particulas (2026-11-30): EL CAMPO DE LUZ EN LA PARTICULA. Hasta hoy `particle.vsh`
        // leia SOLO el lightmap de vanilla (`Color * texelFetch(Sampler2, UV2/16, 0)`), asi que una
        // particula en una cueva con el preset `extrema` seguia brillando con la luz de siempre mientras
        // el suelo ya estaba a negro: el ultimo cabo de R3. Los dos vec4 los llena por NOMBRE
        // `Uniforms.vec4f_uniformMap` (los mismos `u_OrgField`/`u_OrgFieldSec` del terreno y de las
        // entidades). std140: MVP ocupa 0..64, `u_OrgField` cae en 64 y `u_OrgFieldSec` en 80. (o_-)
        Vector4f u_OrgField;
        Vector4f u_OrgFieldSec;
        // [DELTA] R3-particulas (2026-11-30): LAS CUATRO PERILLAS DE OSCURIDAD (D0) AL FINAL, como
        // CUATRO `float` (96, 100, 104 y 108 => el bloque pasa de 64 a 112 B). Es el MISMO idioma que
        // `TerrainPipelineBase.VertexUbo` y los 11 pipelines de entidad, y entran por NOMBRE desde
        // `Uniforms.vec1f_uniformMap` (las claves ya existen desde D0).
        // LOS DOS LADOS O NINGUNO: si el GLSL declara 112 B y el descriptor se sube con 64, el rango
        // queda indefinido y el MVP sale basura (la particula se va a la nada, sin error en el log).
        // Gate: `EspejoUboTest.elUboDeParticulaLlevaElCampoYLaOscuridad`. (x_x)
        float u_OrgNoche;
        float u_OrgCuevas;
        float u_OrgGamma;
        float u_OrgOscuridad;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f ColorModulator;
        Vector4f FogColor;
        float FogStart;
        float FogEnd;
        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA. Los DOS vec4 van AL FINAL y en este
        // orden (layout FIJO, no reordenar): el bloque pasa de 40 a 80 bytes (u_DynLight en el offset
        // 48 y u_DynLightParams en el 64). El GLSL del fragment (particle.fsh) declara el par IGUAL y
        // AL FINAL del `layout(binding = 1) uniform UBO`. Sin estos campos el `range` del descriptor
        // queda MENOR que el bloque del shader => indefinido. El valor entra por NOMBRE desde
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
    @Sampler(binding = 3) int Sampler2;
    // [DELTA] R3-particulas (2026-11-30): EL ATLAS DEL CAMPO (el COMPOSITO), al binding 6 como en el
    // terreno y en las entidades. El NOMBRE es lo que resuelve el slot de textura (`SamplerTextureSlot`:
    // `Sampler6` -> 6) y el binding es el hueco de ESTE descriptor set. El slot 6 lo bindea Organellium
    // una vez por frame como textura PROPIA (`VTextureSelector.bindOwnedTexture`), asi que
    // `bindShaderTextures` no lo pisa con la textura blanca. (o_-)
    @Sampler(binding = 6) int Sampler6;
}
