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
// segunda pasada), queda en el array de host y sube POR SECCION con el MISMO compute de
// subida del cache (`field_upload.csh`, que escribe donde le apunten el binding: aqui, la imagen de
// albedo). Sin imagen nueva de por medio, sin pipeline nuevo, sin tocar el vertex.
//
// [DELTA] LUMINA PERF (2026-12-02): EL ARRAY DE HOST SON 1 BYTE POR MUESTRA CUANDO NADIE MIRA EL
// COLOR. Con la GI y el rebote apagados (el default) `SectionEmitters` no calcula el MapColor y
// escribe el NEUTRO en todas las celdas: 94 MB de RAM guardaban una constante. Ahora se guarda solo el
// ALFA (31 MB), que es lo unico que viaja siempre (la marca de "subido" y el indice del tinte del
// cristal), y el rgb se entrega como NEUTRO. Al encender el rebote en caliente, `activarColor` aloca
// los 4 bytes y siembra los mismos valores (la imagen de la GPU no cambia). (^_^)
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

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>EL COLOR SOLO SE GUARDA SI ALGUIEN LO MIRA.</b>
     *
     * <p><b>POR QUE EXISTE</b>: este array eran 4 bytes por muestra (125 MB con la caja de 20) y el
     * COLOR que lleva (el {@code MapColor}) solo lo gastan la GI y el rebote fino. Con los dos
     * apagados -el default- {@code SectionEmitters} ni siquiera calcula el MapColor: escribe el NEUTRO
     * {@code 0x7F7F7F} en todas las celdas (ver su comentario de {@code albedoUtil}). O sea que 94 MB
     * de RAM guardaban una CONSTANTE. Aqui se guarda solo el ALFA (1 byte por muestra, 31 MB), que es
     * lo que si viaja siempre: la marca de "subido" y el indice del tinte del cristal.</p>
     *
     * <p><b>EL CONTRATO ES EL MISMO</b>: {@link #muestra} devuelve {@code NEUTRO | alfa}, que es
     * EXACTAMENTE lo que el productor escribia con el color apagado. Si el jugador enciende el rebote
     * en caliente, {@link #activarColor()} pasa a {@link #DATA} copiando esos mismos valores (la
     * imagen de la GPU no cambia ni un byte); a partir de ahi cada seccion que se rebarra trae su
     * color de verdad. (^_^)</p>
     */
    private static final boolean CON_COLOR =
            OrganelliumField.GI_ENABLED || OrganelliumField.BOUNCE_FINE_ENABLED;

    /** El neutro del albedo: el mismo literal que `SectionEmitters` escribe sin color. (o_-) */
    public static final int NEUTRO = 0x7F7F7F;

    /** Lo que ocupa el albedo de host AHORA (4 B/muestra con color, 1 B/muestra sin el). (o_-) */
    public static final int BYTES = SECTIONS * SAMPLES * (CON_COLOR ? Integer.BYTES : 1);

    /** El albedo entero: ARGB con el alfa a 255 (la marca de "subido"). Solo si se usa el color. */
    private static int[] DATA = CON_COLOR ? new int[SECTIONS * SAMPLES] : null;

    /**
     * [DELTA] LUMINA PERF (2026-12-02): el ALFA por muestra (el modo barato: 1 byte).
     *
     * <p>224 + ordinal = tine con ese color, 255 = subido y neutro, 0 = sin subir. Es el UNICO dato
     * del albedo que se usa con la GI y el rebote apagados, porque el tinte del cristal lo lee del
     * alfa y el color que lo acompania es una constante. Se suelta (a null) al activar el color.</p>
     */
    private static byte[][] ALFA = CON_COLOR ? null : new byte[SECTIONS][];

    private static final boolean[] SUCIA = new boolean[SECTIONS];
    /**
     * [DELTA] LUMINA PERF (2026-12-21): que alfa UNIFORME tiene ya la seccion (0 = 255 neutro,
     * tinte+1 = tinte, -1 = desconocido o con celdas distintas). Con esto el barrido de seguridad
     * de 4 secciones/frame no vuelve a llenar ni a marcar sucia una seccion que ya esta igual
     * (`albedo` subia 0,05 ms/frame de subidas repetidas). (o_-)
     */
    private static final int[] UNIFORME = new int[SECTIONS];

    static {
        java.util.Arrays.fill(UNIFORME, -1);
    }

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

    /** [DELTA] T3-aa: el censo de 1 M de celdas en `stats()` (diagnostico, apagado por defecto). */
    private static final boolean CENSO =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.albedo.censo", false);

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
        if (rslot >= 0 && rslot < SECTIONS) {
            UNIFORME[rslot] = -1;              // [DELTA] LUMINA PERF (2026-12-21): deja de ser uniforme (o_-)
        }
        int idx = rslot * SAMPLES + s;
        int ahora = (argb & 0x00FFFFFF) | (alfa << 24);
        // [DELTA] (2026-11-19, T3-e) LA PISADA, quedandose con el ULTIMO contexto: si el alfa se borra
        // despues de escribirse, el log lo dice una vez por sesion (fue el testigo que encontro la
        // colision de slots). Sin stacktrace: en un mundo normal no debe salir nunca. (o_-)
        int previo = alfaDe(idx);
        if (tinte < 0 && previo >= ALFA_TINTE_BASE && previo <= ALFA_TINTE_TOPE && !testigoPisada) {
            testigoPisada = true;
            net.vulkanmod.Initializer.LOGGER.warn("[SectionAlbedo] PISADA: alfa {} borrado por una "
                    + "escritura neutra en rslot={} s={} | contexto: {}", previo, rslot, s,
                    SectionEmitters.ctx());
        }
        ajustarTenidos(previo << 24, ahora);        // (o_-) el contador se lleva al dia en la escritura
        // [DELTA] LUMINA PERF (2026-12-02): en el modo barato solo se guarda el alfa; el rgb es el
        // NEUTRO, que es lo que `SectionEmitters` escribe con el color apagado. (o_-)
        if (DATA != null) {
            DATA[idx] = ahora;
        } else {
            byte[] sec = ALFA[rslot];
            if (sec == null) {
                sec = new byte[SAMPLES];
                ALFA[rslot] = sec;
            }
            sec[s] = (byte) alfa;
        }
        if (!SUCIA[rslot]) {
            SUCIA[rslot] = true;
            QUEUE[(colaHead + colaCount) % SECTIONS] = rslot;
            colaCount++;
        }
        escrituras++;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21) **LLENAR LA SECCION ENTERA SIN 4.096 LLAMADAS A `pon`.**
     *
     * <p>Cuando una seccion no tiene emisores, ni tinte, ni color (el caso comun: aire, piedra,
     * tierra), `SectionEmitters` no necesita escribir bloque a bloque: todas las celdas llevan el
     * MISMO alfa (255 = subido y neutro, o 224+color si toda la seccion tine). Un `Arrays.fill` de
     * 4 KB sustituye a 4.096 llamadas con `alfaDe` + `ajustarTenidos`. El contador `tenidos` se
     * mantiene exacto descontando las celdas tintadas que habia en el tramo. (^o^)</p>
     */
    public static void llenar(int rslot, int argb, int tinte) {
        if (rslot < 0 || rslot >= SECTIONS) {
            return;
        }
        int alfa = tinte < 0 ? 0xFF : ALFA_TINTE_BASE + (tinte & 15);
        boolean nuevoTinte = tinte >= 0;
        // [DELTA] LUMINA PERF (2026-12-21): ya esta exactamente asi (mismo alfa uniforme y mismo
        // rgb neutro) => no se toca ni se marca sucia. (o_-)
        int cod = nuevoTinte ? (tinte + 1) : 0;
        if (UNIFORME[rslot] == cod && argb == NEUTRO) {
            return;
        }
        UNIFORME[rslot] = (argb == NEUTRO) ? cod : -1;
        int idx0 = rslot * SAMPLES;
        int previosTinte = 0;
        if (tenidos > 0 || nuevoTinte) {
            if (DATA != null) {
                for (int i = idx0; i < idx0 + SAMPLES; i++) {
                    int a = (DATA[i] >>> 24) & 0xFF;
                    if (a >= ALFA_TINTE_BASE && a <= ALFA_TINTE_TOPE) {
                        previosTinte++;
                    }
                }
            } else {
                byte[] sec = ALFA[rslot];
                if (sec != null) {
                    for (int i = 0; i < SAMPLES; i++) {
                        int a = sec[i] & 0xFF;
                        if (a >= ALFA_TINTE_BASE && a <= ALFA_TINTE_TOPE) {
                            previosTinte++;
                        }
                    }
                }
            }
        }
        if (previosTinte > 0 && !nuevoTinte && !testigoPisada) {
            testigoPisada = true;
            net.vulkanmod.Initializer.LOGGER.warn("[SectionAlbedo] PISADA: {} celdas tintadas "
                    + "borradas por un llenado neutro en rslot={} | contexto: {}", previosTinte, rslot,
                    SectionEmitters.ctx());
        }
        if (nuevoTinte) {
            tenidos += SAMPLES - previosTinte;
        } else {
            tenidos -= previosTinte;
            if (tenidos < 0) {
                tenidos = 0;
            }
        }
        if (DATA != null) {
            int ahora = (argb & 0x00FFFFFF) | (alfa << 24);
            java.util.Arrays.fill(DATA, idx0, idx0 + SAMPLES, ahora);
        } else {
            byte[] sec = ALFA[rslot];
            if (sec == null) {
                sec = new byte[SAMPLES];
                ALFA[rslot] = sec;
            }
            java.util.Arrays.fill(sec, (byte) alfa);
        }
        if (!SUCIA[rslot]) {
            SUCIA[rslot] = true;
            QUEUE[(colaHead + colaCount) % SECTIONS] = rslot;
            colaCount++;
        }
        escrituras += SAMPLES;
    }

    /** Limpia el albedo de una seccion (la que no tiene chunk: sin datos => sin rebote, no el de otra). */
    public static void limpiar(int rslot) {
        if (rslot >= 0 && rslot < SECTIONS) {
            UNIFORME[rslot] = -1;              // [DELTA] LUMINA PERF (2026-12-21): limpia => ya no uniforme (o_-)
        }
        int enTramo = 0;
        for (int i = rslot * SAMPLES; i < (rslot + 1) * SAMPLES; i++) {
            int al = alfaDe(i);
            if (al >= ALFA_TINTE_BASE && al <= ALFA_TINTE_TOPE) {
                tenidos--;                      // (o_-) limpiar tambien descuenta lo que tina
                enTramo++;
            }
        }
        // [DELTA] (2026-11-19, T3-d) Si una limpieza se lleva celdas tintadas por delante, el log lo
        // dice UNA vez por sesion (sin stacktrace: fue el testigo del diagnostico, no una alarma). (o_-)
        if (enTramo > 0 && !testigoLimpieza) {
            testigoLimpieza = true;
            net.vulkanmod.Initializer.LOGGER.warn("[SectionAlbedo] LIMPIEZA que borra {} celdas "
                    + "TINTADAS (rslot={})", enTramo, rslot);
        }
        if (DATA != null) {
            java.util.Arrays.fill(DATA, rslot * SAMPLES, (rslot + 1) * SAMPLES, 0);
        } else {
            if (ALFA[rslot] != null) {
                java.util.Arrays.fill(ALFA[rslot], (byte) 0);
            }
        }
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

    /**
     * Una muestra, para el staging de la subida de COLOR (la imagen RGBA8, que solo existe cuando la
     * GI/rebote esta encendido).
     *
     * <p>[DELTA] LUMINA PERF (2026-12-02): en el modo barato (GI y rebote apagados) el rgb que se
     * entrega es el {@link #NEUTRO}, que es el mismo que el productor habria escrito. (o_-)</p>
     */
    public static int muestra(int rslot, int s) {
        int idx = rslot * SAMPLES + s;
        return DATA != null ? DATA[idx] : (NEUTRO | (alfaDe(idx) << 24));
    }

    /**
     * La MARCA de una muestra, para el staging de la imagen R8 (la que existe SIEMPRE).
     *
     * <p>[DELTA] MEMORIA (2026-12-10): en el byte BAJO, porque el shader de subida escribe los cuatro
     * componentes de un entero empaquetado y en R8 solo se conserva el primero. 0 = sin subir,
     * 224..239 = tinte, 255 = subido y neutro. (o_-)</p>
     */
    public static int muestraMarca(int rslot, int s) {
        return alfaDe(rslot * SAMPLES + s);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): <b>EL COLOR SE ENCIENDE EN CALIENTE SIN REBARRA EL MUNDO.</b>
     *
     * <p>Se llama al encender el rebote (`OrganelliumField.setBounce(true)`). Aloca el array de ARGB y
     * lo rellena desde el alfa: <b>los valores son los mismos que el modo barato ya entrega</b>
     * ({@code NEUTRO | alfa}), asi que la imagen de la GPU no cambia y no hay que resubir ni una
     * seccion. A partir de aqui, cada seccion que se vuelva a barrer escribe su {@code MapColor} de
     * verdad (el productor mira {@code albedoUtil}).</p>
     *
     * <p>El orden importa: si el productor empezara a escribir colores ANTES de que exista el array,
     * esos colores se perderian (escribiria en el alfa). Por eso esto se llama ANTES de tocar los
     * flags de {@code OrganelliumField}. (x_x)</p>
     */
    public static synchronized void activarColor() {
        if (DATA != null) {
            return;
        }
        int[] nuevo = new int[SECTIONS * SAMPLES];
        for (int i = 0; i < nuevo.length; i++) {
            nuevo[i] = NEUTRO | (alfaDe(i) << 24);
        }
        DATA = nuevo;
        ALFA = null;
        java.util.Arrays.fill(UNIFORME, -1);
        net.vulkanmod.Initializer.LOGGER.info("[SectionAlbedo] color ACTIVADO en caliente: {} MB de "
                + "heap (el modo barato eran {} MB). El rgb de las celdas ya sembradas es el NEUTRO; "
                + "las secciones que se rebarrran traen su color real.", MBf(BYTES), MBf((long) SECTIONS * SAMPLES));
    }

    /** Si el albedo guarda el color de verdad (GI o rebote fino encendidos). (o_-) */
    public static boolean conColor() {
        return DATA != null;
    }

    /** El ALFA de una muestra del array vivo (el dato que SIEMPRE existe). (o_-) */
    private static int alfaDe(int idx) {
        if (DATA != null) {
            return (DATA[idx] >>> 24) & 0xFF;
        }
        // [DELTA] F3 (2026-12-16): el ALFA es POR SECCION y PEREZOSO: una seccion sin dato no ocupa
        // nada (antes eran 31,25 MB planos; con ~2.900 secciones vivas queda en ~12 MB). (o_-)
        byte[] sec = ALFA[idx / SAMPLES];
        return sec == null ? 0 : sec[idx % SAMPLES] & 0xFF;
    }

    private static String MBf(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f", bytes / (1024.0 * 1024.0));
    }

    /**
     * [DELTA] F3 (2026-12-16): LO QUE OCUPA DE VERDAD (la reserva es {@link #BYTES}). El ALFA es por
     * seccion y perezoso: solo cuentan las secciones con dato. Es lo que publica la telemetria. (o_-)
     */
    public static long residentes() {
        if (DATA != null) {
            return (long) DATA.length * Integer.BYTES;
        }
        long n = 0;
        if (ALFA != null) {
            for (byte[] sec : ALFA) {
                if (sec != null) {
                    n += sec.length;
                }
            }
        }
        return n;
    }

    public static String stats() {
        // [DELTA] (2026-11-19, T3-c) **EL CONTADOR Y LA VERDAD, EN LA MISMA LINEA.** El incremento
        // dice 0 y la celda que se acaba de escribir lleva alfa 235: o el contador se desincroniza,
        // o alguien borra el array despues. Contar 1 M de celdas una vez por segundo es gratis y
        // separa las dos cosas: si `enArray` > 0 y `tenidos` = 0, el contador miente; si los dos son
        // 0, se borra. (x_x)
        // [DELTA] (2026-11-19, T3-aa) **EL CENSO DEL ARRAY VA DETRAS DE UN FLAG.** Fue el testigo que
        // desperto el tinte (dijo "el contador dice 0 y el array tambien: los dos brazos corren el
        // MISMO camino"), pero son 1 M de celdas recorridas CADA SEGUNDO en el hilo de render. Barato
        // para un diagnostico, caro para produccion: apagado por defecto y se enciende con
        // `organellium.light.albedo.censo=true` (el archivo del motor). (o_-)
        int enArray = -1;
        if (CENSO) {
            enArray = 0;
            for (int i = 0; i < SECTIONS * SAMPLES; i++) {
                int al = alfaDe(i);
                if (al >= ALFA_TINTE_BASE && al <= ALFA_TINTE_TOPE) {
                    enArray++;
                }
            }
        }
        return "albedo[sucias=" + colaCount + " escrituras=" + escrituras
                + " tenidos=" + tenidos + " enArray=" + enArray
                + " color=" + (DATA != null ? "4B" : "1B") + "]";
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
