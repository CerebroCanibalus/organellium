package team.visceral.organellium.engine.random;

/**
 * MC {@code RandomSource} — the common RNG interface used by noise (ported
 * from 1.21.1). Implemented by {@link XoroshiroRandomSource} (the modern RNG)
 * and {@link LegacyRandomSource} (Java's LCG, used by the End island noise).
 */
// [DELTA] — F8.1: interfaz RandomSource de MC portada.
public interface RandomSource {

    int nextInt();

    int nextInt(int bound);

    long nextLong();

    double nextDouble();

    float nextFloat();

    /** MC {@code consumeCount(int)} — consume {@code count} 32-bit values. */
    void consumeCount(int count);

    /** MC {@code forkPositional()} — the positional factory for noise. */
    PositionalRandomFactory forkPositional();
}