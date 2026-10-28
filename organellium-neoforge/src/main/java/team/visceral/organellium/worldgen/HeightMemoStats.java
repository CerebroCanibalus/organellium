// [DELTA] (2026-10-28) - Module: neoforge
//
// Contadores del memo de altura (mision #3). Van en una clase aparte y NO en el mixin: un
// static no-@Unique dentro de un mixin es FATAL al boot (landmine 18). (x_x)
package team.visceral.organellium.worldgen;

import java.util.concurrent.atomic.AtomicLong;

public final class HeightMemoStats {

    public static final AtomicLong HITS = new AtomicLong();
    public static final AtomicLong MISSES = new AtomicLong();
    public static final AtomicLong INVALIDACIONES = new AtomicLong();
    public static final AtomicLong LIMPIEZAS = new AtomicLong();

    private HeightMemoStats() {
    }

    /** Linea de una sola fila para el log del pregen. (o_o) */
    public static String resumen() {
        long h = HITS.get();
        long m = MISSES.get();
        long total = h + m;
        double acierto = total > 0 ? (100.0 * h / total) : 0.0;
        return String.format(java.util.Locale.ROOT,
                "hits=%d misses=%d acierto=%.1f%% invalidaciones=%d limpiezas=%d",
                h, m, acierto, INVALIDACIONES.get(), LIMPIEZAS.get());
    }

    public static void reiniciar() {
        HITS.set(0);
        MISSES.set(0);
        INVALIDACIONES.set(0);
        LIMPIEZAS.set(0);
    }
}