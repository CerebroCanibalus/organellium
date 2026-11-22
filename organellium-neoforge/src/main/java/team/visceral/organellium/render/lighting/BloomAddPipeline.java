// [DELTA] S4-decies-septies (2026-11-22) - Module: neoforge
package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.shader.pipeline.GfxPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.VertexFormatRef;

/**
 * [DELTA] S4-decies-septies (2026-11-22) El pipeline ADITIVO del bloom de LUMINA.
 *
 * <p>Triangulo de pantalla completa sin vertex buffer ({@link VertexFormatRef#NONE}), igual que el
 * compuesto del vendor: el vertex lleva las posiciones en {@code gl_VertexIndex}, asi que este
 * pipeline no necesita formato de vertice (ni buffer de geometria). (^o^)</p>
 *
 * <p><b>ESTA ES LA SONDA</b>: la fase 1 no declara ni UBO ni sampler a proposito. Si un pipeline
 * vacio (sin descriptores) dibuja, entonces el problema del camino del vendor NO es "un pase de
 * pantalla completa no llega", y la piramide del bloom se puede montar encima sin adivinar. Cuando
 * entre la fuente real se le anaden aqui el UBO (ganancia) y el sampler del atlas del bloom: ese
 * cambio es de este fichero, no del vendor. (o_-)</p>
 */
@GfxPipeline(basePath = "bloom_add", vertex = "bloom_add", fragment = "bloom_add",
        vertexFormat = VertexFormatRef.NONE)
public final class BloomAddPipeline implements PipelineDefinition {
}
