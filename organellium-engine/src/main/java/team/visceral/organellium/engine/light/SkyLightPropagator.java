package team.visceral.organellium.engine.light;

/**
 * Sky-light propagation: sunlight falls from the top of a column and is absorbed
 * by opaque blocks (lightBlock). Each block receives {@code max(0, above - lightBlock)}.
 * Opaque blocks (lightBlock == 15) cut the column: everything below gets 0.
 *
 * <p>This matches vanilla's per-column skylight behavior and is cheap enough to run
 * per column on workers — the stencil/region merging is the caller's concern.</p>
 */
// [DELTA] — Organellium Engine (F8): capa 3, propagador skylight.
public final class SkyLightPropagator {

    private SkyLightPropagator() {
    }

    /**
     * Propagates sky light down a column from {@code topY} to {@code bottomY}
     * (inclusive). The block at {@code topY} starts at level 15 (sky above).
     *
     * @return the number of blocks whose sky level changed
     */
    public static int propagateColumn(LightLevels levels, int x, int z, int topY, int bottomY) {
        int changed = 0;
        int incoming = 15;
        for (int y = topY; y >= bottomY; y--) {
            int opacity = levels.lightBlock(x, y, z);
            int level = Math.max(0, incoming - opacity);
            int old = levels.sky(x, y, z);
            levels.setSky(x, y, z, level);
            if (level != old) {
                changed++;
            }
            if (opacity >= 15) {
                // Opaque: below this block, no sky light reaches.
                break;
            }
            // Transparent/partial blocks let the remaining light through.
            incoming = level;
        }
        return changed;
    }
}
