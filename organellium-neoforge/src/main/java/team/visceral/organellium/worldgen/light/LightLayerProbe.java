// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] W4.1 gate de diseno 2a - sonda de la cache de seccion de
 * {@code DataLayerStorageMap.getLayer}.
 *
 * <p><b>Por que</b>: la verdad de codigo (extract) mostro que vanilla YA tiene cache
 * de 2 entradas en getLayer (LRU lastSectionKeys/lastSections). El leaf JFR de
 * getLayer (21.3%) NO distingue hit (camino barato) de miss (shift + map.get, con
 * map.get posiblemente inlineado) -> la tasa de aciertos es DESCONOCIDA y decide si
 * el ataque 2a (cache mas grande) proyecta ganancia o NEUTRAL. Contadores exactos:
 * total de llamadas (HEAD) + misses (el INVOKE map.get dentro de getLayer, via
 * @Redirect) + clears (invalidaciones). Tasa = 1 - misses/calls.</p>
 *
 * <p>Flag {@code organellium.light.layerProbe} (default OFF, gate MixinPlugin).
 * SOLO para una corrida diagnostica: los 2 LongAdder por llamada (~60M/corrida)
 * inflan el tiempo de getLayer -> leer SOLO la tasa, no los ms de prop en esta
 * corrida (documentado en el reporte).</p>
 */
public final class LightLayerProbe {

    public static final String FLAG = "organellium.light.layerProbe";

    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder MISSES = new LongAdder();
    private static final LongAdder CLEARS = new LongAdder();

    private LightLayerProbe() {
    }

    public static boolean isEnabled() {
        return Boolean.getBoolean(FLAG);
    }

    public static void reset() {
        CALLS.reset();
        MISSES.reset();
        CLEARS.reset();
    }

    public static void recordCall() {
        CALLS.increment();
    }

    public static void recordMiss() {
        MISSES.increment();
    }

    public static void recordClear() {
        CLEARS.increment();
    }

    /** Linea de reporte (va dentro del [LightStats]); vacio si no hay llamadas. */
    public static String report() {
        long calls = CALLS.sum();
        if (calls == 0L) {
            return "";
        }
        long misses = MISSES.sum();
        double hitPct = 100.0 * (calls - misses) / calls;
        return String.format(Locale.ROOT,
                "  LAYER cache (probe): calls=%d misses=%d hit=%.2f%% clears=%d%n"
                        + "    (sonda con overhead por llamada: leer SOLO la tasa en esta corrida)",
                calls, misses, hitPct, CLEARS.sum());
    }

    // --- accesores para tests ---
    static long calls() {
        return CALLS.sum();
    }

    static long misses() {
        return MISSES.sum();
    }
}
