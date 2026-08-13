package team.visceral.organellium.engine.light;

/**
 * Flat-array {@link LightLevels}: dense 16×16×16 block/sky/opacity arrays.
 *
 * <p>Mimics Minecraft's actual section storage (contiguous arrays, no hash
 * lookup). Used by the benchmark to answer: does WLP win when memory access is
 * contiguous instead of map-based? The NeoForge bridge will adapt MC's nibble
 * arrays onto this shape.</p>
 */
// [DELTA] — Organellium Engine (F8): almacén plano para el puente.
public class FlatLightLevels implements LightLevels {

    private final int[] block = new int[16 * 16 * 16];
    private final int[] sky = new int[16 * 16 * 16];
    private final int[] opacity = new int[16 * 16 * 16];

    public void setOpacity(int x, int y, int z, int value) {
        opacity[idx(x, y, z)] = value;
    }

    private static int idx(int x, int y, int z) {
        return (x << 8) | (y << 4) | z;
    }

    @Override
    public int sky(int x, int y, int z) {
        return sky[idx(x, y, z)];
    }

    @Override
    public void setSky(int x, int y, int z, int level) {
        sky[idx(x, y, z)] = level;
    }

    @Override
    public int block(int x, int y, int z) {
        return block[idx(x, y, z)];
    }

    @Override
    public void setBlock(int x, int y, int z, int level) {
        block[idx(x, y, z)] = level;
    }

    @Override
    public int lightBlock(int x, int y, int z) {
        return opacity[idx(x, y, z)];
    }
}
