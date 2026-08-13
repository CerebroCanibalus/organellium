package team.visceral.organellium.engine.random;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Port of Minecraft's {@code RandomSupport} (1.21.1, Mojang mappings) — the
 * seed-upgrade helpers every random source uses.
 *
 * <p>Bit-exact port verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>{@code seedUniquifier()} = {@code AtomicLong.updateAndGet(x -> x * 1181783497276652981L)
 *       ^ System.nanoTime()} — the nanoTime matches vanilla (affects only the
 *       first creation; downstream {@code fork()} chains are pure).</li>
 *   <li>{@code upgradeSeedTo128bit(seed)} = {@code (seed ^ 7640891576956012809L,
 *       seed ^ 7640891576956012809L + -7046029254386353131L)}.</li>
 *   <li>{@code mixSeed(seed)} = the MurmurHash3 finalizer constants.</li>
 * </ul>
 */
// [DELTA] — F8.1: RNG de MC portado (paridad del worldgen exige bits exactos).
public final class RandomSupport {

    private static final long SEED_UNIQUIFIER_UPDATE = 1181783497276652981L;
    private static final long SEED_UNIQUIFIER_INIT = 8682522807148012L;

    // 0x6A09E667F3BCC909 — first constant of upgradeSeedTo128bit (sqrt(2)-1 derived)
    private static final long UPGRADE_XOR = 7640891576956012809L;
    // 0x9E3779B97F4A7C15 — golden ratio constant
    private static final long UPGRADE_ADD = -7046029254386353131L;

    // MurmurHash3 finalizer constants (mixSeed)
    private static final long MIX1 = -4658895280553007687L; // 0xBF58476D1CE4E5B9
    private static final long MIX2 = -7723592293110705685L; // 0x94D049BB133111EB

    private static final AtomicLong SEED_UNIQUIFIER = new AtomicLong(SEED_UNIQUIFIER_INIT);

    private RandomSupport() {
    }

    /** MC {@code seedUniquifier()}: multiply-and-XOR with nanoTime (matches vanilla). */
    public static long seedUniquifier() {
        long updated = SEED_UNIQUIFIER.updateAndGet(v -> v * SEED_UNIQUIFIER_UPDATE);
        return updated ^ System.nanoTime();
    }

    /** MC {@code upgradeSeedTo128bit(long)}: the two seed halves for Xoroshiro. */
    public static long[] upgradeSeedTo128bit(long seed) {
        long l = seed ^ UPGRADE_XOR;
        long m = l + UPGRADE_ADD;
        return new long[]{l, m};
    }

    /** MC {@code mixSeed(long)}: MurmurHash3 finalizer (used by positional factories). */
    public static long mixSeed(long seed) {
        long l = seed;
        l = (l ^ (l >>> 30)) * MIX1;
        l = (l ^ (l >>> 27)) * MIX2;
        return l ^ (l >>> 31);
    }
}
