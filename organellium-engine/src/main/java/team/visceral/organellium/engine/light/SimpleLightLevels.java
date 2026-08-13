package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * In-memory {@link LightLevels} implementation backed by position→level maps.
 *
 * <p>Used by the engine when no Minecraft world is available (tests, or a pure
 * region pass before the bridge writes results into MC sections). Not thread-safe;
 * caller synchronizes when workers share it.</p>
 */
// [DELTA] — Organellium Engine (F8): almacen de luz en memoria.
public class SimpleLightLevels implements LightLevels {

    private final Long2IntMap sky = new Long2IntOpenHashMap();
    private final Long2IntMap block = new Long2IntOpenHashMap();
    private final Long2IntMap lightBlock;

    public SimpleLightLevels() {
        this(new Long2IntOpenHashMap());
    }

    /** @param lightBlockMap a map of (x,y,z)→opacity; missing entries read as 0 */
    public SimpleLightLevels(Long2IntMap lightBlockMap) {
        this.lightBlock = lightBlockMap;
    }

    /** Builds a position key: ((long)x << 42) | ((long)y << 21) | (z & 0x1FFFFF). */
    public static long key(int x, int y, int z) {
        return ((long) x << 42) | ((long) y << 21) | (z & 0x1FFFFF);
    }

    @Override
    public int sky(int x, int y, int z) {
        return sky.get(key(x, y, z));
    }

    @Override
    public void setSky(int x, int y, int z, int level) {
        sky.put(key(x, y, z), level);
    }

    @Override
    public int block(int x, int y, int z) {
        return block.get(key(x, y, z));
    }

    @Override
    public void setBlock(int x, int y, int z, int level) {
        block.put(key(x, y, z), level);
    }

    @Override
    public int lightBlock(int x, int y, int z) {
        return lightBlock.get(key(x, y, z));
    }
}
