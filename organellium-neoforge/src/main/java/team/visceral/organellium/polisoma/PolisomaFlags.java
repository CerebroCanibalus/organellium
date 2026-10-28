// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: banderas del sistema.
//
// POR QUE UN FICHERO DE BANDERAS PROPIO: ADR-0023 deja Ribosoma como el camino CPU (motor +
// via Rust de ores) y Polisoma como el camino GPU NUEVO. Mezclar las banderas de los dos en
// `RibosomeEngine` haria que apagar Polisoma obligara a tocar Ribosoma, y el encargo dice
// explicitamente que `RibosomeEngine` queda INTACTO. Aqui viven solo las de Polisoma. (o_o)
//
// TODAS nacen OFF y se LEEN VIGENTES en cada llamada (landmine 18: un `static final` horneado en
// el init de clase se queda con el valor de antes de que otro codigo lo cambie, y el A/B acaba
// comparando dos veces el mismo brazo). La sonda nace gateada aparte (ley L5: una sonda dentro de
// la ventana que mide miente, y encima se atribuye a la fase). (x_x)
package team.visceral.organellium.polisoma;

/**
 * Banderas de Polisoma. (^o^)
 */
public final class PolisomaFlags {

    /**
     * Bandera principal de Polisoma (plan de emision con CBRNG). Default OFF.
     *
     * <p>ESTADO DECLARADO (corregido 2026-10-28): <b>SI tiene consumidor en juego</b>.
     * {@code MixinPolisomaOre} engancha {@link PolisomaP0#planificar} en {@code OreFeature.place}
     * con cancelacion y declive seguro (bandera OFF, config no elegible o plan nulo => vanilla
     * exacto). Este javadoc decia lo contrario y estaba desactualizado: el consumidor se escribio
     * el mismo dia y la documentacion se quedo atras. La fuente de verdad es el codigo.
     *
     * <p>LO QUE SIGUE FALTANDO no es el enganche, es el KERNEL: la resolucion corre en CPU (P0 es
     * la puerta del contrato). Encenderla mide el camino nuevo completo en CPU, que es justo lo
     * que hay que medir antes de portarlo.
     *
     * <p>OJO, DECLARADO: con la bandera ON <b>el mundo cambia</b> respecto a vanilla (CBRNG). Es el
     * criterio del proyecto: determinismo y fronteras, no igualdad con Mojang. (mu_mu)
     */
    public static final String PLAN = "organellium.polisoma";

    /** Sonda gateada de P0: contadores de emision/resolucion. Default OFF. (o_-) */
    public static final String SONDA = "organellium.polisoma.sonda";

    /** G3.1: `Heightmap.primeHeightmaps` repartido entre hilos. Default OFF. (o_-) */
    public static final String HEIGHTMAP_PAR = "organellium.polisoma.heightmap.par";

    /** G3.1: numero de hilos del reparto (int). Ausente = default del codigo. (mu_mu) */
    public static final String HEIGHTMAP_HILOS = "organellium.polisoma.heightmap.hilos";

    private PolisomaFlags() {
    }

    /** Se lee VIGENTE en cada llamada. (o_O) */
    public static boolean plan() {
        return Boolean.getBoolean(PLAN);
    }

    /** Se lee VIGENTE en cada llamada. (o_O) */
    public static boolean sonda() {
        return Boolean.getBoolean(SONDA);
    }

    /** Se lee VIGENTE en cada llamada. (o_O) */
    public static boolean heightmapPar() {
        return Boolean.getBoolean(HEIGHTMAP_PAR);
    }

    /** Hilos del reparto de heightmaps, acotado a [1, 8]. (x_x) */
    public static int heightmapHilos() {
        int procs = Math.max(1, Runtime.getRuntime().availableProcessors());
        int techo = Math.min(8, procs);
        int pedido = Integer.getInteger(HEIGHTMAP_HILOS, 0);
        if (pedido <= 0) {
            return Math.min(techo, 4);
        }
        return Math.max(1, Math.min(pedido, techo));
    }
}