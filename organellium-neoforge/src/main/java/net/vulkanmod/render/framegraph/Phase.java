// [DELTA] (2026-10-30) - Module: neoforge
//
// LA FASE `WORLD_POST`: el mundo esta dibujado, la mano y la GUI todavia no.
//
// POR QUE: es el punto donde se aplica la niebla (una vez, sobre TODA la imagen del mundo, y
// ANTES de la mano, que no lleva niebla como en vanilla). Antes de esta fase, ese punto era un
// ACCIDENTE ("el primer clear sin color del frame") y el hook de la niebla dependia de el; con la
// fase, el orden del frame queda DECLARADO (docs/plans/frame-graph.md).
package net.vulkanmod.render.framegraph;

public enum Phase {
    FRAME_START,
    MID_RENDER,
    /**
     * [DELTA] (2026-10-30) EL MUNDO ESTA DIBUJADO, LA MANO Y LA GUI TODAVIA NO.
     *
     * <p>Es el punto donde se aplica la niebla: una vez, sobre TODA la imagen del mundo, y ANTES
     * de que se dibuje la mano (que no lleva niebla, como en vanilla). Antes de esta fase, ese
     * punto era un accidente ("el primer clear sin color del frame") y el hook de la niebla
     * dependia de el. Con la fase, el orden del frame queda DECLARADO (ver
     * {@code docs/plans/frame-graph.md}).</p>
     */
    WORLD_POST,
    POST_PROCESS
}
