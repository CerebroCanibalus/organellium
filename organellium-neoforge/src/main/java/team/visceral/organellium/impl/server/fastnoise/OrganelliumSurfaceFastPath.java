package team.visceral.organellium.impl.server.fastnoise;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumFastPaletteIndexCache;

/**
 * W3.2: NUEVO path de escritura estilo FastNoise para SURFACE phase.
 *
 * <p>Sustituye al viejo {@code SurfaceFastSetter} (que hookeaba cada setBlockState
 * y escribia via BitStorage). Aqui aprovechamos que vanilla llama setBlockState
 * por cada bloque durante SURFACE; nosotros interceptamos y usamos el cache de
 * indices + two-path write directo al long[] del BitStorage.
 *
 * <p><b>Lifecycle</b>:
 * <ol>
 *   <li>{@link #activate(ChunkAccess, boolean)} — llamado al inicio de buildSurface.
 *       Inicializa el cache y el kill switch.</li>
 *   <li>{@link #tryWrite(int, int, int, BlockState, boolean)} — llamado por el mixin
 *       en ProtoChunk.setBlockState. Retorna true si escribio, false si debe
 *       caer al vanilla.</li>
 *   <li>{@link #deactivate()} — al final de buildSurface. NO llama recalcBlockCounts
 *       porque los counts ya se actualizaron incrementalmente.</li>
 * </ol>
 *
 * <p><b>Kill switch</b>: {@code -Dorganellium.fastnoise=false} desactiva TODO.
 * Default: false hasta validar.
 *
 * <p><b>setUnsaved</b>: como en W2.6 fix, el mixin en ProtoChunk.setBlockState
 * que llama a este codigo SI debe llamar chunk.setUnsaved(true) — eso lo hace
 * el caller (vanilla path) o lo anadimos manualmente aqui.
 */
public final class OrganelliumSurfaceFastPath {

    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.fastnoise", "false"));

    private static final ThreadLocal<OrganelliumSurfaceFastPath> ACTIVE = new ThreadLocal<>();

    private final ChunkAccess chunk;
    private final OrganelliumFastPaletteIndexCache indexCache;
    /** Si true, la paleta se prevee que crezca (slow path). Calculado al activate. */
    private final boolean willGrow;

    private OrganelliumSurfaceFastPath(ChunkAccess chunk, boolean willGrow) {
        this.chunk = chunk;
        this.indexCache = new OrganelliumFastPaletteIndexCache(chunk.getSections());
        this.willGrow = willGrow;
    }

    /**
     * Activa el fast path para este chunk. Llamar desde buildSurface HEAD.
     *
     * @param chunk el chunk que se va a llenar
     * @param willGrow prediccion: true si la paleta crecera (slow path), false si
     *              cabe en 4 bits (fast path)
     */
    public static OrganelliumSurfaceFastPath activate(ChunkAccess chunk, boolean willGrow) {
        if (!ENABLED) return null;
        OrganelliumSurfaceFastPath path = new OrganelliumSurfaceFastPath(chunk, willGrow);
        ACTIVE.set(path);
        return path;
    }

    /** Activa con prediccion por defecto: false (asumimos cabe en 4 bits). */
    public static OrganelliumSurfaceFastPath activate(ChunkAccess chunk) {
        return activate(chunk, false);
    }

    public static OrganelliumSurfaceFastPath getActive() {
        return ACTIVE.get();
    }

    /** Llamar al final de buildSurface. NO recalcula counts (ya incrementales). */
    public static void deactivate() {
        if (!ENABLED) return;
        ACTIVE.remove();
    }

    /**
     * Intenta escribir via fast path. Retorna true si se escribio, false si debe
     * caer al vanilla.
     *
     * <p>El caller (mixin en ProtoChunk.setBlockState) es responsable de NO llamar
     * este metodo si isNotifying=true (queremos writes normales) o si y fuera de
     * rango (queremos vanilla bounds check).
     *
     * @param sectionAccessor accessor a la section (cast a LevelChunkSection)
     * @param x block X local
     * @param y block Y absoluto
     * @param z block Z local
     * @param newState estado a escribir
     * @return true si escrito, false si debe fallback
     */
    public boolean tryWrite(LevelChunkSection section,
                            int x, int y, int z,
                            BlockState newState,
                            BlockState oldState,
                            LevelChunkSectionAccessor sectionAcc) {
        if (this.indexCache.size() == 0) return false;
        int sy = (sectionAcc.organellium$getStatesField().getSerializedSize() > 0)
                ? this.chunk.getSectionIndex(y) : -1;
        if (sy < 0) return false;

        // Si el cache conoce esta section (no air-only al inicio)
        if (sy >= this.indexCache.size()) {
            // Es una section air-only → usamos slow path (puede triggear resize)
            this.indexCache.updateBlock(sy, section, x, y, z, newState, sectionAcc, oldState);
        } else if (this.willGrow) {
            this.indexCache.updateBlock(sy, section, x, y, z, newState, sectionAcc, oldState);
        } else {
            boolean ok = this.indexCache.updateBlockFast(sy, section, x, y, z,
                    newState, sectionAcc, oldState);
            if (!ok) {
                // Cache dice que la paleta excedio 4 bits — usar slow path
                this.indexCache.updateBlock(sy, section, x, y, z, newState, sectionAcc, oldState);
            }
        }
        return true;
    }

    public boolean isActive() {
        return ENABLED;
    }
}
