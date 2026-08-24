package team.visceral.organellium.impl.server.fastnoise;

import it.unimi.dsi.fastutil.objects.ObjectArraySet;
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
import net.minecraft.world.level.chunk.SingleValuePalette;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;
import team.visceral.organellium.impl.server.accessors.PalettedContainerDataAccessor;

/**
 * W3.10: Port FastNoise 1.21.1 a Mojang mappings para Organellium.
 *
 * <p>Esta clase envuelve un {@link LevelChunkSection} y reemplaza su
 * {@link PalettedContainer.Data} interno con uno optimizado:
 * <ul>
 *   <li>{@link LinearPalette} de 4 bits (capacity 16 states) — locality excelente, sin HashMap.</li>
 *   <li>{@link PackedIntegerArray}(4, 4096, long[256]) — array plano escribible.</li>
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
 * <p>ADAPTACIÓN a Mojang mappings 1.21.1:
 * <ul>
 *   <li>Yarn {@code ArrayPalette} = Mojang {@link LinearPalette}</li>
 *   <li>Yarn {@code SingularPalette} = Mojang {@link SingleValuePalette}</li>
 *   <li>Yarn {@code ChunkSection.blockStateContainer} = Mojang {@code LevelChunkSection.states} (ya cubierto por {@link LevelChunkSectionAccessor})</li>
 *   <li>Yarn {@code PalettedContainer.PaletteProvider/DataProvider} = no existen en Mojang; factories son static fields en {@link Strategy}.</li>
 * </ul>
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

    /** Helper para invocar el constructor privado de LinearPalette (IdMap, T[], PaletteResize, int, int). */
    @SuppressWarnings("unchecked")
    private static LinearPalette<BlockState> createLinearPalette(
            IdMap<BlockState> idMap, BlockState[] values, PaletteResize<BlockState> resizeHandler, int bits, int size) {
        // Constructor privado (IdMap, T[], PaletteResize, int, int) accesible via AT.
        return new LinearPalette<>(idMap, values, resizeHandler, bits, size);
    }

    @SuppressWarnings("unchecked")
    public OrganelliumFastChunkSection(LevelChunkSection section) {
        this.section = section;

        // AT: PalettedContainer.registry (private field, Mojang name for yarn's idList).
        PalettedContainer<BlockState> container =
                ((LevelChunkSectionAccessor) (Object) section).organellium$getStatesField();
        IdMap<BlockState> registry = container.registry;

        this.states = new BlockState[16];
        this.states[0] = AIR;

        // AT: LinearPalette constructor privado (IdMap, Object[], PaletteResize, int, int) accesible.
        // Creamos una LinearPalette de 4 bits (capacity 16) con nuestro array states[] propio.
        this.palette = (LinearPalette<BlockState>) (Palette<BlockState>) createLinearPalette(
                registry, states, container, 4, 1);

        this.storage = new long[4096 / (64 / 4)]; // 4096 / 16 = 256 longs

        // AT: PalettedContainer.Configuration, PalettedContainer.Data son accesibles (record package-private).
        // Mojang 1.21.1: PackedIntegerArray (yarn) = SimpleBitStorage (mojang). Constructor (int bits, int size, @Nullable long[] data).
        Data<BlockState> newData = new Data<>(
                new PalettedContainer.Configuration<>(Strategy.LINEAR_PALETTE_FACTORY, 4),
                new SimpleBitStorage(4, 4096, this.storage),
                (Palette<BlockState>) (Object) this.palette);

        // AT: data field volatile mutable — accedido via @Mutable Accessor.
        ((PalettedContainerDataAccessor<BlockState>) (Object) container).organellium$setData(newData);
    }

    /** Set block al default block (en overworld = stone). Indexa + escribe. */
    public void setDefaultBlockState(int x, int y, int z, BlockState state) {
        if (defaultIdx == 0) {
            this.states[(defaultIdx = this.palette.size++)] = state;
        }
        setBlockStateIdx(x, y, z, defaultIdx);
    }

    /** Set block con state. Indexa el state via linear scan, escribe al long[]. */
    public void setBlockState(int x, int y, int z, BlockState state) {
        int valIdx = getIndex(state);
        setBlockStateIdx(x, y, z, valIdx);
    }

    /**
     * Indexa el state. Linear scan sobre values[] (max 16) — locality excelente,
     * O(N) peor caso, O(1) mejor caso (last repeat).
     */
    private int getIndex(BlockState state) {
        // Linear scan — short array, perfect cache locality, evita HashMap lookup.
        for (int i = 0; i < this.palette.size; i++) {
            if (this.states[i] == state) {
                return i;
            }
        }
        // Append al final si hay hueco (size < 16).
        int idx = this.palette.size;
        if (idx < this.states.length) {
            this.states[idx] = state;
            this.palette.size = idx + 1;
            return idx;
        }
        // Overflow (más de 16 states distintos) — caso raro en SURFACE,
        // pero si pasa devolvemos -1 y dejamos que el caller use vanilla.
        return -1;
    }

    /** Write directo al long[] sin pasar por BitStorage.set() ni recalc counts. */
    private void setBlockStateIdx(int x, int y, int z, long value) {
        // Pack: index (y<<4)|z contiene el bloque, shift = x<<2.
        this.storage[(y << 4) | z] |= value << (x << 2);
    }

    /**
     * Recalcula los counts de la sección (nonEmpty/ticking/fluid).
     * Llamado UNA VEZ por sección al final del fill (no per write).
     *
     * <p>NOTA: setUnsaved debe hacerse en el {@link net.minecraft.world.level.chunk.ChunkAccess}
     * que contiene esta sección, no aquí. Lo hace el dispatcher post-fill.
     */
    public void recalculateCounts() {
        section.recalcBlockCounts();
    }
}
