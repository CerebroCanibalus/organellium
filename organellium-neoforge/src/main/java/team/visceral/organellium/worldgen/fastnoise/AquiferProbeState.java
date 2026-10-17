// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// Estado NO-mixin de la sonda del acuifero. El mixin escribe aca y el reporte del fill lee de aca:
// asi el codigo de produccion NO referencia una clase-mixin (mismo patron que
// OrganelliumGpuCornerCache, y la landmine "cast a clase-mixin = ModLauncher is invalid").
//
// POR QUE EXISTE: el acuifero quedo identificado como el costo del eval **por eliminacion**, no por
// medicion. Y el instrumento de fases infla el fill ~33% (los AtomicLong.addAndGet por bloque), asi
// que sus shares no son confiables. Esta sonda cuesta 2 nanoTime POR LLAMADA (~36k por chunk, no
// ~98k x 12 iteraciones) => inflacion ~2%, aceptable.
package team.visceral.organellium.worldgen.fastnoise;

import java.util.concurrent.atomic.LongAdder;

public final class AquiferProbeState {

    public static final LongAdder NANOS = new LongAdder();
    public static final LongAdder CALLS = new LongAdder();
    /** Llamadas que entraron al cuerpo caro (densidad <= 0), o sea las que hacen el triple loop. */
    public static final LongAdder SLOW = new LongAdder();

    private AquiferProbeState() {
    }

    public static void reset() {
        NANOS.reset();
        CALLS.reset();
        SLOW.reset();
    }

    public static String report(long fillTotalNanos) {
        long calls = CALLS.sum();
        long nanos = NANOS.sum();
        long slow = SLOW.sum();
        double msPerChunk = calls > 0 ? nanos / 1e6 / Math.max(calls, 1) : 0.0;
        double pct = fillTotalNanos > 0 ? 100.0 * nanos / fillTotalNanos : 0.0;
        return String.format(java.util.Locale.ROOT,
                "[AquiferProbe] calls=%d (cuerpo caro=%d, %.1f%%) | total=%dms | %.2f ms/llamada"
                        + " | %.1f%% del fill (medido con 2 nanoTime por LLAMADA)",
                calls, slow, calls > 0 ? 100.0 * slow / calls : 0.0,
                nanos / 1_000_000L, msPerChunk, pct);
    }
}
