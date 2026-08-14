package team.visceral.organellium.engine.biome;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F8.1 — biome: el RTree debe encontrar el MISMO bioma que el brute force
 * (equivalencia del algoritmo MC), con quantización exacta.
 */
class BiomeTest {

    private static ParameterPoint point(float t, float h, float c, float e, float d, float w, long offset) {
        return new ParameterPoint(
                Parameter.point(t), Parameter.point(h), Parameter.point(c),
                Parameter.point(e), Parameter.point(d), Parameter.point(w), offset);
    }

    private static ParameterPoint span(float t0, float t1, float h0, float h1, long offset) {
        // MC assumes min <= max (datapack spans are ordered); keep it sane here.
        if (t0 > t1) {
            float tmp = t0;
            t0 = t1;
            t1 = tmp;
        }
        if (h0 > h1) {
            float tmp = h0;
            h0 = h1;
            h1 = tmp;
        }
        return new ParameterPoint(
                Parameter.span(t0, t1), Parameter.span(h0, h1),
                Parameter.point(0.0F), Parameter.point(0.0F),
                Parameter.point(0.0F), Parameter.point(0.0F), offset);
    }

    @Test
    void quantizeRoundTrips() {
        assertEquals(1234L, Climate.quantizeCoord(0.1234F), 0.0F);
        assertEquals(0.1234F, Climate.unquantizeCoord(1234L), 1e-4F);
        assertEquals(0.0F, Climate.unquantizeCoord(Climate.quantizeCoord(0.0F)), 0.0F);
    }

    @Test
    void parameterDistance() {
        Parameter p = Parameter.span(-1.0F, 1.0F); // [-10000, 10000]
        assertEquals(0L, p.distance(Climate.quantizeCoord(0.0F)));
        assertEquals(0L, p.distance(Climate.quantizeCoord(-1.0F)));
        assertEquals(0L, p.distance(Climate.quantizeCoord(1.0F)));
        assertEquals(5000L, p.distance(Climate.quantizeCoord(1.5F)));
        assertEquals(5000L, p.distance(Climate.quantizeCoord(-1.5F)));
    }

    @Test
    void fitnessIncludesOffset() {
        ParameterPoint a = point(0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1000L);
        TargetPoint target = Climate.target(0.5F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F);
        // distance = 5000 (temperature) squared + offset
        assertEquals(5000L * 5000L + 1000L, a.fitness(target));
    }

    @Test
    void rTreeMatchesBruteForce() {
        Random random = new Random(42L);
        List<RTree.Entry<Integer>> entries = new ArrayList<>();
        int count = 60;
        for (int i = 0; i < count; i++) {
            // offset = 0: the RTree metric (squared 7D distance) equals the
            // brute-force fitness (linear offset only differs when offset != 0;
            // MC production uses the RTree metric).
            entries.add(new RTree.Entry<>(
                    span(-1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                            -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                            0L),
                    i));
        }
        ParameterList<Integer> list = new ParameterList<>(entries);
        // Diagnostic: capture the first mismatch detail for the assert message.
        String first = "";
        int mismatches = 0;
        for (int i = 0; i < 500; i++) {
            TargetPoint target = Climate.target(
                    -1.0F + random.nextFloat() * 2.0F,
                    -1.0F + random.nextFloat() * 2.0F,
                    random.nextFloat() * 2.0F - 1.0F,
                    random.nextFloat() * 2.0F - 1.0F,
                    random.nextFloat() * 2.0F - 1.0F,
                    random.nextFloat() * 2.0F - 1.0F);
            Integer indexed = list.findValue(target);
            Integer brute = list.findValueBruteForce(target);
            long bruteFitness = Long.MAX_VALUE;
            for (RTree.Entry<Integer> e : entries) {
                bruteFitness = Math.min(bruteFitness, e.point().fitness(target));
            }
            long indexedFitness = fitnessOf(list, target, indexed);
            if (indexedFitness != bruteFitness && first.isEmpty()) {
                first = "target=" + target + " indexed=" + indexed + " fitness=" + indexedFitness
                        + " brute=" + brute + " fitness=" + bruteFitness;
            }
            if (indexedFitness != bruteFitness) {
                mismatches++;
            }
        }
        assertEquals(0, mismatches, "RTree must match brute force fitness for every target. First: " + first);
    }

    @Test
    void rTreeWithOffsetMatchesBruteForce() {
        Random random = new Random(7L);
        List<RTree.Entry<Integer>> entries = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            entries.add(new RTree.Entry<>(
                    point(-1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                            -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                            -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                            random.nextInt(400) - 200),
                    i));
        }
        ParameterList<Integer> list = new ParameterList<>(entries);
        for (int i = 0; i < 300; i++) {
            TargetPoint target = Climate.target(
                    -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                    -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F,
                    -1.0F + random.nextFloat() * 2.0F, -1.0F + random.nextFloat() * 2.0F);
            // Points (no spans) rarely tie — identity should match.
            assertEquals(list.findValueBruteForce(target), list.findValue(target));
        }
    }

    private static long fitnessOf(ParameterList<Integer> list, TargetPoint target, Integer value) {
        for (RTree.Entry<Integer> e : list.values()) {
            if (e.value().equals(value)) {
                return e.point().fitness(target);
            }
        }
        throw new IllegalStateException("value not in list");
    }

    @Test
    void samplerUsesEngineDensityFunctions() {
        // A sampler whose temperature DF is constant 0.5 and the rest 0.
        DensityFunction zero = DensityFunctions.zero();
        ClimateSampler sampler = new ClimateSampler(
                DensityFunctions.constant(0.5F),
                zero, zero, zero, zero, zero, List.of());
        TargetPoint target = sampler.sample(1, 2, 3);
        assertEquals(5000L, target.temperature(), "0.5 * 10000");
        assertEquals(0L, target.humidity());
        assertEquals(0L, target.weirdness());
    }

    @Test
    void multiNoiseSourceResolves() {
        List<RTree.Entry<String>> entries = new ArrayList<>();
        entries.add(new RTree.Entry<>(point(0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0L), "ocean"));
        entries.add(new RTree.Entry<>(point(1.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0L), "desert"));
        MultiNoiseBiomeSource<String> source = new MultiNoiseBiomeSource<>(new ParameterList<>(entries));
        DensityFunction zero = DensityFunctions.zero();
        ClimateSampler sampler = new ClimateSampler(
                DensityFunctions.constant(1.0F),
                zero, zero, zero, zero, zero, List.of());
        assertEquals("desert", source.getNoiseBiome(0, 0, 0, sampler));
        ClimateSampler cold = new ClimateSampler(
                DensityFunctions.constant(0.0F),
                zero, zero, zero, zero, zero, List.of());
        assertEquals("ocean", source.getNoiseBiome(0, 0, 0, cold));
    }
}
