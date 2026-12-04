// [DELTA] (2026-10-30) - Module: neoforge
//
// NUESTRO GRAFO ("organellium"): el camino canonico de los pases propios.
//
// POR QUE UN GRAFO PROPIO Y NO EL DEL VENDOR: el del vendor (`RadianceGraph`) es de los shader
// packs (radiance, plugins) y vive en la fase POST_PROCESS (el final del frame). La niebla va en
// la fase WORLD_POST (antes de la mano) => necesita su propio grafo, con su propia fase.
//
// EL KILL-SWITCH: `organellium.render.grafo` (0 = el camino imperativo de siempre, 1 = el grafo).
// El defecto es el IMPERATIVO hasta que la puerta se cierre (la captura con la niebla encendida
// tiene que ser IDENTICA con el grafo y sin el). Ver docs/plans/frame-graph.md, B.3.
package team.visceral.organellium.render.graph;

import net.vulkanmod.render.framegraph.FrameGraph;
import net.vulkanmod.render.framegraph.FrameGraphImpl;
import team.visceral.organellium.render.fog.NieblaPass;

public final class OrganelliumGraph implements FrameGraphImpl {
    private static final OrganelliumGraph INSTANCE = new OrganelliumGraph();
    private static FrameGraph graph;

    /**
     * [DELTA] (2026-10-30) LA INSTANCIA (el grafo es un singleton: el motor lo pide cada frame).
     */
    public static OrganelliumGraph instancia() {
        return INSTANCE;
    }

    @Override
    public FrameGraph get() {
        if (graph == null) {
            graph = FrameGraph.fromPasses("organellium", NieblaPass.class);
        }
        return graph;
    }

    @Override
    public void dispose() {
        if (graph != null) {
            graph.dispose();
            graph = null;
        }
    }

    /**
     * [DELTA] (2026-10-30) El camino por el grafo esta encendido?
     *
     * <p><b>DEFECTO = SI (el grafo)</b>: la puerta se cerro el 30-10 (la diferencia entre el camino
     * por el grafo y el imperativo es del tamaño del RUIDO del banco: dos corridas del MISMO camino
     * dan 0,04 % de pixeles y el grafo da 0,04 % => la MISMA imagen). Con {@code
     * -Dorganellium.render.grafo=false} se vuelve al camino imperativo (el kill-switch).</p>
     *
     * <p>Y si el grafo no esta listo (el pipeline no se pudo construir) o falla, se cae igual al
     * imperativo: el kill-switch es SUAVE.</p>
     */
    public static boolean habilitado() {
        // [DELTA] (2026-10-31) EL LECTOR CANONICO del repo (`OrganelliumFlags.getBoolean`):
        // "1"/"true"/"yes" = ON, "0"/"false"/cualquier otra cosa = OFF, y si no hay valor, el
        // default (ON). El `!"false".equalsIgnoreCase` anterior trataba CUALQUIER valor que no sea
        // "false" como ON (con el "0" del banco, el kill-switch no apagaba nada: landmine 72).
        return team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean("organellium.render.grafo", true);
    }
}
