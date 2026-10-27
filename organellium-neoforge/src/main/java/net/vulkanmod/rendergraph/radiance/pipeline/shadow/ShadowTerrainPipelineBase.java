// [DELTA] Organellium (2026-10-19) - vendor Volcanic: LUZ DINAMICA/COLOREADA en el UBO de la sombra.
// Mismo par y mismo layout FIJO que el terreno: al final, offsets 32/48 (bloque 40 -> 64 bytes). Lo
// lee shadow_terrain_tint.fsh. Marcador en la CABECERA: el detector de MODULES.md lo busca en el
// header, no en el cuerpo.
package net.vulkanmod.rendergraph.radiance.pipeline.shadow;

import net.vulkanmod.vulkan.shader.pipeline.PushConstantBlock;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.Uniform;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Bindings shared, sun pov :O */
abstract class ShadowTerrainPipelineBase {

    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
        float WindTime;
        float WindStrength;
        Vector3f CameraWorldPos;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f FogColor;
        float FogStart;
        float FogEnd;
        float AlphaCutout;
        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA. Mismo par y mismo layout FIJO que
        // el terreno (`TerrainPipelineBase.FragmentUbo`): al final, offsets 32 y 48 (bloque 40 -> 64
        // bytes). Lo lee shadow_terrain_tint.fsh; los otros dos (solid/cutout) NO lo declaran y el
        // descriptor les queda MAYOR que el bloque, que es legal => cero efecto ahi.
        Vector4f u_DynLight;
        Vector4f u_DynLightParams;
        // [DELTA] L2-Vulkan multi-fuente (2026-10-19): K = 8 fuentes mas cercanas como DOS arrays
        // paralelos de vec4, AL FINAL y DESPUES del par. `float[]` + `@Uniform(count = 32)` =>
        // `AlignedStruct` los ve como un bloque `float_array` (align 16 B, 128 B) = `vec4[8]` std140
        // (offsets 64..192 y 192..320; el bloque pasa de 64 a 320 bytes). Lo declaran los TRES
        // shaders de sombra (tint lo usa; solid/cutout solo lo declaran).
        @Uniform(count = 32)
        float[] u_DynLightArray;
        @Uniform(count = 32)
        float[] u_DynLightParamsArray;
    }

    @PushConstantBlock
    static class PushConstantsBlock {
        Vector3f ChunkOffset;
    }

    @Sampler(binding = 2) int Sampler0;
    @Sampler(binding = 3) int Sampler2;
}
