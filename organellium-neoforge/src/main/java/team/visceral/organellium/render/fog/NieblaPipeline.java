// [DELTA] (2026-10-30) - Module: neoforge
//
// EL PIPELINE DE LA NIEBLA (el pase de pantalla completa). Ver docs/plans/niebla-gpu.md.
//
// Fullscreen triangle (sin vertex format) + un UBO + dos samplers:
//   slot 0 = el COLOR del mundo (la copia del frame anterior a la niebla)
//   slot 1 = la PROFUNDIDAD (la copia: el pase lee la profundidad mientras escribe el color)
//
// EL UBO: el bloque GLSL (`niebla.fsh`) y este espejo tienen que coincidir EXACTAMENTE (los
// offsets los calcula `PipelineFactory` por reflexion, en el orden de declaracion, std140).
// Los cuatro miembros son vec4/mat4 (multiplos de 16) => sin relleno => sin trampas de layout.
package team.visceral.organellium.render.fog;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

/**
 * [DELTA] (2026-10-30) El pipeline del pase de niebla.
 */
@GfxPipeline(basePath = "niebla", vertex = "niebla", fragment = "niebla",
        vertexFormat = VertexFormatRef.NONE)
public final class NieblaPipeline implements PipelineDefinition {

    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        /** x = enabled, y = `inicio` (bloques), z = `sigma` (1/bloque), w = `H` (la altura). */
        Vector4f NieblaParams;
        /** rgb = el color del aire (la niebla ya oscurecida), a = reservado. */
        Vector4f NieblaAire;
        /** xyz = la posicion de la camara (mundo), w = la altura de los ojos. */
        Vector4f NieblaCamara;
        /** x = yaw, y = pitch, z = tan(FOV/2), w = el aspecto: el rayo, sin matrices. */
        Vector4f NieblaRayo;
        /** x = A, y = B: la linealizacion de la profundidad (dist = B/(d - A)). */
        Vector4f NieblaAB;
    }

    /** El nombre del campo decide el SLOT de la textura (Sampler0 -> 0). */
    @Sampler(binding = 1) int Sampler0;
    @Sampler(binding = 2) int Sampler1;
}
