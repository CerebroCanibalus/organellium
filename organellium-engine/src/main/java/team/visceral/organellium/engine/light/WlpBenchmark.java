package team.visceral.organellium.engine.light;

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
