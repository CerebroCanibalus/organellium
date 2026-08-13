package team.visceral.organellium.engine.light;

/**
 * Storage abstraction for light levels — the propagators read/write through this
 * interface so they stay free of any concrete section representation (and of
 * Minecraft entirely). The NeoForge bridge adapts MC's {@code LevelChunkSection}
 * light arrays onto this.
 */
// [DELTA] — Organellium Engine (F8): capa 3, almacen de luz.
public interface LightLevels {

    /** Sky light level (0-15) at a block position. */
    int sky(int x, int y, int z);

    /** Sets sky light level (0-15) at a block position. */
    void setSky(int x, int y, int z, int level);

    /** Block light level (0-15) at a block position. */
    int block(int x, int y, int z);

    /** Sets block light level (0-15) at a block position. */
    void setBlock(int x, int y, int z, int level);

    /**
     * Light-block (opacity) at a block position: 0 = fully transparent,
     * 15 = fully opaque. The propagators subtract this from incoming light.
     */
    int lightBlock(int x, int y, int z);
}
