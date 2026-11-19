// [DELTA] (2026-11-17, noche 9) - Module: neoforge
//
// F15: EL ALBEDO DE CADA BLOQUE, POR SECCION (la materia prima del rebote fino).
//
// QUE ES: para cada muestra del atlas (1 bloque), el color de superficie que refleja la luz. Sale de
// `BlockState.getMapColor` -lo que pinta el MAPA de vanilla- => cada bloque aporta SU color, sin
// tablas y compatible con cualquier mod por construccion. La piedra devuelve gris, la hierba verde,
// el redstone rojo puro.
//
// COMO VIAJA: la CPU lo llena EN LA MISMA PASADA que descubre los emisores (`SectionEmitters.writeSlot`
// ya recorre los 4096 bloques de la seccion; anadir una lectura de MapColor por bloque no abre una
// segunda pasada), queda en este array de host (4 MB) y sube POR SECCION con el MISMO compute de
// subida del cache (`field_upload.csh`, que escribe donde le apunten el binding: aqui, la imagen de
// albedo). Sin imagen nueva de por medio, sin pipeline nuevo, sin tocar el vertex.
//
// EL ALFA DEL ALBEDO ES LA MARCA DE "SUBIDO": la imagen nace sin limpiar, y el splat no puede leer
// basura de una seccion que todavia no subio => `pon` escribe 0xFF000000 y el splat descarta los
// albedos con alfa 0 (la landmine de siempre: una imagen nueva NO esta a cero porque si). (x_x)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * El albedo por seccion (1 muestra por bloque), en el ANILLO de secciones de mundo.
 *
 * <p>Sin estado de Vulkan: solo el array de host y la cola de sucias. La subida la maneja
 * {@link OrganelliumField#uploadAlbedo} con el pipeline de subida del cache.</p>
 */
public final class SectionAlbedo {

    public static final int SECTIONS = OrganelliumField.SLOTS;
    public static final int SAMPLES = OrganelliumField.SAMPLES_PER_SECTION;
    public static final int BYTES = SECTIONS * SAMPLES * Integer.BYTES;

    /** El albedo entero: ARGB con el alfa a 255 (la marca de "subido"). 4 MB de host. */
    private static final int[] DATA = new int[SECTIONS * SAMPLES];

    private static final boolean[] SUCIA = new boolean[SECTIONS];
    private static final int[] QUEUE = new int[SECTIONS];
    private static int colaHead;
    private static int colaCount;
    private static long escrituras;

    /**
     * [DELTA] (2026-11-19, T3) **CUANTAS MUESTRAS LLEVAN ALFA DE TINTE, EN EL MUNDO REAL.**
     *
     * <p>La duda que cierra este contador no es "la formula esta bien" (eso ya lo fija un test): es
     * <b>si en un mundo de verdad hay celdas marcadas</b>. El test unitario construye un estado con
     * `indiceDeTinte` a mano; si en la escena del cristal el numero sale 0, el fallo esta en QUIEN
     * LLAMA (o en el bloque que se lee), no en la GPU, y el readback seria tiempo perdido. Y si sale
     * &gt; 0, el dato existe en el staging y el siguiente sospechoso es el viaje a la imagen.</p>
     *
     * <p>Se lleva INCREMENTAL (en `pon` y en `limpiar`) en vez de recorrer 4 MB cada vez que la
     * telemetria pide `stats()`: el array es grande y la linea del log se imprime cada segundo. (o_-)</p>
     */
    private static long tenidos;

    /** [DELTA] T3-b bis: el log de la primera escritura con tinte (una vez por sesion). */
    private static boolean testigoPon;

    /** [DELTA] T3-d: el log de la primera limpieza que se lleva celdas tintadas por delante. */
    private static boolean testigoLimpieza;

    /** [DELTA] T3-e: el log de la primera escritura NEUTRA que borra una celda tintada. */
    private static boolean testigoPisada;

    /** Lleva `tenidos` al dia. El alfa de tinte es el rango [224, 239] (ver {@link #ALFA_TINTE_BASE}). (o_-) */
    private static void ajustarTenidos(int antes, int ahora) {
        int a = (antes >>> 24) & 0xFF;
        int b = (ahora >>> 24) & 0xFF;
        if (a >= ALFA_TINTE_BASE && a <= ALFA_TINTE_TOPE) {
            tenidos--;
        }
        if (b >= ALFA_TINTE_BASE && b <= ALFA_TINTE_TOPE) {
            tenidos++;
        }
    }

    private SectionAlbedo() {
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): **EL ALFA QUE DICE "ESTA CELDA TINE"** (ESPEJO de
     * {@code ORG_ALFA_TINTE} en `organellium_occlusion.glsl`).
     *
     * <p>El alfa ya era la marca de "subido" (0 = no, 255 = si y neutro). 254 es la misma marca de
     * "subido" con un significado mas: el bloque es TRANSPARENTE Y DE COLOR (el cristal), asi que la
     * luz que lo cruza sale con SU color. El dato no necesita un buffer nuevo: el {@code MapColor} ya
     * viaja aqui, y el shader solo tenia que saber cuando mirarlo.</p>
     */
    /**
     * [DELTA] (2026-11-19) **EL ALFA LLEVA EL INDICE DEL COLOR, NO UN "SI/NO".**
     *
     * <p>Rangos: 0 = sin subir, 255 = subido y neutro, <b>224 + ordinal (0..15)</b> = tine con el color
     * de ese {@code DyeColor}. El shader resuelve el color con una tabla de 16 constantes
     * (`organellium_tinte.glsl`), asi que no hace falta ni un byte mas de VRAM ni tocar la GI (que
     * interpreta {@code rgb == 0} como AIRE y el vidrio tiene que seguir siendo "aire" para ella).</p>
     */
    public static final int ALFA_TINTE_BASE = 224;

    /** El rango [224, 239] es "tine con color": 16 valores, uno por {@code DyeColor}. */
    public static final int ALFA_TINTE_TOPE = 239;

    /**
     * Escribe el albedo de UNA muestra y marca su seccion sucia (para la subida).
     *
     * @param rslot el slot del ANILLO de la seccion (el mismo que los emisores)
     * @param s     la muestra dentro de la seccion (0..4095, el orden (lx, ly, lz) del atlas)
     * @param argb  el {@code MapColor.col} del bloque
     */
    public static void pon(int rslot, int s, int argb) {
        pon(rslot, s, argb, -1);
    }

    /**
     * [DELTA] P10b-1 (2026-11-18): la misma escritura, diciendo si el bloque TINE la luz que lo cruza.
     *
     * <p>{@code tinte} solo tiene sentido para un bloque que deja pasar la luz y tiene color propio
     * (ver {@code VoxelOccupancy.tineLaLuz}): el cristal de color, y de paso el hielo y el slime, que
     * tambien son medios con color. Un cubo opaco no llega aqui con tinte porque la luz muere antes
     * (ponerlo no haria dano, pero seria un dato que miente).</p>
     */
    public static void pon(int rslot, int s, int argb, int tinte) {
        int alfa = tinte < 0 ? 0xFF : ALFA_TINTE_BASE + (tinte & 15);
        int idx = rslot * SAMPLES + s;
        int ahora = (argb & 0x00FFFFFF) | (alfa << 24);
        // [DELTA] (2026-11-19, T3-e) **LA PISADA.** `enArray=0` y la limpieza no toca nada:
        // entonces la celda tintada se escribe y OTRA escritura con -1 (alfa 255) la pisa en el
        // mismo barrido. Aqui se caza la primera: dice el rslot y la muestra, y de donde viene.
        // Si la pisada existe, el problema NO es la GPU ni el shader: es que dos secciones del
        // mundo comparten slot del anillo (mapeo por mascara) y la segunda borra el tinte de la
        // primera. (x_x)
        int previo = (DATA[idx] >>> 24) & 0xFF;
        if (tinte < 0 && previo >= ALFA_TINTE_BASE && previo <= ALFA_TINTE_TOPE && !testigoPisada) {
            testigoPisada = true;
            net.vulkanmod.Initializer.LOGGER.warn("[SectionAlbedo] PISADA: alfa {} borrado por una "
                    + "escritura neutra en rslot={} s={} | contexto: {}", previo, rslot, s,
                    SectionEmitters.ctx());
            new Throwable("quien pisa").printStackTrace();
        }
        ajustarTenidos(DATA[idx], ahora);          // (o_-) el contador se lleva al dia en la escritura
        DATA[idx] = ahora;
        // [DELTA] (2026-11-19, T3-b bis) **EL TESTIGO DE LA ESCRITURA.** Medido: `tinteVistos=1212` (el
        // indice se calcula) y `tenidos=0` (el contador no sube), asi que el fallo esta ENTRE esas dos
        // lineas. Este log unico dice el rslot, la muestra, el alfa calculado y lo que habia antes: si
        // el alfa sale 235 y `antes` sale 235, el que miente es el contador; si `rslot` no es el de la
        // seccion del cristal, hay una segunda escritura que la pisa. (x_x)
        if (tinte >= 0 && !testigoPon) {
            testigoPon = true;
            net.vulkanmod.Initializer.LOGGER.info("[SectionAlbedo] PRIMER PON TINTE: rslot={} s={} "
                    + "tinte={} alfa={} antes={} idx={}", rslot, s, tinte, alfa,
                    (DATA[idx] >>> 24) & 0xFF, idx);
        }
        if (!SUCIA[rslot]) {
            SUCIA[rslot] = true;
            QUEUE[(colaHead + colaCount) % SECTIONS] = rslot;
            colaCount++;
        }
        escrituras++;
    }

    /** Limpia el albedo de una seccion (la que no tiene chunk: sin datos => sin rebote, no el de otra). */
    public static void limpiar(int rslot) {
        int enTramo = 0;
        for (int i = rslot * SAMPLES; i < (rslot + 1) * SAMPLES; i++) {
            ajustarTenidos(DATA[i], 0);            // (o_-) limpiar tambien descuenta lo que tina
            int al = (DATA[i] >>> 24) & 0xFF;
            if (al >= ALFA_TINTE_BASE && al <= ALFA_TINTE_TOPE) {
                enTramo++;
            }
        }
        // [DELTA] (2026-11-19, T3-d) **QUIEN BORRA LAS CELDAS TINTADAS.** Medido: `enArray=0` y
        // `tenidos=0` mientras `pon` escribe alfa 235 (rslot=0, s=2048). O sea: las celdas se
        // BORRAN despues de escribirse. El unico sitio que las borra es este, y hay que saber
        // desde donde se llama: si es el barrido normal, limpiar una seccion con chunk seria un
        // error de orden; si es un reset, el reset esta tirando trabajo bueno. (x_x)
        if (enTramo > 0 && !testigoLimpieza) {
            testigoLimpieza = true;
            net.vulkanmod.Initializer.LOGGER.warn("[SectionAlbedo] LIMPIEZA que borra {} celdas "
                    + "TINTADAS (rslot={})", enTramo, rslot);
            new Throwable("quien llama a limpiar").printStackTrace();
        }
        java.util.Arrays.fill(DATA, rslot * SAMPLES, (rslot + 1) * SAMPLES, 0);
        if (!SUCIA[rslot]) {
            SUCIA[rslot] = true;
            QUEUE[(colaHead + colaCount) % SECTIONS] = rslot;
            colaCount++;
        }
    }

    /** La siguiente seccion sucia (para la subida), o -1 si no hay. */
    public static int tomarSucia() {
        if (colaCount == 0) {
            return -1;
        }
        int slot = QUEUE[colaHead];
        colaHead = (colaHead + 1) % SECTIONS;
        colaCount--;
        SUCIA[slot] = false;
        return slot;
    }

    /** Una muestra, para el staging de la subida. */
    public static int muestra(int rslot, int s) {
        return DATA[rslot * SAMPLES + s];
    }

    public static String stats() {
        // [DELTA] (2026-11-19, T3-c) **EL CONTADOR Y LA VERDAD, EN LA MISMA LINEA.** El incremento
        // dice 0 y la celda que se acaba de escribir lleva alfa 235: o el contador se desincroniza,
        // o alguien borra el array despues. Contar 1 M de celdas una vez por segundo es gratis y
        // separa las dos cosas: si `enArray` > 0 y `tenidos` = 0, el contador miente; si los dos son
        // 0, se borra. (x_x)
        int enArray = 0;
        for (int v : DATA) {
            int al = (v >>> 24) & 0xFF;
            if (al >= ALFA_TINTE_BASE && al <= ALFA_TINTE_TOPE) {
                enArray++;
            }
        }
        return "albedo[sucias=" + colaCount + " escrituras=" + escrituras
                + " tenidos=" + tenidos + " enArray=" + enArray + "]";
    }

    /**
     * [DELTA] (2026-11-19, T3): cuantas muestras del albedo llevan alfa de TINTE ahora mismo.
     *
     * <p>Es la mitad CPU de la pregunta "el cristal tine": si esto es 0 en una escena con cristal,
     * no hay nada que subir y el readback de la GPU solo puede dar 0. (o_-)</p>
     */
    public static long tenidos() {
        return tenidos;
    }
}
