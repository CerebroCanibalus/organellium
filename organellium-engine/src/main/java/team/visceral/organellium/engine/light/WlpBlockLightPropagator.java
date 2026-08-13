package team.visceral.organellium.engine.light;

import java.util.ArrayDeque;

/**
 * WLP block-light propagator: same semantics as {@link BlockLightPropagator} but
 * processes rows of 16 blocks in X as a single packed unit (one {@code long},
 * one nibble per block) using {@link LightBits}.
 *
 * <p>Each queue entry is a row {@code (x0, y, z, packed)} where {@code packed}
 * channel {@code i} is the light already attenuated by the destination block's
 * opacity (or the raw emission level for a source). A row settles with
 * {@code max(current, packed)}; light leaving the row is decremented and then
 * attenuated by each neighbour's opacity when enqueued — so a light source is
 * never attenuated by its own opacity (mirrors the scalar propagator).</p>
 *
 * <p>Termination: a row only propagates when it improved (lit new channels), so
 * settled rows stop expanding; each hop decrements the level to 0.</p>
 *
 * <p>Current constraint: only regions with a full 16-wide X span are accelerated;
 * other regions delegate to the scalar propagator.</p>
 */
// [DELTA] — Organellium Engine (F8): propagador WLP por filas (0fps.net).
public final class WlpBlockLightPropagator {

    private static final int ROW = 16;

    private WlpBlockLightPropagator() {
    }

    /** A row of 16 blocks in X: channel i = block (x0+i, y, z). */
    private record Row(int x0, int y, int z, long packed) {
    }

    /**
     * Propagates block light from {@code sources} within the box
     * [minX..maxX] × [minY..maxY] × [minZ..maxZ] (inclusive), with identical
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

        ArrayDeque<Row> queue = new ArrayDeque<>();
        // Seed the queue with the sources inside the region. The raw emission
        // level is enqueued (NOT attenuated by the source's own opacity). The
        // row processing writes it because current < source level.
        for (LightSource source : sources) {
            if (source.x() < minX || source.x() > maxX
                    || source.y() < minY || source.y() > maxY
                    || source.z() < minZ || source.z() > maxZ) {
                continue;
            }
            if (source.level() > levels.block(source.x(), source.y(), source.z())) {
                long packed = LightBits.set(0, source.x() - minX, source.level());
                queue.add(new Row(minX, source.y(), source.z(), packed));
            }
        }

        while (!queue.isEmpty()) {
            processRow(levels, queue, queue.poll(),
                    minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    private static void processRow(LightLevels levels, ArrayDeque<Row> queue, Row row,
                                   int minX, int minY, int minZ,
                                   int maxX, int maxY, int maxZ) {
        // 1. Current light of the row.
        long current = 0;
        for (int i = 0; i < ROW; i++) {
            current |= ((long) levels.block(row.x0() + i, row.y(), row.z())) << (4 * i);
        }
        // 2. Channels that improve: incoming (already opacity-attenuated by the
        //    enqueuer, or raw emission for sources) beats the current light.
        long improved = LightBits.lessThan(current, row.packed());
        if (improved == 0) {
            // Nothing new lit: settled. Do not propagate (termination).
            return;
        }
        long newRow = LightBits.max(current, row.packed());
        // 3. Write only the improved channels.
        for (int i = 0; i < ROW; i++) {
            if (LightBits.get(improved, i) != 0) {
                levels.setBlock(row.x0() + i, row.y(), row.z(), LightBits.get(newRow, i));
            }
        }
        // 4. Light leaving this row (decremented) — attenuated by each neighbour's
        //    opacity when enqueued, so a source is never dimmed by itself.
        long propagated = LightBits.decrement(newRow);
        if (propagated == 0) {
            return;
        }
        // Y+ / Y- / Z+ / Z-: whole rows (same X span).
        enqueueAttenuated(levels, queue, row.x0(), row.y() + 1, row.z(), propagated,
                minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, queue, row.x0(), row.y() - 1, row.z(), propagated,
                minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, queue, row.x0(), row.y(), row.z() + 1, propagated,
                minY, maxY, minZ, maxZ);
        enqueueAttenuated(levels, queue, row.x0(), row.y(), row.z() - 1, propagated,
                minY, maxY, minZ, maxZ);
        // X+ : channel i moves to i+1; X- : channel i moves to i-1. Channels that
        // leave the 16-wide row are lost (the region is one row wide in X).
        enqueueAttenuatedShifted(levels, queue, row.x0(), row.y(), row.z(),
                propagated << 4, minY, maxY, minZ, maxZ);
        enqueueAttenuatedShifted(levels, queue, row.x0(), row.y(), row.z(),
                propagated >>> 4, minY, maxY, minZ, maxZ);
    }

    private static void enqueueAttenuated(LightLevels levels, ArrayDeque<Row> queue,
                                          int x0, int y, int z, long propagated,
                                          int minY, int maxY, int minZ, int maxZ) {
        if (y < minY || y > maxY || z < minZ || z > maxZ) {
            return;
        }
        long opacity = rowOpacity(levels, x0, y, z);
        queue.add(new Row(x0, y, z, LightBits.subtractSaturate(propagated, opacity)));
    }

    private static void enqueueAttenuatedShifted(LightLevels levels, ArrayDeque<Row> queue,
                                                 int x0, int y, int z, long shifted,
                                                 int minY, int maxY, int minZ, int maxZ) {
        long opacity = rowOpacity(levels, x0, y, z);
        queue.add(new Row(x0, y, z, LightBits.subtractSaturate(shifted, opacity)));
    }

    private static long rowOpacity(LightLevels levels, int x0, int y, int z) {
        long opacity = 0;
        for (int i = 0; i < ROW; i++) {
            opacity |= ((long) levels.lightBlock(x0 + i, y, z)) << (4 * i);
        }
        return opacity;
    }
}
