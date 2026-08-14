package team.visceral.organellium.engine.biome;

import java.util.List;

/**
 * Port of MC's {@code Climate.ParameterPoint} (1.21.1) — the 7D climate region
 * of a biome (6 parameters + an offset bias).
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>{@code fitness(target)} = sum of squared distances over the 6
 *       parameters + offset (the RTree ordering key)</li>
 *   <li>{@code parameterSpace()} = the 6 parameters + the offset as a point
 *       (7 dimensions — the RTree uses 7)</li>
 * </ul>
 */
// [DELTA] — F8.1: ParameterPoint de Climate portado.
public record ParameterPoint(Parameter temperature, Parameter humidity, Parameter continentalness,
                             Parameter erosion, Parameter depth, Parameter weirdness, long offset) {

    /** MC {@code fitness(TargetPoint)} — squared distance sum + offset. */
    long fitness(TargetPoint target) {
        return square(temperature.distance(target.temperature()))
                + square(humidity.distance(target.humidity()))
                + square(continentalness.distance(target.continentalness()))
                + square(erosion.distance(target.erosion()))
                + square(depth.distance(target.depth()))
                + square(weirdness.distance(target.weirdness()))
                + offset;
    }

    /** MC {@code parameterSpace()} — 6 params + offset as a point (7D). */
    protected List<Parameter> parameterSpace() {
        return List.of(temperature, humidity, continentalness, erosion, depth, weirdness,
                new Parameter(offset, offset));
    }

    private static long square(long value) {
        return value * value;
    }
}
