package net.vulkanmod.render.chunk.graph;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.interfaces.FrustumMixed;
import net.vulkanmod.render.chunk.*;
import net.vulkanmod.render.chunk.build.RenderRegionBuilder;
import net.vulkanmod.render.chunk.build.TaskDispatcher;
import net.vulkanmod.render.chunk.frustum.VFrustum;
import net.vulkanmod.render.culling.DepthOcclusion;
import net.vulkanmod.render.optimization.AdaptiveChunkUploadBudget;
import net.vulkanmod.render.chunk.util.AreaSetQueue;
import net.vulkanmod.render.chunk.util.ResettableQueue;
import org.joml.FrustumIntersection;

import java.util.ArrayList;
import java.util.List;

public class SectionGraph {
    Minecraft minecraft;
    private final Level level;

    // [DELTA] (2026-10-29) H5-b: OCLUSION POR NIEBLA. Si la niebla termina antes que la vista
    // (nether, celdas de 1 bloque, lluvia fuerte), las secciones de mas alla NO se ven: no hay
    // razon para dibujarlas ni para meshearlas. Es la misma idea que `useFogOcclusion` del cerebro.
    // Con la niebla alargada del overworld no cambia nada (el tope queda por encima de la vista).
    private static final boolean FOG_OCCLUSION =
            Boolean.parseBoolean(System.getProperty("organellium.render.fogocclusion", "true"));
    private static final int MIN_FOG_CHUNKS = 2;

    private int effectiveRenderDistance;
    private double effectiveLimitSq = Double.MAX_VALUE;

    // [DELTA] (2026-10-29) Paso 6 (H3): las ediciones del jugador van primero, con techo propio
    // para no comerse el presupuesto del frame y dejar el terreno sin meshear. (o_o)
    private static final boolean PLAYER_FIRST =
            Boolean.parseBoolean(System.getProperty("organellium.render.playerfirst", "true"));
    private static final int MAX_PLAYER_REBUILDS_PER_FRAME = 8;

    private final SectionGrid sectionGrid;
    private final ChunkAreaManager chunkAreaManager;
    private final TaskDispatcher taskDispatcher;
    private final ResettableQueue<RenderSection> sectionQueue = new ResettableQueue<>();
    private final AreaSetQueue chunkAreaQueue;
    private short lastFrame = 0;

    private final ResettableQueue<RenderSection> blockEntitiesSections = new ResettableQueue<>();
    private final ResettableQueue<RenderSection> rebuildQueue = new ResettableQueue<>();

    private VFrustum frustum;

    private net.minecraft.world.phys.Vec3 cameraPos;

    public RenderRegionBuilder renderRegionCache;
    int nonEmptyChunks;

    public SectionGraph(Level level, SectionGrid sectionGrid, TaskDispatcher taskDispatcher) {
        this.level = level;
        this.sectionGrid = sectionGrid;
        this.chunkAreaManager = sectionGrid.getChunkAreaManager();
        this.taskDispatcher = taskDispatcher;

        this.chunkAreaQueue = new AreaSetQueue(sectionGrid.getChunkAreaManager().size);
        this.minecraft = Minecraft.getInstance();
        this.renderRegionCache = WorldRenderer.getInstance().renderRegionCache;
    }

    public void update(Camera camera, Frustum frustum, boolean spectator) {
        BlockPos blockpos = camera.getBlockPosition();

        this.minecraft.getProfiler().popPush("update");

        boolean spectatorInsideSolid = spectator && this.level.getBlockState(blockpos).isSolidRender(this.level, blockpos);
        boolean flag = SectionTraversalPolicy.shouldUseDirectionalCulling(this.minecraft.smartCull, spectatorInsideSolid, this.level.dimensionType().hasSkyLight());

        this.frustum = (((FrustumMixed) (frustum)).customFrustum()).offsetToFullyIncludeCameraCube(8);
        this.sectionGrid.updateFrustumVisibility(this.frustum);

        // [DELTA] (2026-10-29) H5-b: la distancia efectiva se recalcula por frame (la niebla cambia
        // con el clima, la dimension y el estar bajo el agua) y se aplica como tope duro del BFS. (o_o)
        this.updateEffectiveDistance(camera.getPosition());

        this.minecraft.getProfiler().push("partial_update");

        this.initUpdate();
        this.initializeQueueForFullUpdate(camera);

        if (flag) {
            this.updateRenderChunks();
            if (this.nonEmptyChunks == 0) {
                retryWithoutDirectionalCulling(camera);
            }
        } else {
            this.updateRenderChunksSpectator();
        }

        this.scheduleRebuilds();

        // [DELTA] (2026-10-28) Cauce-V C3-lite: la pertenencia de secciones a la cola de cada area
        // acaba de cambiar; invalida las listas indirectas cacheadas. (o_o)
        WorldRenderer.bumpGraphVersion();

        this.minecraft.getProfiler().pop();
    }

    private void retryWithoutDirectionalCulling(Camera camera) {
        this.initUpdate();
        this.initializeQueueForFullUpdate(camera);
        this.updateRenderChunksSpectator();
    }

    private void initializeQueueForFullUpdate(Camera camera) {
        Vec3 vec3 = camera.getPosition();
        BlockPos blockpos = camera.getBlockPosition();
        RenderSection renderSection = this.sectionGrid.getSectionAtBlockPos(blockpos);

        if (renderSection == null) {
            boolean flag = blockpos.getY() > this.level.getMinBuildHeight();
            int y = flag ? this.level.getMaxBuildHeight() - 8 : this.level.getMinBuildHeight() + 8;
            int x = Mth.floor(vec3.x / 16.0D) * 16;
            int z = Mth.floor(vec3.z / 16.0D) * 16;

            int renderDistance = WorldRenderer.getInstance().getRenderDistance();
            int side = renderDistance * 2 + 1;

            this.sectionQueue.ensureCapacity(side * side);

            for (int x1 = -renderDistance; x1 <= renderDistance; ++x1) {
                for (int z1 = -renderDistance; z1 <= renderDistance; ++z1) {

                    RenderSection renderSection1 = this.sectionGrid.getSectionAtBlockPos(
                            x + SectionPos.sectionToBlockCoord(x1, 8), y, z + SectionPos.sectionToBlockCoord(z1, 8));
                    if (renderSection1 != null) {
                        initFirstNode(renderSection1, this.lastFrame);
                        this.sectionQueue.add(renderSection1);
                    }
                }
            }

        } else {
            initFirstNode(renderSection, this.lastFrame);

            this.sectionQueue.add(renderSection);
        }

    }

    private static void initFirstNode(RenderSection renderSection, short frame) {
        renderSection.mainDir = 7;
        renderSection.sourceDirs = (byte) (1 << 7);
        renderSection.directions = (byte) 0xFF;
        renderSection.setLastFrame(frame);
        renderSection.visibility |= INIT_VISIBILITY;
        renderSection.directionChanges = 0;
        renderSection.steps = 0;
    }

    private static final long INIT_VISIBILITY = computeInitVisibility();

    private static long computeInitVisibility() {
        long vis = 0;
        for (int dir = 0; dir < 6; dir++) {
            vis |= 1L << ((6 << 3) + dir);
            vis |= 1L << ((7 << 3) + dir);
        }

        return vis;
    }

    private void initUpdate() {
        this.resetUpdateQueues();

        this.lastFrame++;
        this.nonEmptyChunks = 0;
    }

    private void resetUpdateQueues() {
        this.chunkAreaQueue.clear();
        this.sectionGrid.getChunkAreaManager().resetQueues();
        this.sectionQueue.clear();
        this.blockEntitiesSections.clear();
        this.rebuildQueue.clear();
    }

    private void updateRenderChunks() {
        int maxDirectionsChanges = Initializer.CONFIG.advCulling - 1;

        while (this.sectionQueue.hasNext()) {
            RenderSection renderSection = this.sectionQueue.poll();

            if (notInFrustum(renderSection))
                continue;

            if (renderSection.directionChanges > maxDirectionsChanges)
                continue;

            if (!renderSection.isCompletelyEmpty()) {
                renderSection.getChunkArea().sectionQueue.add(renderSection);
                this.chunkAreaQueue.add(renderSection.getChunkArea());
                this.nonEmptyChunks++;
            }

            if (renderSection.containsBlockEntities()) {
                this.blockEntitiesSections.ensureCapacity(1);
                this.blockEntitiesSections.add(renderSection);
            }

            if (renderSection.isDirty()) {
                this.rebuildQueue.ensureCapacity(1);
                this.rebuildQueue.add(renderSection);
            }

            byte dirs = (byte) (renderSection.getVisibilityDirs() & renderSection.getDirections());

            visitAdjacentNodes(renderSection, dirs);
        }
    }

    private void scheduleRebuilds() {
        int maxScheduledRebuilds = AdaptiveChunkUploadBudget.chooseRebuildScheduleBudget(this.rebuildQueue.size());
        int scheduledRebuilds = 0;

        // [DELTA] (2026-10-29) Paso 6 (H3): PRIMERO lo que toco el jugador. El sintoma que arregla es
        // el unico que el jugador nota ("puse un bloque y tarda en verse"): sin esto, una edicion
        // entrada detras de 200 secciones de carga esperaba su turno. Con techo propio para que
        // colocar bloques a toda velocidad no se coma el presupuesto del frame. (^-^)
        if (PLAYER_FIRST) {
            int playerBudget = Math.min(maxScheduledRebuilds, MAX_PLAYER_REBUILDS_PER_FRAME);

            for (int i = 0; i < this.rebuildQueue.size() && scheduledRebuilds < playerBudget; i++) {
                RenderSection section = this.rebuildQueue.get(i);

                if (!section.isDirty() || !section.isDirtyFromPlayer())
                    continue;

                if (section.rebuildChunkAsync(this.taskDispatcher, this.renderRegionCache)) {
                    section.setNotDirty();
                    scheduledRebuilds++;
                }
            }
        }

        for (int i = 0; i < this.rebuildQueue.size() && scheduledRebuilds < maxScheduledRebuilds; i++) {
            RenderSection section = this.rebuildQueue.get(i);

            if (!section.isDirty())
                continue;

            if (section.rebuildChunkAsync(this.taskDispatcher, this.renderRegionCache)) {
                section.setNotDirty();
                scheduledRebuilds++;
            }
        }

        if (scheduledRebuilds < this.rebuildQueue.size()) {
            WorldRenderer.getInstance().scheduleGraphUpdate();
        }

        this.rebuildQueue.clear();
    }

    private boolean notInFrustum(RenderSection renderSection) {
        // [DELTA] (2026-10-29) H5-b: tope por niebla ANTES del frustum (es mas barato y descarta
        // justo lo que la niebla ya tapa). (o_o)
        if (this.beyondFog(renderSection))
            return true;

        byte frustumRes = renderSection.getChunkArea().inFrustum(renderSection.frustumIndex);
        if (frustumRes > FrustumIntersection.INTERSECT) {
            return true;
        } else if (frustumRes == FrustumIntersection.INTERSECT) {
            return !frustum.testFrustum(renderSection.xOffset, renderSection.yOffset, renderSection.zOffset,
                    renderSection.xOffset + 16, renderSection.yOffset + 16, renderSection.zOffset + 16);
        }
        return false;
    }

    private void visitAdjacentNodes(RenderSection renderSection, byte dirs) {
        dirs &= renderSection.adjDirs;

        this.sectionQueue.ensureCapacity(6);

        RenderSection relativeSection;

        relativeSection = renderSection.adjDown;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.DOWN, (byte) GraphDirections.UP, dirs);

        relativeSection = renderSection.adjUp;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.UP, (byte) GraphDirections.DOWN, dirs);

        relativeSection = renderSection.adjNorth;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.NORTH, (byte) GraphDirections.SOUTH, dirs);

        relativeSection = renderSection.adjSouth;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.SOUTH, (byte) GraphDirections.NORTH, dirs);

        relativeSection = renderSection.adjWest;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.WEST, (byte) GraphDirections.EAST, dirs);

        relativeSection = renderSection.adjEast;
        checkToAdd(renderSection, relativeSection, (byte) GraphDirections.EAST, (byte) GraphDirections.WEST, dirs);
    }

    private void checkToAdd(RenderSection renderSection, RenderSection relativeSection, byte dir, byte opposite, byte dirs) {
        if ((dirs & (1 << dir)) != 0) {
            addNode(renderSection, relativeSection, dir, opposite);
        }
    }

    private void updateRenderChunksSpectator() {
        while (this.sectionQueue.hasNext()) {
            RenderSection renderSection = this.sectionQueue.poll();

            if (notInFrustum(renderSection))
                continue;

            if (!renderSection.isCompletelyEmpty()) {
                renderSection.getChunkArea().sectionQueue.add(renderSection);
                this.chunkAreaQueue.add(renderSection.getChunkArea());
                this.nonEmptyChunks++;
            }

            if (renderSection.isDirty()) {
                this.rebuildQueue.ensureCapacity(1);
                this.rebuildQueue.add(renderSection);
            }

            byte dirs = (byte) (renderSection.adjDirs & renderSection.getDirections());

            visitAdjacentNodes(renderSection, dirs);
        }
    }

    private void addNode(RenderSection renderSection, RenderSection relativeSection, byte direction, byte opposite) {
        if (relativeSection.getLastFrame() != this.lastFrame) {
            relativeSection.setLastFrame(this.lastFrame);

            relativeSection.mainDir = direction;
            relativeSection.sourceDirs = (byte) (1 << direction);

            final byte steps = (byte) (renderSection.steps + 1);
            relativeSection.directionChanges = (byte) (steps < 10 ? 0 : 127);
            relativeSection.steps = steps;

            relativeSection.directions = (byte) (renderSection.directions & ~(1 << opposite));
            this.sectionQueue.add(relativeSection);
        }

        relativeSection.addDir(direction);

        boolean increase = (renderSection.sourceDirs & 1 << direction) == 0 && !renderSection.isCompletelyEmpty();
        byte dc = increase ? (byte) (renderSection.directionChanges + 1) : renderSection.directionChanges;

        relativeSection.directionChanges = dc < relativeSection.directionChanges ? dc : relativeSection.directionChanges;
    }

    public AreaSetQueue getChunkAreaQueue() {
        return this.chunkAreaQueue;
    }

    /**
     * [DELTA] (2026-10-29) H5-b: distancia efectiva = min(vista, lo que la niebla deja ver). Se
     * recalcula una vez por frame y solo muerde cuando la niebla es CORTA (nether, agua, tormenta);
     * en el overworld despejado el fin de niebla esta por encima de la vista y no cambia nada. (⌒‿⌒)
     */
    private void updateEffectiveDistance(net.minecraft.world.phys.Vec3 cameraPos) {
        int renderDistance = WorldRenderer.getInstance().getRenderDistance();
        int effective = renderDistance;

        if (FOG_OCCLUSION) {
            float fogEnd = com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd();

            if (fogEnd > 0.0f && !Float.isInfinite(fogEnd)) {
                int fogChunks = Mth.ceil(fogEnd / 16.0f);
                effective = Math.min(renderDistance, Math.max(MIN_FOG_CHUNKS, fogChunks + 1));
            }
        }

        this.effectiveRenderDistance = effective;

        if (effective >= renderDistance) {
            this.effectiveLimitSq = Double.MAX_VALUE;
            return;
        }

        double limit = (effective * 16.0d) + 16.0d;
        this.effectiveLimitSq = limit * limit;
        this.cameraPos = cameraPos;
    }

    private boolean beyondFog(RenderSection renderSection) {
        if (this.effectiveLimitSq == Double.MAX_VALUE || this.cameraPos == null)
            return false;

        double dx = (renderSection.xOffset + 8) - this.cameraPos.x;
        double dy = (renderSection.yOffset + 8) - this.cameraPos.y;
        double dz = (renderSection.zOffset + 8) - this.cameraPos.z;

        return dx * dx + dy * dy + dz * dz > this.effectiveLimitSq;
    }

    public ResettableQueue<RenderSection> getSectionQueue() {
        return this.sectionQueue;
    }

    public ResettableQueue<RenderSection> getBlockEntitiesSections() {
        return this.blockEntitiesSections;
    }

    public short getLastFrame() {
        return lastFrame;
    }

    public String getStatistics() {
        int totalSections = this.sectionGrid.getSectionCount();
        int sections = this.sectionQueue.size();
        int renderDistance = WorldRenderer.getInstance().getRenderDistance();
        String tasksInfo = this.taskDispatcher == null ? "null" : this.taskDispatcher.getStats();

        String occlusionInfo = "";
        if (Initializer.CONFIG.lodDepthSnapshot) {
            int tested = DepthOcclusion.getTestedCount();
            int culled = DepthOcclusion.getCulledCount();
            occlusionInfo = String.format(", Occl-culled: %d/%d", culled, tested);
        }

        return String.format("Chunks: %d(%d)/%d D: %d, %s%s", this.nonEmptyChunks, sections, totalSections, renderDistance, tasksInfo, occlusionInfo);
    }

    public List<String> getStatisticsAsList() {
        List<String> stats = new ArrayList<>();

        int totalGridSections = this.sectionGrid.getSectionCount();
        int queuedSections = this.sectionQueue.size();
        int renderDistance = WorldRenderer.getInstance().getRenderDistance();
        String tasksStats = (this.taskDispatcher != null) ? this.taskDispatcher.getStats() : "N/A";

        stats.add("§7Rendered:§r §a" + this.nonEmptyChunks + "§r §7(Queue: §e" + queuedSections + "§7 / Total: §f" + totalGridSections + "§7)");
        stats.add("§7Distance:§r §a" + renderDistance + " chunks§r | §7Tasks:§r §f" + tasksStats);

        if (Initializer.CONFIG.lodDepthSnapshot) {
            int tested = DepthOcclusion.getTestedCount();
            int culled = DepthOcclusion.getCulledCount();
            stats.add("§7Occlusion:§r §c" + culled + "§7/§f" + tested + " §7culled");
        }

        return stats;
    }

    public VFrustum getFrustum() {
        return this.frustum;
    }
}

