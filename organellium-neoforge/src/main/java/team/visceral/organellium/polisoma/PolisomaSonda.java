// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: sonda gateada.
//
// LEY L5, EN LA PRIMERA LINEA QUE ESCRIBE: una sonda sin bandera propia contamina la medicion de la
// fase en la que vive (fue el landmine 9: `SONDA_AGUA` colgada de `profiling` leia 1,57 MB por
// celda dentro de la ventana). Aqui la sonda NACE con su bandera (`organellium.polisoma.sonda`,
// default OFF) y el llamador la consulta ANTES de tocar nada.
//
// NO mide tiempo: mide CUENTAS. El tiempo de una fase sin sistema completo no significa nada (ley
// L8: el aislado acusa, no absuelve) y correr el cronometro aqui dentro seria exactamente el probe
// effect que la casa ya pago. Cuando toque medir, lo dira el orquestador con el harness. (mu_mu)
package team.visceral.organellium.polisoma;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Contadores de Polisoma-P0. (^o^)
 */
public final class PolisomaSonda {

    /** Colocaciones que entraron al plan. (o_-) */
    public static final AtomicLong VENAS = new AtomicLong();
    /** Colocaciones que DECLINARON (config no elegible o clave de orden fuera de rango). (o_-) */
    public static final AtomicLong DECLINADAS = new AtomicLong();
    /** Celdas ofrecidas al buffer (incluye las que pierden la resolucion). (mu_mu) */
    public static final AtomicLong OFERTAS = new AtomicLong();
    /** Secciones resueltas. (o_-) */
    public static final AtomicLong SECCIONES = new AtomicLong();
    /** Celdas que quedan con estado propio tras resolver. (o_-) */
    public static final AtomicLong CELDAS = new AtomicLong();
    /** Llamadas a `primeHeightmaps` resueltas por el camino repartido (G3.1). (o_-) */
    public static final AtomicLong HEIGHTMAPS = new AtomicLong();

    /** [DELTA] 28/10 MOTIVOS del declive: sin esto, 127k declinadas no dicen nada. (x_x) */
    public static final AtomicLong DECL_ELEGIBLE = new AtomicLong();
    public static final AtomicLong DECL_CAJA = new AtomicLong();
    public static final AtomicLong DECL_CLAVE = new AtomicLong();

    /** [DELTA] 28/10 TIEMPO: nanos dentro de `planificar` y de la aplicacion. (o_O) */
    public static final AtomicLong NS_PLAN = new AtomicLong();

    // [DELTA] REPARTO DE MENAS (OreFeatureRepartoMixin): predicado vs geometria+escritura.
    public static final AtomicLong NS_DOPLACE = new AtomicLong();
    public static final AtomicLong NS_PREDICADO = new AtomicLong();
    public static final AtomicLong CANDIDATOS = new AtomicLong();
    public static final AtomicLong VENAS_VANILLA = new AtomicLong();
    public static final AtomicLong NS_APLICAR = new AtomicLong();

    private PolisomaSonda() {
    }

    /** true si la sonda esta encendida; se lee VIGENTE en cada llamada. (x_x) */
    public static boolean on() {
        return PolisomaFlags.sonda();
    }

    /** Anota una colocacion resuelta. El llamador solo entra si {@link #on()}. (o_-) */
    public static void vena(int ofertas, int secciones, int celdas) {
        VENAS.incrementAndGet();
        OFERTAS.addAndGet(ofertas);
        SECCIONES.addAndGet(secciones);
        CELDAS.addAndGet(celdas);
    }

    /** Anota una colocacion declinada. (o_-) */
    public static void declinada() {
        DECLINADAS.incrementAndGet();
    }

    /** [DELTA] 28/10 declive CON MOTIVO: 0=elegibilidad, 1=caja, 2=clave. (o_-) */
    public static void declinada(int motivo) {
        DECLINADAS.incrementAndGet();
        if (motivo == 0) {
            DECL_ELEGIBLE.incrementAndGet();
        } else if (motivo == 1) {
            DECL_CAJA.incrementAndGet();
        } else {
            DECL_CLAVE.incrementAndGet();
        }
    }

    /** Anota una llamada de `primeHeightmaps` (G3.1). (o_-) */
    public static void heightmap() {
        HEIGHTMAPS.incrementAndGet();
    }

    /**
     * Reparto de menas: predicado vs geometria+escritura. Publica SIEMPRE (es barata) para que la
     * canaria del pregen no dependa de otra bandera. (o_-)
     */
    public static String reparto() {
        long venas = VENAS_VANILLA.get();
        return "oreReparto venas=" + venas
                + " candidatos=" + CANDIDATOS.get()
                + " candVena=" + (venas == 0L ? 0L : CANDIDATOS.get() / venas)
                + " doPlaceMs=" + (NS_DOPLACE.get() / 1_000_000L)
                + " predicadoMs=" + (NS_PREDICADO.get() / 1_000_000L)
                + " restoMs=" + ((NS_DOPLACE.get() - NS_PREDICADO.get()) / 1_000_000L);
    }

    /** Linea de resumen; vacia si la sonda esta apagada (no se gasta en formatear). (mu_mu) */
    public static String resumen() {
        if (!on()) {
            return "";
        }
        return "[Polisoma] venas=" + VENAS.get() + " declinadas=" + DECLINADAS.get()
                + " [elegible=" + DECL_ELEGIBLE.get() + " caja=" + DECL_CAJA.get()
                + " clave=" + DECL_CLAVE.get() + "]"
                + " ofertas=" + OFERTAS.get() + " secciones=" + SECCIONES.get()
                + " celdas=" + CELDAS.get() + " heightmaps=" + HEIGHTMAPS.get()
                + " planMs=" + (NS_PLAN.get() / 1_000_000L)
                + " aplicarMs=" + (NS_APLICAR.get() / 1_000_000L)
                + " usVena=" + (VENAS.get() == 0L ? 0L
                : (NS_PLAN.get() + NS_APLICAR.get()) / VENAS.get() / 1_000L);
    }
}