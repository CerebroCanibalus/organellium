package team.visceral.organellium.engine.noise;

/**
 * Port of MC's {@code BlockPos} long packing used by the worldgen caches
 * (1.21.1), verified against bytecode 2026-08-13. Layout (from the real
 * {@code BlockPos} static init):
 * <pre>
 *   PACKED_X_LENGTH = PACKED_Z_LENGTH = 26, PACKED_Y_LENGTH = 12
 *   Z_OFFSET = PACKED_Y_LENGTH = 12
 *   X_OFFSET = PACKED_Y_LENGTH + PACKED_Z_LENGTH = 38
 *   long = (x &amp; X_MASK) &lt;&lt; 38  |  (y &amp; Y_MASK)  |  (z &amp; Z_MASK) &lt;&lt; 12
 * </pre>
 * Y occupies the low bits (shift 0); Z the middle; X the high bits.
 */
// [DELTA] — F8.1-bis: helpers de BlockPos del motor funcional.
public final class BlockPosUtil {

    public static final int PACKED_X_LENGTH = 26;
    public static final int PACKED_Z_LENGTH = 26;
    public static final int PACKED_Y_LENGTH = 12;

    private static final int X_OFFSET = PACKED_Y_LENGTH + PACKED_Z_LENGTH;
    private static final int Z_OFFSET = PACKED_Y_LENGTH;

    private static final long PACKED_X_MASK = (1L << PACKED_X_LENGTH) - 1;
    private static final long PACKED_Y_MASK = (1L << PACKED_Y_LENGTH) - 1;
    private static final long PACKED_Z_MASK = (1L << PACKED_Z_LENGTH) - 1;

    private BlockPosUtil() {
    }

    /** MC {@code BlockPos.asLong(x, y, z)} — exact layout, verified. */
    public static long asLong(int x, int y, int z) {
        return ((long) x & PACKED_X_MASK) << X_OFFSET
            | ((long) z & PACKED_Z_MASK) << Z_OFFSET
            | (long) y & PACKED_Y_MASK;
    }

    /** MC {@code BlockPos.getX(long)} — sign-extended via arithmetic shift. */
    public static int getX(long packed) {
        return (int) (packed << 64 - X_OFFSET - PACKED_X_LENGTH >> 64 - PACKED_X_LENGTH);
    }

    /** MC {@code BlockPos.getY(long)} — sign-extended via arithmetic shift. */
    public static int getY(long packed) {
        return (int) (packed << 64 - PACKED_Y_LENGTH >> 64 - PACKED_Y_LENGTH);
    }

    /** MC {@code BlockPos.getZ(long)} — sign-extended via arithmetic shift. */
    public static int getZ(long packed) {
        return (int) (packed << 64 - Z_OFFSET - PACKED_Z_LENGTH >> 64 - PACKED_Z_LENGTH);
    }
}
