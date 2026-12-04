// [DELTA] (2026-10-30) - Module: neoforge
//
// LA NIEBLA, COMO PASE DEL GRAFO (docs/plans/frame-graph.md, Fase B).
//
// QUE ES: la DECLARACION del pase. El grafo sabe (por estos campos) que hay un pase de pantalla
// completa que:
//   - se ejecuta en la fase `WORLD_POST` (el mundo esta dibujado, la mano y la GUI todavia no),
//   - lee el COLOR del mundo (la copia que presto el motor) en el slot 0,
//   - lee la PROFUNDIDAD del mundo (la copia) en el slot 1,
//   - lee el ATLAS DE LA LUZ (el near tier del motor) en el slot 6 (el mismo que el terreno),
//   - y ESCRIBE EN SITIO, sobre el framebuffer del mundo (el recurso prestado).
//
// POR QUE "EN SITIO" Y NO EN UN TARGET DEL GRAFO: el grafo es una cadena de targets y al final se
// presenta el ultimo. Si la niebla escribiera en un target del grafo, la MANO (que se dibuja
// despues, en el framebuffer del mundo) se quedaria fuera de la cadena => al presentar se veria el
// mundo sin niebla. De ahi el recurso externo escribible (`FrameGraph.bindExternal`).
package team.visceral.organellium.render.fog;

import net.vulkanmod.render.framegraph.Input;
import net.vulkanmod.render.framegraph.Output;
import net.vulkanmod.render.framegraph.Pass;
import net.vulkanmod.render.framegraph.Phase;
import net.vulkanmod.render.framegraph.Texture;

/**
 * [DELTA] (2026-10-30) El pase de la niebla en el grafo.
 *
 * <p>El motor le presta los recursos en cada frame (las copias del color y de la profundidad, el
 * atlas de la luz y el framebuffer del mundo); el grafo solo se encarga del ORDEN y del DIBUJO.</p>
 */
@Pass(name = "niebla", pipeline = NieblaPipeline.class, phase = Phase.WORLD_POST)
public final class NieblaPass {
    /** El COLOR del mundo (la copia): slot 0 (`Sampler0` del pipeline). */
    @Input(value = "nieblaColor", slot = 0) Texture color;
    /** La PROFUNDIDAD del mundo (la copia): slot 1 (`Sampler1`). */
    @Input(value = "nieblaDepth", slot = 1) Texture depth;
    /** El ATLAS DE LA LUZ (el near tier): slot 6 (`Sampler6`, el mismo que el terreno). */
    @Input(value = "nieblaLuz", slot = 6) Texture luz;
    /** Se dibuja EN SITIO: el framebuffer del mundo (prestado por el motor). */
    @Output(value = "world", external = true) Texture world;

    /**
     * [DELTA] (2026-10-31) EL PASE MEZCLA (la convencion `blendActivo()` del grafo).
     *
     * <p>Con el camino con blend (docs/plans/multipass.md, Ruta B), el pase NO lee el color del
     * mundo: escribe la fuente del blend y el hardware la mezcla sobre el attachment del mundo
     * (que ya esta ahi) => sin la COPIA de pantalla completa del color.</p>
     *
     * <p>El grafo pregunta esto al CONSTRUIRSE (una vez), asi que el flag de arranque ya esta
     * leido ✓.</p>
     */
    public static boolean blendActivo() {
        return NieblaUniforms.blendActivo();
    }
}
