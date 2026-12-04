// [DELTA] (2026-10-31) - Module: neoforge
//
// LA DECLARACION DE UN PASE DEL GRAFO.
//
// QUE ES: la fase (cuando corre), el pipeline (que dibuja), el ejecutor (si el pase es codigo Java
// en vez de un blit) y, desde el 31-10, si el pase DIBUJA MEZCLANDO (blend) en vez de escribiendo
// el color entero.
//
// POR QUE EL BLEND (docs/plans/multipass.md, Ruta B): la niebla se aplica EN SITIO, sobre el
// framebuffer del mundo. El camino viejo la escribia con el color leido (una COPIA de pantalla
// completa por frame, ~8,3 MB a 1080p); con blend, el pase emite la fuente y el hardware mezcla
// sobre el attachment que ya esta ahi => cero copias. El blend es PARTE DEL ESTADO DEL PIPELINE
// (no hay dynamic state para el blend en Vulkan core), asi que el grafo tiene que aplicarlo
// alrededor del draw, igual que hace con el viewport.
package net.vulkanmod.render.framegraph;

import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Pass {
    String name();

    Phase phase() default Phase.POST_PROCESS;

    Class<? extends PipelineDefinition> pipeline() default PipelineDefinition.class;

    Class<? extends PassExecutor> executor() default PassExecutor.class;

    /**
     * [DELTA] (2026-10-31) EL PASE MEZCLA (alpha blend clasico: src=SRC_ALPHA,
     * dst=ONE_MINUS_SRC_ALPHA; el alpha del destino NO se toca).
     *
     * <p>Lo usa la niebla: su salida es la fuente del blend (el color del aire y la densidad), y
     * el hardware la mezcla con el attachment del mundo. Ver {@code docs/plans/multipass.md}.</p>
     */
    boolean blend() default false;
}
