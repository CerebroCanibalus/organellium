package team.visceral.organellium.engine.biome;

/**
 * Port of MC's {@code Climate} (1.21.1) — the quantization and target/point
 * factories of the biome system.
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>{@code quantizeCoord(v) = (long)(v * 10000.0F)} (QUANTIZATION_FACTOR =
 *       10000.0f — NOT 4.0; the climate floats are quantized at 1e-4)</li>
 *   <li>{@code unquantizeCoord(v) = (float)v / 10000.0F}</li>
 *   <li>{@code target(...)} builds a TargetPoint from 6 quantized floats</li>
 * </ul>
 */
// [DELTA] — F8.1: Climate de MC portado (quantización de biomas).
public final class Climate {

    private static final float QUANTIZATION_FACTOR = 10000.0F;

    private Climate() {
    }

    public static long quantizeCoord(float value) {
        return (long) (value * QUANTIZATION_FACTOR);
    }

    public static float unquantizeCoord(long value) {
        return (float) value / QUANTIZATION_FACTOR;
    }

    public static TargetPoint target(float temperature, float humidity, float continentalness,
                                     float erosion, float depth, float weirdness) {
        return new TargetPoint(
                quantizeCoord(temperature),
                quantizeCoord(humidity),
                quantizeCoord(continentalness),
                quantizeCoord(erosion),
                quantizeCoord(depth),
                quantizeCoord(weirdness));
    }
}
