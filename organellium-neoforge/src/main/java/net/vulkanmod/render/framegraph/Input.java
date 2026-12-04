// [DELTA] (2026-10-30) - Module: neoforge
//
// EL SLOT EXPLICITO de una entrada (`@Input(value = "nieblaLuz", slot = 6)`).
//
// POR QUE: el slot de una textura es una propiedad del PIPELINE (el nombre del sampler: el
// `Sampler6` va al slot 6, como en el terreno), no del orden en que se declaren los campos del
// pase. Con el numerado secuencial, un pase que usa el slot 6 (el atlas de la luz) no se puede
// expresar: el grafo lo pondria en el 2.
package net.vulkanmod.render.framegraph;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Input {
    String value();

    /**
     * [DELTA] (2026-10-30) EL SLOT DE LA TEXTURA (0, 1, 2...), o -1 (el defecto) = el siguiente
     * libre, segun el orden de los campos.
     *
     * <p>POR QUE: el slot de una textura es una propiedad del PIPELINE (el nombre del sampler: el
     * `Sampler6` va al slot 6, como en el terreno), no del orden en que se declaren los campos del
     * pase. Con el numerado secuencial, un pase que usa el slot 6 (el atlas de la luz) no se puede
     * expresar: el grafo lo pondria en el 2.</p>
     */
    int slot() default -1;
}
