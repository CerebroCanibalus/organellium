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
        // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA EL FOG. Los DOS vec4 del campo de luz
        // (el near tier de nuestro motor), con los MISMOS nombres que usa el terreno => los
        // resuelve `Uniforms.vec4f_uniformMap` por nombre (los dos lados o ninguno).
        //   u_OrgField    = la origen de la caja del campo (bloques, RELATIVA A LA CAMARA) + el flag
        //   u_OrgFieldSec = la misma origen, en SECCIONES DE MUNDO
        // VAN AL FINAL: el bloque pasa de 80 a 112 bytes (todo vec4 => sin relleno).
        Vector4f u_OrgField;
        Vector4f u_OrgFieldSec;
        // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA. x = la FUERZA (0 = apagada,
        // 1 = la de por defecto), y = el ALCANCE (en bloques: hasta donde llega la luz).
        // VA AL FINAL y es un vec4 (no un float) para que el bloque mida 128 bytes, que es lo que
        // pide el std140 del GLSL (ver la nota de `AlignedStruct`).
        Vector4f NieblaLuz;
        // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (Henyey-Greenstein, docs/plans/
        // niebla-gpu.md 5c).   NieblaSol = xyz = la direccion AL sol (mundo, Y arriba),
        // w = la anisotropia (g);   NieblaSolColor = rgb = el color del sol, w = la fuerza (0 = de
        // noche). VAN AL FINAL (el bloque pasa de 128 a 160 bytes: todo vec4 => sin relleno, que
        // es lo que pide el std140 del GLSL: ver la nota de `AlignedStruct`).
        Vector4f NieblaSol;
        Vector4f NieblaSolColor;
    }

    /** El nombre del campo decide el SLOT de la textura (Sampler0 -> 0). */
    @Sampler(binding = 1) int Sampler0;
    @Sampler(binding = 2) int Sampler1;
    /**
     * [DELTA] (2026-10-30) N3-SIMPLE: el ATLAS DEL CAMPO DE LUZ (el near tier). Va en el slot 6
     * porque es el slot que usa el terreno (`organellium_field.glsl` lee `Sampler6`) => el include se
     * puede usar tal cual, sin duplicar las constantes del anillo.
     */
    @Sampler(binding = 6) int Sampler6;
}
