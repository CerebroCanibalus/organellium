package team.visceral.organellium.engine.random;

/**
 * Port of Minecraft's {@code PositionalRandomFactory} (1.21.1) — derives
 * deterministic per-position random sources for noise.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>{@code at(x,y,z)} = {@code new XoroshiroRandomSource(Mth.getSeed(x,y,z) ^ seedLo, seedHi)}</li>
 *   <li>{@code withSeed(seed)} = {@code new XoroshiroRandomSource(seed ^ seedLo, seed ^ seedHi)}</li>
 *   <li>created by {@code XoroshiroRandomSource.forkPositional()} from two
 *       {@code nextLong()}s of the parent state (deterministic chain).</li>
 * </ul>
 */
// [DELTA] — F8.1: positional factory de MC portado (semillas por posición).
public final class PositionalRandomFactory {

    private final long seedLo;
    private final long seedHi;

    PositionalRandomFactory(long seedLo, long seedHi) {
        this.seedLo = seedLo;
        this.seedHi = seedHi;
    }

    /** MC {@code fromSeed(long)} — mixSeed as the base seed half. */
    public static PositionalRandomFactory fromSeed(long seed) {
        return new PositionalRandomFactory(RandomSupport.mixSeed(seed), 0L);
    }

    /** MC {@code at(x,y,z)} — deterministic per-position source. */
    public XoroshiroRandomSource at(int x, int y, int z) {
        long l = CoordHash.getSeed(x, y, z) ^ seedLo;
        return new XoroshiroRandomSource(l, seedHi);
    }

    /** MC {@code withSeed(seed)} — deterministic per-name source. */
    public XoroshiroRandomSource withSeed(long seed) {
        return new XoroshiroRandomSource(seed ^ seedLo, seed ^ seedHi);
    }

    /** MC {@code withSeed(String)} — hashed name source (Guava MD5 equivalent is
     *  not needed for noise; kept for API parity, deterministic). */
    public XoroshiroRandomSource withSeed(String name) {
        long h = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < name.length(); i++) {
            h = (h * 31L) + name.charAt(i);
        }
        return withSeed(h);
    }
}
