// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.fastnoise;

import java.lang.reflect.Field;
import net.minecraft.core.IdMap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainer.Data;
import net.minecraft.world.level.chunk.PalettedContainer.Strategy;

/**
 * W3.10: Port FastNoise 1.21.1 a Mojang mappings para Organellium.
 *
 * <p>Esta clase envuelve un {@link LevelChunkSection} y reemplaza su
 * {@link PalettedContainer.Data} interno con uno optimizado:
 * <ul>
 *   <li>{@link LinearPalette} de 4 bits (capacity 16 states) — locality excelente, sin HashMap.</li>
 *   <li>{@link SimpleBitStorage}(4, 4096, long[256]) — array plano escribible.</li>
 *   <li>Linear scan en {@code values[]} para {@code idFor()} — O(N) peor caso pero locality.</li>
 * </ul>
 *
 * <p>El bypass evita el overhead de vanilla:
 * <ul>
 *   <li>{@code getAndSetUnchecked}: lookup HashMap + 4 reads + write + counts update (5 compares + branches).</li>
 *   <li>Nuestro path: linear scan en values[16] + 1 write a long[] + counts deferred.</li>
 * </ul>
 *
 * <p><b>Crítico</b>: NO llamamos {@code recalcBlockCounts()} per write. Lo dejamos
 * diferido para el final del fill (en {@link OrganelliumNoiseFillDispatcher#populateNoise}).
 * Esto convierte 17K updates de count O(1) en 1 scan O(N) por section.
 *
 * <p><b>Acceso a campos private</b>: usamos reflection cacheada porque el module barrier
 * de Java 9+ impide que {@code LevelChunkSection} (módulo minecraft@1.21.1) implemente una
 * interfaz de accessor inyectada por mixin (módulo organellium@0.1.0) en runtime: el cast
 * lanza ClassCastException. Un accessor mixin solo es visible desde DENTRO de otro mixin.
 * Esta es la lección módulo system (regla 14, tercera iteración): usar accessors mixin desde
 * código regular es un anti-pattern. Los accessors de ese intento se ELIMINARON en el sweep
 * de código muerto (2026-10-15); el detalle histórico queda en
 * {@code docs/history/AGENTS-pre-fase-0-full.md}.
 */
public final class OrganelliumFastChunkSection {

    /** AIR constant — vanilla lo usa para skip si state == AIR. */
    public static final BlockState AIR = Blocks.AIR.defaultBlockState();

    /** Section vanilla que estamos wrappeando. */
    private final LevelChunkSection section;

    /** Storage directo: 4096 bloques a 4 bits = 256 longs. */
    private final long[] storage;

    /** Paleta linear (4 bits = 16 states max). */
    private final LinearPalette<BlockState> palette;

    /** Array de states: index 0 = AIR, siguientes = bloques añadidos. */
    private final BlockState[] states;

    /** Indice del default block (en overworld = stone). */
    private int defaultIdx = 0;

    // === Reflection cached fields (módulo system workaround) ===
    private static final Field LEVEL_CHUNK_SECTION_STATES_FIELD;
    private static final Field PALETTED_CONTAINER_DATA_FIELD;
    private static final Field PALETTED_CONTAINER_REGISTRY_FIELD;
    private static final Field LINEAR_PALETTE_SIZE_FIELD;

    static {
        try {
            LEVEL_CHUNK_SECTION_STATES_FIELD = LevelChunkSection.class.getDeclaredField("states");
            LEVEL_CHUNK_SECTION_STATES_FIELD.setAccessible(true);
            PALETTED_CONTAINER_DATA_FIELD = PalettedContainer.class.getDeclaredField("data");
            PALETTED_CONTAINER_DATA_FIELD.setAccessible(true);
            PALETTED_CONTAINER_REGISTRY_FIELD = PalettedContainer.class.getDeclaredField("registry");
            PALETTED_CONTAINER_REGISTRY_FIELD.setAccessible(true);
            LINEAR_PALETTE_SIZE_FIELD = LinearPalette.class.getDeclaredField("size");
            LINEAR_PALETTE_SIZE_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException("OrganelliumFastChunkSection: cannot initialize reflection cache", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainer.Data<T> getData(PalettedContainer<T> container) {
        try {
            return (PalettedContainer.Data<T>) PALETTED_CONTAINER_DATA_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.data", e);
        }
    }

    private static <T> void setData(PalettedContainer<T> container, PalettedContainer.Data<T> data) {
        try {
            PALETTED_CONTAINER_DATA_FIELD.set(container, data);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot write PalettedContainer.data", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> IdMap<T> getRegistry(PalettedContainer<T> container) {
        try {
            return (IdMap<T>) PALETTED_CONTAINER_REGISTRY_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.registry", e);
        }
    }

    private static int getPaletteSize(LinearPalette<?> palette) {
        try {
            return LINEAR_PALETTE_SIZE_FIELD.getInt(palette);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LinearPalette.size", e);
        }
    }

    private static void setPaletteSize(LinearPalette<?> palette, int size) {
        try {
            LINEAR_PALETTE_SIZE_FIELD.setInt(palette, size);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot write LinearPalette.size", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<BlockState> getStatesContainer(LevelChunkSection section) {
        try {
            return (PalettedContainer<BlockState>) LEVEL_CHUNK_SECTION_STATES_FIELD.get(section);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LevelChunkSection.states", e);
        }
    }

    /** Helper: crea una LinearPalette de 4 bits con array custom via AT (constructor private). */
    @SuppressWarnings("unchecked")
    private static LinearPalette<BlockState> createLinearPalette(
            IdMap<BlockState> idMap, BlockState[] values, PaletteResize<BlockState> resizeHandler, int bits, int size) {
        return new LinearPalette<>(idMap, values, resizeHandler, bits, size);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public OrganelliumFastChunkSection(LevelChunkSection section) {
        this.section = section;

        // Reflection (módulo system workaround): acceder al PalettedContainer del LevelChunkSection.
        PalettedContainer<BlockState> container = getStatesContainer(section);
        IdMap<BlockState> registry = getRegistry(container);

        this.states = new BlockState[16];
        this.states[0] = AIR;

        // LinearPalette(4 bits, capacity 16) con nuestro array states[] propio via AT (constructor privado).
        this.palette = (LinearPalette<BlockState>) (Palette<BlockState>) createLinearPalette(
                registry, states, container, 4, 1);

        this.storage = new long[4096 / (64 / 4)]; // 4096 / 16 = 256 longs

        // Reemplaza el PalettedContainer.Data con uno optimizado via reflection.
        Data<BlockState> newData = new Data<>(
                new PalettedContainer.Configuration<>(Strategy.LINEAR_PALETTE_FACTORY, 4),
                new SimpleBitStorage(4, 4096, this.storage),
                (Palette<BlockState>) (Object) this.palette);

        setData(container, newData);
    }

    /** Set block al default block (en overworld = stone). Indexa + escribe. */
    public void setDefaultBlockState(int x, int y, int z, BlockState state) {
        if (defaultIdx == 0) {
            this.states[(defaultIdx = getPaletteSize(this.palette))] = state;
            setPaletteSize(this.palette, defaultIdx + 1);
        }
        setBlockStateIdx(x, y, z, defaultIdx);
    }

    /** Set block con state. Indexa el state via linear scan, escribe al long[]. */
    public void setBlockState(int x, int y, int z, BlockState state) {
        int valIdx = getIndex(state);
        if (valIdx < 0) {
            // Overflow: paleta > 16 states distintos. Caemos al vanilla setBlockState.
            section.setBlockState(x, y, z, state, false);
            return;
        }
        setBlockStateIdx(x, y, z, valIdx);
    }

    /**
     * Indexa el state. Linear scan sobre values[] (max 16) — locality excelente,
     * O(N) peor caso, O(1) mejor caso (last repeat).
     */
    private int getIndex(BlockState state) {
        int size = getPaletteSize(this.palette);
        for (int i = 0; i < size; i++) {
            if (this.states[i] == state) {
                return i;
            }
        }
        if (size < this.states.length) {
            this.states[size] = state;
            setPaletteSize(this.palette, size + 1);
            return size;
        }
        // Overflow (más de 16 states distintos) — caso raro en SURFACE,
        // pero si pasa devolvemos -1 y dejamos que el caller use vanilla.
        return -1;
    }

    /** Write directo al long[] sin pasar por BitStorage.set() ni recalc counts. */
    private void setBlockStateIdx(int x, int y, int z, long value) {
        this.storage[(y << 4) | z] |= value << (x << 2);
    }

    /** Recalcula counts (nonEmpty/ticking/fluid). Llamado UNA VEZ por sección al final del fill. */
    public void recalculateCounts() {
        section.recalcBlockCounts();
    }
}
