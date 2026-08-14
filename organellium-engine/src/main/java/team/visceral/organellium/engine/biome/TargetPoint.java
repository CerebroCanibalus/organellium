package team.visceral.organellium.engine.biome;

/**
 * Port of MC's {@code Climate.TargetPoint} (1.21.1) — the quantized 6D climate
 * sample point. {@code toParameterArray()} returns 7 longs (6 climate + 0 for
 * the offset) for the RTree search. Verified against bytecode 2026-08-12.
 */
// [DELTA] — F8.1: TargetPoint de Climate portado.
public record TargetPoint(long temperature, long humidity, long continentalness,
                          long erosion, long depth, long weirdness) {

    protected long[] toParameterArray() {
        return new long[]{temperature, humidity, continentalness, erosion, depth, weirdness, 0L};
    }
}
