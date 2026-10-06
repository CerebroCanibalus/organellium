// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.fastnoise;

import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import team.visceral.organellium.impl.worldgen.VanillaBlockStateRef;

/**
 * W3.10: Port FastWorldgen.populateNoise 1.21.1 a Mojang mappings.
 *
 * <p>Reemplaza el ciclo triple-nested de {@code NoiseBasedChunkGenerator.doFill} con
 * uno que escribe DIRECTO al {@code long[]} del BitStorage via
 * {@link OrganelliumFastChunkSection}, evitando el overhead de vanilla
 * ({@code PalettedContainer.getAndSetUnchecked} + counts incrementales por bloque).
 *
 * <p><b>Ganancia esperada</b>: ~1.69x en fill noise (FastNoise 1.21.1).
 *
 * <p><b>Adaptación Mojang 1.21.1</b>:
 * <ul>
 *   <li>Yarn {@code ChunkNoiseSampler} (clase separada) = Mojang {@link NoiseChunk} (todo integrado).</li>
 *   <li>Yarn {@code sampleBlockState()} = Mojang {@code NoiseChunk.getInterpolatedState()} (protected, accesible).</li>
 *   <li>Yarn {@code getHorizontalCellBlockCount()} = Mojang {@code NoiseChunk.cellWidth()} (protected).</li>
 *   <li>Yarn {@code getVerticalCellBlockCount()} = Mojang {@code NoiseChunk.cellHeight()} (protected).</li>
 *   <li>Yarn {@code AquiferSampler} = Mojang {@link Aquifer} (interface).</li>
 *   <li>Yarn {@code getAquiferSampler()} = Mojang {@code NoiseChunk.aquifer()} (público).</li>
 *   <li>Yarn {@code markBlockForPostprocessing} = Mojang {@code ChunkAccess.markPosForPostprocessing}.</li>
 * </ul>
 */
public final class OrganelliumNoiseFillDispatcher {

    public static final BlockState AIR = Blocks.AIR.defaultBlockState();

    /** Kill switch para el bypass FastNoise-style. Default ON (Boolean.getBoolean). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.fastnoise");

    // === Telemetria ===
    private static final java.util.concurrent.atomic.AtomicLong ATTEMPTS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong APPLIED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FALLBACK_EMPTY = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FALLBACK_KILL = new java.util.concurrent.atomic.AtomicLong();

    // === Telemetria de timing (para medir overhead del bypass W3.10) ===
    private static final java.util.concurrent.atomic.AtomicLong TOTAL_NS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong REFLECTION_NS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong WRITE_NS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FINALIZE_NS = new java.util.concurrent.atomic.AtomicLong();

    /** Reportar estadisticas de uso del bypass (llamado desde el harness). */
    public static String getTelemetry() {
        long attempts = ATTEMPTS.get();
        long applied = APPLIED.get();
        long fbEmpty = FALLBACK_EMPTY.get();
        long fbKill = FALLBACK_KILL.get();
        long n = applied > 0 ? applied : 1;
        long totalMs = TOTAL_NS.get() / 1_000_000L;
        long reflMs = REFLECTION_NS.get() / 1_000_000L;
        long writeMs = WRITE_NS.get() / 1_000_000L;
        long finMs = FINALIZE_NS.get() / 1_000_000L;
        double avgMs = applied > 0 ? (double) TOTAL_NS.get() / 1_000_000.0 / n : 0;
        double avgReflPct = totalMs > 0 ? 100.0 * reflMs / totalMs : 0;
        double avgWritePct = totalMs > 0 ? 100.0 * writeMs / totalMs : 0;
        double avgFinPct = totalMs > 0 ? 100.0 * finMs / totalMs : 0;
        return String.format("attempts=%d applied=%d(%.1f%%) fbEmpty=%d fbKill=%d | avg=%.2fms/chunk [refl=%.1f%% write=%.1f%% fin=%.1f%%]",
                attempts, applied, attempts > 0 ? 100.0 * applied / attempts : 0,
                fbEmpty, fbKill, avgMs, avgReflPct, avgWritePct, avgFinPct);
    }

    /** Reset de contadores (para ventanas de medicion). */
    public static void resetTelemetry() {
        ATTEMPTS.set(0); APPLIED.set(0); FALLBACK_EMPTY.set(0); FALLBACK_KILL.set(0);
        TOTAL_NS.set(0); REFLECTION_NS.set(0); WRITE_NS.set(0); FINALIZE_NS.set(0);
    }

    public static void recordFallbackNonEmpty() {
        FALLBACK_EMPTY.incrementAndGet();
    }

    public static void recordFallbackKill() {
        FALLBACK_KILL.incrementAndGet();
    }

    // === W3.13 #1: AT hace getInterpolatedState/cellWidth/cellHeight públicos en NoiseChunk ===
    // === y states público en LevelChunkSection (ver accesstransformer.cfg). Llamada directa, ===
    // === sin reflection en el hot loop (elimina el 34.4% de overhead medido en W3.10 diagnosis). ===

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainer.Data<T> getData(PalettedContainer<T> container) {
        return container.data;
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<BlockState> getStatesContainer(LevelChunkSection section) {
        return section.states;
    }

    /**
     * Indica si el chunk está completamente vacío (todas las secciones son
     * SingularPalette). Si lo está, el bypass es seguro (no hay state previo
     * que perder).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean isEmpty(ChunkAccess chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        for (LevelChunkSection section : sections) {
            if (section == null) continue;
            // Si la palette NO es SingleValuePalette, hay contenido previo -> no vacío.
            PalettedContainer<BlockState> states = getStatesContainer(section);
            PalettedContainer.Data<BlockState> data = getData(states);
            if (!(data.palette() instanceof SingleValuePalette)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Fast path del doFill de {@code NoiseBasedChunkGenerator}.
     *
     * <p>Mantiene paridad con vanilla pero:
     * <ul>
     *   <li>Usa {@link OrganelliumFastChunkSection} para escribir directo al long[].</li>
     *   <li>NO llama {@code setBlockState} per-bloque (evita counts incrementales).</li>
     *   <li>Llama {@code recalculateCounts()} UNA VEZ al final del fill (no per write).</li>
     *   <li>Difiere {@code Heightmap.populateHeightmaps} al final (vanilla lo hace per write).</li>
     *   <li>Maneja aquifer fluid ticks (markPosForPostprocessing).</li>
     * </ul>
     *
     * <p>Reproduce el ciclo de {@code NoiseBasedChunkGenerator.doFill} exactamente:
     * mismo cell iteration order, mismas condiciones (state==AIR skip,
     * debugPreliminarySurfaceLevel, aquifer fluid ticks).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void populateNoise(
            NoiseChunk noiseChunk,
            BlockState defaultBlock,
            ChunkAccess chunk,
            int minimumCellY,
            int cellHeight,
            OrganelliumFastChunkSection[] fastSections,
            int minimumY) {

        ATTEMPTS.incrementAndGet();
        long t0 = System.nanoTime();

        ChunkPos chunkPos = chunk.getPos();
        int chunkStartX = chunkPos.getMinBlockX();
        int chunkStartZ = chunkPos.getMinBlockZ();
        Aquifer aquifer = noiseChunk.aquifer();

        // CRÍTICO: vanilla llama initializeForFirstCellX() antes del loop (doFill línea 361).
        // Sin esto: "Trying to sample interpolator outside the interpolation loop".
        noiseChunk.initializeForFirstCellX();

        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();

        // W3.13 #1: cellWidth/cellHeight son públicos vía AT (accesstransformer.cfg). Llamada directa.
        long tRefl = System.nanoTime();
        int cellWidth = noiseChunk.cellWidth();
        int verticalCellBlockCount = noiseChunk.cellHeight();
        int i1 = 16 / cellWidth;
        int j1 = 16 / cellWidth;
        REFLECTION_NS.addAndGet(System.nanoTime() - tRefl);

        LevelChunkSection[] sections = chunk.getSections();

        for (int cellX = 0; cellX < i1; cellX++) {
            noiseChunk.advanceCellX(cellX);

            for (int cellZ = 0; cellZ < j1; cellZ++) {
                int i2 = chunk.getSectionsCount() - 1;
                LevelChunkSection levelChunkSection = chunk.getSection(i2);

                for (int cellY = cellHeight - 1; cellY >= 0; cellY--) {
                    noiseChunk.selectCellYZ(cellY, cellZ);

                    for (int verticalCellBlock = verticalCellBlockCount - 1;
                         verticalCellBlock >= 0;
                         verticalCellBlock--) {
                        int blockY = (minimumCellY + cellY) * verticalCellBlockCount + verticalCellBlock;
                        int blockYInSection = blockY & 15;
                        double verticalCellProgress =
                                (double) verticalCellBlock / (double) verticalCellBlockCount;
                        noiseChunk.updateForY(blockY, verticalCellProgress);

                        int sectionIdx = (blockY - minimumY) >> 4;

                        for (int cellBlockX = 0; cellBlockX < cellWidth; cellBlockX++) {
                            int blockX = chunkStartX + cellX * cellWidth + cellBlockX;
                            int blockXInSection = blockX & 15;
                            double cellXProgress = (double) cellBlockX / (double) cellWidth;
                            noiseChunk.updateForX(blockX, cellXProgress);

                            for (int cellBlockZ = 0; cellBlockZ < cellWidth; cellBlockZ++) {
                                int blockZ = chunkStartZ + cellZ * cellWidth + cellBlockZ;
                                int blockZInSection = blockZ & 15;
                                double cellZProgress = (double) cellBlockZ / (double) cellWidth;
                                noiseChunk.updateForZ(blockZ, cellZProgress);

                                long tRefl2 = System.nanoTime();
                                BlockState blockstate = noiseChunk.getInterpolatedState();
                                REFLECTION_NS.addAndGet(System.nanoTime() - tRefl2);
                                if (blockstate == null) {
                                    blockstate = defaultBlock;
                                }

                                // debugPreliminarySurfaceLevel (vanilla siempre retorna lo mismo en prod).
                                // Saltamos la llamada — el método retorna blockstate sin cambios.
                                // blockstate = this.debugPreliminarySurfaceLevel(noisechunk, l3, l2, k4, blockstate);

                                if (blockstate != AIR && !SharedConstants.debugVoidTerrain(chunk.getPos())) {
                                    // Get/create FastChunkSection for this sectionIdx.
                                    if (i2 != chunk.getSectionIndex(blockY)) {
                                        i2 = chunk.getSectionIndex(blockY);
                                        levelChunkSection = chunk.getSection(i2);
                                    }

                                    OrganelliumFastChunkSection fastSection = fastSections[sectionIdx];
                                    if (fastSection == null) {
                                        fastSection = (fastSections[sectionIdx] = new OrganelliumFastChunkSection(levelChunkSection));
                                    }

                                    long tWrite = System.nanoTime();
                                    if (blockstate == null) {
                                        fastSection.setDefaultBlockState(blockXInSection, blockYInSection, blockZInSection, defaultBlock);
                                    } else {
                                        fastSection.setBlockState(blockXInSection, blockYInSection, blockZInSection, blockstate);
                                    }
                                    WRITE_NS.addAndGet(System.nanoTime() - tWrite);

                                    // Aquifer fluid tick handling (idéntico a vanilla).
                                    if (aquifer.shouldScheduleFluidUpdate() && !new VanillaBlockStateRef(blockstate).hasFluid()) {
                                        mutable.set(blockX, blockY, blockZ);
                                        chunk.markPosForPostprocessing(mutable);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            noiseChunk.swapSlices();
        }

        noiseChunk.stopInterpolation();

        // Recalcular counts + heightmaps UNA VEZ por sección (no per-write).
        long tFin = System.nanoTime();
        for (OrganelliumFastChunkSection fastSection : fastSections) {
            if (fastSection != null) {
                fastSection.recalculateCounts();
            }
        }

        // Heightmap (vanilla lo hace per-write, nosotros al final — mismo resultado).
        // En Mojang 1.21.1: primeHeightmaps(ChunkAccess, Set<Heightmap.Types>).
        Heightmap.primeHeightmaps(
                chunk,
                ObjectArraySet.of(Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG));

        // Marcar el chunk como dirty (vanilla lo hace per-write via setBlockState).
        chunk.setUnsaved(true);
        FINALIZE_NS.addAndGet(System.nanoTime() - tFin);

        TOTAL_NS.addAndGet(System.nanoTime() - t0);
        APPLIED.incrementAndGet();
    }
}
