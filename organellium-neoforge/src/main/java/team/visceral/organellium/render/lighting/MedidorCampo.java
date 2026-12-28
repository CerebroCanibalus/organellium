// [DELTA] LUMINA (2026-12-01) - EL MEDIDOR DEL CAMPO: QUE PIEZA DE LUMINA SE LLEVA EL FRAME.
//
// POR QUE EXISTE. El General reporta "aun hay lag, sobre todo al moverme entre varios chunks" y no
// habia UN numero que dijera que pieza lo paga. `Perfil` (render/sonda) exige el flag
// `organellium.perfil` y solo separa `campo` como un bloque: dentro de el viven SIETE cosas que se
// arreglan distinto (el barrido de la grilla, el de emisores, la subida de validez, el cache de
// disco, el horneado, el far tier, el splat y el blur). Con `campo=72 ms` no se sabe cual.
//
// QUE MIDE, Y COMO. Cada pieza se cierra con DOS lecturas de `nanoTime` (25 ns cada una). Nueve
// piezas por frame son ~450 ns sobre un frame de 16 ms = 0,003 %: se puede dejar ENCENDIDO siempre,
// que es lo que pide el General ("un medidor ligero integrado, sin flags que recordar"). Lo que se
// publica cada 3 s:
//
//   [campo] 3.0s frames=90 | LUMINA p50=0.72 p99=4.10 max=72.00 ms
//         | media: grilla=0.12 emisores=0.31 validez=0.02 cache=0.04 horneado=0.08 lejos=0.01
//                  splat=0.02 blur=0.01 sucio=0.00
//         | pico(72.00ms): grilla=44.80 emisores=26.10 | peor=grilla
//
//   `LUMINA` = la rebanada completa del frame (la suma de las piezas). `pico` = el frame mas caro de
//   la ventana y SU reparto: es el numero que responde "por que se siente el tiron". `peor` = la
//   pieza que mas pesa en esa media. Lo que dure el tick y no tenga pieza no se publica: mejor un
//   hueco declarado que un `resto` que se come lo que nadie miro.
//
// LO QUE ESTE MEDIDOR NO PUEDE DECIR (declarado): la GPU. Todo esto es CPU del hilo de render; un
// compute que solo ENCOLA cuenta ~0. El coste de GPU del horneado y del splat sigue SIN MEDIR (hace
// falta timestamp query, otro trabajo).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] LUMINA (2026-12-01) El medidor del campo. Encendido SIEMPRE: su coste es de nanosegundos
 * y su valor es que no hay que recordar ningun flag para saber quien paga el frame. (o_-)
 */
public final class MedidorCampo {

    // ---- LAS PIEZAS. Anadir una = anadir el nombre y subir N. ----
    /** El barrido de la grilla de ocupacion (`VoxelOccupancyBuffer.tick`). (o_-) */
    public static final int GRILLA = 0;
    /** El barrido de emisores (`SectionEmitters.tick`). (o_-) */
    public static final int EMISORES = 1;
    /** La subida de la validez y la textura de la grilla. (o_-) */
    public static final int VALIDEZ = 2;
    /** El cache de disco (`uploadCached`: 32 KB por seccion DENTRO del frame). (o_-) */
    public static final int CACHE = 3;
    /** El horneado (drenado de la cola + dispatches). (o_-) */
    public static final int HORNEADO = 4;
    /** El far tier (gather + rebote). (o_-) */
    public static final int LEJOS = 5;
    /** El splat de la luz dinamica. (o_-) */
    public static final int SPLAT = 6;
    /** El blur del composito. (o_-) */
    public static final int BLUR = 7;
    /**
     * [DELTA] LUMINA PERF (2026-12-02) **MARCAR SUCIO, EN TRES MOTIVOS.**
     *
     * <p>POR QUE SE PARTIO: la pieza unica `sucio` dio 252,97 ms en UN frame del arranque (medido,
     * `lago-final` 11:58:35). Saber que "marcar" cuesta 253 ms no dice donde esta el arreglo: caben
     * tres culpables muy distintos -el marco entero de la primera vez, la capa que entra al mover la
     * caja, o la contabilidad de la cola- y cada uno se arregla de otra forma. Y si el numero sale de
     * ESPERAR el candado que tiene el hilo del servidor (los `fill` de la escena meten miles de
     * eventos de bloque), el arreglo no es optimizar el bucle: es no compartir el candado.</p>
     *
     * <p>Se miden por separado: {@link #SUCIO_TODO} (las 8.000 de la primera vez),
     * {@link #SUCIO_MUEVE} (la capa que entra) y {@link #SUCIO_COLA} (cancelar pendientes + volcar
     * las diferidas). {@link #SUCIO_ESPERA} es el tiempo que se pasa DENTRO del candado antes de
     * entrar: si esa pieza se lleva el pico, el trabajo no es nuestro. (x_x)</p>
     */
    public static final int SUCIO_TODO = 8;
    /** La capa que ENTRA al mover la caja (`markDirtyOnBoxMove`). (o_-) */
    public static final int SUCIO_MUEVE = 9;
    /** La contabilidad de la cola al moverse (`cancelarPendientesReasignados` + `volcarDiferidas`). (o_-) */
    public static final int SUCIO_COLA = 10;
    /** Lo que se ESPERA el candado de la cola (lo tiene el hilo del servidor con los eventos de bloque). (x_x) */
    public static final int SUCIO_ESPERA = 11;
    // [DELTA] DISECCION (2026-12-20): piezas que faltaban para cerrar el reparto de LUMINA en CPU.
    // MEDIDO en el A/B contra Sodium: `[campo]` publicaba ~0,5 ms de piezas pero `Perfil.campo`
    // (el tick entero) media ~0,34 ms y `resto` se comia el trabajo no cronometrado. Estas siete
    // son los tramos que quedaban sin dueno: subidas de albedo, mascara, guardado del cache,
    // envios de fuentes/sombras, pase de sombra CPU, cambios de bloque pendientes y publicar. (o_-)
    /** La subida del albedo (`uploadAlbedo`). (o_-) */
    public static final int ALBEDO = 12;
    /** La mascara de tiles validos y la eleccion de mascara del splat. (o_-) */
    public static final int MASCARA = 13;
    /** El guardado del cache (`saveToCache`: barrido + readback). (o_-) */
    public static final int GUARDAR = 14;
    /** Los envios de fuentes dinamicas y de sombras de entidad. (o_-) */
    public static final int ENVIOS = 15;
    /** El pase de sombra de entidades en CPU (`shadowEntities`). (o_-) */
    public static final int SOMBRA = 16;
    /** Los cambios de bloque pendientes (`applyPendingBlockChanges`). (o_-) */
    public static final int CAMBIOS = 17;
    /** `OrganelliumField.publishToShaders` (transiciones + bind). (o_-) */
    public static final int PUBLICAR = 18;
    /** La telemetria periodica del campo (construye la linea de 30 numeros). (o_-) */
    public static final int TELEMETRIA = 19;
    /**
     * [DELTA] DISECCION (2026-12-20): el trabajo del tick del campo que NO esta en ninguna pieza
     * medida. Se calcula en `OrganelliumField.tick` como (tiempo del tick - suma de piezas que
     * corrieron dentro). Si sale grande, hay codigo sin dueno; si sale ~0, el reparto esta cerrado. (o_-)
     */
    public static final int RESTO = 20;
    /** [DELTA] DISECCION (2026-12-20): la camara/mirada del tick (incluye volcado de diferidas). (o_-) */
    public static final int MIRADA = 21;
    /** [DELTA] DISECCION (2026-12-20): la decision de dormir el composito. (o_-) */
    public static final int DECISION = 22;
    /** [DELTA] DISECCION (2026-12-20): probeAlbedo + binds + BrickAtlasGpu.tick. (o_-) */
    public static final int ACCESORIOS = 23;
    /** [DELTA] DISECCION (2026-12-20): las marcas de timestamp (`vkCmdWriteTimestamp`). (o_-) */
    public static final int MARCAS_GPU = 24;
    /** [DELTA] DISECCION (2026-12-20): DynLightSource.update + DynLightUniforms.update. (o_-) */
    public static final int DYN = 25;
    /** [DELTA] DISECCION (2026-12-20): FrustumCampo.actualizar (matrices del volumen de vision). (o_-) */
    public static final int FRUSTUM = 26;
    /** [DELTA] DISECCION (2026-12-20): SunShadow.bindCascades + captura de camara/sol. (o_-) */
    public static final int SUN = 27;
    /** [DELTA] DISECCION (2026-12-20): OrganelliumField.setOrigin. (o_-) */
    public static final int ORIGEN = 28;
    /** [DELTA] DISECCION (2026-12-20): ResidenciaAtlas.flush (fin del tick del campo). (o_-) */
    public static final int ATLAS = 29;
    /** Cuantas piezas hay. (o_-) */
    public static final int N = 30;
    private static final String[] NOMBRE = {"grilla", "emisores", "validez", "cache", "horneado",
        "lejos", "splat", "blur", "sucioTodo", "sucioMueve", "sucioCola", "sucioEspera",
        "albedo", "mascara", "guardar", "envios", "sombra", "cambios", "publicar", "telemetria",
        "resto", "mirada", "decision", "accesorios", "marcasGpu", "dyn", "frustum", "sun",
        "origen", "atlas"};

    /**
     * Histograma del TOTAL por frame: 0,25 ms por bin hasta 128 ms.
     *
     * <p>Topado a 128 ms a proposito: el pico patologico del campo medido el 24-11 fue 199 ms, pero
     * el interes es el REGIMEN (p50/p99). Lo que pase de 128 se cuenta en `rebasados` y se dice, en
     * vez de devolver el tope como si fuera el percentil (landmine del 14-11: `p95=64.13` con un
     * max de 372). (x_x)</p>
     */
    static final int BINS = 512;
    static final float MS_POR_BIN = 0.25f;
    /** Cada cuanto se publica la linea. (o_-) */
    private static final long CADA_NS =
            Math.max(1000L, Long.getLong("organellium.campo.cadaMs", 3000L)) * 1_000_000L;

    private static final long[] ACUM = new long[N];    // ns del frame EN CURSO
    private static final long[] SUMA = new long[N];    // ns acumulados en la ventana
    private static final long[] PICO = new long[N];    // el maximo de una sola vez en la ventana
    private static final long[] PEOR = new long[N];    // las piezas del frame mas caro
    private static final int[] HIST = new int[BINS];

    private static long inicioAnterior;
    private static long ventana;
    private static long frames;
    private static long rebasados;
    private static long publicaciones;
    private static long ventanas;
    private static float peorMs;
    private static boolean peorNueva;

    private static final int[] ORDEN = new int[N];
    /** Medias de la ULTIMA ventana publicada (no de la que corre). (o_-) */
    private static final float[] MEDIA = new float[N];
    private static final java.lang.StringBuilder SB = new java.lang.StringBuilder(320);

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>EL TIRON, FRAME A FRAME (`organellium.sonda.tirones`).</b>
     *
     * <p><b>POR QUE HACE FALTA OTRO INSTRUMENTO</b>: la linea `[campo]` es una ventana de 3 s, y
     * ademas DESCARTA el primer frame cuando entre frames pasa mas de un segundo ("una pausa no es un
     * frame de juego"). El tiron de ENTRAR AL MUNDO es exactamente eso: un frame larguisimo detras de
     * una pausa larga, asi que el `max` de `[campo]` no lo ve nunca (y por eso el 119 ms del 24-11 se
     * midio con otra cosa).</p>
     *
     * <p>Aqui se publica CADA frame que pase del umbral, con las piezas de ese frame y la parte que no
     * es nuestra (`resto = dt - LUMINA`), que es lo que dice si el tiron es de LUMINA o del mesher, de
     * los chunks o del propio arranque. Es un flag porque en un arranque normal salen decenas:
     * {@code organellium.sonda.tirones=25} (ms; 0 = apagado, el default). (x_x)</p>
     */
    private static final float TIRON_MS =
            team.visceral.organellium.glue.config.OrganelliumFlags.getFloat(
                    "organellium.sonda.tirones", 0.0f);
    /** Tope de lineas por sesion: un arranque con el umbral bajo puede tirar cientos. (o_-) */
    private static final int TIRON_LINEAS = 200;
    private static long tirones;
    private static long tironesCallados;

    private MedidorCampo() {
    }

    /** `nanoTime`. SIEMPRE (no hay flag): el coste es el de una lectura de reloj. (o_-) */
    public static long t() {
        return System.nanoTime();
    }

    /** [DELTA] DISECCION (2026-12-20): suma de lo acumulado en el frame en curso (para el RESTO). (o_-) */
    public static long totalAcum() {
        long s = 0L;
        for (int i = 0; i < N; i++) {
            s += ACUM[i];
        }
        return s;
    }

    /** Cierra una pieza desde `t0`. (o_-) */
    public static void suma(int pieza, long t0) {
        if (t0 != 0L) {
            ACUM[pieza] += System.nanoTime() - t0;
        }
    }

    /**
     * Apunta nanosegundos DIRECTOS a una pieza. Es de paquete y existe para el gate: sin esto, el
     * medidor solo se puede probar con un hilo y `nanoTime` reales, o sea nunca con numeros
     * conocidos. (o_-)
     */
    static void apuntaNs(int pieza, long ns) {
        if (pieza >= 0 && pieza < N && ns > 0L) {
            ACUM[pieza] += ns;
        }
    }

    /**
     * Cierra el frame. Se llama UNA vez por frame, al final del hook que ya corre una vez por frame
     * (`VulkanDynLightFeed.onRenderLevelStage`), o sea DESPUES de las dos ticks y de la publicacion.
     *
     * <p>El total es la suma de las piezas: `resto` no se inventa, sale de la diferencia con lo que
     * dure el tick completo (que el llamante apunta con {@link #sumaTick(long)}). (o_-)</p>
     */
    public static void frame() {
        long ahora = System.nanoTime();
        if (ventana == 0L) {
            // [DELTA] LUMINA PERF (2026-12-02): la PRIMERA ventana nacia en 0 (el origen de los
            // tiempos) y su linea publicaba "46505.5s": un instrumento que miente en la primera linea
            // ensena a no creerse las demas. (x_x)
            ventana = ahora;
        }
        long total = 0L;
        for (int i = 0; i < N; i++) {
            total += ACUM[i];
        }
        // [DELTA] LUMINA PERF (2026-12-02): EL TIRON SE MIDE ANTES DEL DESCARTE POR PAUSA.
        // El frame de "entrar al mundo" llega justo despues de un hueco de segundos: si se midiera
        // despues del `if` de abajo, seria justo el que se tira a la basura. (x_x)
        if (TIRON_MS > 0f && inicioAnterior != 0L) {
            long dtNs = ahora - inicioAnterior;
            if (dtNs >= (long) (TIRON_MS * 1_000_000f)) {
                logTiron(dtNs, total);
            }
        }
        if (inicioAnterior != 0L && (ahora - inicioAnterior) > 1_000_000_000L) {
            // Una pausa (menu, sin foco, carga) no es un frame de juego: la ventana se reinicia.
            reiniciarVentana(ahora);
        } else if (inicioAnterior != 0L) {
            float ms = total / 1_000_000.0f;
            int bin = (int) (ms / MS_POR_BIN);
            if (bin < 0) {
                bin = 0;
            }
            if (bin >= BINS) {
                rebasados++;
            } else {
                HIST[bin]++;
            }
            if (ms > peorMs) {
                peorMs = ms;
                System.arraycopy(ACUM, 0, PEOR, 0, N);
                peorNueva = true;
            }
            for (int i = 0; i < N; i++) {
                SUMA[i] += ACUM[i];
                if (ACUM[i] > PICO[i]) {
                    PICO[i] = ACUM[i];
                }
            }
            frames++;
            if (ahora - ventana >= CADA_NS) {
                publicar(ahora);
            }
        }
        inicioAnterior = ahora;
        java.util.Arrays.fill(ACUM, 0L);
    }

    /** Una ventana nueva (arranque, pausa o `reiniciar`). (o_-) */
    private static void reiniciarVentana(long ahora) {        ventana = ahora;
        frames = 0;
        rebasados = 0;
        peorMs = 0f;
        peorNueva = false;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
        java.util.Arrays.fill(HIST, 0);
    }

    /** Reinicia todo (lo usa el banco al empezar una escena). (o_-) */
    public static void reiniciar() {
        long ahora = System.nanoTime();
        inicioAnterior = 0L;
        ventana = ahora;                 // la ventana empieza AHORA, no en el origen de los tiempos
        ventanas = 0;
        publicaciones = 0;
        reiniciarVentana(ahora);
        java.util.Arrays.fill(ACUM, 0L);
        java.util.Arrays.fill(PEOR, 0L);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): una linea por frame lento, con el reparto de ESE frame.
     *
     * <p>`dt` es el periodo entre este frame y el anterior (lo que siente el jugador), `LUMINA` la
     * suma de nuestras piezas y `resto` la diferencia: si `resto` se lleva casi todo, el tiron NO es
     * del campo y perseguirlo aqui seria tiempo perdido (landmine 80 y la leccion del 24-11).</p>
     */
    private static void logTiron(long dtNs, long totalNs) {
        tirones++;
        if (tirones > TIRON_LINEAS) {
            tironesCallados++;
            if (tironesCallados == 1L) {
                net.vulkanmod.Initializer.LOGGER.info("[tiron] tope de {} lineas alcanzado; "
                        + "el resto se cuenta en silencio", TIRON_LINEAS);
            }
            return;
        }
        net.vulkanmod.Initializer.LOGGER.info(formatearTiron(tirones, dtNs, ACUM, OrganelliumField.pending(),
                dtNs > 1_000_000_000L));
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): la linea del tiron, como funcion PURA (para el gate).
     *
     * <p>El contrato que fija: `LUMINA` es la suma de las piezas del frame, `resto` es `dt - LUMINA`
     * (lo que NO es nuestro) y una pieza por debajo de 0,05 ms no se nombra. Si algun dia alguien
     * cambia `resto` por otra cosa, el numero que dice "no es del campo" deja de valer y la puerta lo
     * ve. (o_-)</p>
     */
    static String formatearTiron(long n, long dtNs, long[] piezas, int pendientes, boolean pausa) {
        long total = 0L;
        for (int i = 0; i < N; i++) {
            total += piezas[i];
        }
        StringBuilder sb = new StringBuilder(200);
        sb.append(String.format(java.util.Locale.ROOT, "[tiron] #%d dt=%.1f ms | LUMINA=%.1f ms",
                n, dtNs / 1_000_000.0, total / 1_000_000.0));
        for (int i = 0; i < N; i++) {
            float v = piezas[i] / 1_000_000.0f;
            if (v >= 0.05f) {
                sb.append(String.format(java.util.Locale.ROOT, " %s=%.1f", NOMBRE[i], v));
            }
        }
        sb.append(String.format(java.util.Locale.ROOT, " | resto=%.1f | pendientes=%d | pausa=%s",
                (dtNs - total) / 1_000_000.0, pendientes, pausa ? "si" : "no"));
        return sb.toString();
    }

    /** Cuantos tirones se han publicado (telemetria de las corridas). (o_-) */
    public static long tirones() {
        return tirones;
    }

    private static void publicar(long ahora) {
        if (frames <= 0) {
            ventana = ahora;
            return;
        }
        float seg = (ahora - ventana) / 1_000_000_000.0f;
        float p50 = percentil(0.50f);
        float p99 = percentil(0.99f);

        float[] ms = new float[N];
        for (int i = 0; i < N; i++) {
            ms[i] = SUMA[i] / (float) frames / 1_000_000.0f;
            MEDIA[i] = ms[i];
            ORDEN[i] = i;
        }
        // Insercion de 9 elementos, una vez cada 3 s: el orden es "quien traga primero".
        for (int i = 1; i < N; i++) {
            int v = ORDEN[i];
            int j = i - 1;
            while (j >= 0 && ms[ORDEN[j]] < ms[v]) {
                ORDEN[j + 1] = ORDEN[j];
                j--;
            }
            ORDEN[j + 1] = v;
        }

        SB.setLength(0);
        SB.append(String.format(java.util.Locale.ROOT,
                "[campo] %.1fs frames=%d | LUMINA p50=%.2f p99=%.2f max=%.2f ms%s",
                seg, frames, p50, p99, peorMs,
                rebasados > 0 ? (" (+" + rebasados + " sobre " + (int) (BINS * MS_POR_BIN) + "ms)") : ""));
        SB.append(" | media:");
        for (int k = 0; k < N; k++) {
            int i = ORDEN[k];
            if (ms[i] >= 0.005f) {
                SB.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i], ms[i]));
            }
        }
        if (peorNueva) {
            SB.append(String.format(java.util.Locale.ROOT, " | pico(%.2fms):", peorMs));
            for (int k = 0; k < N; k++) {
                int i = ORDEN[k];
                float v = PEOR[i] / 1_000_000.0f;
                if (v >= 0.05f) {
                    SB.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i], v));
                }
            }
        }
        SB.append(" | peor=").append(NOMBRE[ORDEN[0]]);
        net.vulkanmod.Initializer.LOGGER.info(SB.toString());

        ventanas++;
        publicaciones++;
        frames = 0;
        rebasados = 0;
        peorMs = 0f;
        peorNueva = false;
        ventana = ahora;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
        java.util.Arrays.fill(HIST, 0);
    }

    /**
     * El percentil del histograma, sin ordenar nada. Es la unica aritmetica no obvia del medidor y
     * por eso la que un test puede fijar con histogramas sinteticos (landmine 12: nada de gates que
     * nunca fallan, pero el percentil SI se puede probar). (o_-)
     */
    static float percentilDe(int[] hist, long total, float fraccion) {
        if (total <= 0) {
            return 0f;
        }
        long objetivo = (long) Math.ceil(total * fraccion);
        long acc = 0;
        for (int i = 0; i < hist.length; i++) {
            acc += hist[i];
            if (acc >= objetivo) {
                return (i + 0.5f) * MS_POR_BIN;
            }
        }
        return (hist.length + 0.5f) * MS_POR_BIN;
    }

    private static float percentil(float f) {
        return percentilDe(HIST, frames + rebasados, f);
    }

    /** La media de una pieza en la ultima ventana publicada, en ms (para cruzar con otras lineas). (o_-) */
    public static float mediaMs(int pieza) {
        return pieza >= 0 && pieza < N ? MEDIA[pieza] : 0f;
    }

    /** Cuantas lineas se han publicado. (o_-) */
    public static long publicaciones() {
        return publicaciones;
    }

    /** El pico de una pieza en la ventana que corre, en ms. (o_-) */
    public static float picoMs(int pieza) {
        return PICO[pieza] / 1_000_000.0f;
    }

    /** El nombre de una pieza (telemetria de otras clases). (o_-) */
    public static String nombre(int pieza) {
        return pieza >= 0 && pieza < N ? NOMBRE[pieza] : "?";
    }
}
