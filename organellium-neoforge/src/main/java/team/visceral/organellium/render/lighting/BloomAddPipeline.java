// [DELTA] S4-decies-septies (2026-11-22) - Module: neoforge
package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;
import org.joml.Vector4f;

/**
 * [DELTA] S4-decies-septies (2026-11-22) El pipeline ADITIVO del bloom de LUMINA.
 *
 * <p>Triangulo de pantalla completa sin vertex buffer ({@link VertexFormatRef#NONE}) + un UBO de un
 * vec4 (ganancia y modo) + un sampler (el atlas del bloom). Es la MISMA forma que el compuesto del
 * vendor ({@code KawaseCompositePipeline}: UBO en el binding 0 y samplers detras), que es el unico
 * pase de pantalla completa con sampler que este motor tiene probado. (^o^)</p>
 *
 * <p>EL UBO SE REGISTRA POR NOMBRE DE CAMPO ({@code BloomParams}) desde
 * {@link OrganelliumBloomUniforms#registrar()}, sobre el mapa del vendor y SIN editar el vendor:
 * {@code Uniforms.vec4f_uniformMap} es un mapa publico. Si el nombre no esta registrado, el
 * uniform llega a cero y el efecto es INERTE SIN ERROR (la clase de fallo de la landmine 131), por
 * eso la sonda (modo 1) no depende de el. (o_-)</p>
 */
@GfxPipeline(basePath = "bloom_add", vertex = "bloom_add", fragment = "bloom_add",
        vertexFormat = VertexFormatRef.NONE)
public final class BloomAddPipeline implements PipelineDefinition {

    /** std140: el ORDEN y los tipos tienen que reflejar el bloque GLSL de {@code bloom_add.fsh}. */
    @Ubo(stage = Stage.FRAGMENT, binding = 0)
    static class FragUbo {
        /** x = ganancia, y = modo (0 normal, 1 sonda, 2 atlas crudo), z/w reservados. */
        Vector4f BloomParams;
    }

    /** Nombre de campo GLSL: decide el SLOT de la textura (Sampler0 -> 0). */
    @Sampler(binding = 1) int Sampler0;
}
