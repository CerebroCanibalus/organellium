package team.visceral.organellium.engine.random;

/**
 * Port of MC's {@code LegacyRandomSource} (1.21.1) — the classic Java LCG
 * (48-bit, multiplier 25214903917, increment 11), used by the End island
 * density function ({@code EndIslandDensityFunction} consumes 17292 values
 * before building its SimplexNoise).
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>constructor: {@code seed = (seed ^ MULTIPLIER) & MODULUS_MASK}</li>
 *   <li>{@code next(bits) = (seed*MULTIPLIER + INCREMENT) & MODULUS_MASK,
 *       return m >>> (48 - bits)}</li>
 *   <li>{@code nextInt(bound)} — Java Random's rejection algorithm with the
 *       power-of-two fast path</li>
 *   <li>{@code nextDouble = ((next(26) << 27) + next(27)) * 2^-53}</li>
 * </ul>
 */
// [DELTA] — F8.1: LegacyRandomSource de MC portado (End island noise).
public final class LegacyRandomSource implements RandomSource {

    private static final long MULTIPLIER = 25214903917L;
    private static final long INCREMENT = 11L;
    private static final long MODULUS_MASK = (1L << 48) - 1;

    private long seed;

    public LegacyRandomSource(long seed) {
        this.seed = (seed ^ MULTIPLIER) & MODULUS_MASK;
    }

    public void setSeed(long seed) {
        this.seed = (seed ^ MULTIPLIER) & MODULUS_MASK;
    }

    private long next(int bits) {
        long m = (this.seed * MULTIPLIER + INCREMENT) & MODULUS_MASK;
        this.seed = m;
        return m >>> (48 - bits);
    }

    @Override
    public int nextInt() {
        return (int) next(32);
    }

    @Override
    public int nextInt(int bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("bound must be positive");
        }
        if ((bound & -bound) == bound) { // power of two
            return (int) ((bound * (long) next(31)) >> 31);
        }
        int bits;
        int val;
        do {
            bits = (int) next(31);
            val = bits % bound;
        } while (bits - val + (bound - 1) < 0);
        return val;
    }

    @Override
    public long nextLong() {
        return ((long) next(32) << 32) + next(32);
    }

    @Override
    public double nextDouble() {
        return ((double) ((next(26) << 27) + next(27))) * 1.1102230246251565E-16;
    }

    @Override
    public float nextFloat() {
        return (float) next(24) / 16777216.0F;
    }

    @Override
    public void consumeCount(int count) {
        for (int i = 0; i < count; i++) {
            nextInt();
        }
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return new PositionalRandomFactory(nextLong(), nextLong());
    }
}