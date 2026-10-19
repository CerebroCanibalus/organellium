// [DELTA] Organellium (2026-10-19) - vendor Volcanic: LUZ DINAMICA/COLOREADA en el UBO de la sombra.
// Mismo par y mismo layout FIJO que el terreno: al final, offsets 32/48 (bloque 40 -> 64 bytes). Lo
// lee shadow_terrain_tint.fsh. Marcador en la CABECERA: el detector de MODULES.md lo busca en el
// header, no en el cuerpo.
package net.vulkanmod.rendergraph.radiance.pipeline.shadow;

import net.vulkanmod.vulkan.shader.pipeline.PushConstantBlock;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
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
    }

    @PushConstantBlock
    static class PushConstantsBlock {
        Vector3f ChunkOffset;
    }

    @Sampler(binding = 2) int Sampler0;
    @Sampler(binding = 3) int Sampler2;
}
