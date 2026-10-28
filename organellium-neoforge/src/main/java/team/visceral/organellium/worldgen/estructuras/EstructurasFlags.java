// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// Banderas del frente ESTRUCTURAS (S4). Todas leen UNA vez en el inicializador de
// clase: el JIT pliega la constante y el costo con la bandera apagada es cero.
//
// Regla de la casa: ninguna de estas banderas cambia el default de una anterior, y
// todas nacen APAGADAS. Se encienden desde el stack (docs/plans/stacks.md). (o_-)
package team.visceral.organellium.worldgen.estructuras;

public final class EstructurasFlags {

    /** E1: registro de plantillas (paleta de estados + tabla de rotacion/espejo) en VRAM. */
    private static final boolean PLANTILLAS_VRAM =
            Boolean.getBoolean("organellium.estructuras.plantillas.vram");

    /** E2: kernel de START por celda con halo (posicion de estructura como producto). */
    private static final boolean GPU_START =
            Boolean.getBoolean("organellium.estructuras.gpu.start");

    /**
     * Gate de paridad EXACTA (E2). Compara el producto GPU contra la ruta vanilla
     * (`StructurePlacement.isStructureChunk`) sobre una region fija al arrancar el mundo
     * y escribe `[estructuras] difs=..`. Es aritmetica entera: un dif es un bug. (mu_mu)
     */
    private static final boolean PARIDAD =
            Boolean.getBoolean("organellium.estructuras.paridad");

    /** E3: REFERENCES desde el indice de starts (sin WorldGenRegion, sin espera). */
    private static final boolean GPU_REFS =
            Boolean.getBoolean("organellium.estructuras.gpu.refs");

    /** Lado de la celda EN CHUNKS (16 = 256 chunks por despacho). */
    private static final int LADO_CELDA =
            Math.max(1, Integer.getInteger("organellium.estructuras.celda", 16));

    /** Halo de la reticula. 8 = el radio que exige `createReferences` (17x17). */
    private static final int HALO =
            Math.max(0, Integer.getInteger("organellium.estructuras.halo", 8));

    /** Radio (en chunks) de la region de paridad. 16 => 33x33 = 1089 chunks. */
    private static final int RADIO_PARIDAD =
            Math.max(1, Integer.getInteger("organellium.estructuras.paridad.radio", 16));

    /** Tope de entradas del indice de starts por nivel (evita crecer sin limite). */
    private static final int INDICE_MAX =
            Math.max(1024, Integer.getInteger("organellium.estructuras.indice.max", 200_000));

    /**
     * Sondeo de la espera de REFERENCES: con esto encendido se mide el tiempo de pared de
     * cada SR y se publica `[refs] ... espera_ms=..`. Sonda de la casa: flag propio. (o_o)
     */
    private static final boolean REFS_PROBE =
            Boolean.getBoolean("organellium.estructuras.refs.probe");

    private EstructurasFlags() {
    }

    public static boolean plantillasVram() {
        return PLANTILLAS_VRAM;
    }

    public static boolean gpuStart() {
        return GPU_START;
    }

    public static boolean paridad() {
        return PARIDAD;
    }

    public static boolean gpuRefs() {
        return GPU_REFS;
    }

    public static int ladoCelda() {
        return LADO_CELDA;
    }

    public static int halo() {
        return HALO;
    }

    public static int radioParidad() {
        return RADIO_PARIDAD;
    }

    public static int indiceMax() {
        return INDICE_MAX;
    }

    public static boolean refsProbe() {
        return REFS_PROBE;
    }

    /** Una linea con el estado de TODAS las banderas (L9: el valor tiene que estar en el log). (^o^) */
    public static String describe() {
        return "plantillas.vram=" + PLANTILLAS_VRAM
                + " gpu.start=" + GPU_START
                + " gpu.refs=" + GPU_REFS
                + " refs.sombra=" + refsSombra()
                // [DELTA] (2026-10-28) La piramide se publica AQUI (arranque) y no solo al final: un
                // brazo que se atasca nunca llega al final, y sin este dato no se puede distinguir
                // "la bandera no llego" de "la bandera llego y no basto". (x_x)
                + " piramide.ss8=" + Boolean.parseBoolean(System.getProperty("organellium.piramide.ss8", "true"))
                + " piramide.blender=" + Boolean.getBoolean("organellium.piramide.blender.opcional")
                // [DELTA] (2026-10-28) Y el CONTADOR de rebajas: sin el, "rebajo 6 requisitos" y
                // "no rebajo ninguno" son indistinguibles desde el log de un run que no termina.
                + " piramide.rebajas=[" + team.visceral.organellium.worldgen.piramide.PiramideSS8.resumen() + "]"
                + " paridad=" + PARIDAD
                + " celda=" + LADO_CELDA
                + " halo=" + HALO
                + " radioParidad=" + RADIO_PARIDAD
                + " refs.probe=" + REFS_PROBE;
    }

    /**
     * [DELTA] (2026-10-28) EL CONTRATO NUEVO: en vez de declinar cuando falta un vecino, cubrirlo.
     *
     * <p>Default OFF: el camino viejo (declinar => vanilla) sigue siendo el de produccion mientras el
     * candado `SS @ 8` este puesto, porque ahi vanilla SI tiene a los vecinos. Solo tiene sentido con
     * `-Dorganellium.piramide.ss8=false`, y entonces es OBLIGATORIO: sin esto, declinar mata el
     * worldgen (medido: `IllegalStateException: Requested chunk unavailable`, atasco al 0 %).</p>
     */
    public static boolean refsSombra() {
        return Boolean.getBoolean("organellium.estructuras.refs.sombra");
    }
}