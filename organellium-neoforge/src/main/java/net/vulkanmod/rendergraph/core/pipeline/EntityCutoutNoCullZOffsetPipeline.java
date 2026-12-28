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
        // [DELTA] (2026-11-14) EL CAMPO DE LUZ (el mismo termino que el terreno): origen de la caja
        // relativo a la camara + la seccion de mundo de la caja. Los dos ENTRAN POR NOMBRE desde
        // `Uniforms.vec4f_uniformMap` (igual que en `TerrainPipelineBase`).
        Vector4f u_OrgField;
        Vector4f u_OrgFieldSec;
        // [DELTA] R3b (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD, como CUATRO `float` AL FINAL
        // (std140 las apila en 128, 132, 136 y 140 => el bloque pasa de 128 a 144 bytes). Es el mismo
        // idioma que `TerrainPipelineBase.VertexUbo`: el GLSL del `.vsh` las declara IGUAL y AL FINAL,
        // y el valor entra POR NOMBRE desde `Uniforms.vec1f_uniformMap` (las cuatro claves ya estan:
        // las registro D0 para el terreno, asi que aqui no hay nada mas que hacer).
        //
        // POR QUE EL VERTICE: la luz de la entidad se compone ahi (`lightMapColor` o el retorno de
        // `orgLuzEntidad`). Si estos campos faltan, el descriptor se sube con 128 B y el shader declara
        // 144 => rango indefinido y `gl_Position` mal. Gate: `OscuridadTest.elUboDeEntidadLlevaLaOscuridadAlFinal`.
        float u_OrgNoche;
        float u_OrgCuevas;
        float u_OrgGamma;
        float u_OrgOscuridad;
        // [DELTA] VITRINA (2026-12-20): origen de la seccion cacheada relativo a la camara (xyz).
        // Va AL FINAL: offset 144, bloque 160 B (mismo idioma que la oscuridad). El valor entra por
        // NOMBRE desde `Uniforms.vec4f_uniformMap`; lo escribe `VitrinaAlmacen` solo mientras dibuja
        // la malla cacheada y lo deja en 0 el resto del tiempo. (o_-)
        Vector4f u_OrgEntityOffset;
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
        // [DELTA] (2026-11-14) EL CAMPO en el FRAGMENT: el .fsh lo declara para el GATE del modelo
        // viejo (`u_OrgField.w <= 0` = sin campo => el HSV de siempre). Entra POR NOMBRE desde
        // `Uniforms.vec4f_uniformMap`; si FALTA aqui, el bloque del shader es 16 B mayor que el
        // descriptor y el rango queda indefinido.
        Vector4f u_OrgField;
    }

    @Sampler(binding = 2) int Sampler0;
    @Sampler(binding = 3) int Sampler1;
    @Sampler(binding = 4) int Sampler2;
    // [DELTA] (2026-11-14) el CAMPO (el COMPOSITO) al binding 6. El NOMBRE `Sampler6` es lo que
    // resuelve el slot de textura (6), igual que en el terreno; el binding es el hueco del
    // descriptor set de ESTE pipeline (2..6).
    @Sampler(binding = 6) int Sampler6;
}
