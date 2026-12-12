// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// EL TECHO DE MALLAS EN COLA: ADAPTATIVO Y MALEABLE EN RUNTIME.
//
// QUE ES: el numero que usa `MemBudgetCollector` para dejar de encolar mallas. Mas techo = el
// mesher puede ir mas adelantado (menos espera) y ocupa mas memoria; menos techo = backpressure
// antes y menos memoria. MEDIDO (JFR + `[pipe] pendientes=`): en regimen la cola real de subidas va
// en 18-130 chunks (~16 MB), o sea que los 512 MB de antes eran 32x el pico y nunca se tocaban.
//
// LA REGLA (no es una corazonada, sale del pico medido): techo = 2 x PICO RECIENTE + margen, con
// decaimiento lento (half-life ~700 frames). Una tormenta de chunks sube el pico y sube el techo;
// la calma lo baja sola. Acotado a [128, 1024] chunks = [16, 128] MB.
//
// POR QUE NO BAJAR MAS: por debajo del pico reciente el techo MANDA y frena al mesher; 2x deja
// margen sin volver a los 512. POR QUE NO UN OBJETIVO FIJO: el pico cambia con la escena (vuelo,
// vista, pregen) y un numero cableado miente en cuanto la escena cambia.
//
// MALEABLE EN RUNTIME: `fijar(chunks)` clava un techo (override manual) y `auto()` vuelve al
// controlador; el comando `/organellium chunks <MB|auto>` es su boca. El flag de arranque
// `organellium.chunks.budgetMB` (un valor > 0) fija el techo manual desde el principio.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.chunk.compile.executor;

/**
 * El techo de mallas en cola, adaptativo por pico reciente y maleable en runtime.
 */
public final class PresupuestoMallas {

    /** La estimacion de bytes por malla en cola (espejo del `MemBudgetCollector`). (o_-) */
    public static final long ESTIMADO_POR_CHUNK = 128L * 1024;

    /** Los topes del controlador: 16 MB no estrangula en regimen; 128 MB es el peor caso permitido. */
    public static final int CHUNKS_MIN = 128;
    public static final int CHUNKS_MAX = 1024;

    /** El valor de arranque (32 MB): entre el pico medido y el margen. (o_-) */
    private static final int CHUNKS_INICIO = 256;

    /** Margen fijo sobre el doble del pico (en chunks): cubre el ruido de la cola. (o_-) */
    private static final int MARGEN = 64;

    /** Decaimiento del pico por frame: 0,999 => half-life ~700 frames (~23 s a 30 fps). (o_-) */
    private static final double DECAIMIENTO = 0.999;

    private static int limiteChunks = CHUNKS_INICIO;
    private static double pico;
    /** Override manual (en chunks) o null = automatico. */
    private static Integer manual;

    static {
        // El flag de arranque clava el techo desde el principio (si no, manda el controlador).
        Long mb = Long.getLong("organellium.chunks.budgetMB");
        if (mb != null && mb > 0) {
            fijar((int) Math.min(CHUNKS_MAX, mb * 8L));
        }
    }

    private PresupuestoMallas() {
    }

    /** El techo vigente en bytes (lo lee el collector en cada frame). (o_-) */
    public static synchronized long limiteBytes() {
        return (long) limiteChunks * ESTIMADO_POR_CHUNK;
    }

    /** El techo vigente en chunks (para la telemetria). (o_-) */
    public static synchronized int limiteChunks() {
        return limiteChunks;
    }

    /** Si manda el override manual. (o_-) */
    public static synchronized boolean esManual() {
        return manual != null;
    }

    /**
     * Una muestra del frame (una por frame, con la cola de subidas pendientes).
     *
     * @param pendientes     chunks construidos esperando subida (`[pipe] pendientes=`)
     * @param uploadsPorFrame lo que el frame puede subir (para no reaccionar a un pico momentaneo)
     */
    public static synchronized void muestra(int pendientes, int uploadsPorFrame) {
        pico = Math.max(pendientes, pico * DECAIMIENTO);
        if (manual != null) {
            limiteChunks = manual;
            return;
        }
        limiteChunks = techoPara(pico, uploadsPorFrame);
    }

    /**
     * La REGLA, pura y testeable: techo = 2 x (pico - 2 frames de subida) + margen, acotado.
     *
     * <p>Se resta lo que el frame drena en dos frames porque un pico de arranque (mundo recien
     * cargado) no dice nada del regimen; y el doble del resto es el margen para no estrangular. (o_-)</p>
     */
    static int techoPara(double pico, int uploadsPorFrame) {
        double util = Math.max(pico - 2.0 * Math.max(1, uploadsPorFrame), 0.0);
        return Math.max(CHUNKS_MIN, Math.min(CHUNKS_MAX, (int) Math.ceil(2.0 * util) + MARGEN));
    }

    /** Solo tests: vuelve al estado de arranque (el controlador tiene estado estatico). (o_-) */
    static synchronized void reiniciar() {
        limiteChunks = CHUNKS_INICIO;
        pico = 0.0;
        manual = null;
    }

    /** Clava el techo a mano (en chunks) hasta que se llame a {@link #auto()}. (•_•) */
    public static synchronized void fijar(int chunks) {
        manual = Math.max(CHUNKS_MIN, Math.min(CHUNKS_MAX, chunks));
        limiteChunks = manual;      // el efecto es inmediato, no en la proxima muestra (o_-)
    }

    /** Vuelve al controlador automatico. (o_-) */
    public static synchronized void auto() {
        manual = null;
    }

    /** El estado en una linea, para el log. (o_-) */
    public static synchronized String resumen() {
        return String.format(java.util.Locale.ROOT,
                "mallas[techo=%d chunks (%d MB) pico=%.0f modo=%s]",
                limiteChunks, limiteChunks * ESTIMADO_POR_CHUNK >> 20, pico,
                manual != null ? "manual" : "auto");
    }
}
