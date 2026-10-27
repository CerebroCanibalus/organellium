// [DELTA] Organellium (2026-10-18) - Module: neoforge
//
// CONTADOR DE CHUNKS POR SEGUNDO. Existe porque el harness `live` NO medía la tasa:
// `LiveBenchmark` reportaba el DELTA de chunks CARGADOS, que en regimen estacionario es
// ~0 (el jugador carga al frente y descarga atras). Sin un contador de COMPLETIONES no
// se puede afirmar nada sobre "ch/s en movimiento".
//
// Que cuenta: UNA completion por (chunk, status). El hook esta en el RETURN de
// `ChunkStep.apply`. Verificado que el RETURN corre EXACTAMENTE UNA VEZ por
// (chunk,status): cuando `ChunkStepOffloadMixin` cancela en el HEAD (fase offloadeada),
// el RETURN de la invocacion EXTERNA no corre -- solo el de la re-entrada en el worker.
// Prueba documental: `PregenPhaseStats` (mismo RETURN) reporta SURFACE count=833 para 841
// chunks (1 por chunk), NO 1666. Si el RETURN externo corriera, seria el doble.
//
// Por que SURFACE es el proxy de "chunks generados": SURFACE tiene dependencia acumulada
// de radio 0 (solo necesita su propio NOISE) y TODO chunk generado lo atraviesa una vez.
// FULL y FEATURES se reportan tambien como control cruzado.
//
// Costo cuando esta apagado: un volatile read + un branch. Se enciende solo durante la
// ventana de medicion del harness.
package team.visceral.organellium.worldgen;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

public final class WorldgenRate {

    /** ChunkStatus.getIndex() va de 0 (EMPTY) a 11 (FULL); 16 da margen. */
    private static final int N = 16;

    private static final LongAdder[] COUNTS = new LongAdder[N];

    static {
        for (int i = 0; i < N; i++) {
            COUNTS[i] = new LongAdder();
        }
    }

    private static volatile boolean enabled;
    private static volatile long startNanos;

    private WorldgenRate() {
    }

    /** Arranca una ventana limpia. Llamado desde el hilo server. */
    public static void reset() {
        for (LongAdder c : COUNTS) {
            c.reset();
        }
        startNanos = System.nanoTime();
        enabled = true;
    }

    public static void stop() {
        enabled = false;
    }

    /**
     * Una completion de (chunk, status). Se llama desde el RETURN de {@code ChunkStep.apply},
     * o sea desde CUALQUIER hilo (workers + el mailbox).
     */
    public static void count(int statusIndex) {
        if (enabled && statusIndex >= 0 && statusIndex < N) {
            COUNTS[statusIndex].increment();
        }
    }

    public static long countOf(int statusIndex) {
        return statusIndex >= 0 && statusIndex < N ? COUNTS[statusIndex].sum() : 0L;
    }

    public static double elapsedSec() {
        long s = startNanos;
        return s == 0L ? 0.0 : (System.nanoTime() - s) / 1e9;
    }

    /**
     * Linea de MAQUINA (locale ROOT): la parsea el driver A/B. SURFACE = la tasa de chunks
     * generados (1 completion por chunk).
     */
    public static String report() {
        double sec = Math.max(elapsedSec(), 1e-9);
        // `rate` = FULL: la metrica COMPARABLE con el pregen (que cuenta chunks FULL via
        // getChunkNow). SURFACE cuenta tambien los chunks del FRENTE, que el gradiente de
        // niveles corta antes de FULL => sobreestima. Medido en live step=3: SURFACE 76.6/s
        // pero FULL 49.2/s (y el delta de chunks cargados, +776, coincide con FULL).
        return String.format(Locale.ROOT,
                "[WorldgenRate] elapsed=%.2fs chunks=%d rate=%.1f chunksPerSec"
                        + " | FULL=%d FEATURES=%d SURFACE=%d LIGHT=%d",
                sec, COUNTS[11].sum(), COUNTS[11].sum() / sec,
                COUNTS[11].sum(), COUNTS[7].sum(), COUNTS[5].sum(), COUNTS[9].sum());
    }
}
