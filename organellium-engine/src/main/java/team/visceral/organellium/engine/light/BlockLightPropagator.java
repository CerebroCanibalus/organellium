package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;

/**
 * Block-light propagation: BFS from block-emitted sources across a region,
 * decreasing by 1 per step through transparent blocks (lightBlock).
 *
 * <p>Region-oriented so workers can resolve disjoint regions in parallel; the
 * {@code propagateBorder} method then stitches light across region boundaries
 * (stencil of borders, ENGINE.md 3.3).</p>
 */
// [DELTA] — Organellium Engine (F8): capa 3, propagador blocklight.
public final class BlockLightPropagator {

    private BlockLightPropagator() {
    }

    /**
     * Propagates block light from {@code sources} within the box
     * [minX..maxX] × [minY..maxY] × [minZ..maxZ] (inclusive).
     * Sources outside the box are ignored.
     */
    public static void propagateRegion(LightLevels levels,
                                       int minX, int minY, int minZ,
                                       int maxX, int maxY, int maxZ,
                                       LightSource... sources) {
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
        // Seed the queue with the sources that are inside the region.
        for (LightSource source : sources) {
            if (source.x() < minX || source.x() > maxX
                    || source.y() < minY || source.y() > maxY
                    || source.z() < minZ || source.z() > maxZ) {
                continue;
            }
            int current = levels.block(source.x(), source.y(), source.z());
            if (source.level() > current) {
                levels.setBlock(source.x(), source.y(), source.z(), source.level());
                enqueue(queue, source.x(), source.y(), source.z());
            }
        }
        while (!queue.isEmpty()) {
            long packed = queue.dequeueLong();
            int x = unpackX(packed);
            int y = unpackY(packed);
            int z = unpackZ(packed);
            int level = levels.block(x, y, z) - 1;
            if (level <= 0) {
                continue;
            }
            // Propagate to the 6 neighbours that are inside the region and brighter.
            tryNeighbour(levels, queue, x + 1, y, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x - 1, y, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y + 1, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y - 1, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y, z + 1, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y, z - 1, level, minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    /**
     * Propagates light that crosses a region boundary: for each position on the
     * boundary plane, take the light level from the adjacent region (already
     * resolved) and flood it into this region.
     *
     * <p>{@code axis}: 0 = X (plane x = {@code boundaryCoord}), 1 = Y, 2 = Z.
     * {@code outward} selects which side is the source (true: +axis).</p>
     */
    public static void propagateBorder(LightLevels levels, int axis, boolean outward,
                                       int boundaryCoord,
                                       int minX, int minY, int minZ,
                                       int maxX, int maxY, int maxZ) {
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
        int sourceCoord = boundaryCoord + (outward ? 1 : -1);
        if (axis == 0) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    int source = levels.block(sourceCoord, y, z);
                    if (source > 0) {
                        levels.setBlock(boundaryCoord, y, z, Math.max(levels.block(boundaryCoord, y, z), source - 1));
                        enqueue(queue, boundaryCoord, y, z);
                    }
                }
            }
        } else if (axis == 1) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    int source = levels.block(x, sourceCoord, z);
                    if (source > 0) {
                        levels.setBlock(x, boundaryCoord, z, Math.max(levels.block(x, boundaryCoord, z), source - 1));
                        enqueue(queue, x, boundaryCoord, z);
                    }
                }
            }
        } else {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    int source = levels.block(x, y, sourceCoord);
                    if (source > 0) {
                        levels.setBlock(x, y, boundaryCoord, Math.max(levels.block(x, y, boundaryCoord), source - 1));
                        enqueue(queue, x, y, boundaryCoord);
                    }
                }
            }
        }
        // Continue flooding through the region from the seeded boundary.
        flood(levels, queue, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static void flood(LightLevels levels, LongArrayFIFOQueue queue,
                              int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        while (!queue.isEmpty()) {
            long packed = queue.dequeueLong();
            int x = unpackX(packed);
            int y = unpackY(packed);
            int z = unpackZ(packed);
            int level = levels.block(x, y, z) - 1;
            if (level <= 0) {
                continue;
            }
            tryNeighbour(levels, queue, x + 1, y, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x - 1, y, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y + 1, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y - 1, z, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y, z + 1, level, minX, minY, minZ, maxX, maxY, maxZ);
            tryNeighbour(levels, queue, x, y, z - 1, level, minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    private static void tryNeighbour(LightLevels levels, LongArrayFIFOQueue queue,
                                     int x, int y, int z, int level,
                                     int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
            return;
        }
        int attenuated = Math.max(0, level - levels.lightBlock(x, y, z));
        if (attenuated > levels.block(x, y, z)) {
            levels.setBlock(x, y, z, attenuated);
            enqueue(queue, x, y, z);
        }
    }

    private static void enqueue(LongArrayFIFOQueue queue, int x, int y, int z) {
        queue.enqueue(pack(x, y, z));
    }

    /** Packs (x, y, z) into a long: 21 bits per coordinate, z lowest. */
    private static long pack(int x, int y, int z) {
        return ((long) x << 42) | ((long) y << 21) | (z & 0x1FFFFF);
    }

    private static int unpackX(long packed) {
        return (int) (packed >> 42);
    }

    private static int unpackY(long packed) {
        return (int) ((packed >> 21) & 0x1FFFFF);
    }

    private static int unpackZ(long packed) {
        return (int) (packed & 0x1FFFFF);
    }
}
