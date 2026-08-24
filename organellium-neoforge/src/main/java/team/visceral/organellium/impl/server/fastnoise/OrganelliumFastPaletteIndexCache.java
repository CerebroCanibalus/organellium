package team.visceral.organellium.impl.server.fastnoise;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;
import team.visceral.organellium.impl.server.accessors.PalettedContainerDataAccessor;

/**
 * W3.1: cache state->idx por seccion + two-path write directo a long[].
 *
 * <p>Inspirado en FastNoise (ZenXArch) - su {@code FastPaletteIndexCache}.
 * La idea: en SURFACE phase, la misma paleta se reutiliza ~17K veces por chunk.
 * Cada llamada a {@code palette.idFor(state)} hace lookup en HashMap.
 * Cacheamos el id por (section, state) y escribimos directo al long[] del BitStorage.
 *
 * <p><b>Two-path write</b>:
 * <ul>
 *   <li>{@link #updateBlockFast} — escribe directo al long[] storage asumiendo que
 *       cabe en 4 bits (LinearPalette, max 16 states). Sin overhead de BitStorage.</li>
 *   <li>{@link #updateBlock} — si la paleta cabe todavía, también escribe al long[].
 *       Si no, delega a {@link BitStorage#set} (que internamente maneja el resize).</li>
 * </ul>
 *
 * <p>Prediccion: {@link #willGrow} se calcula UNA vez al inicio del chunk y
 * determina el path a usar.
 *
 * <p>Counts incrementales: si se setea un bloque no-air/no-fluid, incrementamos
 * los contadores de la seccion directamente (via accessor). Al final NO llamamos
 * recalcBlockCounts() — los contadores ya estan bien.
 */
public final class OrganelliumFastPaletteIndexCache {

    /** Sections que tenian contenido al inicio del fill. */
    private final int[] sectionIndices;
    /** Cache por seccion: ultimo state que pasamos. */
    private final BlockState[] lastStatePerSection;
    /** Cache por seccion: idx del ultimo state. */
    private final int[] lastIdxPerSection;
    /** True si la paleta de la seccion sigue siendo LinearPalette (4 bits = 16 max). */
    private final boolean[] stillLinear;

    public OrganelliumFastPaletteIndexCache(LevelChunkSection[] sections) {
        int size = 0;
        int maxIdx = -1;
        for (int i = sections.length - 1; i >= 0; i--) {
            if (sections[i] != null && !sections[i].hasOnlyAir()) {
                maxIdx = i;
                break;
            }
        }
        if (maxIdx < 0) {
            this.sectionIndices = new int[0];
            this.lastStatePerSection = new BlockState[0];
            this.lastIdxPerSection = new int[0];
            this.stillLinear = new boolean[0];
            return;
        }
        size = maxIdx + 1;
        this.sectionIndices = new int[size];
        this.lastStatePerSection = new BlockState[size];
        this.lastIdxPerSection = new int[size];
        this.stillLinear = new boolean[size];
        for (int i = 0; i < size; i++) {
            this.sectionIndices[i] = i;
            // Se asume LinearPalette inicialmente; updateBlock puede invalidarlo.
            this.stillLinear[i] = true;
        }
    }

    /** Numero de sections que la cache conoce (no air-only). */
    public int size() {
        return this.sectionIndices.length;
    }

    /**
     * Prediccion: si el numero maximo de states actuales en cualquier seccion
     * + los nuevos states del rule supera 16, la paleta crecera y necesitaremos
     * el slow path (updateBlock).
     *
     * @param maxCurrentSize tamano maximo de cualquier paleta actual
     * @param newStatesCount numero de states distintos que el rule puede emitir
     * @return true si creemos que crecera (slow path), false si cabe en 4 bits (fast path)
     */
    public static boolean willGrow(int maxCurrentSize, int newStatesCount) {
        return (maxCurrentSize + newStatesCount) > 16;
    }

    /**
     * FAST PATH: escribe directo al long[] del BitStorage asumiendo que la paleta
     * cabe en 4 bits. Si la paleta crece (palette.size > 16) en medio del fill,
     * caemos al slow path automaticamente (next call uses updateBlock).
     *
     * <p>Tambien actualiza los counts incrementales via accessor.
     *
     * @return true si se escribio, false si el fast path fallo y hay que usar updateBlock
     */
    public boolean updateBlockFast(int sy, LevelChunkSection section,
                                    int x, int y, int z, BlockState newState,
                                    LevelChunkSectionAccessor sectionAcc,
                                    BlockState oldState) {
        int idx = getIdxFast(sy, section, newState);
        // Si idx >= 16, la paleta excedio LinearPalette (4 bits). Invalidar fast path.
        if (idx >= 16) {
            this.stillLinear[sy] = false;
            return false;
        }

        PalettedContainer<BlockState> container = sectionAcc.organellium$getStatesField();
        BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().storage();
        long[] data = storage.getRaw();

        // Indice packed: (y << 4 | z) << 2 | x, donde el resultado se multiplica por bits
        // Como solo manejamos 4 bits aca, el calculo es directo:
        int dataIdx = (y << 4) | z;
        int shift = x << 2;
        data[dataIdx] = (data[dataIdx] & ~(0xFL << shift)) | (((long) idx) << shift);

        // Counts incrementales: solo si old != new y alguno es no-air/no-fluid
        updateCounts(sectionAcc, oldState, newState);
        return true;
    }

    /**
     * SLOW PATH: usa BitStorage.set() (que internamente maneja resize si hace falta).
     * Mas lento que fast path pero correcto en todos los casos.
     */
    public void updateBlock(int sy, LevelChunkSection section,
                            int x, int y, int z, BlockState newState,
                            LevelChunkSectionAccessor sectionAcc,
                            BlockState oldState) {
        PalettedContainer<BlockState> container = sectionAcc.organellium$getStatesField();
        if (this.stillLinear[sy]) {
            // Todavia cabe en 4 bits: intentar fast path
            int idx = getIdxFast(sy, section, newState);
            if (idx < 16) {
                BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                        .organellium$getData().storage();
                long[] data = storage.getRaw();
                int dataIdx = (y << 4) | z;
                int shift = x << 2;
                data[dataIdx] = (data[dataIdx] & ~(0xFL << shift)) | (((long) idx) << shift);
                updateCounts(sectionAcc, oldState, newState);
                return;
            }
            // Excedio 4 bits: invalidar cache de esta seccion
            this.stillLinear[sy] = false;
        }
        // Fallback: usar BitStorage.set() vanilla. Esto puede triggear resize.
        BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().storage();
        int idx = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().palette().idFor(newState);
        storage.set((y << 4 | z) << 4 | x, idx);
        updateCounts(sectionAcc, oldState, newState);
    }

    private int getIdxFast(int sy, LevelChunkSection section, BlockState state) {
        if (this.lastStatePerSection[sy] == state) {
            return this.lastIdxPerSection[sy];
        }
        PalettedContainer<BlockState> container = ((LevelChunkSectionAccessor) (Object) section)
                .organellium$getStatesField();
        PalettedContainer.Data<BlockState> data = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData();
        int idx = data.palette().idFor(state);
        this.lastStatePerSection[sy] = state;
        this.lastIdxPerSection[sy] = idx;
        return idx;
    }

    /**
     * W3.2: counts incrementales via accessor.
     * No llamamos recalcBlockCounts() al final — estos contadores ya estan bien.
     *
     * <p>NOTA: oldState puede ser null en el primer write (la seccion era air-only).
     */
    private static void updateCounts(LevelChunkSectionAccessor acc,
                                     BlockState oldState, BlockState newState) {
        // Decrementar old
        if (oldState != null && !oldState.isAir()) {
            acc.organellium$setNonEmptyBlockCount(
                    (short) (acc.organellium$getNonEmptyBlockCount() - 1));
            if (oldState.isRandomlyTicking()) {
                acc.organellium$setTickingBlockCount(
                        (short) (acc.organellium$getTickingBlockCount() - 1));
            }
            if (!oldState.getFluidState().isEmpty()) {
                acc.organellium$setTickingFluidCount(
                        (short) (acc.organellium$getTickingFluidCount() - 1));
            }
        }
        // Incrementar new
        if (newState != null && !newState.isAir()) {
            acc.organellium$setNonEmptyBlockCount(
                    (short) (acc.organellium$getNonEmptyBlockCount() + 1));
            if (newState.isRandomlyTicking()) {
                acc.organellium$setTickingBlockCount(
                        (short) (acc.organellium$getTickingBlockCount() + 1));
            }
            if (!newState.getFluidState().isEmpty()) {
                acc.organellium$setTickingFluidCount(
                        (short) (acc.organellium$getTickingFluidCount() + 1));
            }
        }
    }
}
