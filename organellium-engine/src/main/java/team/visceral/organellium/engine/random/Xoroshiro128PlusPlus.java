package team.visceral.organellium.engine.random;

/**
 * Port of Minecraft's {@code Xoroshiro128PlusPlus} (1.21.1) — the core RNG
 * engine: two {@code long}s of state, Xoroshiro128++ step.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <pre>
 * long nextLong() {
 *     long s0 = state[0], s1 = state[1];
 *     long result = Long.rotateLeft(s0 + s1, 17) + s0;
 *     s1 ^= s0;
 *     state[0] = Long.rotateLeft(s0, 49) ^ s1 ^ (s1 &lt;&lt; 21);
 *     state[1] = Long.rotateLeft(s1, 28);
 *     return result;
 * }
 * </pre>
 */
// [DELTA] — F8.1: núcleo RNG Xoroshiro128++ portado (paridad bit-exacta).
public final class Xoroshiro128PlusPlus {

    private long lo;
    private long hi;

    public Xoroshiro128PlusPlus(long lo, long hi) {
        // No zero-state guard: vanilla sets state directly (the seed upgrade
        // never produces (0,0)); a guard here would break bit parity.
        this.lo = lo;
        this.hi = hi;
    }

    public long nextLong() {
        long s0 = lo;
        long s1 = hi;
        long result = Long.rotateLeft(s0 + s1, 17) + s0;
        s1 ^= s0;
        lo = Long.rotateLeft(s0, 49) ^ s1 ^ (s1 << 21);
        hi = Long.rotateLeft(s1, 28);
        return result;
    }
}
