// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.fastnoise;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;
import team.visceral.organellium.impl.server.accessors.PalettedContainerDataAccessor;

/**
 * W3.1+W3.3: cache state->idx por seccion + two-path write directo a long[].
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
 * <p><b>W3.3 fix: NO leemos oldState, NO usamos counts incrementales</b>.
 * Vanilla lo hace, pero ese codigo (seccion.setBlockState) cuesta un lookup
 * extra en BitStorage + 3 comparaciones por write (~17K por chunk).
 * En su lugar, al cerrar el fill (ver OrganelliumSurfaceFastPath.finish()),
 * llamamos {@code recalcBlockCounts} UNA VEZ por cada section tocada.
 * Esto es O(secciones_tocadas * 4096) vs O(writes * 4) = ~28K vs ~68K.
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
     */
    public static boolean willGrow(int maxCurrentSize, int newStatesCount) {
        return (maxCurrentSize + newStatesCount) > 16;
    }

    /**
     * FAST PATH: escribe directo al long[] del BitStorage asumiendo que la paleta
     * cabe en 4 bits. Si la paleta crece (palette.size > 16) en medio del fill,
     * caemos al slow path automaticamente (next call uses updateBlock).
     *
     * @return true si se escribio, false si el fast path fallo y hay que usar updateBlock
     */
    public boolean updateBlockFast(int sy, LevelChunkSection section,
                                    int x, int y, int z, BlockState newState,
                                    LevelChunkSectionAccessor sectionAcc) {
        int idx = getIdxFast(sy, section, newState);
        if (idx >= 16) {
            this.stillLinear[sy] = false;
            return false;
        }

        PalettedContainer<BlockState> container = sectionAcc.organellium$getStatesField();
        BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().storage();
        long[] data = storage.getRaw();

        int dataIdx = (y << 4) | z;
        int shift = x << 2;
        data[dataIdx] = (data[dataIdx] & ~(0xFL << shift)) | (((long) idx) << shift);
        return true;
    }

    /**
     * SLOW PATH: usa BitStorage.set() (que internamente maneja resize si hace falta).
     * Mas lento que fast path pero correcto en todos los casos.
     */
    public void updateBlock(int sy, LevelChunkSection section,
                            int x, int y, int z, BlockState newState,
                            LevelChunkSectionAccessor sectionAcc) {
        PalettedContainer<BlockState> container = sectionAcc.organellium$getStatesField();
        if (this.stillLinear[sy]) {
            int idx = getIdxFast(sy, section, newState);
            if (idx < 16) {
                BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                        .organellium$getData().storage();
                long[] data = storage.getRaw();
                int dataIdx = (y << 4) | z;
                int shift = x << 2;
                data[dataIdx] = (data[dataIdx] & ~(0xFL << shift)) | (((long) idx) << shift);
                return;
            }
            this.stillLinear[sy] = false;
        }
        BitStorage storage = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().storage();
        int idx = ((PalettedContainerDataAccessor<BlockState>) (Object) container)
                .organellium$getData().palette().idFor(newState);
        storage.set((y << 4 | z) << 4 | x, idx);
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
}
