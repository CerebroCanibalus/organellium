package team.visceral.organellium.engine.random;

/**
 * Port of Minecraft's {@code XoroshiroRandomSource} (1.21.1) — the
 * {@code RandomSource} used for worldgen.
 *
 * <p>Bit-exact port verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>{@code (long seed)}: {@code upgradeSeedTo128bit(seed)} + {@code mixSeed}
 *       on both halves (MC {@code RandomSupport.c(seed)})</li>
 *   <li>{@code (long lo, long hi)}: direct state (used by positional factories)</li>
 *   <li>{@code nextBits(bits)} = {@code engine.nextLong() & (1L<<bits)-1}</li>
 *   <li>{@code nextInt(bound)} — Java {@code Random} rejection sampling</li>
 *   <li>{@code nextFloat()} = {@code (float)nextBits(24) * 5.9604645E-8f}</li>
 *   <li>{@code nextDouble()} = {@code (double)nextBits(53) * 1.1102230246251565E-16}</li>
 *   <li>{@code nextGaussian()} — Box-Muller with a one-value cache</li>
 *   <li>{@code fork()} = new source from one {@code nextLong()}</li>
 *   <li>{@code forkPositional()} = positional factory from two {@code nextLong()}s</li>
 * </ul>
 */
// [DELTA] — F8.1: RandomSource de MC portado (worker-local determinista).
public final class XoroshiroRandomSource {

    private final Xoroshiro128PlusPlus engine;
    private final GaussianGenerator gaussian;

    /** MC {@code XoroshiroRandomSource(long)} — world seed with upgrade + mix. */
    public XoroshiroRandomSource(long seed) {
        long[] s = RandomSupport.upgradeSeedTo128bit(seed);
        long lo = RandomSupport.mixSeed(s[0]);
        long hi = RandomSupport.mixSeed(s[1]);
        this.engine = new Xoroshiro128PlusPlus(lo, hi);
        this.gaussian = new GaussianGenerator(this);
    }

    /** MC {@code XoroshiroRandomSource(long, long)} — direct state (positional). */
    public XoroshiroRandomSource(long lo, long hi) {
        this.engine = new Xoroshiro128PlusPlus(lo, hi);
        this.gaussian = new GaussianGenerator(this);
    }

    /** MC {@code nextBits(bits)}: mask the top bits of the next long. */
    public long nextBits(int bits) {
        return engine.nextLong() & (bits == 64 ? -1L : (1L << bits) - 1L);
    }

    /** MC {@code nextLong()}. */
    public long nextLong() {
        return engine.nextLong();
    }

    /** MC {@code nextInt()} — 32 bits as int. */
    public int nextInt() {
        return (int) engine.nextLong();
    }

    /** MC {@code nextInt(bound)} — rejection sampling, bound must be positive. */
    public int nextInt(int bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("Bound must be positive");
        }
        int bits = (int) engine.nextLong();
        long l = Integer.toUnsignedLong(bits);
        long m = l * (long) bound;
        long low = m & 0xFFFFFFFFL;
        if (low < bound) {
            long threshold = (0xFFFFFFFFL - (long) bound + 1L) % bound;
            while (low < threshold) {
                bits = (int) engine.nextLong();
                l = Integer.toUnsignedLong(bits);
                m = l * (long) bound;
                low = m & 0xFFFFFFFFL;
            }
        }
        return (int) (m >>> 32);
    }

    /** MC {@code nextBoolean()}. */
    public boolean nextBoolean() {
        return (engine.nextLong() & 1L) != 0L;
    }

    /** MC {@code nextFloat()}. */
    public float nextFloat() {
        return (float) nextBits(24) * 5.9604645E-8f;
    }

    /** MC {@code nextDouble()}. */
    public double nextDouble() {
        return (double) nextBits(53) * 1.1102230246251565E-16;
    }

    /** MC {@code nextGaussian()}. */
    public double nextGaussian() {
        return gaussian.nextGaussian();
    }

    /** MC {@code fork()}: a new source seeded from this one's current state. */
    public XoroshiroRandomSource fork() {
        return new XoroshiroRandomSource(engine.nextLong());
    }

    /** MC {@code forkPositional()}: the positional factory for noise. */
    public PositionalRandomFactory forkPositional() {
        return new PositionalRandomFactory(engine.nextLong(), engine.nextLong());
    }

    /** MC {@code consumeCount(int)} — consume {@code count} 32-bit values
     *  (each = one engine step), used to keep RNG parity when octaves are
     *  skipped (amplitudes == 0). */
    public void consumeCount(int count) {
        for (int i = 0; i < count; i++) {
            engine.nextLong();
        }
    }
}
