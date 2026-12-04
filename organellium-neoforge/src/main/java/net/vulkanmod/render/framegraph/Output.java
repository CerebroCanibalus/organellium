// [DELTA] (2026-10-30) - Module: neoforge
//
// EL RECURSO PRESTADO por el motor (`@Output(value = "world", external = true)`).
//
// POR QUE: un pase que dibuja EN SITIO (la niebla, sobre el framebuffer del mundo, antes de la
// mano) escribe en un framebuffer del MOTOR: el grafo no lo crea ni lo destruye, solo lo presta
// (`FrameGraph.bindExternal`). Sin esto, el grafo seria una cadena de targets y la mano (que se
// dibuja despues en el framebuffer del mundo) se quedaria fuera de la cadena.
package net.vulkanmod.render.framegraph;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Output {
    String value();

    Format format() default Format.RGBA16F;

    float scale() default 1.0f;

    float clear() default 0.0f;

    boolean pingpong() default false;

    /**
     * [DELTA] (2026-10-30) EL RECURSO ES PRESTADO POR EL MOTOR (no lo crea el grafo).
     *
     * <p>Lo usa un pase que dibuja EN SITIO, sobre un framebuffer del motor (la niebla, sobre el
     * framebuffer del mundo, antes de la mano). El grafo no le reserva memoria: el motor le presta
     * su imagen y su framebuffer con {@code FrameGraph.bindExternal}.</p>
     */
    boolean external() default false;
}
