// [DELTA] (2026-11-14) - Module: neoforge
//
// EL MEDIDOR DE FRAME: QUE SE LLEVA EL TIEMPO, SIN COSTAR TIEMPO.
//
// POR QUE EXISTE: el repo no tenia NINGUN numero de milisegundos. `SondaFrame` cuenta render passes y
// copias (util, pero no dice si el frame tarda 3 ms o 40). Sin eso, tres sesiones seguidas se fueron en
// discutir "que pesa" de oido, y me equivoque dos veces: primero persiguiendo el horneado (28
// secciones/s, el 0,02 % del trabajo) y luego culpando al blur.
//
// QUE MIDE (y que NO):
//   - `dt` = el intervalo REAL entre dos inicios de frame del hilo de render. Incluye TODO: CPU, la
//     espera de la GPU al presentar, GC, y el trabajo de los demas hilos que le quiten CPU. Es el
//     numero que siente el jugador (fps y tirones).
//   - Las PIEZAS son tiempo de CPU MEDIDO DENTRO del frame, con `nanoTime` alrededor de las
//     llamadas. Un `splat` que solo ENCOLA trabajo en la GPU cuenta casi cero aqui: es correcto y hay
//     que leerlo asi. Lo que no es de nadie sale como `resto` = p50 - suma de las piezas. Ese `resto`
//     es la verdad que evita echarle la culpa a la pieza equivocada.
//
// COSTE (por que no se nota): UNA lectura de `nanoTime` por frame (~25 ns) + un punado de sumas de
// long, y por pieza dos lecturas mas. Cero asignaciones dentro del frame (todo son arrays primitivos
// preasignados); solo se construye la linea de log cada 3 s. Con el flag APAGADO, `ON` es
// `static final` => el JIT pliega la rama y el codigo compilado no tiene nada.
//
// COMO SE LEE (una linea cada 3 s, y la del PEOR frame cuando cambia):
//   [perfil] 3.0s frames=1042 fps=306 | p50=3.10 p95=4.40 p99=8.75 max=52.30 ms | tirones=2
//         | campo=1.12 splat=0.31 blur=0.42 escalera=0.02 horneado=0.10 terreno=1.90 | resto=0.98
//   [perfil] PEOR 52.30ms | campo=31.20 splat=18.90 blur=11.00 terreno=2.10 | resto=19.00
//
// ASCII puro. (o_O)
package team.visceral.organellium.render.sonda;

import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] (2026-11-14) El medidor de frame. Ver la cabecera del fichero.
 *
 * <p><b>ENCENDIDO</b>: {@code -Dorganellium.perfil=true} (o el archivo del jugador). Apagado por
 * defecto, como todas las sondas del repo. (o_-)</p>
 */
public final class Perfil {

    /** Apagado por defecto. `static final` a proposito: el JIT pliega todas las ramas. */
    public static final boolean ON = OrganelliumFlags.getBoolean("organellium.perfil", false);

    // ---- LAS PIEZAS (buckets). Anadir una = anadir el nombre y subir N.
    public static final int CAMPO = 0;
    public static final int SPLAT = 1;
    public static final int BLUR = 2;
    public static final int ESCALERA = 3;
    public static final int HORNEADO = 4;
    public static final int TERRENO = 5;
    /** [DELTA] S5-V39 (2026-11-24): el FAR TIER, que corre DENTRO de `campo` y puede ser el tiron. */
    public static final int LEJOS = 6;
    /** [DELTA] S5-V40 (2026-11-24): el CACHE de disco (lee por seccion DENTRO del tick). */
    public static final int CACHE = 7;
    public static final int N = 8;
    private static final String[] NOMBRE = {"campo", "splat", "blur", "escalera", "horneado", "terreno",
        "lejos", "cache"};

    /**
     * Histograma: 0,25 ms por bin hasta 1024 ms (lo que pase de ahi se cuenta aparte).
     *
     * <p>[DELTA] (2026-11-14) ESTABA TOPADO EN 64 ms Y MENTIA. Con 256 bins, en cuanto mas del 5 % de
     * los frames pasaba de 64 ms (la carga del mundo, sin ir mas lejos) el `p95` y el `p99` salian
     * <b>64,13 ms los dos</b>, que es el tope devuelto como si fuera el percentil. Medido: tres
     * corridas seguidas con `p95=64.13 p99=64.13` y un `max` de 138-372 ms — o sea, el p99 real
     * estaba por encima de 100 ms y el instrumento decia 64. 4096 bins = 16 KB estaticos, pagados una
     * vez. (x_x)</p>
     */
    static final int BINS = 4096;
    static final float MS_POR_BIN = 0.25f;

    /** Un frame de mas de esto es un TIRON (25 ms = por debajo de 40 fps). Perilla de lectura. */
    private static final int TIRON_MS = Integer.getInteger("organellium.perfil.tironMs", 25);

    /** Cada cuanto se publica la linea (ms). */
    private static final long CADA_NS =
            Math.max(500L, Long.getLong("organellium.perfil.cadaMs", 3000L)) * 1_000_000L;

    private static final long[] ACUM = new long[N];    // ns del frame EN CURSO
    private static final long[] SUMA = new long[N];    // ns acumulados en la ventana
    private static final long[] PICO = new long[N];    // el maximo de una sola vez en la ventana
    private static final long[] PEOR = new long[N];    // las piezas del PEOR frame de la ventana
    private static final int[] HIST = new int[BINS];

    private static long inicioAnterior;
    private static long ventana;
    private static long frames;
    private static long rebasados;
    private static long tirones;
    private static long publicaciones;
    private static float peorMs;
    private static boolean peorNueva;

    private Perfil() {
    }

    /** `nanoTime` solo si la sonda esta encendida. Devuelve 0 si no, y {@link #suma} lo ignora. */
    public static long t() {
        return ON ? System.nanoTime() : 0L;
    }

    /** Cierra una pieza: suma lo que tardo desde `t0`. (o_-) */
    public static void suma(int pieza, long t0) {
        if (ON && t0 != 0L) {
            ACUM[pieza] += System.nanoTime() - t0;
        }
    }

    /**
     * [DELTA] (2026-11-14) EL FRAME: se llama UNA vez al principio de cada frame del hilo de render.
     *
     * <p>Cierra el frame anterior (que es el que da el `dt` real y el que tiene sus piezas en
     * {@link #ACUM}), lo apunta en el histograma y en los acumuladores, y publica si toca.</p>
     */
    public static void frame() {
        if (!ON) {
            return;
        }
        long ahora = System.nanoTime();
        if (inicioAnterior != 0L) {
            long dt = ahora - inicioAnterior;
            // [DELTA] (2026-11-14) UNA PAUSA NO ES UN TIRON. Si el juego se quedo sin foco, se abrio un
            // menu o el hilo se paro >1 s, ese `dt` no mide el frame: se descarta y se reinicia la
            // ventana (si no, `max` sale con 8000 ms y el `p99` deja de significar nada).
            if (dt > 1_000_000_000L) {
                ventana = ahora;
                frames = 0;
                rebasados = 0;
                tirones = 0;
                peorMs = 0f;
                peorNueva = false;
                java.util.Arrays.fill(SUMA, 0L);
                java.util.Arrays.fill(PICO, 0L);
                java.util.Arrays.fill(HIST, 0);
                java.util.Arrays.fill(ACUM, 0L);
                inicioAnterior = ahora;
                return;
            }
            float ms = dt / 1_000_000.0f;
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
            if (dt >= TIRON_MS * 1_000_000L) {
                tirones++;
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
        } else {
            ventana = ahora;
        }
        inicioAnterior = ahora;
        java.util.Arrays.fill(ACUM, 0L);
    }

    /** Las piezas ordenadas de MAS a MENOS (lo que traga primero). Indices en un array reusado. */
    private static final int[] ORDEN = new int[N];

    /**
     * [DELTA] (2026-11-14) REINICIA LA VENTANA. Lo llama el modo `perfil` del banco al empezar el
     * barrido, y hace falta: sin esto la sesion mide tambien la CARGA DEL MUNDO (el peor frame medido
     * fue de 479 ms con `campo=151`) y el p50/p99 de una prueba de 3 minutos quedaria contaminado por
     * los primeros 20 segundos. Con el reinicio, la linea dice exactamente lo que paso DURANTE la
     * escena. (o_-)
     */
    public static void reiniciar() {
        if (!ON) {
            return;
        }
        inicioAnterior = 0L;
        ventana = 0L;
        frames = 0;
        rebasados = 0;
        tirones = 0;
        publicaciones = 0;
        peorMs = 0f;
        peorNueva = false;
        java.util.Arrays.fill(ACUM, 0L);
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
        java.util.Arrays.fill(PEOR, 0L);
        java.util.Arrays.fill(HIST, 0);
    }

    private static void publicar(long ahora) {
        if (frames <= 0) {
            ventana = ahora;
            return;
        }
        float seg = (ahora - ventana) / 1_000_000_000.0f;
        float p50 = percentil(0.50f);
        float p95 = percentil(0.95f);
        float p99 = percentil(0.99f);

        // La media por frame de cada pieza, en ms.
        float[] ms = new float[N];
        float sumaMs = 0f;
        for (int i = 0; i < N; i++) {
            ms[i] = SUMA[i] / (float) frames / 1_000_000.0f;
            sumaMs += ms[i];
            ORDEN[i] = i;
        }
        // Insercion: 6 elementos, se hace una vez cada 3 s.
        for (int i = 1; i < N; i++) {
            int v = ORDEN[i];
            int j = i - 1;
            while (j >= 0 && ms[ORDEN[j]] < ms[v]) {
                ORDEN[j + 1] = ORDEN[j];
                j--;
            }
            ORDEN[j + 1] = v;
        }

        StringBuilder sb = new StringBuilder(256);
        sb.append(String.format(java.util.Locale.ROOT,
                "[perfil] %.1fs frames=%d fps=%.0f | p50=%.2f p95=%.2f p99=%.2f max=%.2f ms "
                        + "| tirones=%d (>%d ms) |",
                seg, frames, frames / Math.max(seg, 0.001f), p50, p95, p99, peorMs, tirones, TIRON_MS));
        for (int k = 0; k < N; k++) {
            int i = ORDEN[k];
            sb.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i], ms[i]));
        }
        sb.append(String.format(java.util.Locale.ROOT, " | resto=%.2f", Math.max(0f, p50 - sumaMs)));
        net.vulkanmod.Initializer.LOGGER.info(sb.toString());

        if (peorNueva) {
            float sp = 0f;
            for (int i = 0; i < N; i++) {
                sp += PEOR[i] / 1_000_000.0f;
            }
            StringBuilder w = new StringBuilder(160);
            w.append(String.format(java.util.Locale.ROOT, "[perfil] PEOR %.2fms |", peorMs));
            for (int k = 0; k < N; k++) {
                int i = ORDEN[k];
                float v = PEOR[i] / 1_000_000.0f;
                if (v > 0.005f) {
                    w.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i], v));
                }
            }
            w.append(String.format(java.util.Locale.ROOT, " | resto=%.2f", Math.max(0f, peorMs - sp)));
            net.vulkanmod.Initializer.LOGGER.info(w.toString());
            peorNueva = false;
        }

        publicaciones++;
        frames = 0;
        rebasados = 0;
        tirones = 0;
        peorMs = 0f;
        ventana = ahora;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
        java.util.Arrays.fill(HIST, 0);
    }

    /** El percentil del histograma (sin ordenar nada). (o_-) */
    private static float percentil(float fraccion) {
        return percentil(HIST, frames + rebasados, fraccion);
    }

    /**
     * [DELTA] (2026-11-14) El percentil de un histograma cualquiera: lo unico con aritmetica no obvia
     * de la sonda, y por eso lo que `PerfilTest` comprueba con histogramas sinteticos.
     *
     * @param hist   los bins (cada uno con su numero de frames)
     * @param total  frames contados (incluye los que se salieron del rango)
     * @param f      la fraccion (0.5 = mediana)
     */
    static float percentil(int[] hist, long total, float fraccion) {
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

    /** Cuantas lineas se han publicado (para una puerta que exija evidencia). (o_-) */
    public static long publicaciones() {
        return publicaciones;
    }

    /** El pico de una pieza en la ventana, en ms (telemetria de otras sondas). (o_-) */
    public static float picoMs(int pieza) {
        return PICO[pieza] / 1_000_000.0f;
    }
}