package team.visceral.organellium.engine.random;

/**
 * Port of Minecraft's {@code Mth.getSeed(int,int,int)} — the coordinate hash
 * used by positional random factories (noise seeding).
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <pre>
 * long l = (long)(x * 3129871) ^ (long)z * 116129781L ^ (long)y;
 * l = l * l * 42317861L + l * 11L;
 * return l &gt;&gt; 16;
 * </pre>
 */
// [DELTA] — F8.1: hash de coordenadas de MC portado.
final class CoordHash {

    private CoordHash() {
    }

    static long getSeed(int x, int y, int z) {
        long l = (long) (x * 3129871) ^ (long) z * 116129781L ^ (long) y;
        l = l * l * 42317861L + l * 11L;
        return l >> 16;
    }
}
