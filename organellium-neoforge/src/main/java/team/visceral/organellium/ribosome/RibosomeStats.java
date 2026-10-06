// [DELTA]
package team.visceral.organellium.ribosome;

import java.util.concurrent.atomic.LongAdder;

/**
 * Instrumentacion exclusiva de Ribosoma (idea A del plan R2): contadores de
 * NS y conteos en el camino de ore/decoration, volcados en el DONE del
 * pregen. Motivo: los markers del FeaturesProfiler son INCLUSIVOS y
 * sobreestiman ~4x (leccion R1) y los metrics de fase son demasiado gruesos
 * (A/B R2 = NEUTRAL sin poder explicar QUE se movia). Aqui se mide el
 * trabajo REAL: ns en prime, place, doPlace, split structures/features y
 * hit-rate de la memo y del plan cache.
 *
 * <p>Flag {@code organellium.ribosome.stats} (default OFF) reenviado en
 * build.gradle.kts. Cuando esta OFF el costo es un booleano por call.
 */
public final class RibosomeStats {

    private RibosomeStats() {}

    public static final boolean ENABLED = Boolean.getBoolean("organellium.ribosome.stats");

    // Indices para begin/end (un ThreadLocal, un slot por zona).
    public static final int ZONE_PRIME = 0;
    public static final int ZONE_PLACE = 1;
    public static final int ZONE_DOPLACE = 2;
    public static final int ZONE_STRUCT = 3;
    public static final int ZONE_FEATURE = 4;
    private static final int ZONES = 5;

    private static final ThreadLocal<long[]> START =
            ThreadLocal.withInitial(() -> new long[ZONES]);

    // --- primeHeightmaps (vanilla, mixin en Heightmap) ---
    public static final LongAdder PRIME_CALLS = new LongAdder();
    public static final LongAdder PRIME_NS = new LongAdder();
    public static final LongAdder PRIME_WG_CALLS = new LongAdder();
    public static final LongAdder PRIME_WG_NS = new LongAdder();

    // --- OreFeature.place / doPlace ---
    public static final LongAdder PLACE_CALLS = new LongAdder();
    public static final LongAdder PLACE_OK = new LongAdder();
    public static final LongAdder PLACE_NS = new LongAdder();
    public static final LongAdder DOPLACE_CALLS = new LongAdder();
    public static final LongAdder DOPLACE_OK = new LongAdder();
    public static final LongAdder DOPLACE_NS = new LongAdder();

    // --- canPlaceOre / memo (cuentan en OreRuleMemo + redirect) ---
    public static final LongAdder TEST_CALLS = new LongAdder();
    public static final LongAdder TAG_CALLS = new LongAdder();
    public static final LongAdder MEMO_HITS = new LongAdder();
    public static final LongAdder MEMO_FILLS = new LongAdder();

    // --- decoration split (solo con planner ON, en MixinApplyBiomeDecoration) ---
    public static final LongAdder STRUCT_NS = new LongAdder();
    public static final LongAdder STRUCT_STEPS = new LongAdder();
    public static final LongAdder FEATURE_NS = new LongAdder();
    public static final LongAdder FEATURE_CALLS = new LongAdder();

    // --- plan cache (DecorationPlanCache) ---
    public static final LongAdder PLAN_HITS = new LongAdder();
    public static final LongAdder PLAN_MISSES = new LongAdder();

    public static void begin(int zone) {
        START.get()[zone] = System.nanoTime();
    }

    /** Acumula y devuelve los ns desde el begin de la zona. */
    public static long end(int zone) {
        long now = System.nanoTime();
        return now - START.get()[zone];
    }

    /** Dump multi-linea; vacio si el flag esta OFF. */
    public static String dump() {
        if (!ENABLED) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[Ribosoma] stats exclusivos (organellium.ribosome.stats):");
        append(sb, "prime", PRIME_CALLS.sum(), PRIME_NS.sum());
        append(sb, "prime-WG (ore-trigger)", PRIME_WG_CALLS.sum(), PRIME_WG_NS.sum());
        append(sb, "ore place", PLACE_CALLS.sum(), PLACE_NS.sum());
        sb.append(String.format("%n  ore place aceptadas: %d/%d (%.1f%%)",
                PLACE_OK.sum(), PLACE_CALLS.sum(),
                pct(PLACE_OK.sum(), PLACE_CALLS.sum())));
        append(sb, "doPlace (vein body)", DOPLACE_CALLS.sum(), DOPLACE_NS.sum());
        sb.append(String.format("%n  doPlace con escrituras: %d/%d (%.1f%%)",
                DOPLACE_OK.sum(), DOPLACE_CALLS.sum(),
                pct(DOPLACE_OK.sum(), DOPLACE_CALLS.sum())));
        sb.append(String.format("%n  canPlaceOre: calls=%d tagCalls=%d",
                TEST_CALLS.sum(), TAG_CALLS.sum()));
        long memoDen = MEMO_HITS.sum() + MEMO_FILLS.sum();
        sb.append(String.format("%n  memo: hits=%d fills=%d (hitRate=%.1f%%)",
                MEMO_HITS.sum(), MEMO_FILLS.sum(), pct(MEMO_HITS.sum(), memoDen)));
        sb.append(String.format("%n  planner: structures=%.2fms (%d steps) | features=%.2fms (%d calls)",
                ms(STRUCT_NS.sum()), STRUCT_STEPS.sum(),
                ms(FEATURE_NS.sum()), FEATURE_CALLS.sum()));
        long planDen = PLAN_HITS.sum() + PLAN_MISSES.sum();
        sb.append(String.format("%n  planCache: hits=%d misses=%d (hitRate=%.1f%%)",
                PLAN_HITS.sum(), PLAN_MISSES.sum(), pct(PLAN_HITS.sum(), planDen)));
        return sb.toString();
    }

    private static void append(StringBuilder sb, String name, long calls, long ns) {
        sb.append(String.format("%n  %-24s calls=%d total=%.2fms avg=%.1fus",
                name, calls, ms(ns), calls > 0 ? (ns / 1000.0) / calls : 0.0));
    }

    private static double ms(long ns) {
        return ns / 1_000_000.0;
    }

    private static double pct(long a, long b) {
        return b > 0 ? a * 100.0 / b : 0.0;
    }
}
