// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.fastnoise;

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
import team.visceral.organellium.worldgen.engine.VanillaBlockStateRef;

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

    /**
     * Kill switch para el bypass FastNoise-style.
     *
     * <p><b>[DELTA] 2026-10-20 - EL DEFAULT DEL CODIGO TIENE QUE SER EL DEL GRADLE.</b> Decia
     * {@code Boolean.getBoolean(...)} (ausente = FALSE) mientras el Gradle lo reenviaba con
     * {@code getOrElse("true")} ⇒ en el JAR INSTALADO (sin Gradle) el bypass FastNoise quedaba
     * <b>OFF</b> (y el javadoc de arriba decia "Default ON": el default estaba en el codigo y
     * en la doc, pero NO en el efecto). El default vive en el CODIGO y el Gradle solo reenvia
     * con {@code orNull}. Auditoria: {@code scripts/audit_flag_defaults.py}.</p>
     */
    public static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fastnoise", "true"));

    // === Telemetria ===
    private static final java.util.concurrent.atomic.AtomicLong ATTEMPTS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong APPLIED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FALLBACK_EMPTY = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FALLBACK_KILL = new java.util.concurrent.atomic.AtomicLong();

    // === Telemetria de timing (para medir overhead del bypass W3.10) ===
    // REGLA DE MEDICION (2026-10-17): NO instrumentar el loop mas interno con varios pares de
    // nanoTime. Cada par ~20-25ns x ~98k bloques/chunk = ~5ms/chunk: con dos pares, el fill de
    // 76ms ya incluye ~10ms de MEDICION, y ese overhead cae en el "residual".
    // Por eso: UN solo par por bloque, elegido por `organellium.stepwork.fill`:
    //   "none" (DEFAULT, cero pares) | "write" | "eval" (getInterpolatedState) | "iter" (iteracion
    //   interna completa: eval + interp + write + aquifer) => "eval" vs "iter" da la resta exacta.
    public static final String FILL_MODE = System.getProperty("organellium.stepwork.fill", "none");
    private static final boolean T_WRITE = "write".equals(FILL_MODE);
    private static final boolean T_EVAL = "eval".equals(FILL_MODE);
    private static final boolean T_ITER = "iter".equals(FILL_MODE);
    /**
     * [DELTA] (2026-10-18) F1b.10: modo `outer` = atribuye la ESTRUCTURA EXTERNA del fill
     * (`advanceCellX`, `selectCellYZ`, `updateForY/X`), que es el bloque mas grande sin dueno:
     * 768 celdas por chunk. A diferencia de `iter` (un par de nanoTime por BLOQUE, que infla el
     * fill ~33%), esto son 768 x 3 pares por CHUNK => ~0,1 ms => instrumento LIMPIO.
     */
    private static final boolean T_OUTER = "outer".equals(FILL_MODE);
    private static final java.util.concurrent.atomic.AtomicLong OUTER_SELECT_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong OUTER_UPDATE_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong OUTER_ADVANCE_NS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong OUTER_CELLS =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * [DELTA] (2026-10-18) F1b.13: cantidad de interpoladores del NoiseChunk (se captura una vez).
     * Decide el ataque sobre `selectCellYZ`: pocos => el costo es el esqueleto del arbol por punto;
     * muchos => es el fan-out de `Mth.lerp3` (7 lerps + 3 divisiones) por punto e interpolador (^o^)
     */
    private static final java.util.concurrent.atomic.AtomicInteger INTERP_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(-1);

    /**
     * [DELTA] (2026-10-18) F1b.13: contadores del camino vectorizado vs el vanilla.
     * `VECTOR_FILLS` = veces que `NoiseChunkVectorFillMixin` CANCELA `fillAllDirectly` (solo pasa si
     * la raiz es un `NoiseInterpolator`). `INTERP_COMPUTES` = veces que se evalua un interpolador.
     * Si VECTOR_FILLS queda en 0 mientras INTERP_COMPUTES es ~1M/chunk, el flag `fill.vector` es un
     * NO-OP y el `Mth.lerp3` (7 lerps + 3 divisiones) sigue vivo en el camino que domina (o_O)
     * Escritura no atomica a proposito: el fill de UN chunk corre en UN hilo => el conteo alcanza.
     */
    public static volatile long VECTOR_FILLS;
    public static volatile long INTERP_COMPUTES;

    public static void noteVectorFill() {
        VECTOR_FILLS++;
    }

    public static void noteInterpCompute() {
        INTERP_COMPUTES++;
    }

    /** [DELTA] F1b.13: veces que el hoisting de `Mth.lerp3` sirvio el valor cacheado (A/B). */
    public static volatile long LERP3_HOISTS;

    public static void noteLerp3Hoist() {
        LERP3_HOISTS++;
    }

    /**
     * [DELTA] F1b.14: `CacheAllInCell` -- total de `compute` por bloque y cuantos caen al FALLBACK
     * (reevaluar el arbol) en vez de leer el array ya calculado. reads = total - fallbacks.
     */
    public static volatile long CACHE_COMPUTES;
    public static volatile long CACHE_FALLBACKS;

    public static void noteCacheCompute() {
        CACHE_COMPUTES++;
    }

    public static void noteCacheFallback() {
        CACHE_FALLBACKS++;
    }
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
        // TECHO de GPU: fraccion del fill que es la EVALUACION de las density functions
        // (tiempo dentro de fillArray, medido por el mixin). No depende de nuestra
        // implementacion GPU: es el maximo ahorrable. Se imprime CON el conteo de llamadas
        // porque con calls=0 el ratio seria 0 y la conclusion falsa (mixin no aplicado).
        long cornerMs = team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache
                .cornerNanos() / 1_000_000L;
        long cornerCalls = team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache
                .cornerCalls();
        double avgCornerPct = totalMs > 0 ? 100.0 * cornerMs / totalMs : 0;
        // OJO con el label (leccion del dia): antes decia `refl=` y NO era reflexion -- era
        // getInterpolatedState(). Ahora el label dice el MODO, porque el mismo contador mide cosas
        // distintas segun el modo.
        return String.format("attempts=%d applied=%d(%.1f%%) fbEmpty=%d fbKill=%d | avg=%.2fms/chunk "
                        + "[medicion=%s par=%.1f%% write=%.1f%% fin=%.1f%% esquinas=%.1f%%(n=%d) "
                        + "serve=%.1f%%(n=%d)] arboles=[%s]",
                attempts, applied, attempts > 0 ? 100.0 * applied / attempts : 0,
                fbEmpty, fbKill, avgMs, FILL_MODE, avgReflPct, avgWritePct, avgFinPct,
                avgCornerPct, cornerCalls,
                totalMs > 0 ? 100.0 * (team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache
                        .serveNanos() / 1_000_000L) / totalMs : 0,
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache.serveCalls(),
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuCornerCache.topTrees(3))
                + " interp=" + INTERP_COUNT.get()
                + " vec=" + VECTOR_FILLS + " ic=" + INTERP_COMPUTES + " hoist=" + LERP3_HOISTS
                + " cache=" + CACHE_COMPUTES + " fb=" + CACHE_FALLBACKS
                + aquiferProbeLine()
                + outerProbeLine();
    }

    /**
     * [DELTA] (2026-10-18) F1b.10: linea del modo `outer` (vacia si el modo no esta activo).
     * Atribuye la ESTRUCTURA EXTERNA del fill (768 celdas/chunk): `selectCellYZ` (que incluye las
     * slices de las celdas = las "esquinas"), `updateForY/X` y `advanceCellX`. Es el bloque mas
     * grande sin dueno y este instrumento es LIMPIO (768x3 pares por chunk, no por bloque).
     */
    private static String outerProbeLine() {
        if (!T_OUTER) {
            return "";
        }
        long total = TOTAL_NS.get();
        long sel = OUTER_SELECT_NS.get();
        long upd = OUTER_UPDATE_NS.get();
        long adv = OUTER_ADVANCE_NS.get();
        long cells = OUTER_CELLS.get();
        java.util.function.BiFunction<Long, String, String> f = (ns, label) -> String.format(
                java.util.Locale.ROOT, " %s=%.2fms(%.1f%%)", label, ns / 1e6,
                total > 0 ? 100.0 * ns / total : 0.0);
        return "\n  [OuterProbe] celdas=" + cells
                + f.apply(sel, "selectCellYZ") + f.apply(upd, "updateForY/X") + f.apply(adv, "advanceCellX")
                + String.format(java.util.Locale.ROOT, " | select=%.0f ns/celda", cells > 0 ? (double) sel / cells : 0.0)
                + "  (instrumento limpio: pares de nanoTime por CELDA, no por bloque)";
    }

    /**
     * [DELTA] (2026-10-18) F1b.9: linea de la sonda del acuifero (vacia si la sonda esta apagada).
     * Existe porque el acuifero estaba identificado como el costo del eval **por eliminacion**:
     * el instrumento de fases infla el fill ~33% (un addAndGet por bloque) y sus shares no son
     * confiables. La sonda cuesta 2 nanoTime POR LLAMADA => ~2% de inflacion.
     */
    private static String aquiferProbeLine() {
        if (!Boolean.parseBoolean(System.getProperty("organellium.aquifer.probe", "false"))) {
            return "";
        }
        return "\n  " + AquiferProbeState.report(TOTAL_NS.get());
    }

    /** Reset de contadores (para ventanas de medicion). */
    public static void resetTelemetry() {
        ATTEMPTS.set(0); APPLIED.set(0); FALLBACK_EMPTY.set(0); FALLBACK_KILL.set(0);
        TOTAL_NS.set(0); REFLECTION_NS.set(0); WRITE_NS.set(0); FINALIZE_NS.set(0);
        AquiferProbeState.reset();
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

        // F1b.13: captura UNICA del numero de interpoladores (lectura via AT, costo cero).
        if (INTERP_COUNT.get() < 0) {
            try {
                INTERP_COUNT.set(noiseChunk.interpolators.size());
            } catch (Throwable t) {
                INTERP_COUNT.set(-2);
            }
        }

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
            long tAdv = T_OUTER ? System.nanoTime() : 0L;
            noiseChunk.advanceCellX(cellX);
            if (T_OUTER) {
                OUTER_ADVANCE_NS.addAndGet(System.nanoTime() - tAdv);
            }

            for (int cellZ = 0; cellZ < j1; cellZ++) {
                int i2 = chunk.getSectionsCount() - 1;
                LevelChunkSection levelChunkSection = chunk.getSection(i2);

                for (int cellY = cellHeight - 1; cellY >= 0; cellY--) {
                    long tSel = T_OUTER ? System.nanoTime() : 0L;
                    noiseChunk.selectCellYZ(cellY, cellZ);
                    if (T_OUTER) {
                        OUTER_SELECT_NS.addAndGet(System.nanoTime() - tSel);
                        OUTER_CELLS.incrementAndGet();
                    }

                    for (int verticalCellBlock = verticalCellBlockCount - 1;
                         verticalCellBlock >= 0;
                         verticalCellBlock--) {
                        int blockY = (minimumCellY + cellY) * verticalCellBlockCount + verticalCellBlock;
                        int blockYInSection = blockY & 15;
                        double verticalCellProgress =
                                (double) verticalCellBlock / (double) verticalCellBlockCount;
                        long tY = T_OUTER ? System.nanoTime() : 0L;
                        noiseChunk.updateForY(blockY, verticalCellProgress);
                        if (T_OUTER) {
                            OUTER_UPDATE_NS.addAndGet(System.nanoTime() - tY);
                        }

                        int sectionIdx = (blockY - minimumY) >> 4;

                        for (int cellBlockX = 0; cellBlockX < cellWidth; cellBlockX++) {
                            int blockX = chunkStartX + cellX * cellWidth + cellBlockX;
                            int blockXInSection = blockX & 15;
                            double cellXProgress = (double) cellBlockX / (double) cellWidth;
                            long tX = T_OUTER ? System.nanoTime() : 0L;
                            noiseChunk.updateForX(blockX, cellXProgress);
                            if (T_OUTER) {
                                OUTER_UPDATE_NS.addAndGet(System.nanoTime() - tX);
                            }

                            for (int cellBlockZ = 0; cellBlockZ < cellWidth; cellBlockZ++) {
                                int blockZ = chunkStartZ + cellZ * cellWidth + cellBlockZ;
                                int blockZInSection = blockZ & 15;
                                double cellZProgress = (double) cellBlockZ / (double) cellWidth;
                                noiseChunk.updateForZ(blockZ, cellZProgress);

                                long tIter = T_ITER ? System.nanoTime() : 0L;
                                long tEval = T_EVAL ? System.nanoTime() : 0L;
                                BlockState blockstate = noiseChunk.getInterpolatedState();
                                if (T_EVAL) {
                                    REFLECTION_NS.addAndGet(System.nanoTime() - tEval);
                                }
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

                                    long tWrite = T_WRITE ? System.nanoTime() : 0L;
                                    if (blockstate == null) {
                                        fastSection.setDefaultBlockState(blockXInSection, blockYInSection, blockZInSection, defaultBlock);
                                    } else {
                                        fastSection.setBlockState(blockXInSection, blockYInSection, blockZInSection, blockstate);
                                    }
                                    if (T_WRITE) {
                                        WRITE_NS.addAndGet(System.nanoTime() - tWrite);
                                    }

                                    // Aquifer fluid tick handling (idéntico a vanilla).
                                    if (aquifer.shouldScheduleFluidUpdate() && !new VanillaBlockStateRef(blockstate).hasFluid()) {
                                        mutable.set(blockX, blockY, blockZ);
                                        chunk.markPosForPostprocessing(mutable);
                                    }
                                }
                                if (T_ITER) {
                                    // Cierra el par de la ITERACION COMPLETA (corre para aire tambien).
                                    REFLECTION_NS.addAndGet(System.nanoTime() - tIter);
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
