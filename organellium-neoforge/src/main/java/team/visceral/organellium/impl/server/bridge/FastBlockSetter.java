package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.util.BitStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.aquifer.FluidKind;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * F8.4.X — Bypasses {@code LevelChunkSection.setBlockState()} during worldgen fill.
 *
 * <p>During the NOISE fill step, only 3-4 block states are used (stone, water,
 * lava, air). Vanilla's {@code setBlockState} goes through palette lookup,
 * potential resize, and ID resolution on EVERY call. This class pre-resolves
 * the palette IDs and writes directly to the {@code BitStorage}, bypassing
 * all that overhead.</p>
 *
 * <p>Technique from Noisium/FastNoise: "Setting the blockstate via
 * abstractions/built-in functions is bypassed. Instead, the block states
 * are set directly in the palette storage."</p>
 *
 * <p>Thread-UNSAFE: use only in single-threaded fill paths (EngineChunkFiller).</p>
 */
// [DELTA] — F8.4.X: setBlockState bypass for worldgen fill.
public final class FastBlockSetter {

    private static final Logger LOGGER = LoggerFactory.getLogger("FastBlockSetter");

    // Reflection handles (cached once)
    private static Field sectionStatesField;
    private static Field dataField;
    private static boolean available = false;

    static {
        try {
            sectionStatesField = LevelChunkSection.class.getDeclaredField("states");
            sectionStatesField.setAccessible(true);
            dataField = PalettedContainer.class.getDeclaredField("data");
            dataField.setAccessible(true);
            available = true;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] Reflection init failed: {}", e.getMessage());
        }
    }

    // Per-section state (reset on each init)
    private int solidId = -1;
    private int waterId = -1;
    private int lavaId = -1;
    private int bitsPerEntry;
    private long[] storageData;
    private boolean ready = false;

    /**
     * Initialize for a given chunk section. Resolves palette IDs and
     * caches the storage array for fast writes.
     */
    @SuppressWarnings("unchecked")
    public boolean init(LevelChunkSection section, BlockState defaultBlock) {
        if (!available) return false;
        try {
            PalettedContainer<BlockState> states = (PalettedContainer<BlockState>) sectionStatesField.get(section);

            // Prime the palette: set once for each state to force palette expansion
            states.set(0, 0, 0, defaultBlock);
            states.set(0, 0, 1, Blocks.WATER.defaultBlockState());
            states.set(0, 0, 2, Blocks.LAVA.defaultBlockState());

            Object rawData = dataField.get(states);

            // PalettedContainer.Data is a record — use accessor methods
            Object palette = rawData.getClass().getMethod("palette").invoke(rawData);
            BitStorage storage = (BitStorage) rawData.getClass().getMethod("storage").invoke(rawData);

            bitsPerEntry = storage.getBits();
            if (bitsPerEntry <= 0) {
                LOGGER.warn("[FastBlockSetter] bitsPerEntry={}, cannot use fast path", bitsPerEntry);
                ready = false;
                return false;
            }
            storageData = storage.getRaw();

            // Resolve palette IDs — these are now stable after priming
            Method idForMethod = palette.getClass().getMethod("idFor", Object.class);
            solidId = (int) idForMethod.invoke(palette, defaultBlock);
            waterId = (int) idForMethod.invoke(palette, Blocks.WATER.defaultBlockState());
            lavaId = (int) idForMethod.invoke(palette, Blocks.LAVA.defaultBlockState());

            ready = true;
            return true;
        } catch (Exception e) {
            LOGGER.warn("[FastBlockSetter] Init failed: {}", e.getMessage());
            ready = false;
            return false;
        }
    }

    /**
     * Set the solid (defaultBlock) state — the most common case during worldgen.
     */
    public void setSolid(int x, int y, int z) {
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        setStorageValue(index, solidId);
    }

    /**
     * Set a block state by FluidKind. Returns true if set, false if air/skip.
     */
    public boolean setByFluidKind(int x, int y, int z, FluidKind kind) {
        if (kind == null) return false;
        int id = switch (kind) {
            case WATER -> waterId;
            case LAVA -> lavaId;
            default -> -1;
        };
        if (id < 0) return false;
        int index = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        setStorageValue(index, id);
        return true;
    }

    /**
     * Direct bit-packed write to the storage long[].
     * Core optimization: no palette lookup, no resize, no ID resolution.
     */
    private void setStorageValue(int index, int value) {
        int valuesPerLong = 64 / bitsPerEntry;
        int longIndex = index / valuesPerLong;
        int bitOffset = (index % valuesPerLong) * bitsPerEntry;
        long mask = ((1L << bitsPerEntry) - 1) << bitOffset;
        storageData[longIndex] = (storageData[longIndex] & ~mask) | (((long) value << bitOffset) & mask);
    }

    /**
     * Mark the section as dirty after bulk writes.
     */
    public void markDirty(LevelChunkSection section) {
        section.recalcBlockCounts();
    }

    public boolean isReady() { return ready; }
}
