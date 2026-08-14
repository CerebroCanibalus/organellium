package team.visceral.organellium.engine.noise;

/**
 * Minimal port of MC's {@code ChunkPos} helpers used by the noise caches
 * (the chunk-local position packing for {@code Cache2D} and friends).
 */
// [DELTA] - F8.1: helpers de ChunkPos del motor funcional.
public final class ChunkPosUtil {
    public static final long INVALID_CHUNK_POS = Long.MAX_VALUE;

    private ChunkPosUtil() {
    }

    /** MC {@code ChunkPos.asLong(x, z)}. */
    public static long asLong(int x, int z) {
        return (long) x & 0xFFFFFFFFL | ((long) z & 0xFFFFFFFFL) << 32;
    }
}
