// [DELTA] Organellium (2026-10-22): grafo de secciones + culling. CULLING 2.0 F1/F2 (2026-12-20).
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
import net.vulkanmod.render.culling.CullFlags;
import net.vulkanmod.render.culling.CullProbe;
import net.vulkanmod.render.culling.DepthOcclusion;
import net.vulkanmod.render.culling.FrustumPlanes;
import net.vulkanmod.render.culling.VisibilityState;
import net.vulkanmod.render.optimization.AdaptiveChunkUploadBudget;
import net.vulkanmod.render.chunk.util.AreaSetQueue;
import net.vulkanmod.render.chunk.util.ResettableQueue;
import org.joml.FrustumIntersection;

import java.util.ArrayList;
import java.util.List;

public class SectionGraph {
    Minecraft minecraft;
    private final Level level;

    // [DELTA] (2026-10-29) H5-b: OCLUSION POR NIEBLA.
    private static final boolean FOG_OCCLUSION =
            Boolean.parseBoolean(System.getProperty("organellium.render.fogocclusion", "true"));
    private static final int MIN_FOG_CHUNKS = 2;

    private int effectiveRenderDistance;
    private double effectiveLimitSq = Double.MAX_VALUE;

    // [DELTA] (2026-10-29) Paso 6 (H3): las ediciones del jugador van primero.
    private static final boolean PLAYER_FIRST =
            Boolean.parseBoolean(System.getProperty("organellium.render.playerfirst", "true"));
    private static final int MAX_PLAYER_REBUILDS_PER_FRAME = 8;

    private final SectionGrid sectionGrid;
    private final ChunkAreaManager chunkAreaManager;
    private final TaskDispatcher taskDispatcher;
    private final ResettableQueue<RenderSection> sectionQueue = new ResettableQueue<>();
    private final AreaSetQueue chunkAreaQueue;
    private int lastFrame = 0; // [DELTA] CULLING 2.0 F1: int, no short. (o_-)

    private final ResettableQueue<RenderSection> blockEntitiesSections = new ResettableQueue<>();
    private final ResettableQueue<RenderSection> rebuildQueue = new ResettableQueue<>();
    // [DELTA] LUMINA PERF (2026-12-21): **COLA PLANA DE REBUILDS PENDIENTES (indices de seccion).**
    //
    // MEDIDO (p1-dis3/dis4): con la camara en orbita hay ~550 secciones sucias VISIBLES por frame
    // y el viejo `pendingRebuilds` (LinkedHashSet<RenderSection>) llegaba a ~6.500 entradas.
    // `scheduleRebuilds` recorria `rebuildQueue` TRES veces por frame y hacia ~550 `add` al
    // HashSet: 0,06-0,09 ms/frame (todo `prog`). Ahora:
    //   - el encolado recorre `result.dirty` (int[]) y `pendEnCola` (boolean[] plano): cero
    //     accesos a objetos `RenderSection` y cero hashing;
    //   - el despacho saca como mucho `budget` (<= 48) y para en seco si `canSchedule()` es false
    //     (presion de vuelta = O(1) en vez de recorrer 550 secciones para nada);
    //   - los que no se pueden despachar (chunk sin datos / rechazo) rotan al final con tope de
    //     intentos, sin perderse. (^o^)
    private final int[] pendCola;
    private final boolean[] pendEnCola;
    private int pendHead;
    private int pendTail;
    private int pendCount;

    private VFrustum frustum;

    private net.minecraft.world.phys.Vec3 cameraPos;

    public RenderRegionBuilder renderRegionCache;
    int nonEmptyChunks;

    // [DELTA] CULLING 2.0 F2: worker + generacion. El render thread nunca espera. (o_-)
    private SectionGraphWorker worker;
    private int requestGeneration;
    private int lastAppliedGeneration = -1;

    /**
     * [DELTA] LUMINA PERF (2026-12-20): POOL DE ARRAYS DEL SNAPSHOT. Medido con JFR en el A/B vs
     * Sodium: `SectionGraph.launchAsync` gastaba ~1 ms/frame del Render thread construyendo arrays
     * de ~10.000 secciones (477 KB) CADA frame mientras la camara se mueve. Ahora los arrays se
     * reutilizan (el worker libera `Snapshot.inUse` al terminar) y la topologia (x,y,z,adj) solo se
     * reescribe cuando `SectionGrid.topologyVersion()` cambia. (o_O)
     */
    private static final class SnapshotPool {
        final int n;
        final int[] xs;
        final int[] ys;
        final int[] zs;
        final int[] adj;
        final float[] planes = new float[24];
        SectionGraphSolver.Snapshot last;
        net.vulkanmod.render.chunk.RenderSection[] source;
        int topoVersion = -1;

        SnapshotPool(int n) {
            this.n = n;
            this.xs = new int[n];
            this.ys = new int[n];
            this.zs = new int[n];
            this.adj = new int[n * 6];
        }
    }

    private final List<SnapshotPool> snapshotPools = new ArrayList<>();

    public SectionGraph(Level level, SectionGrid sectionGrid, TaskDispatcher taskDispatcher) {
        this.level = level;
        this.sectionGrid = sectionGrid;
        this.chunkAreaManager = sectionGrid.getChunkAreaManager();
        this.taskDispatcher = taskDispatcher;

        this.chunkAreaQueue = new AreaSetQueue(sectionGrid.getChunkAreaManager().size);
        int n = sectionGrid.sections != null ? sectionGrid.sections.length : 0;
        this.pendCola = new int[n];
        this.pendEnCola = new boolean[n];
        this.minecraft = Minecraft.getInstance();
        this.renderRegionCache = WorldRenderer.getInstance().renderRegionCache;
        if (CullFlags.GRAPH_ASYNC && CullFlags.GRAPH_THREADS > 0) {
            this.worker = new SectionGraphWorker();
        }
    }

    /** Suelta el worker al recrear el renderer o salir del mundo. (o_-) */
    public void shutdown() {
        if (this.worker != null) {
            this.worker.stop();
            this.worker = null;
        }
        java.util.Arrays.fill(this.pendEnCola, false);
        this.pendHead = this.pendTail = this.pendCount = 0;
        this.snapshotPools.clear();
    }

    public void update(Camera camera, Frustum frustum, boolean spectator) {
        BlockPos blockpos = camera.getBlockPosition();

        this.minecraft.getProfiler().popPush("update");

        boolean spectatorInsideSolid = spectator && this.level.getBlockState(blockpos).isSolidRender(this.level, blockpos);
        boolean flag = SectionTraversalPolicy.shouldUseDirectionalCulling(this.minecraft.smartCull, spectatorInsideSolid, this.level.dimensionType().hasSkyLight());

        long tGrafo = CullProbe.t();
        this.frustum = (((FrustumMixed) (frustum)).customFrustum()).offsetToFullyIncludeCameraCube(8);

        this.updateEffectiveDistance(camera.getPosition());

        if (this.worker != null) {
            long tLanzar = CullProbe.t();
            boolean lanzado = this.launchAsync(camera, flag);
            CullProbe.suma(CullProbe.LANZAR, tLanzar);
            if (lanzado) {
                CullProbe.suma(CullProbe.GRAFO, tGrafo);
                this.minecraft.getProfiler().pop();
                return;
            }
        }

        // [DELTA] LUMINA PERF (2026-12-21): **EL OCTREE DEL FRUSTUM SOLO ES DEL CAMINO SINCRONO.**
        //
        // MEDIDO: `frustumBuffer` (FrustumOctree, 100 areas x hasta 72 tests) costaba 0,04-0,05
        // ms/frame y su UNICO lector es `notInFrustum` (los BFS sincronos). El camino async (por
        // defecto) prueba los 6 planos en el solver y no lo lee: se calculaba para nadie. Ahora se
        // calcula justo antes de entrar al camino sincrono. (^o^)
        long tFrustum = CullProbe.t();
        this.sectionGrid.updateFrustumVisibility(this.frustum);
        CullProbe.suma(CullProbe.FRUSTUM, tFrustum);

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
        VisibilityState.setGraphFrame(this.lastFrame);
        VisibilityState.setEffectiveBlocks(this.effectiveLimitSq == Double.MAX_VALUE
                ? -1.0f : (float) Math.sqrt(this.effectiveLimitSq));
        CullProbe.suma(CullProbe.GRAFO, tGrafo);

        this.minecraft.getProfiler().pop();
    }

    /**
     * [DELTA] CULLING 2.0 F2 (2026-12-20): construye un snapshot inmutable y lo entrega al worker.
     * El resultado se aplica en {@link #frameTick()} cuando termina. Si no hay snapshot posible
     * (sin seccion inicial) devuelve false y el llamante usa el camino sincrono. (o_-)
     */
    private boolean launchAsync(Camera camera, boolean directional) {
        Vec3 camPos = camera.getPosition();
        BlockPos blockpos = camera.getBlockPosition();
        RenderSection start = this.sectionGrid.getSectionAtBlockPos(blockpos);
        if (start == null) {
            return false;
        }
        RenderSection[] sections = this.sectionGrid.sections;
        int n = sections.length;
        SnapshotPool pool = null;
        for (int i = 0, m = this.snapshotPools.size(); i < m; i++) {
            SnapshotPool p = this.snapshotPools.get(i);
            if (p.n == n && (p.last == null || !p.last.inUse)) {
                pool = p;
                break;
            }
        }
        if (pool == null) {
            pool = new SnapshotPool(n);
            this.snapshotPools.add(pool);
        }
        int topo = this.sectionGrid.topologyVersion();
        if (pool.source != sections || pool.topoVersion != topo) {
            for (int i = 0; i < n; i++) {
                RenderSection s = sections[i];
                if (s == null) {
                    pool.adj[i * 6] = pool.adj[i * 6 + 1] = pool.adj[i * 6 + 2] = -1;
                    pool.adj[i * 6 + 3] = pool.adj[i * 6 + 4] = pool.adj[i * 6 + 5] = -1;
                    continue;
                }
                pool.xs[i] = s.xOffset;
                pool.ys[i] = s.yOffset;
                pool.zs[i] = s.zOffset;
                int base = i * 6;
                pool.adj[base] = idx(s.adjDown);
                pool.adj[base + 1] = idx(s.adjUp);
                pool.adj[base + 2] = idx(s.adjNorth);
                pool.adj[base + 3] = idx(s.adjSouth);
                pool.adj[base + 4] = idx(s.adjWest);
                pool.adj[base + 5] = idx(s.adjEast);
            }
            pool.source = sections;
            pool.topoVersion = topo;
        }
        // [DELTA] LUMINA PERF (2026-12-21): EL ESTADO VOLATIL YA NO SE COPIA AQUI.
        //
        // MEDIDO: este bucle (10.584 secciones, 5 accesores + el VisGraph) costaba 0,20 ms/frame
        // (55 % del grafo). Ahora `SectionGrid` mantiene el espejo plano (`graphVis`/`graphFlags`) y
        // cada `RenderSection` escribe su celda en sus setters; el worker lee el espejo directo.
        // El snapshot sigue siendo inmutable en lo que importa (posiciones/adyacencia/planos por
        // pool), y una mutacion concurrente de una seccion es la misma carrera benigna de 1 frame
        // que ya existia entre `submit` y `applyAsyncResult`. (^o^)
        long[] vis = this.sectionGrid.graphVis;
        byte[] flags = this.sectionGrid.graphFlags;
        if (vis == null || flags == null || vis.length != n) {
            // Rejilla sin espejo (camino de tests/constructor raro): se arma local, como antes. (o_-)
            vis = new long[n];
            flags = new byte[n];
            for (int i = 0; i < n; i++) {
                RenderSection s = sections[i];
                if (s == null) {
                    continue;
                }
                vis[i] = s.visibility;
                byte f = 0;
                if (s.isCompiled()) f |= SectionGraphSolver.FLAG_COMPILED;
                if (s.isCompletelyEmpty()) f |= SectionGraphSolver.FLAG_EMPTY;
                if (s.containsBlockEntities()) f |= SectionGraphSolver.FLAG_HAS_BE;
                if (s.isDirty()) f |= SectionGraphSolver.FLAG_DIRTY;
                if (s.isDirtyFromPlayer()) f |= SectionGraphSolver.FLAG_DIRTY_PLAYER;
                flags[i] = f;
            }
        }

        boolean hasPlanes = this.frustum != null;
        double pcx = 0, pcy = 0, pcz = 0;
        if (hasPlanes) {
            FrustumPlanes.extract(this.frustum.getMatrix(), pool.planes);
            pcx = this.frustum.getCamX();
            pcy = this.frustum.getCamY();
            pcz = this.frustum.getCamZ();
        }
        boolean fogActive = this.effectiveLimitSq != Double.MAX_VALUE && this.cameraPos != null;
        double fx = this.cameraPos != null ? this.cameraPos.x : 0.0;
        double fy = this.cameraPos != null ? this.cameraPos.y : 0.0;
        double fz = this.cameraPos != null ? this.cameraPos.z : 0.0;

        SectionGraphSolver.Snapshot snapshot = new SectionGraphSolver.Snapshot(
                n, start.gridIndex, pool.xs, pool.ys, pool.zs, pool.adj, vis, flags,
                directional, CullFlags.DIRECTION_LIMIT, CullFlags.UNKNOWN_OPEN,
                fogActive, this.effectiveLimitSq, fx, fy, fz,
                hasPlanes, pool.planes, pcx, pcy, pcz, ++this.requestGeneration);
        pool.last = snapshot;
        this.worker.submit(snapshot);
        return true;
    }

    private static int idx(RenderSection s) {
        return s == null ? -1 : s.gridIndex;
    }

    /** [DELTA] CULLING 2.0 F2: una vez por frame del render thread: aplica grafo y reintenta. (o_-) */
    public void frameTick() {
        if (this.worker != null) {
            SectionGraphSolver.Result result = this.worker.poll();
            if (result != null) {
                long t = CullProbe.t();
                this.applyAsyncResult(result);
                CullProbe.suma(CullProbe.APLICA, t);
                CullProbe.suma(CullProbe.GRAFO, t);
            }
        }
        long tProg = CullProbe.t();
        this.retryPendingRebuilds();
        CullProbe.suma(CullProbe.PROG, tProg);
    }

    private void applyAsyncResult(SectionGraphSolver.Result result) {
        if (result.generation <= this.lastAppliedGeneration) {
            return;
        }
        this.lastAppliedGeneration = result.generation;

        this.chunkAreaQueue.clear();
        this.chunkAreaManager.resetQueues();
        this.sectionQueue.clear();
        this.blockEntitiesSections.clear();
        this.rebuildQueue.clear();

        this.lastFrame++;
        RenderSection[] sections = this.sectionGrid.sections;
        long tLoops = CullProbe.t();
        // [DELTA] LUMINA PERF (2026-12-21): recorrido por los VISITADOS en orden BFS (ver
        // `Result.order`), no barrido de las 10.584 banderas. Una `ensureCapacity` fuera del bucle.
        // `lastFrame` va al espejo plano (`SectionGrid.graphFrame`): escribir el campo de ~3.500
        // objetos dispersos costaba 0,06 ms de fallos de cache. (o_-)
        int[] order = result.order;
        int[] frames = this.sectionGrid.graphFrame;
        this.sectionQueue.ensureCapacity(order.length);
        long tVisit = CullProbe.t();
        for (int i = 0; i < order.length; i++) {
            int idx = order[i];
            if (idx < sections.length) {
                RenderSection s = sections[idx];
                if (s != null) {
                    if (frames != null) {
                        frames[idx] = this.lastFrame;
                    } else {
                        s.setLastFrame(this.lastFrame);
                    }
                    this.sectionQueue.add(s);
                }
            }
        }
        CullProbe.suma(CullProbe.APLICA_VISIT, tVisit);

        for (int idx : result.visible) {
            RenderSection s = sections[idx];
            if (s == null) continue;
            ChunkArea area = s.getChunkArea();
            if (area != null) {
                area.sectionQueue.add(s);
                this.chunkAreaQueue.add(area);
            }
            CullProbe.grafoVisible();
        }
        this.nonEmptyChunks = result.nonEmpty;

        for (int idx : result.blockEntities) {
            RenderSection s = sections[idx];
            if (s == null) continue;
            this.blockEntitiesSections.ensureCapacity(1);
            this.blockEntitiesSections.add(s);
        }
        CullProbe.suma(CullProbe.APLICA_LOOPS, tLoops);

        CullProbe.grafoResumen(result.visitadas, result.frustum, result.niebla, result.direccion,
                result.desconocidas, result.bloqueadas);

        long tProg = CullProbe.t();
        this.scheduleRebuilds(result.dirty, result.dirtyPlayer);
        CullProbe.suma(CullProbe.PROG_SCHED, tProg);
        CullProbe.suma(CullProbe.PROG, tProg);
        WorldRenderer.bumpGraphVersion();
        VisibilityState.setGraphFrame(this.lastFrame);
        VisibilityState.setEffectiveBlocks(this.effectiveLimitSq == Double.MAX_VALUE
                ? -1.0f : (float) Math.sqrt(this.effectiveLimitSq));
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

    private static void initFirstNode(RenderSection renderSection, int frame) {
        renderSection.mainDir = 7;
        renderSection.sourceDirs = (byte) (1 << 7);
        renderSection.directions = (byte) 0xFF;
        renderSection.setLastFrame(frame);
        // [DELTA] CULLING 2.0 F1 (2026-12-20): YA NO se muta `visibility` (el viejo
        // INIT_VISIBILITY ensuciaba filas 6/7 para siempre). getVisibilityDirs resuelve el nodo
        // inicial por sourceDirs bit 7. (o_-)
        renderSection.directionChanges = 0;
        renderSection.steps = 0;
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
        int maxDirectionsChanges = CullFlags.DIRECTION_LIMIT <= 0
                ? Integer.MAX_VALUE : CullFlags.DIRECTION_LIMIT - 1;

        while (this.sectionQueue.hasNext()) {
            RenderSection renderSection = this.sectionQueue.poll();
            CullProbe.grafoVisitada();

            if (notInFrustum(renderSection))
                continue;

            if (renderSection.directionChanges > maxDirectionsChanges) {
                CullProbe.grafoDireccion();
                continue;
            }

            if (!renderSection.isCompletelyEmpty()) {
                renderSection.getChunkArea().sectionQueue.add(renderSection);
                this.chunkAreaQueue.add(renderSection.getChunkArea());
                this.nonEmptyChunks++;
                CullProbe.grafoVisible();
            }

            if (renderSection.containsBlockEntities()) {
                this.blockEntitiesSections.ensureCapacity(1);
                this.blockEntitiesSections.add(renderSection);
            }

            if (renderSection.isDirty()) {
                this.rebuildQueue.ensureCapacity(1);
                this.rebuildQueue.add(renderSection);
            }

            if (!renderSection.isCompiled()) {
                if (CullFlags.UNKNOWN_OPEN) {
                    CullProbe.grafoDesconocida();
                } else {
                    CullProbe.grafoBloqueada();
                }
            }
            byte dirs = (byte) (renderSection.getVisibilityDirs() & renderSection.getDirections());

            visitAdjacentNodes(renderSection, dirs);
        }
    }

    // [DELTA] LUMINA PERF (2026-12-21): encola los indices sucios en la cola plana sin tocar los
    // objetos `RenderSection` (solo el array `dirty` y el boolean[] `pendEnCola`). (o_-)
    private void encolarDirty(int[] dirty) {
        if (dirty == null) {
            return;
        }
        final int n = this.pendCola.length;
        for (int i = 0; i < dirty.length; i++) {
            int idx = dirty[i];
            if (idx < 0 || idx >= n || this.pendEnCola[idx]) {
                continue;
            }
            this.pendEnCola[idx] = true;
            this.pendCola[this.pendTail] = idx;
            this.pendTail = this.pendTail + 1 == n ? 0 : this.pendTail + 1;
            this.pendCount++;
        }
    }

    private void reencolar(int idx) {
        if (this.pendEnCola[idx]) {
            return;
        }
        this.pendEnCola[idx] = true;
        this.pendCola[this.pendTail] = idx;
        this.pendTail = this.pendTail + 1 == this.pendCola.length ? 0 : this.pendTail + 1;
        this.pendCount++;
    }

    /**
     * Despacha hasta `budget` rebuilds de la cola plana. Para en seco si el despachador no acepta
     * (presion de vuelta): la cola se conserva tal cual para el frame siguiente. (o_-)
     */
    private int procesarRebuilds(int budget) {
        if (budget <= 0 || this.taskDispatcher == null || this.pendCount == 0) {
            return 0;
        }
        final int n = this.pendCola.length;
        final RenderSection[] sections = this.sectionGrid.sections;
        int hechos = 0;
        int intentos = 0;
        int maxIntentos = Math.max(1, Math.min(this.pendCount, budget * 2 + 8));
        while (this.pendCount > 0 && hechos < budget && intentos < maxIntentos) {
            if (!this.taskDispatcher.canSchedule()) {
                break;
            }
            int idx = this.pendCola[this.pendHead];
            this.pendHead = this.pendHead + 1 == n ? 0 : this.pendHead + 1;
            this.pendCount--;
            this.pendEnCola[idx] = false;
            intentos++;
            RenderSection section = idx < sections.length ? sections[idx] : null;
            if (section == null || !section.isDirty()) {
                continue;
            }
            if (section.rebuildChunkAsync(this.taskDispatcher, this.renderRegionCache)) {
                section.setNotDirty();
                hechos++;
                CullProbe.rebuildEncolado();
            } else {
                reencolar(idx);         // chunk sin datos o rechazo: al final, sin perderse (o_-)
            }
        }
        return hechos;
    }

    /** [DELTA] CULLING 2.0 F2: aplica una lista de sucios (async: indices del solver). (o_-) */
    private void scheduleRebuilds(int[] dirty, int[] dirtyPlayer) {
        if (this.taskDispatcher == null) {
            return;
        }
        int hechos = 0;
        if (PLAYER_FIRST && dirtyPlayer != null && dirtyPlayer.length > 0) {
            RenderSection[] sections = this.sectionGrid.sections;
            for (int i = 0; i < dirtyPlayer.length && hechos < MAX_PLAYER_REBUILDS_PER_FRAME; i++) {
                int idx = dirtyPlayer[i];
                if (idx < 0 || idx >= sections.length) {
                    continue;
                }
                RenderSection section = sections[idx];
                if (section == null || !section.isDirty() || !section.isDirtyFromPlayer()) {
                    continue;
                }
                if (!this.taskDispatcher.canSchedule()) {
                    break;
                }
                if (section.rebuildChunkAsync(this.taskDispatcher, this.renderRegionCache)) {
                    section.setNotDirty();
                    hechos++;
                    CullProbe.rebuildEncolado();
                }
            }
        }
        this.encolarDirty(dirty);
        CullProbe.colas(dirty == null ? 0 : dirty.length, this.pendCount);
        int budget = AdaptiveChunkUploadBudget.chooseRebuildScheduleBudget(this.pendCount);
        this.procesarRebuilds(Math.max(0, budget - hechos));
    }

    /** [DELTA] LUMINA PERF (2026-12-21): camino sincrono (BFS viejo) -> misma cola plana. (o_-) */
    private void scheduleRebuilds() {
        if (this.taskDispatcher == null) {
            return;
        }
        for (int i = 0; i < this.rebuildQueue.size(); i++) {
            RenderSection s = this.rebuildQueue.get(i);
            if (s == null || !s.isDirty()) {
                continue;
            }
            int idx = s.gridIndex;
            if (idx >= 0 && idx < this.pendCola.length && !this.pendEnCola[idx]) {
                this.pendEnCola[idx] = true;
                this.pendCola[this.pendTail] = idx;
                this.pendTail = this.pendTail + 1 == this.pendCola.length ? 0 : this.pendTail + 1;
                this.pendCount++;
            }
        }
        CullProbe.colas(this.rebuildQueue.size(), this.pendCount);
        this.rebuildQueue.clear();
        int budget = AdaptiveChunkUploadBudget.chooseRebuildScheduleBudget(this.pendCount);
        this.procesarRebuilds(budget);
    }

    /** [DELTA] CULLING 2.0 F2: reintenta los rebuilds pendientes con el presupuesto del frame. (o_-) */
    private void retryPendingRebuilds() {
        if (this.pendCount == 0 || this.taskDispatcher == null) {
            return;
        }
        if (!this.taskDispatcher.canSchedule()) {
            return;         // presion de vuelta: O(1), la cola espera al siguiente frame (o_-)
        }
        int budget = AdaptiveChunkUploadBudget.chooseRebuildScheduleBudget(this.pendCount);
        this.procesarRebuilds(budget);
    }

    private boolean notInFrustum(RenderSection renderSection) {
        if (this.beyondFog(renderSection)) {
            CullProbe.grafoNiebla();
            return true;
        }

        byte frustumRes = renderSection.getChunkArea().inFrustum(renderSection.frustumIndex);
        if (frustumRes > FrustumIntersection.INTERSECT) {
            CullProbe.grafoFrustum();
            return true;
        } else if (frustumRes == FrustumIntersection.INTERSECT) {
            boolean fuera = !frustum.testFrustum(renderSection.xOffset, renderSection.yOffset, renderSection.zOffset,
                    renderSection.xOffset + 16, renderSection.yOffset + 16, renderSection.zOffset + 16);
            if (fuera) {
                CullProbe.grafoFrustum();
            }
            return fuera;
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
        if (relativeSection != null && (dirs & (1 << dir)) != 0) {
            addNode(renderSection, relativeSection, dir, opposite);
        }
    }

    private void updateRenderChunksSpectator() {
        while (this.sectionQueue.hasNext()) {
            RenderSection renderSection = this.sectionQueue.poll();
            CullProbe.grafoVisitada();

            if (notInFrustum(renderSection))
                continue;

            if (!renderSection.isCompletelyEmpty()) {
                renderSection.getChunkArea().sectionQueue.add(renderSection);
                this.chunkAreaQueue.add(renderSection.getChunkArea());
                this.nonEmptyChunks++;
                CullProbe.grafoVisible();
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
     * [DELTA] (2026-10-29) H5-b: distancia efectiva = min(vista, lo que la niebla deja ver).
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

    public int getLastFrame() {
        return this.lastFrame;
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

        stats.add("\u00a77Rendered:\u00a7r \u00a7a" + this.nonEmptyChunks + "\u00a7r \u00a77(Queue: \u00a7e" + queuedSections + "\u00a77 / Total: \u00a7f" + totalGridSections + "\u00a77)");
        stats.add("\u00a77Distance:\u00a7r \u00a7a" + renderDistance + " chunks\u00a7r | \u00a77Tasks:\u00a7r \u00a7f" + tasksStats);

        if (Initializer.CONFIG.lodDepthSnapshot) {
            int tested = DepthOcclusion.getTestedCount();
            int culled = DepthOcclusion.getCulledCount();
            stats.add("\u00a77Occlusion:\u00a7r \u00a7c" + culled + "\u00a77/\u00a7f" + tested + " \u00a77culled");
        }

        return stats;
    }

    public VFrustum getFrustum() {
        return this.frustum;
    }
}
