package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;

/**
 * WLP block-light propagator: same semantics as {@link BlockLightPropagator} but
 * processes rows of 16 blocks in X as a single packed unit (one {@code long},
 * one nibble per block) using {@link LightBits}.
 *
 * <p>Each queue entry is a row {@code (y, z, packed)} where {@code x0 = minX} is
 * constant for a region. {@code packed} channel {@code i} is the light already
 * attenuated by the destination block's opacity (or the raw emission level for a
 * source). A row settles with {@code max(current, packed)}; light leaving the row
 * is decremented and then attenuated by each neighbour's opacity when enqueued â€”
 * so a light source is never attenuated by its own opacity.</p>
 *
 * <p>Performance notes (vs the first WLP prototype): the opacity of each row is
 * computed once and cached in a map (keyed by y,z) instead of re-reading 16
 * lightBlocks per enqueue (6Ã— per propagated row); the queue is primitive
 * ({@code LongArrayFIFOQueue} for packed yz + packed levels) instead of
 * allocating a record per entry.</p>
 */
// [DELTA] â€” Organellium Engine (F8): propagador WLP por filas (0fps.net).
public final class WlpBlockLightPropagator {

    private static final int ROW = 16;

    private WlpBlockLightPropagator() {
    }

    /**
     * Propagates block light from {@code sources} within the box
     * [minX..maxX] Ã— [minY..maxY] Ã— [minZ..maxZ] (inclusive), with identical
     * semantics to {@link BlockLightPropagator#propagateRegion}.
     */
    public static void propagateRegion(LightLevels levels,
                                       int minX, int minY, int minZ,
                                       int maxX, int maxY, int maxZ,
                                       LightSource... sources) {
        // WLP rows are exactly 16 wide; otherwise delegate (same result).
        if (maxX - minX + 1 != ROW) {
            BlockLightPropagator.propagateRegion(levels, minX, minY, minZ,
                    maxX, maxY, maxZ, sources);
            return;
        }

        // Per-row opacity cache: (y,z) -> packed 16-nibble opacity. Computed lazily
        // once per row, reused across all enqueues that touch that row.
        Long2LongOpenHashMap opacityCache = new Long2LongOpenHashMap();
        // Primitive FIFO: parallel queues of packed (y,z) and packed light levels.
        LongArrayFIFOQueue yzQueue = new LongArrayFIFOQueue();
        LongArrayFIFOQueue levelQueue = new LongArrayFIFOQueue();

        // Seed the queue with the sources inside the region. Raw emission level is
        // enqueued (NOT attenuated by the source's own opacity).
        for (LightSource source : sources) {
            if (source.x() < minX || source.x() > maxX
                    || source.y() < minY || source.y() > maxY
                    || source.z() < minZ || source.z() > maxZ) {
                continue;
            }
            if (source.level() > levels.block(source.x(), source.y(), source.z())) {
                long packed = LightBits.set(0, source.x() - minX, source.level());
                yzQueue.enqueue(packYz(source.y(), source.z()));
                levelQueue.enqueue(packed);
            }
        }

        while (!yzQueue.isEmpty()) {
            long yz = yzQueue.dequeueLong();
            long packed = levelQueue.dequeueLong();
            int y = (int) (yz >>> 32);
            int z = (int) (yz & 0xFFFFFFFFL);
            processRow(levels, yzQueue, levelQueue, opacityCache,
                    minX, minY, minZ, maxX, maxY, maxZ, y, z, packed);
        }
    }

    private static void processRow(LightLevels levels,
                                   LongArrayFIFOQueue yzQueue,
                                   LongArrayFIFOQueue levelQueue,
                                   Long2LongOpenHashMap opacityCache,
                                   int minX, int minY, int minZ,
                                   int maxX, int maxY, int maxZ,
                                   int y, int z, long packed) {
        // 1. Current light of the row.
        long current = 0;
        for (int i = 0; i < ROW; i++) {
            current |= ((long) levels.block(minX + i, y, z)) << (4 * i);
        }
        // 2. Channels that improve: incoming (already opacity-attenuated by the
        //    enqueuer, or raw emission for sources) beats the current light.
        long improved = LightBits.lessThan(current, packed);
        if (improved == 0) {
            return; // settled â€” termination.
        }
        long newRow = LightBits.max(current, packed);
        // 3. Write only the improved channels.
        for (int i = 0; i < ROW; i++) {
            if (LightBits.get(improved, i) != 0) {
                levels.setBlock(minX + i, y, z, LightBits.get(newRow, i));
            }
        }
        // 4. Light leaving this row (decremented).
        long propagated = LightBits.decrement(newRow);
        if (propagated == 0) {
            return;
        }
        // Y+ / Y- / Z+ / Z-: whole rows (same X span).
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y + 1, z, propagated, minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y - 1, z, propagated, minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y, z + 1, propagated, minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y, z - 1, propagated, minY, maxY, minZ, maxZ);
        // X+ : channel i -> i+1; X- : channel i -> i-1 (channels leaving the
        // 16-wide row are lost â€” the region is one row wide in X).
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y, z, propagated << 4, minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, yzQueue, levelQueue, opacityCache,
                minX, y, z, propagated >>> 4, minY, maxY, minZ, maxZ);
    }

    private static void enqueueAttenuated(LightLevels levels,
                                          LongArrayFIFOQueue yzQueue,
                                          LongArrayFIFOQueue levelQueue,
                                          Long2LongOpenHashMap opacityCache,
                                          int minX, int y, int z, long propagated,
                                          int minY, int maxY, int minZ, int maxZ) {
        if (y < minY || y > maxY || z < minZ || z > maxZ) {
            return;
        }
        long opacity = rowOpacity(levels, opacityCache, minX, y, z);
        yzQueue.enqueue(packYz(y, z));
        levelQueue.enqueue(LightBits.subtractSaturate(propagated, opacity));
    }

    private static long rowOpacity(LightLevels levels, Long2LongOpenHashMap cache,
                                   int minX, int y, int z) {
        long key = packYz(y, z);
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        long opacity = 0;
        for (int i = 0; i < ROW; i++) {
            opacity |= ((long) levels.lightBlock(minX + i, y, z)) << (4 * i);
        }
        cache.put(key, opacity);
        return opacity;
    }

    private static long packYz(int y, int z) {
        return ((long) y << 32) | (z & 0xFFFFFFFFL);
    }
}
