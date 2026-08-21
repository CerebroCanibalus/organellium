package team.visceral.organellium.impl.bridge.dfc.cache;

/**
 * F8.4.D.11 — Packs (x, z) coordinates into a single long key for the
 * inline HashMap cache used by the generated fillArray() loop.
 *
 * <p><b>Layout</b>: x in high 32 bits, z in low 32 bits. This matches
 * vanilla MC's {@code ChunkPos.asLong(int, int)} layout, which is what
 * the vanilla {@code Cache2D} class uses. Matching this layout means
 * our cache keys are interchangeable with vanilla's cache keys (useful
 * for future integration with vanilla's own cache state).</p>
 *
 * <p><b>Why a class for this?</b> The key packing logic is used in
 * multiple places (bytecode emission, tests, debug). Centralizing it
 * ensures parity with vanilla and makes the bytecode generator easier
 * to audit.</p>
 */
// [DELTA] — F8.4.D.11: localized key packing for inline cache in fillArray.
public final class Cache2DKeyPacker {

    private Cache2DKeyPacker() {}

    /**
     * Pack (x, z) coordinates into a long using vanilla's ChunkPos layout.
     *
     * <p>Layout: high 32 bits = x (sign-extended via int), low 32 bits = z.
     * The high-bit sign-extension is consistent with {@code
     * net.minecraft.core.SectionPos.asLong} which uses similar trickery
     * for coordinate ranges beyond 2^21.</p>
     *
     * @param x block X coordinate (int)
     * @param z block Z coordinate (int)
     * @return packed long key, unique per (x, z) pair
     */
    public static long packXZ(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }
}