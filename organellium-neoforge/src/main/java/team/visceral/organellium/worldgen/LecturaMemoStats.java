// [DELTA] (2026-10-28) - Module: neoforge
//
// Contabilidad del memo de LECTURAS de bloque. La linea `[Pregen] LECTURAMEMO` prueba que la memo
// HIZO TRABAJO: sin ella, "0,7 us por lectura" y "la memo no se aplico" son indistinguibles
// (landmine 30, tres veces hoy). (o_-)
package team.visceral.organellium.worldgen;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

public final class LecturaMemoStats {

    private static final LongAdder ACIERTOS = new LongAdder();
    private static final LongAdder FALLOS = new LongAdder();

    private LecturaMemoStats() {
    }

    public static void acierto() {
        ACIERTOS.increment();
    }

    public static void fallo() {
        FALLOS.increment();
    }

    public static boolean alguna() {
        return ACIERTOS.sum() + FALLOS.sum() > 0L;
    }

    public static String resumen() {
        long h = ACIERTOS.sum();
        long m = FALLOS.sum();
        long t = h + m;
        return String.format(Locale.ROOT, "hits=%d fallos=%d acierto=%.1f%%",
                h, m, t == 0L ? 0.0 : 100.0 * h / t);
    }
}