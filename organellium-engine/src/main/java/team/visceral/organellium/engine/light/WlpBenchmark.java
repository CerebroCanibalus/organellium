package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * Micro-benchmark: WLP row propagation vs scalar loop (ENGINE-BENCHMARK.md §3.4).
 *
 * <p>Pure Java, no Minecraft. Measures the core operation of light propagation —
 * decrement-and-compare a row of 16 blocks — under both implementations, plus the
 * opacity application. Run with {@code java -cp <classes>} or via a test.</p>
 *
 * <p>Interpreting results: WLP wins when the word-level ops amortize across the
 * whole row; the scalar loop pays a branch per block. JIT matters — run at least
 * 3 iterations and ignore the first (warmup).</p>
 */
// [DELTA] — Organellium Engine (F8): micromedición WLP.
public final class WlpBenchmark {

    private WlpBenchmark() {
    }

    /** Scalar reference: propagate a row of 16 levels with decrement + opacity. */
    static long propagateScalar(long packed, long opacity) {
        long result = 0;
        for (int i = 0; i < 16; i++) {
            int level = (int) ((packed >>> (4 * i)) & 0xF);
            int op = (int) ((opacity >>> (4 * i)) & 0xF);
            int propagated = Math.max(0, level - 1 - op);
            result |= ((long) propagated) << (4 * i);
        }
        return result;
    }

    /** WLP: decrement all 16, then subtract opacity with saturation. */
    static long propagateWlp(long packed, long opacity) {
        return LightBits.subtractSaturate(LightBits.decrement(packed), opacity);
    }

    public static void main(String[] args) {
        // Deterministic pseudo-random packed rows (mix of levels and opacities).
        long seed = 0x9E3779B97F4A7C15L;
        long[] rows = new long[1024];
        long[] ops = new long[1024];
        for (int i = 0; i < rows.length; i++) {
            seed ^= seed << 13;
            seed ^= seed >>> 7;
            seed ^= seed << 17;
            rows[i] = seed;
            ops[i] = seed >>> 1;
        }

        // Correctness: WLP must equal scalar on all rows.
        for (int i = 0; i < rows.length; i++) {
            long expected = propagateScalar(rows[i], ops[i]);
            long actual = propagateWlp(rows[i], ops[i]);
            if (expected != actual) {
                throw new IllegalStateException("MISMATCH row " + i
                        + " expected " + expected + " got " + actual);
            }
        }
        System.out.println("[WlpBenchmark] correctness: " + rows.length + " rows OK");

        int iterations = 10_000_000;
        // Warmup (JIT).
        bench("warmup", rows, ops, iterations / 20, true);
        // Real runs.
        long scalarNs = bench("scalar", rows, ops, iterations, false);
        long wlpNs = bench("wlp    ", rows, ops, iterations, true);

        System.out.printf("[WlpBenchmark] scalar: %.2f ns/op%n", scalarNs / (double) iterations);
        System.out.printf("[WlpBenchmark] wlp:    %.2f ns/op%n", wlpNs / (double) iterations);
        System.out.printf("[WlpBenchmark] speedup: %.2fx%n", scalarNs / (double) wlpNs);

        // Full propagator benchmark: real BFS on a 16x16x16 section with random
        // opacity, a few sources. Two storages: SimpleLightLevels (hash map) and
        // FlatLightLevels (contiguous arrays, like MC sections). Answer: does WLP
        // win when memory access is contiguous instead of map-based?
        int[][] opacities = buildOpacities();
        LightSource[] sources = {
                new LightSource(8, 8, 8, 15),
                new LightSource(2, 3, 4, 10),
                new LightSource(13, 12, 5, 12)
        };

        benchPropagator("map ", opacities, sources, false, 2_000);
        benchPropagator("flat", opacities, sources, true, 2_000);
    }

    private static int[][] buildOpacities() {
        int[][] opacities = new int[16 * 16 * 16][];
        long seed = 0xCAFEBABEL;
        for (int i = 0; i < opacities.length; i++) {
            seed ^= seed << 13;
            seed ^= seed >>> 7;
            seed ^= seed << 17;
            opacities[i] = new int[] { (int) (seed & 0xF) };
        }
        return opacities;
    }

    private static long benchPropagator(String name, int[][] opacities,
                                        LightSource[] sources, boolean flat, int iterations) {
        // Warmup.
        long w = 0;
        for (int it = 0; it < iterations / 10; it++) {
            w += propagateSection((it & 1) == 1, opacities, sources, flat);
        }
        if (w == 0xDEADBEEFL) {
            System.out.println(name + " " + w);
        }

        long scalarNs = System.nanoTime();
        long sink = 0;
        for (int it = 0; it < iterations; it++) {
            sink += propagateSection(false, opacities, sources, flat);
        }
        long scalarEnd = System.nanoTime();

        long wlpNs = System.nanoTime();
        for (int it = 0; it < iterations; it++) {
            sink += propagateSection(true, opacities, sources, flat);
        }
        long wlpEnd = System.nanoTime();
        if (sink == 0xDEADBEEFL) {
            System.out.println(name + " " + sink);
        }

        long scalarTotal = scalarEnd - scalarNs;
        long wlpTotal = wlpEnd - wlpNs;
        System.out.printf("[WlpBenchmark] %s propagator scalar: %.2f us/op%n",
                name, scalarTotal / 1000.0 / iterations);
        System.out.printf("[WlpBenchmark] %s propagator wlp:    %.2f us/op%n",
                name, wlpTotal / 1000.0 / iterations);
        System.out.printf("[WlpBenchmark] %s propagator speedup: %.2fx%n",
                name, scalarTotal / (double) wlpTotal);
        return wlpTotal;
    }

    /** Runs the full BFS on a 16^3 section and returns the sum of all light (sink). */
    private static long propagateSection(boolean useWlp, int[][] opacities,
                                         LightSource[] sources, boolean flat) {
        LightLevels levels;
        if (flat) {
            FlatLightLevels flatLevels = new FlatLightLevels();
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        int idx = (x * 16 + y) * 16 + z;
                        flatLevels.setOpacity(x, y, z, opacities[idx][0]);
                    }
                }
            }
            levels = flatLevels;
        } else {
            Long2IntOpenHashMap map = new Long2IntOpenHashMap();
            SimpleLightLevels simpleLevels = new SimpleLightLevels(map);
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        int idx = (x * 16 + y) * 16 + z;
                        map.put(SimpleLightLevels.key(x, y, z), opacities[idx][0]);
                    }
                }
            }
            levels = simpleLevels;
        }
        if (useWlp) {
            WlpBlockLightPropagator.propagateRegion(levels, 0, 0, 0, 15, 15, 15, sources);
        } else {
            BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 15, 15, 15, sources);
        }
        long sum = 0;
        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    sum += levels.block(x, y, z);
                }
            }
        }
        return sum;
    }

    private static long bench(String name, long[] rows, long[] ops, int iterations, boolean useWlp) {
        long start = System.nanoTime();
        long sink = 0;
        for (int it = 0; it < iterations; it++) {
            int i = it & (rows.length - 1);
            sink ^= useWlp
                    ? propagateWlp(rows[i], ops[i])
                    : propagateScalar(rows[i], ops[i]);
        }
        long end = System.nanoTime();
        if (sink == 0xDEADBEEFL) { // never true; defeats DCE
            System.out.println(name + " " + sink);
        }
        return end - start;
    }
}
