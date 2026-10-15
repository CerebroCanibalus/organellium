// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceMaps;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.*;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.worldgen.cauce.CauceConfig;
import team.visceral.organellium.worldgen.cauce.CauceOrchestrator;
import team.visceral.organellium.worldgen.cauce.jobs.CauceCancellationToken;
import team.visceral.organellium.worldgen.cauce.jobs.CauceChunkJobRouter;
import team.visceral.organellium.worldgen.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.worldgen.cauce.metrics.VertigoMetrics;
import team.visceral.organellium.worldgen.cauce.scheduler.CauceLane;
import team.visceral.organellium.worldgen.cauce.scheduler.VertigoPriority;
import team.visceral.organellium.worldgen.cauce.snapshot.CauceChunkRenderContext;
import team.visceral.organellium.worldgen.cauce.snapshot.SectionSnapshotCache;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import team.visceral.organellium.impl.gl.device.CommandList;
import team.visceral.organellium.impl.gl.device.RenderDevice;
import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildOutput;
import team.visceral.organellium.impl.render.chunk.compile.executor.ChunkBuilder;
import team.visceral.organellium.impl.render.chunk.compile.executor.ChunkJobResult;
import team.visceral.organellium.impl.render.chunk.compile.executor.ChunkJobCollector;
import team.visceral.organellium.impl.render.chunk.compile.executor.MemBudgetCollector;
import team.visceral.organellium.impl.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import team.visceral.organellium.impl.render.chunk.compile.tasks.ChunkBuilderSortTask;
import team.visceral.organellium.impl.render.chunk.compile.tasks.ChunkBuilderTask;
import team.visceral.organellium.impl.render.chunk.data.BuiltSectionInfo;
import team.visceral.organellium.impl.render.chunk.data.BuiltSectionMeshParts;
import team.visceral.organellium.impl.render.chunk.lists.ChunkRenderList;
import team.visceral.organellium.impl.render.chunk.lists.SortedRenderLists;
import team.visceral.organellium.impl.render.chunk.lists.VisibleChunkCollector;
import team.visceral.organellium.impl.render.chunk.occlusion.GraphDirection;
import team.visceral.organellium.impl.render.chunk.occlusion.OcclusionCuller;
import team.visceral.organellium.impl.render.chunk.region.RenderRegion;
import team.visceral.organellium.impl.render.chunk.region.RenderRegionManager;
import team.visceral.organellium.impl.render.chunk.terrain.DefaultTerrainRenderPasses;
import team.visceral.organellium.impl.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkMeshFormats;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;
import team.visceral.organellium.impl.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.impl.render.texture.SpriteUtil;
import team.visceral.organellium.impl.render.viewport.CameraTransform;
import team.visceral.organellium.impl.render.viewport.Viewport;
import team.visceral.organellium.impl.util.MathUtil;
import team.visceral.organellium.impl.util.iterator.ByteIterator;
import team.visceral.organellium.impl.world.WorldSlice;
import team.visceral.organellium.impl.world.cloned.ChunkRenderContext;
import team.visceral.organellium.impl.world.cloned.ClonedChunkSectionCache;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.apache.commons.lang3.ArrayUtils;
import team.visceral.organellium.api.ChunkMeshEvent;
import team.visceral.organellium.impl.render.ShaderModBridge;
import team.visceral.organellium.impl.render.chunk.sorting.TranslucentQuadAnalyzer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public class RenderSectionManager {
    private final ChunkBuilder builder;

    private final Thread renderThread = Thread.currentThread();

    private final RenderRegionManager regions;
    private final ClonedChunkSectionCache sectionCache;
    private final SectionSnapshotCache snapshotCache;
    private final @Nullable CauceChunkJobRouter cauceRouter;

    private final Long2ReferenceMap<RenderSection> sectionByPosition = new Long2ReferenceOpenHashMap<>();

    private final ConcurrentLinkedDeque<ChunkJobResult<ChunkBuildOutput>> buildResults = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Runnable> asyncSubmittedTasks = new ConcurrentLinkedDeque<>();

    private final ChunkRenderer chunkRenderer;

    private final ClientLevel world;

    private final ReferenceSet<RenderSection> sectionsWithGlobalEntities = new ReferenceOpenHashSet<>();

    private final OcclusionCuller occlusionCuller;

    private final int renderDistance;

    private final ChunkVertexType vertexType;

    @NotNull
    private SortedRenderLists renderLists;

    @NotNull
    private Map<ChunkUpdateType, ArrayDeque<RenderSection>> rebuildLists;

    private int lastUpdatedFrame;

    private boolean needsUpdate;

    private @Nullable BlockPos lastCameraPosition;
    private Vec3 cameraPosition = Vec3.ZERO;

    private long lastFrameTimeUpdate;
    private int lastRecordedFrame;

    private final boolean translucencySorting;

    public RenderSectionManager(ClientLevel world, int renderDistance, CommandList commandList) {
        ChunkVertexType vertexType = Organellium.canUseVanillaVertices() ? ChunkMeshFormats.VANILLA_LIKE : ChunkMeshFormats.COMPACT;

        this.vertexType = vertexType;

        this.world = world;
        this.builder = new ChunkBuilder(world, vertexType);

        this.needsUpdate = true;
        this.renderDistance = renderDistance;

        this.regions = new RenderRegionManager(commandList, vertexType);
        this.sectionCache = new ClonedChunkSectionCache(this.world);
        this.snapshotCache = new SectionSnapshotCache(this.world);

        this.chunkRenderer = new DefaultChunkRenderer(RenderDevice.INSTANCE, vertexType, this.regions.getGlobalGeometryBuffer());

        var orchestrator = CauceOrchestrator.getInstance();
        if (orchestrator != null) {
            this.cauceRouter = new CauceChunkJobRouter(this.world, this.vertexType, orchestrator, this.buildResults::add);
        } else {
            this.cauceRouter = null;
        }

        this.renderLists = SortedRenderLists.empty();
        this.occlusionCuller = new OcclusionCuller(Long2ReferenceMaps.unmodifiable(this.sectionByPosition), this.world);

        this.rebuildLists = new EnumMap<>(ChunkUpdateType.class);

        for (var type : ChunkUpdateType.values()) {
            this.rebuildLists.put(type, new ArrayDeque<>());
        }

        this.translucencySorting = Organellium.canApplyTranslucencySorting();
    }

    public void runAsyncTasks() {
        Runnable task;

        while ((task = this.asyncSubmittedTasks.poll()) != null) {
            task.run();
        }
    }

    public void update(Camera camera, Viewport viewport, int frame, boolean spectator) {
        this.lastCameraPosition = camera.getBlockPosition();
        this.cameraPosition = camera.getPosition();

        this.snapshotCache.updateCamera(this.cameraPosition.x, this.cameraPosition.y, this.cameraPosition.z,
                camera.getYRot(), camera.getXRot());

        this.triggerPrefetch();

        this.createTerrainRenderList(camera, viewport, frame, spectator);

        this.needsUpdate = false;
        this.lastUpdatedFrame = frame;
    }

    private void checkTranslucencyChange() {
        if(!this.translucencySorting || lastCameraPosition == null)
            return;

        int camSectionX = SectionPos.blockToSectionCoord(cameraPosition.x);
        int camSectionY = SectionPos.blockToSectionCoord(cameraPosition.y);
        int camSectionZ = SectionPos.blockToSectionCoord(cameraPosition.z);

        this.scheduleTranslucencyUpdates(camSectionX, camSectionY, camSectionZ);
    }

    private void scheduleTranslucencyUpdates(int camSectionX, int camSectionY, int camSectionZ) {
        var sortRebuildList = this.rebuildLists.get(ChunkUpdateType.SORT);
        var importantSortRebuildList = this.rebuildLists.get(ChunkUpdateType.IMPORTANT_SORT);
        var allowImportant = allowImportantRebuilds();
        for (Iterator<ChunkRenderList> it = this.renderLists.iterator(); it.hasNext(); ) {
            ChunkRenderList entry = it.next();
            var region = entry.getRegion();
            ByteIterator sectionIterator = entry.sectionsWithGeometryIterator(false);
            if (sectionIterator == null) {
                continue;
            }
            while (sectionIterator.hasNext()) {
                var section = region.getSection(sectionIterator.nextByteAsInt());

                if (section == null || !section.isBuilt()) {
                    // Nonexistent/unbuilt sections are not relevant
                    continue;
                }

                boolean hasTranslucentData = section.isNeedsDynamicTranslucencySorting();

                if (!hasTranslucentData) {
                    // Sections without sortable translucent data are not relevant
                    continue;
                }

                ChunkUpdateType update = ChunkUpdateType.getPromotionUpdateType(section.getPendingUpdate(), (allowImportant && this.shouldPrioritizeRebuild(section)) ? ChunkUpdateType.IMPORTANT_SORT : ChunkUpdateType.SORT);

                if (update == null) {
                    // We wouldn't be able to resort this section anyway
                    continue;
                }

                double dx = cameraPosition.x - section.lastCameraX;
                double dy = cameraPosition.y - section.lastCameraY;
                double dz = cameraPosition.z - section.lastCameraZ;
                double camDelta = (dx * dx) + (dy * dy) + (dz * dz);

                if (camDelta < 1) {
                    // Didn't move enough, ignore
                    continue;
                }

                boolean cameraChangedSection = camSectionX != SectionPos.blockToSectionCoord(section.lastCameraX) ||
                        camSectionY != SectionPos.blockToSectionCoord(section.lastCameraY) ||
                        camSectionZ != SectionPos.blockToSectionCoord(section.lastCameraZ);

                if (cameraChangedSection || section.isAlignedWithSectionOnGrid(camSectionX, camSectionY, camSectionZ)) {
                    section.setPendingUpdate(update);
                    // Inject it into the rebuild lists
                    (update == ChunkUpdateType.IMPORTANT_SORT ? importantSortRebuildList : sortRebuildList).add(section);

                    section.lastCameraX = cameraPosition.x;
                    section.lastCameraY = cameraPosition.y;
                    section.lastCameraZ = cameraPosition.z;
                }
            }
        }
    }

    private void createTerrainRenderList(Camera camera, Viewport viewport, int frame, boolean spectator) {
        this.resetRenderLists();

        final var searchDistance = this.getSearchDistance();
        final var useOcclusionCulling = this.shouldUseOcclusionCulling(camera, spectator);

        var visitor = new VisibleChunkCollector(frame);

        this.occlusionCuller.findVisible(visitor, viewport, searchDistance, useOcclusionCulling, frame);

        this.renderLists = visitor.createRenderLists();
        this.rebuildLists = visitor.getRebuildLists();

                // a la cámara ANTES de que submitRebuildTasks las drene hacia Cauce.
        // Pure ordering — el estado final es idéntico (ver worldgen/cauce/scheduler/VertigoPriority).
        VertigoPriority.sortRebuildLists(this.rebuildLists,
                this.cameraPosition.x, this.cameraPosition.y, this.cameraPosition.z);

        this.checkTranslucencyChange();
    }

    private float getSearchDistance() {
        float distance;

        // TODO: does *every* shaderpack really disable fog?
        if (Organellium.options().performance.useFogOcclusion && !ShaderModBridge.areShadersEnabled()) {
            distance = this.getEffectiveRenderDistance();
        } else {
            distance = this.getRenderDistance();
        }

        return distance;
    }

    private boolean shouldUseOcclusionCulling(Camera camera, boolean spectator) {
        final boolean useOcclusionCulling;
        BlockPos origin = camera.getBlockPosition();

        if (spectator && this.world.getBlockState(origin)
                .isSolidRender(this.world, origin))
        {
            useOcclusionCulling = false;
        } else {
            useOcclusionCulling = Minecraft.getInstance().smartCull;
        }
        return useOcclusionCulling;
    }

    private void resetRenderLists() {
        this.renderLists = SortedRenderLists.empty();

        for (var list : this.rebuildLists.values()) {
            list.clear();
        }
    }

    public void onSectionAdded(int x, int y, int z) {
        long key = SectionPos.asLong(x, y, z);

        if (this.sectionByPosition.containsKey(key)) {
            return;
        }

        RenderRegion region = this.regions.createForChunk(x, y, z);

        RenderSection renderSection = new RenderSection(region, x, y, z);
        region.addSection(renderSection);

        this.sectionByPosition.put(key, renderSection);

        ChunkAccess chunk = this.world.getChunk(x, z);
        LevelChunkSection section = chunk.getSections()[this.world.getSectionIndexFromSectionY(y)];

        boolean isEmpty = (section == null || section.hasOnlyAir()) && ChunkMeshEvent.post(this.world, SectionPos.of(x, y, z)).isEmpty();
        if (isEmpty) {
            this.updateSectionInfo(renderSection, BuiltSectionInfo.EMPTY);
        } else {
            renderSection.setPendingUpdate(ChunkUpdateType.INITIAL_BUILD);
        }

        this.connectNeighborNodes(renderSection);

        this.needsUpdate = true;
    }

    public void onSectionRemoved(int x, int y, int z) {
        RenderSection section = this.sectionByPosition.remove(SectionPos.asLong(x, y, z));

        if (section == null) {
            return;
        }

        RenderRegion region = section.getRegion();

        if (region != null) {
            region.removeSection(section);
        }

        this.disconnectNeighborNodes(section);
        this.updateSectionInfo(section, null);

        section.delete();

        this.needsUpdate = true;
    }

    public void renderLayer(ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        boolean profiling = profiler.isEnabled();
        long start = profiling ? profiler.start("render_layer_total") : 0L;

        RenderDevice device = RenderDevice.INSTANCE;
        CommandList commandList = device.createCommandList();

        // GPU work is submitted between render() and flush(); measure that submission window.
        if (profiling) profiler.startGpu("gpu_render_layer_total");
        this.chunkRenderer.render(matrices, commandList, this.renderLists, pass, new CameraTransform(x, y, z));
        commandList.flush();
        if (profiling) profiler.endGpu();

        if (profiling) profiler.end(start, "render_layer_total");
    }

    public void tickVisibleRenders() {
        Iterator<ChunkRenderList> it = this.renderLists.iterator();

        while (it.hasNext()) {
            ChunkRenderList renderList = it.next();

            var region = renderList.getRegion();
            var iterator = renderList.sectionsWithSpritesIterator();

            if (iterator == null) {
                continue;
            }

            while (iterator.hasNext()) {
                var section = region.getSection(iterator.nextByteAsInt());

                if (section == null) {
                    continue;
                }

                var sprites = section.getAnimatedSprites();

                if (sprites == null) {
                    continue;
                }

                for (TextureAtlasSprite sprite : sprites) {
                    SpriteUtil.markSpriteActive(sprite);
                }
            }
        }
    }

    public boolean isSectionVisible(int x, int y, int z) {
        RenderSection render = this.getRenderSection(x, y, z);

        if (render == null) {
            return false;
        }

        return render.getLastVisibleFrame() == this.lastUpdatedFrame;
    }

    public void updateChunks(boolean updateImmediately) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        long start = profiler.start("chunk_update");

        this.sectionCache.cleanup();
        this.snapshotCache.cleanup();
        this.regions.update();

        if (this.cauceRouter != null) {
            // With Cauce, mesh rebuilds are submitted asynchronously to the BUILD lane.
            // Cauce has its own backpressure (submitBuild returns false), so the collector
            // budget is irrelevant for Cauce builds. We still separate IMPORTANT from normal
            // to ensure camera-movement chunks are always submitted first.
            var urgentCollector = new ChunkJobCollector(Integer.MAX_VALUE, this.buildResults::add);
            var normalCollector = new ChunkJobCollector(Integer.MAX_VALUE, this.buildResults::add);

            // IMPORTANT tasks: always submit first (camera-movement chunks)
            this.submitRebuildTasks(urgentCollector, ChunkUpdateType.IMPORTANT_REBUILD);
            this.submitRebuildTasks(urgentCollector, ChunkUpdateType.IMPORTANT_SORT);

            // Normal tasks: submit after important (Cauce handles backpressure internally)
            this.submitRebuildTasks(normalCollector, ChunkUpdateType.REBUILD);
            this.submitRebuildTasks(normalCollector, ChunkUpdateType.INITIAL_BUILD);
            this.submitRebuildTasks(normalCollector, ChunkUpdateType.SORT);

            urgentCollector.awaitCompletion(this.builder);
            normalCollector.awaitCompletion(this.builder);

            // Trigger upload of any results that finished since last frame
            this.uploadChunks();
        } else {
            // Legacy path: budget matters because addSubmittedJob IS called.
            // IMPORTANT tasks bypass the budget entirely.
            // Normal tasks are limited by memory budget.
            var urgentCollector = new ChunkJobCollector(Integer.MAX_VALUE, this.buildResults::add);
            var normalCollector = new MemBudgetCollector(this.buildResults::add);

            this.submitRebuildTasks(urgentCollector, ChunkUpdateType.IMPORTANT_REBUILD);
            this.submitRebuildTasks(urgentCollector, ChunkUpdateType.IMPORTANT_SORT);

            this.submitRebuildTasks(updateImmediately ? urgentCollector : normalCollector, ChunkUpdateType.REBUILD);
            this.submitRebuildTasks(updateImmediately ? urgentCollector : normalCollector, ChunkUpdateType.INITIAL_BUILD);
            this.submitRebuildTasks(updateImmediately ? urgentCollector : normalCollector, ChunkUpdateType.SORT);

            urgentCollector.awaitCompletion(this.builder);
            normalCollector.awaitCompletion(this.builder);
        }

        profiler.end(start, "chunk_update");
    }

    /**
     * Predictively prefetches section snapshots for chunks the camera is moving toward.
     * Submitted to the PREPARE lane without blocking the render thread.
     */
    private void triggerPrefetch() {
        if (!CauceConfig.enabled() || !CauceConfig.useSnapshots()) {
            return;
        }

        int maxDistance = CauceConfig.maxPrefetchDistance();
        if (maxDistance <= 0) {
            return;
        }

        var orchestrator = CauceOrchestrator.getInstance();
        if (orchestrator == null) {
            return;
        }

        var targets = this.snapshotCache.predictPrefetchTargets(maxDistance);
        var scheduler = orchestrator.scheduler();

        for (var pos : targets) {
            final int cx = pos.x;
            final int cz = pos.z;

            try {
                scheduler.submit(CauceLane.PREPARE, () -> this.snapshotCache.acquire(cx, cz));
            } catch (RejectedExecutionException e) {
                // Backpressure: stop submitting once the lane is saturated
                break;
            }
        }
    }

    private long estimateFrameTimeNanos(int frame) {
        // Best-effort frame time estimate based on frame number delta and wall clock.
        // A proper implementation would integrate with the in-game frame timer.
        long now = System.nanoTime();
        long previous = this.lastFrameTimeUpdate;
        this.lastFrameTimeUpdate = now;

        if (previous == 0 || frame == this.lastRecordedFrame) {
            this.lastRecordedFrame = frame;
            return TimeUnit.MILLISECONDS.toNanos(16);
        }

        int deltaFrames = Math.max(1, frame - this.lastRecordedFrame);
        this.lastRecordedFrame = frame;

        long elapsedNanos = now - previous;
        return elapsedNanos / deltaFrames;
    }

    public void uploadChunks() {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        boolean profiling = profiler.isEnabled();
        long start = profiling ? profiler.start("chunk_upload") : 0L;

        var results = this.collectChunkBuildResults();

        if (results.isEmpty()) {
            if (profiling) profiler.end(start, "chunk_upload");
            return;
        }

        if (profiling) profiler.startGpu("gpu_chunk_upload");
        this.processChunkBuildResults(results);
        if (profiling) profiler.endGpu();

        for (var result : results) {
            result.delete();
        }

        this.needsUpdate = true;

        if (profiling) profiler.end(start, "chunk_upload");
    }

    private void processChunkBuildResults(ArrayList<ChunkBuildOutput> results) {
        var filtered = filterChunkBuildResults(results);

        this.regions.uploadMeshes(RenderDevice.INSTANCE.createCommandList(), filtered);

        for (var result : filtered) {
            ChunkLifecycleMetrics.getInstance().recordUploaded(result.render.getPosition().asLong());

                        // orden de ENTREGA contra el de SUBMISSION (saturación de workers visible).
            VertigoMetrics.getInstance().recordCompleted(result.render.getCenterY(), this.cameraPosition.y);

            if(result.info != null) {
                this.updateSectionInfo(result.render, result.info);
                if (this.translucencySorting) {
                    // We only change the translucency info on full rebuilds, as sorts can keep using the same data
                    this.updateTranslucencyInfo(result.render, result.meshes);
                }
            }

            var job = result.render.getBuildCancellationToken();

            if (job != null && result.buildTime >= result.render.getLastSubmittedFrame()) {
                result.render.setBuildCancellationToken(null);
            }

            result.render.setLastBuiltFrame(result.buildTime);
        }
    }

    private void updateTranslucencyInfo(RenderSection render, Map<TerrainRenderPass, BuiltSectionMeshParts> meshes) {
        Map<TerrainRenderPass, TranslucentQuadAnalyzer.SortState> sortStates = new Reference2ObjectArrayMap<>();
        for(var entry : meshes.entrySet()) {
            if(entry.getKey().isSorted()) {
                sortStates.put(entry.getKey(), entry.getValue().getSortState().compactForStorage());
            }
        }
        render.setTranslucencySortStates(sortStates.isEmpty() ? Collections.emptyMap() : sortStates);
    }

    private void updateSectionInfo(RenderSection render, BuiltSectionInfo info) {
        render.setInfo(info);

        if (info == null || ArrayUtils.isEmpty(info.globalBlockEntities)) {
            this.sectionsWithGlobalEntities.remove(render);
        } else {
            this.sectionsWithGlobalEntities.add(render);
        }
    }

    private static List<ChunkBuildOutput> filterChunkBuildResults(ArrayList<ChunkBuildOutput> outputs) {
        var map = new Reference2ReferenceLinkedOpenHashMap<RenderSection, ChunkBuildOutput>();

        for (var output : outputs) {
            if (output.render.isDisposed() || output.render.getLastBuiltFrame() > output.buildTime) {
                continue;
            }

            var render = output.render;
            var previous = map.get(render);

            if (previous == null || previous.buildTime < output.buildTime) {
                map.put(render, output);
            }
        }

        return new ArrayList<>(map.values());
    }

    private ArrayList<ChunkBuildOutput> collectChunkBuildResults() {
        ArrayList<ChunkBuildOutput> results = new ArrayList<>();
        ChunkJobResult<ChunkBuildOutput> result;

        while ((result = this.buildResults.poll()) != null) {
            results.add(result.unwrap());
        }

        return results;
    }

    private void submitRebuildTasks(ChunkJobCollector collector, ChunkUpdateType type) {
        var queue = this.rebuildLists.get(type);

        while (!queue.isEmpty() && collector.canOffer()) {
            RenderSection section = queue.remove();

            if (section.isDisposed()) {
                continue;
            }

            // Because Sodium creates the update queue on the frame before it's processed,
            // the update type might no longer match. Filter out such a scenario.
            if (section.getPendingUpdate() != type) {
                continue;
            }

            int frame = this.lastUpdatedFrame;
            ChunkBuilderTask<ChunkBuildOutput> task = type.isSort() ? this.createSortTask(section, frame) : this.createRebuildTask(section, frame);

            if (task == null && type.isSort()) {
                // Ignore sorts that became invalid
                section.setPendingUpdate(null);
                continue;
            }

            if (task != null) {
                if (!type.isSort()) {
                    ChunkLifecycleMetrics.getInstance().recordBuildScheduled(section.getPosition().asLong());
                }

                if (this.cauceRouter != null && !type.isSort()) {
                    // Use Cauce async build lane for meshing tasks
                    // Cancel any build that is still in flight for this section before submitting a new one.
                    var previousToken = section.getBuildCancellationToken();
                    if (previousToken != null) {
                        previousToken.setCancelled();
                    }

                    // Invalidate the cached snapshot so the BUILD worker always reads fresh
                    // light data from the world's light engine (which may have finished processing
                    // after the PREPARE lane took the initial snapshot with default sky=0 values).
                    SectionPos secPos = section.getPosition();
                    this.snapshotCache.invalidate(secPos.getX(), secPos.getZ());

                    var token = new CauceCancellationToken();
                    section.setBuildCancellationToken(token);

                    boolean accepted = this.cauceRouter.submitBuild(task, section.getPosition().asLong(), type.isImportant(), token);

                    if (!accepted) {
                        // Backpressure: the task was never submitted. Cancel the unused token and clear it
                        // so the section will be re-submitted on the next frame.
                        token.setCancelled();
                        section.setBuildCancellationToken(null);
                        // W8 ADMIT METRIC: registrar rechazo para diagnóstico.
                        ChunkLifecycleMetrics.getInstance().recordSubmitRejected();
                        this.rebuildLists.get(type).add(section);
                        continue;
                    }

                    // W8 ADMIT METRIC: registrar aceptación para diagnóstico.
                    ChunkLifecycleMetrics.getInstance().recordSubmitAccepted();

                                        // (solo tareas ACEPTADAS — las rechazadas por backpressure se re-encolan).
                    VertigoMetrics.getInstance().recordSubmitted(section.getCenterY(), this.cameraPosition.y);
                } else {
                    // Legacy synchronous chunk builder
                    var job = this.builder.scheduleTask(task, type.isImportant(), collector::onJobFinished);
                    collector.addSubmittedJob(job);
                    section.setBuildCancellationToken(job);

                                        VertigoMetrics.getInstance().recordSubmitted(section.getCenterY(), this.cameraPosition.y);
                }

                if (!type.isSort()) {
                    // Prevent further sorts from being performed on this section
                    section.setTranslucencySortStates(Collections.emptyMap());
                }
            } else {
                var result = ChunkJobResult.successfully(new ChunkBuildOutput(section, BuiltSectionInfo.EMPTY, Collections.emptyMap(), frame));
                this.buildResults.add(result);

                section.setBuildCancellationToken(null);
            }

            section.setLastSubmittedFrame(frame);
            section.setPendingUpdate(null);
        }
    }

    public @Nullable ChunkBuilderMeshingTask createRebuildTask(RenderSection render, int frame) {
        ChunkRenderContext context;

        if (CauceConfig.enabled() && CauceConfig.useSnapshots()) {
            context = CauceChunkRenderContext.prepare(this.world, render.getPosition(), this.snapshotCache);
        } else {
            context = WorldSlice.prepare(this.world, render.getPosition(), this.sectionCache);
        }

        if (context == null) {
            return null;
        }

        return new ChunkBuilderMeshingTask(render, context, frame).withCameraPosition(this.cameraPosition);
    }

    public ChunkBuilderSortTask createSortTask(RenderSection render, int frame) {
        Map<TerrainRenderPass, TranslucentQuadAnalyzer.SortState> sortStates = render.getTranslucencySortStates();
        if(sortStates.isEmpty() || sortStates.values().stream().noneMatch(TranslucentQuadAnalyzer.SortState::requiresDynamicSorting))
            return null;
        return new ChunkBuilderSortTask(render, (float)cameraPosition.x, (float)cameraPosition.y, (float)cameraPosition.z, frame, sortStates);
    }

    public void markGraphDirty() {
        this.needsUpdate = true;
    }

    public boolean needsUpdate() {
        return this.needsUpdate;
    }

    public ChunkBuilder getBuilder() {
        return this.builder;
    }

    public void destroy() {
        this.builder.shutdown(); // stop all the workers, and cancel any tasks

        for (var result : this.collectChunkBuildResults()) {
            result.delete(); // delete resources for any pending tasks (including those that were cancelled)
        }

        this.sectionsWithGlobalEntities.clear();
        this.resetRenderLists();
        this.snapshotCache.clear();

        try (CommandList commandList = RenderDevice.INSTANCE.createCommandList()) {
            this.regions.delete(commandList);
            this.chunkRenderer.delete(commandList);
        }
    }

    public int getTotalSections() {
        return this.sectionByPosition.size();
    }

    public int getVisibleChunkCount() {
        var sections = 0;
        var iterator = this.renderLists.iterator();

        while (iterator.hasNext()) {
            var renderList = iterator.next();
            sections += renderList.getSectionsWithGeometryCount();
        }

        return sections;
    }

    private void scheduleRebuildOffThread(int x, int y, int z, boolean important) {
        asyncSubmittedTasks.add(() -> this.scheduleRebuild(x, y, z, important));
    }

    public void scheduleRebuild(int x, int y, int z, boolean important) {
        if (Thread.currentThread() != renderThread) {
            this.scheduleRebuildOffThread(x, y, z, important);
            return;
        }

        this.sectionCache.invalidate(x, y, z);
        this.snapshotCache.invalidate(x, z);

        RenderSection section = this.sectionByPosition.get(SectionPos.asLong(x, y, z));

        if (section != null) {
            ChunkUpdateType pendingUpdate;

            if (allowImportantRebuilds() && (important || this.shouldPrioritizeRebuild(section))) {
                pendingUpdate = ChunkUpdateType.IMPORTANT_REBUILD;
            } else {
                pendingUpdate = ChunkUpdateType.REBUILD;
            }

            pendingUpdate = ChunkUpdateType.getPromotionUpdateType(section.getPendingUpdate(), pendingUpdate);
            if (pendingUpdate != null) {
                // Any build currently in flight for this section is now stale; cancel it so the worker
                // stops early and the new update takes precedence.
                var previousToken = section.getBuildCancellationToken();
                if (previousToken != null) {
                    previousToken.setCancelled();
                    section.setBuildCancellationToken(null);
                }

                section.setPendingUpdate(pendingUpdate);

                this.needsUpdate = true;
            }
        }
    }

    private static final float NEARBY_REBUILD_DISTANCE = Mth.square(16.0f);

    private boolean shouldPrioritizeRebuild(RenderSection section) {
        return this.lastCameraPosition != null && section.getSquaredDistance(this.lastCameraPosition) < NEARBY_REBUILD_DISTANCE;
    }

    private static boolean allowImportantRebuilds() {
        return !Organellium.options().performance.alwaysDeferChunkUpdates;
    }

    private float getEffectiveRenderDistance() {
        var color = RenderSystem.getShaderFogColor();
        var distance = RenderSystem.getShaderFogEnd();

        var renderDistance = this.getRenderDistance();

        // The fog must be fully opaque in order to skip rendering of chunks behind it
        if (!Mth.equal(color[3], 1.0f)) {
            return renderDistance;
        }

        return Math.min(renderDistance, distance + 0.5f);
    }

    private float getRenderDistance() {
        return this.renderDistance * 16.0f;
    }

    private void connectNeighborNodes(RenderSection render) {
        for (int direction = 0; direction < GraphDirection.COUNT; direction++) {
            RenderSection adj = this.getRenderSection(render.getChunkX() + GraphDirection.x(direction),
                    render.getChunkY() + GraphDirection.y(direction),
                    render.getChunkZ() + GraphDirection.z(direction));

            if (adj != null) {
                adj.setAdjacentNode(GraphDirection.opposite(direction), render);
                render.setAdjacentNode(direction, adj);
            }
        }
    }

    private void disconnectNeighborNodes(RenderSection render) {
        for (int direction = 0; direction < GraphDirection.COUNT; direction++) {
            RenderSection adj = render.getAdjacent(direction);

            if (adj != null) {
                adj.setAdjacentNode(GraphDirection.opposite(direction), null);
                render.setAdjacentNode(direction, null);
            }
        }
    }

    private RenderSection getRenderSection(int x, int y, int z) {
        return this.sectionByPosition.get(SectionPos.asLong(x, y, z));
    }

    private Collection<String> getSortingStrings() {
        List<String> list = new ArrayList<>();

        int[] sectionCounts = new int[TranslucentQuadAnalyzer.Level.VALUES.length];

        for (Iterator<ChunkRenderList> it = this.renderLists.iterator(); it.hasNext(); ) {
            var renderList = it.next();
            var region = renderList.getRegion();
            var listIter = renderList.sectionsWithGeometryIterator(false);
            if(listIter != null) {
                while(listIter.hasNext()) {
                    RenderSection section = region.getSection(listIter.nextByteAsInt());
                    // Do not count sections without translucent data
                    if(section == null || section.getTranslucencySortStates().isEmpty()) {
                        continue;
                    }

                    sectionCounts[section.getHighestSortingLevel().ordinal()]++;
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Sorting: ");
        TranslucentQuadAnalyzer.Level[] values = TranslucentQuadAnalyzer.Level.VALUES;
        for (int i = 0; i < values.length; i++) {
            TranslucentQuadAnalyzer.Level level = values[i];
            sb.append(level.name());
            sb.append('=');
            sb.append(sectionCounts[level.ordinal()]);
            if((i + 1) < values.length) {
                sb.append(", ");
            }
        }

        list.add(sb.toString());

        var cameraEntity = Minecraft.getInstance().getCameraEntity();
        if(cameraEntity != null) {
            var hitResult = cameraEntity.pick(20, 0, false);
            if(hitResult != null && hitResult.getType() == HitResult.Type.BLOCK) {
                var pos = ((BlockHitResult)hitResult).getBlockPos();
                var self = this.getRenderSection(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
                if(self != null && !self.getTranslucencySortStates().isEmpty() && self.getTranslucencySortStates().keySet().stream().anyMatch(TerrainRenderPass::isSorted)) {
                    list.add("Targeted Section: " + self.getHighestSortingLevel().name());
                }
            }
        }

        return list;
    }

    public Collection<String> getDebugStrings() {
        List<String> list = new ArrayList<>();

        int count = 0, indexCount = 0;

        long deviceUsed = 0;
        long deviceAllocated = 0;

        long indexUsed = 0, indexAllocated = 0;

        for (var region : this.regions.getLoadedRegions()) {
            var resources = region.getResources();

            if (resources == null) {
                continue;
            }

            var buffer = resources.getGeometryArena();

            deviceUsed += buffer.getDeviceUsedMemoryL();
            deviceAllocated += buffer.getDeviceAllocatedMemoryL();

            var indexBuffer = resources.getIndexArena();

            if (indexBuffer != null) {
                indexUsed += indexBuffer.getDeviceUsedMemoryL();
                indexAllocated += indexBuffer.getDeviceAllocatedMemoryL();
                indexCount++;
            }

            count++;
        }

        list.add(String.format("Geometry Pool: %d/%d MiB (%d buffers)", MathUtil.toMib(deviceUsed), MathUtil.toMib(deviceAllocated), count));
        if (indexUsed > 0) {
            list.add(String.format("Index Pool: %d/%d MiB (%d buffers)", MathUtil.toMib(indexUsed), MathUtil.toMib(indexAllocated), indexCount));
        }
        list.add(String.format("Transfer Queue: %s", this.regions.getStagingBuffer().toString()));

        list.add(String.format("Chunk Builder: Permits=%02d | Busy=%02d | Total=%02d",
                this.builder.getScheduledJobCount(), this.builder.getBusyThreadCount(), this.builder.getTotalThreadCount())
        );

        list.add(String.format("Chunk Queues: U=%02d (P0=%03d | P1=%03d | P2=%03d)",
                this.buildResults.size(),
                this.rebuildLists.get(ChunkUpdateType.IMPORTANT_REBUILD).size(),
                this.rebuildLists.get(ChunkUpdateType.REBUILD).size(),
                this.rebuildLists.get(ChunkUpdateType.INITIAL_BUILD).size())
        );

        if(this.translucencySorting) {
            list.addAll(getSortingStrings());
        }

        return list;
    }

    public @NotNull SortedRenderLists getRenderLists() {
        return this.renderLists;
    }

    public boolean isSectionBuilt(int x, int y, int z) {
        var section = this.getRenderSection(x, y, z);
        return section != null && section.isBuilt();
    }

    public void onChunkAdded(int x, int z) {
        for (int y = this.world.getMinSection(); y < this.world.getMaxSection(); y++) {
            this.onSectionAdded(x, y, z);
        }
    }

    public void onChunkRemoved(int x, int z) {
        for (int y = this.world.getMinSection(); y < this.world.getMaxSection(); y++) {
            this.onSectionRemoved(x, y, z);
        }
    }

    public Collection<RenderSection> getSectionsWithGlobalEntities() {
        return ReferenceSets.unmodifiable(this.sectionsWithGlobalEntities);
    }

    public ChunkVertexType getVertexType() {
        return this.vertexType;
    }
}
