package net.vulkanmod.render.chunk;

import com.google.common.collect.Sets;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.util.StaticQueue;
import net.vulkanmod.render.material.PbrAtlas;
import net.vulkanmod.render.pipeline.RenderPipeline;
import net.vulkanmod.render.pipeline.RenderStateSnapshot;
import net.vulkanmod.render.profiling.ChunkBuildStats;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.frustum.VFrustum;
import net.vulkanmod.render.chunk.build.BlockRenderer;
import net.vulkanmod.render.chunk.build.RenderRegionBuilder;
import net.vulkanmod.render.chunk.build.TaskDispatcher;
import net.vulkanmod.render.chunk.build.task.ChunkTask;
import net.vulkanmod.render.chunk.graph.SectionGraph;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.FrameTimer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import team.visceral.organellium.render.chunk.TableDraw;
import team.visceral.organellium.render.sonda.FasesFrame;
import org.lwjgl.vulkan.VkCommandBuffer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.Buffer;
import net.vulkanmod.vulkan.memory.IndexBuffer;
import net.vulkanmod.vulkan.memory.IndirectBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.pass.ShadowMap;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

import java.util.*;

public class WorldRenderer {
    private static WorldRenderer INSTANCE;

    // [DELTA] (2026-10-28) Presupuesto del orden de translucidos: 15 ACEPTADAS y 64 MIRADAS por
    // pasada. Antes eran 15 miradas y descartaba el retorno, asi que las que no lo necesitaban
    // gastaban el turno. (o_o)
    private static final int MAX_TRANSLUCENT_SORTS_PER_FRAME = 15;
    private static final int MAX_TRANSLUCENT_SORT_INSPECTIONS = 64;

    /**
     * [DELTA] (2026-10-29) G3: con el sort en GPU el techo de 15 desaparece, porque el coste por
     * seccion deja de ser un reordenado de CPU con subida de indices y pasa a ser un despacho de UN
     * workgroup. Se deja un techo alto (no infinito) para que un frame con la cola entera sucia no
     * grabe cientos de despachos: el techo es una red, no la politica. (o_o)
     */
    private static final int MAX_TRANSLUCENT_SORTS_GPU = 256;
    private static final int MAX_TRANSLUCENT_INSPECTIONS_GPU = 1024;

    private final Minecraft minecraft;
    private ClientLevel level;
    private int renderDistance;
    private final RenderBuffers renderBuffers;

    // [DELTA] (2026-10-29) Paso 6: verdadero mientras LevelRenderer esta aplicando un cambio de
    // bloques (setBlockDirty/setBlocksDirty). Sirve para distinguir una edicion del resto. (o_o)
    private boolean blockChangeScope;

    private Vec3 cameraPos;
    private int lastCameraSectionX;
    private int lastCameraSectionY;
    private int lastCameraSectionZ;
    private float lastCameraX;
    private float lastCameraY;
    private float lastCameraZ;
    private float lastCamRotX;
    private float lastCamRotY;

    private SectionGrid sectionGrid;

    private SectionGraph sectionGraph;
    private boolean graphNeedsUpdate;
    private float lastFogEnd = Float.NaN; // [DELTA] CULLING 2.0 F1: cambio de niebla fuerza update. (o_-)
    private long lastShadowListNanos; // [DELTA] CULLING 2.0 F4: throttle del barrido de sombras. (o_-)

    private final Set<BlockEntity> globalBlockEntities = Sets.newHashSet();

    private final TaskDispatcher taskDispatcher;

    private double xTransparentOld;
    private double yTransparentOld;
    private double zTransparentOld;

    // [DELTA] (2026-10-29) G3: estado del reintento del sort en GPU. `translucentSortPending` queda
    // encendido cuando una pasada no encontro NADA que ordenar (el mundo seguia cargando), y `sortTicks`
    // limita el reintento a uno cada 10 frames para no recorrer la cola entera constantemente. (o_o)
    private boolean translucentSortPending;
    private long sortTicks;

    IndirectBuffer[] indirectBuffers;
    private IndirectBuffer[][] shadowIndirectBuffers;
    private IndirectBuffer[][] shadowTintIndirectBuffers;

    public RenderRegionBuilder renderRegionCache;

    private final List<Runnable> onAllChangedCallbacks = new ObjectArrayList<>();

    private PipelineManager pipelineManager;

    private WorldRenderer(RenderBuffers renderBuffers) {
        this.minecraft = Minecraft.getInstance();
        this.renderBuffers = renderBuffers;
        this.renderRegionCache = new RenderRegionBuilder();
        this.taskDispatcher = new TaskDispatcher();

        ChunkTask.setTaskDispatcher(this.taskDispatcher);
        allocateIndirectBuffers();

        BlockRenderer.setBlockColors(this.minecraft.getBlockColors());

        Renderer.getInstance().addOnResizeCallback(() -> {
            if (this.indirectBuffers.length != Renderer.getFramesNum())
                allocateIndirectBuffers();
        });

        pipelineManager = Renderer.getInstance().getPipelineManager();
    }

    private void allocateIndirectBuffers() {
        if (this.indirectBuffers != null)
            Arrays.stream(this.indirectBuffers).forEach(Buffer::freeBuffer);

        this.indirectBuffers = new IndirectBuffer[Renderer.getFramesNum()];

        for (int i = 0; i < this.indirectBuffers.length; ++i) {
            this.indirectBuffers[i] = new IndirectBuffer(1000000, MemoryTypes.HOST_MEM);

        }

        if (this.shadowIndirectBuffers != null)
            for (IndirectBuffer[] perCascade : this.shadowIndirectBuffers)
                Arrays.stream(perCascade).forEach(Buffer::freeBuffer);

        this.shadowIndirectBuffers = new IndirectBuffer[ShadowMap.CASCADES][Renderer.getFramesNum()];

        for (int c = 0; c < this.shadowIndirectBuffers.length; ++c) {
            for (int i = 0; i < this.shadowIndirectBuffers[c].length; ++i) {
                this.shadowIndirectBuffers[c][i] = new IndirectBuffer(1000000, MemoryTypes.HOST_MEM);
            }
        }

        if (this.shadowTintIndirectBuffers != null)
            for (IndirectBuffer[] perCascade : this.shadowTintIndirectBuffers)
                Arrays.stream(perCascade).forEach(Buffer::freeBuffer);
        this.shadowTintIndirectBuffers = new IndirectBuffer[ShadowMap.CASCADES][Renderer.getFramesNum()];
        for (int c = 0; c < this.shadowTintIndirectBuffers.length; ++c) {
            for (int i = 0; i < this.shadowTintIndirectBuffers[c].length; ++i) {
                this.shadowTintIndirectBuffers[c][i] = new IndirectBuffer(1000000, MemoryTypes.HOST_MEM);
            }
        }
    }

    public static WorldRenderer init(RenderBuffers renderBuffers) {
        if (INSTANCE != null)
            return INSTANCE;
        else
            return INSTANCE = new WorldRenderer(renderBuffers);
    }

    public static WorldRenderer getInstance() {
        return INSTANCE;
    }

    public static ClientLevel getLevel() {
        return INSTANCE.level;
    }

    public static Vec3 getCameraPos() {
        return INSTANCE.cameraPos;
    }

    public void setupRenderer(Camera camera, Frustum frustum, boolean isCapturedFrustum, boolean spectator) {
        net.vulkanmod.render.culling.CullFlags.logEffective();
        if (this.sectionGraph != null) {
            this.sectionGraph.frameTick();
        }
        this.cameraPos = camera.getPosition();
        // [DELTA] CULLING 2.0 F1 (2026-12-20): la niebla puede cambiar con la camara QUIETA
        // (clima, agua, dimension). Antes la distancia efectiva se quedaba vieja (T8). (o_-)
        float fogAhora = RenderSystem.getShaderFogEnd();
        if (Float.compare(fogAhora, this.lastFogEnd) != 0) {
            this.lastFogEnd = fogAhora;
            this.graphNeedsUpdate = true;
        }
        if (this.minecraft.options.getEffectiveRenderDistance() != this.renderDistance) {
            this.allChanged();
        }

        this.level.getProfiler().push("camera");
        float cameraX = (float) cameraPos.x();
        float cameraY = (float) cameraPos.y();
        float cameraZ = (float) cameraPos.z();

        int sectionX = SectionPos.posToSectionCoord(cameraX);
        int sectionY = SectionPos.posToSectionCoord(cameraY);
        int sectionZ = SectionPos.posToSectionCoord(cameraZ);

        if (this.lastCameraSectionX != sectionX || this.lastCameraSectionY != sectionY || this.lastCameraSectionZ != sectionZ) {
            this.lastCameraSectionX = sectionX;
            this.lastCameraSectionY = sectionY;
            this.lastCameraSectionZ = sectionZ;
            this.sectionGrid.repositionCamera(cameraX, cameraZ);
        }

        double entityDistanceScaling = this.minecraft.options.entityDistanceScaling().get();
        Entity.setViewScale(Mth.clamp((double) this.renderDistance / 8.0D, 1.0D, 2.5D) * entityDistanceScaling);

        this.level.getProfiler().popPush("cull");
        this.minecraft.getProfiler().popPush("culling");

        this.minecraft.getProfiler().popPush("update");

        boolean cameraMoved = false;

        float d_xRot = Math.abs(camera.getXRot() - this.lastCamRotX);
        float d_yRot = Math.abs(camera.getYRot() - this.lastCamRotY);

        cameraMoved |= d_xRot > 2.0f || d_yRot > 2.0f;
        cameraMoved |= cameraX != this.lastCameraX || cameraY != this.lastCameraY || cameraZ != this.lastCameraZ;

        this.graphNeedsUpdate |= cameraMoved;

        if (!isCapturedFrustum) {

            if (this.graphNeedsUpdate) {
                this.graphNeedsUpdate = false;
                this.lastCameraX = cameraX;
                this.lastCameraY = cameraY;
                this.lastCameraZ = cameraZ;
                this.lastCamRotX = camera.getXRot();
                this.lastCamRotY = camera.getYRot();

                this.sectionGraph.update(camera, frustum, spectator);
            }
        }

        // [DELTA] CULLING 2.0 F0/F6 (2026-12-20): una vez por frame se publica el contrato de
        // visibilidad (camara, vista, niebla, planos, modo conservador) y se cierra la ventana de
        // la sonda [cull]. (o_-)
        boolean shaderpack = false;
        boolean post = false;
        boolean escalada = false;
        try {
            shaderpack = net.vulkanmod.render.sodium.SodiumShaderBridge.isActive();
            post = net.vulkanmod.vulkan.pass.DefaultMainPass.postShaderActive();
            escalada = post && "radiance".equals(Initializer.CONFIG.selectedShader);
        } catch (Throwable ignored) {
            // sin fabrica de shaders todavia: camino gpu. (o_-)
        }
        boolean conservador = net.vulkanmod.render.culling.CullFlags.conservadorPorShader(
                shaderpack, post, escalada);
        String motivo = conservador ? (shaderpack ? "shaderpack" : "radiance/escala") : "";
        VFrustum vivo = frustum instanceof net.vulkanmod.interfaces.FrustumMixed mixed
                ? mixed.customFrustum() : null;
        net.vulkanmod.render.culling.VisibilityState.beginFrame(
                cameraPos.x(), cameraPos.y(), cameraPos.z(), this.renderDistance,
                RenderSystem.getShaderFogEnd(), vivo, conservador, motivo);
        net.vulkanmod.render.culling.CullProbe.contexto(conservador ? "conservador" : "gpu",
                this.renderDistance, 0);
        net.vulkanmod.render.culling.CullProbe.frame();

        this.indirectBuffers[Renderer.getCurrentFrame()].reset();

        this.minecraft.getProfiler().pop();
    }

    public void uploadSections() {
        if (this.sectionGrid == null)
            return;

        this.minecraft.getProfiler().push("upload");

        try {
            if (this.taskDispatcher.updateSections()) {
                this.scheduleGraphUpdate();
            }
        } catch (Exception e) {

            Initializer.LOGGER.error("Failed to upload chunk sections; resetting renderer", e);
            allChanged();
        }

        this.minecraft.getProfiler().pop();
    }

    public boolean isSectionCompiled(BlockPos blockPos) {
        RenderSection renderSection = this.sectionGrid.getSectionAtBlockPos(blockPos);
        return renderSection != null && renderSection.isCompiled();
    }

    public void allChanged() {
        if (this.level != null) {

            this.level.clearTintCaches();

            this.renderRegionCache.clear();
            this.taskDispatcher.createThreads();

            this.graphNeedsUpdate = true;

            this.renderDistance = this.minecraft.options.getEffectiveRenderDistance();
            if (this.sectionGrid != null) {
                this.sectionGrid.releaseAllBuffers();
            }

            this.shadowSections.clear();
            this.lastShadowSecX = Integer.MIN_VALUE;
            bumpGeometryVersion();

            this.taskDispatcher.clearBatchQueue();
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): al cambiar de mundo se tiran los jobs de
            // cubos encolados/en vuelo (sus secciones ya no existen). (o_-)
            team.visceral.organellium.render.tamiz.MesherGpu.limpiar();
            synchronized (this.globalBlockEntities) {
                this.globalBlockEntities.clear();
            }
            if (this.sectionGraph != null) {
                this.sectionGraph.shutdown(); // [DELTA] CULLING 2.0 F2: suelta el worker. (o_-)
            }
            net.vulkanmod.render.culling.VisibilityState.reset();
            net.vulkanmod.render.culling.FrameDepth.reset();

            this.sectionGrid = new SectionGrid(this.level, this.renderDistance);
            this.sectionGraph = new SectionGraph(this.level, this.sectionGrid, this.taskDispatcher);

            this.onAllChangedCallbacks.forEach(Runnable::run);

            Entity entity = this.minecraft.getCameraEntity();
            if (entity != null) {
                this.sectionGrid.repositionCamera(entity.getX(), entity.getZ());
            }

        }
    }

    public void setLevel(@Nullable ClientLevel level) {
        this.lastCameraX = Float.MIN_VALUE;
        this.lastCameraY = Float.MIN_VALUE;
        this.lastCameraZ = Float.MIN_VALUE;

        this.lastCameraSectionX = Integer.MIN_VALUE;
        this.lastCameraSectionY = Integer.MIN_VALUE;
        this.lastCameraSectionZ = Integer.MIN_VALUE;

        this.level = level;
        ChunkStatusMap.createInstance(renderDistance);

        if (level != null)
            this.allChanged();
        else {
            // [DELTA] CULLING 2.0 F2 (2026-12-20): suelta el worker y el contrato de visibilidad. (o_-)
            if (this.sectionGraph != null) {
                this.sectionGraph.shutdown();
            }
            net.vulkanmod.render.culling.VisibilityState.reset();
            net.vulkanmod.render.culling.FrameDepth.reset();
            // [DELTA] VITRINA CACHE (2026-12-19): al salir del mundo se sueltan los VertexBuffer
            // persistentes del cache de cofres. (o_-)
            team.visceral.organellium.render.be.VitrinaAlmacen.limpiar();
            if (this.sectionGrid != null) {
                this.sectionGrid.releaseAllBuffers();
                this.sectionGrid = null;
            }

            this.shadowSections.clear();
            this.lastShadowSecX = Integer.MIN_VALUE;

            bumpGeometryVersion();

            this.taskDispatcher.stopThreads();
            this.graphNeedsUpdate = true;
        }
    }

    public void addOnAllChangedCallback(Runnable runnable) {
        this.onAllChangedCallbacks.add(runnable);
    }

    public void clearOnAllChangedCallbacks() {
        this.onAllChangedCallbacks.clear();
    }

    // [DELTA] LUMINA PERF (2026-12-21): el lote de tabla se graba entero desde
    // `renderLoteTabla` (WorldRenderer); si falla se cae al camino CPU de abajo sin dibujos a
    // medias. (o_-)
    private boolean renderLoteTabla(Renderer renderer, RenderPipeline pipeline, TerrainRenderType terrainRenderType,
                                    double camX, double camY, double camZ, long fadeNowParam, boolean fadeSplit,
                                    VulkanImage normalAtlas, boolean marcaOpaco) {
        VkCommandBuffer cb = Renderer.getCommandBuffer();
        long tableStart = net.vulkanmod.render.profiling.DrawStats.beginTable();
        final long tTabla = FasesFrame.tDet();

        final net.vulkanmod.render.chunk.ChunkAreaManager areas = this.sectionGrid.getChunkAreaManager();
        TableDraw.iniciarLote(cb, areas.size, areas.getChunkArea(0).sectionTable().slots(),
                this.sectionGrid.sections.length);

        // Fase 1: reservar huecos (sube las tablas sucias y pone contadores a cero). Sin comandos.
        for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(false); iterator.hasNext(); ) {
            ChunkArea chunkArea = iterator.next();
            DrawBuffers drawBuffers = chunkArea.drawBuffers;

            if (drawBuffers.getAreaBuffer(terrainRenderType) == null || chunkArea.sectionQueue.size() <= 0) {
                continue;
            }

            // [DELTA] LUMINA PERF (2026-12-21): el bitmap de visibilidad de esta area sale de su
            // cola visible del grafo; el kernel lo usa para no dibujar lo que la CPU ya descarto. (o_-)
            int visibles = TableDraw.marcarVisibles(chunkArea);

            if (visibles <= 0) {
                chunkArea.fadePending = false;
                continue;
            }

            // [DELTA] LUMINA PERF (2026-12-21): UN item por area: el kernel reparte el pase
            // principal y el de fade en un solo dispatch (listas contiguas y dos contadores). (o_-)
            if (TableDraw.reservar(chunkArea, terrainRenderType, fadeNowParam, visibles) < 0) {
                FasesFrame.sumaDet(FasesFrame.D_TABLA, tTabla);
                net.vulkanmod.render.profiling.DrawStats.endTable(tableStart, false);
                return false;
            }

            FasesFrame.cuentaDet(FasesFrame.C_TABLAS);
            FasesFrame.cuentaDet(FasesFrame.C_AREAS);
            chunkArea.fadePending = fadeSplit && chunkArea.tieneFade(fadeNowParam);
        }

        // Fase 2: UNA barrera host->compute, todos los dispatches y UNA barrera compute->indirect.
        if (!TableDraw.despacharLote(cb)) {
            FasesFrame.sumaDet(FasesFrame.D_TABLA, tTabla);
            net.vulkanmod.render.profiling.DrawStats.endTable(tableStart, false);
            return false;
        }

        FasesFrame.sumaDet(FasesFrame.D_TABLA, tTabla);

        if (marcaOpaco) {
            marcaTiempoGpu(FrameTimer.M_TERRENO_COMPUTE_FIN);
        }

        // [DELTA] TAMIZ T3 (2026-12-21): Fase 3 = UN draw para TODO el pase principal. El vertex
        // buffer es compartido por tipo y la camara modulo 4096 va en un solo push: se ata una vez
        // y el draw indirecto recorre la lista global que acaba de emitir el kernel. (o_-)
        if (TableDraw.loteTotalVisible() > 0) {
            final long tBind = FasesFrame.tDet();

            if (DrawBuffers.bindSharedVertex(cb, pipeline, terrainRenderType, camX, camY, camZ)) {
                renderer.uploadAndBindUBOs(pipeline);
                FasesFrame.sumaDet(FasesFrame.D_BIND, tBind);
                final long tDraw = FasesFrame.tDet();
                TableDraw.dibujar(cb);
                FasesFrame.sumaDet(FasesFrame.D_TABLA, tDraw);
            } else {
                FasesFrame.sumaDet(FasesFrame.D_BIND, tBind);
            }
        }

        if (marcaOpaco) {
            marcaTiempoGpu(FrameTimer.M_TERRENO_MAIN_FIN);
        }

        // Fase 4: pase de fade (UN draw; pipeline de fade, alfa en el byte alto).
        if (fadeSplit && TableDraw.loteHayFade()) {
            final long tFade = FasesFrame.tDet();
            RenderPipeline fadePipeline = pipelineManager.getPipeline(pipelineManager.ROLE_TERRAIN_FADE, terrainRenderType);
            renderer.bindGraphicsPipeline(fadePipeline);
            VTextureSelector.bindShaderTextures(fadePipeline);

            if (normalAtlas != null) {
                VTextureSelector.bindTexture(4, normalAtlas);
            }

            if (TableDraw.loteTotalVisible() > 0
                    && DrawBuffers.bindSharedVertex(cb, fadePipeline, terrainRenderType, camX, camY, camZ)) {
                renderer.uploadAndBindUBOs(fadePipeline);
                final long tDraw = FasesFrame.tDet();
                TableDraw.dibujarFade(cb);
                FasesFrame.sumaDet(FasesFrame.D_TABLA, tDraw);
            }

            FasesFrame.sumaDet(FasesFrame.D_FADE, tFade);
        }

        net.vulkanmod.render.profiling.DrawStats.endTable(tableStart, true);
        return true;
    }

    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): lista reutilizada con el orden de dibujo del translucido. (o_-) */
    private final ArrayList<RenderSection> translucentScratch = new ArrayList<>(1024);

    /**
     * [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): dibuja TODA la capa TRANSLUCENT con UN dispatch de
     * emision ordenada + UN `vkCmdDrawIndexedIndirect`, sin construir listas indirectas ni binds ni
     * draws por area en CPU. La lista de visibles se escribe en el MISMO orden en que la recorria
     * la CPU (areas y secciones en orden inverso de sus colas), y el kernel copia los registros de
     * la tabla a comandos en ese orden (las entradas sin geometria llevan indexCount=0). (o_-)
     */
    private boolean renderLoteTablaTranslucido(Renderer renderer, RenderPipeline pipeline,
                                               TerrainRenderType terrainRenderType, double camX,
                                               double camY, double camZ) {
        final net.vulkanmod.render.chunk.ChunkAreaManager areas = this.sectionGrid.getChunkAreaManager();

        if (areas == null || areas.size == 0) {
            return false;
        }

        VkCommandBuffer cb = Renderer.getCommandBuffer();
        TableDraw.iniciarLoteTranslucido(cb, areas.size, areas.getChunkArea(0).sectionTable().slots(),
                this.sectionGrid.sections.length);

        ArrayList<RenderSection> orden = this.translucentScratch;
        orden.clear();
        boolean ok = true;

        for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(true);
             iterator.hasNext(); ) {
            ChunkArea area = iterator.next();
            var queue = area.sectionQueue;
            int n = queue.size();
            int cuenta = 0;

            for (int i = n - 1; i >= 0; i--) {
                RenderSection s = queue.get(i);

                if (s == null || s.tableSlot() < 0) {
                    continue;
                }

                if (s.getDrawParameters(terrainRenderType).indexCount() <= 0) {
                    continue;
                }

                orden.add(s);
                cuenta++;
            }

            if (cuenta > 0 && TableDraw.reservar(area, terrainRenderType, 0L, cuenta) < 0) {
                ok = false;
                break;
            }
        }

        if (!ok) {
            return false;
        }

        if (orden.isEmpty()) {
            return true;
        }

        int visibles = TableDraw.marcarVisiblesSecciones(orden);

        if (visibles != orden.size()) {
            return false;
        }

        if (!TableDraw.despacharLote(cb)) {
            return false;
        }

        if (TableDraw.loteTotalVisible() > 0
                && DrawBuffers.bindSharedVertex(cb, pipeline, terrainRenderType, camX, camY, camZ)) {
            renderer.uploadAndBindUBOs(pipeline);
            TableDraw.dibujarOrdenado(cb);

            if (!this.loggedTranslucentLote) {
                this.loggedTranslucentLote = true;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[tamiz] translucido tabla: primer lote listo visibles={} (emision ordenada en GPU, 1 draw indirecto)",
                        TableDraw.loteTotalVisible()); // (o_-)
            }
        }

        return true; // (^-^)
    }

    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): traza one-shot del primer lote de translucido. (o_-) */
    private boolean loggedTranslucentLote;

    public void renderSectionLayer(RenderType renderType, double camX, double camY, double camZ, Matrix4f modelView, Matrix4f projection) {
        // [DELTA] (2026-11-14) EL MEDIDOR: el submit del TERRENO en el backend VULKAN. Es el camino que
        // se usa de verdad (el `DefaultChunkRenderer` es el del GL) y por eso sin esto la pieza mas
        // grande caia en `resto`. Un solo `nanoTime` por capa de RenderType; suma en el mismo bucket.
        final long tPerfil = team.visceral.organellium.render.sonda.Perfil.t();
        final long tCmdCull = net.vulkanmod.render.culling.CullProbe.t();
        TerrainRenderType terrainRenderType = TerrainRenderType.get(renderType);
        // [DELTA] LUMINA PERF (2026-12-21): split de `terreno` (detalle de `[fases]`, solo con
        // `organellium.fases.detalle`) y marcas GPU del opaco real (`M_TERRENO_INICIO/FIN`). Las
        // marcas se escriben SIEMPRE que el nivel se dibuja, como manda `FrameTimer.MARCAS`. (o_-)
        final boolean marcaOpaco = terrainRenderType == TerrainRenderType.CUTOUT_MIPPED;
        final long tDet = FasesFrame.tDet();
        if (marcaOpaco) {
            marcaTiempoGpu(FrameTimer.M_TERRENO_INICIO);
        }
        TerrainRenderState.prepareWorldTerrainState();
        renderType.setupRenderState();

        this.sortTranslucentSections(camX, camY, camZ);

        this.minecraft.getProfiler().push("filterempty");
        this.minecraft.getProfiler().popPush(() -> "render_" + renderType);

        final boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;
        final boolean indirectDraw = Initializer.CONFIG.indirectDraw && DeviceManager.supportsFastIndirectDraw();
        final long fadeNow = System.nanoTime();
        final boolean fadeSplit = !isTranslucent && RenderSection.anyFading(fadeNow)
                && !net.vulkanmod.render.sodium.SodiumShaderBridge.isActive();

        VRenderSystem.applyMVP(modelView, projection);
        VRenderSystem.setPrimitiveTopology(VertexFormat.Mode.TRIANGLES);

        Renderer renderer = Renderer.getInstance();
        RenderPipeline pipeline = pipelineManager.getPipeline(PipelineManager.ROLE_TERRAIN_MAIN, terrainRenderType);
        renderer.bindGraphicsPipeline(pipeline);

        VTextureSelector.bindShaderTextures(pipeline);
        VulkanImage normalAtlas = PbrAtlas.getBlockNormalAtlas();

        if (normalAtlas != null)
            VTextureSelector.bindTexture(4, normalAtlas);

        IndexBuffer indexBuffer = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(Renderer.getCommandBuffer(), indexBuffer);

        int currentFrame = Renderer.getCurrentFrame();
        Set<TerrainRenderType> allowedRenderTypes = Initializer.CONFIG.uniqueOpaqueLayer ? TerrainRenderType.COMPACT_RENDER_TYPES : TerrainRenderType.SEMI_COMPACT_RENDER_TYPES;

        if (allowedRenderTypes.contains(terrainRenderType)) {
            terrainRenderType.setCutoutUniform();

            // [DELTA] LUMINA PERF (2026-12-21): LOTE DE TABLA (G1-bis). Si se puede, el pase entero
            // (opaco + fade) va por el lote: UNA barrera host->compute, todos los dispatches, UNA
            // barrera compute->indirect y los draws por area. Si no se puede o falla, se cae al
            // camino de CPU de siempre con la tabla desactivada (no se repite el fallo por area). (o_-)
            boolean loteHecho = false;
            if (indirectDraw && TableDraw.puedeLote(terrainRenderType)) {
                loteHecho = renderLoteTabla(renderer, pipeline, terrainRenderType, camX, camY, camZ,
                        fadeSplit ? fadeNow : 0L, fadeSplit, normalAtlas, marcaOpaco);
            } else if (indirectDraw && terrainRenderType == TerrainRenderType.TRANSLUCENT
                    && TableDraw.TRANSLUCIDO && TableDraw.puedeLoteTranslucido()) {
                // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): un dispatch + un draw, orden conservado. (o_-)
                loteHecho = renderLoteTablaTranslucido(renderer, pipeline, terrainRenderType,
                        camX, camY, camZ);
            }

            if (!loteHecho) {
                if (marcaOpaco) {
                    marcaTiempoGpu(FrameTimer.M_TERRENO_COMPUTE_FIN);
                }
                boolean ubosBound = false;
                for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(isTranslucent); iterator.hasNext(); ) {
                    ChunkArea chunkArea = iterator.next();
                    var queue = chunkArea.sectionQueue;
                    DrawBuffers drawBuffers = chunkArea.drawBuffers;

                    if (drawBuffers.getAreaBuffer(terrainRenderType) != null && queue.size() > 0) {

                        final long tBind = FasesFrame.tDet();
                        drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, terrainRenderType, camX, camY, camZ);
                        if (!ubosBound) {
                            renderer.uploadAndBindUBOs(pipeline);
                            ubosBound = true;
                        }
                        FasesFrame.sumaDet(FasesFrame.D_BIND, tBind);
                        FasesFrame.cuentaDet(FasesFrame.C_AREAS);

                        if (indirectDraw)
                            chunkArea.fadePending = drawBuffers.buildDrawBatchesIndirect(indirectBuffers[currentFrame], queue, terrainRenderType, fadeSplit ? fadeNow : 0L, false, true, true);
                        else
                            chunkArea.fadePending = drawBuffers.buildDrawBatchesDirect(queue, terrainRenderType, fadeSplit ? fadeNow : 0L, false);
                    }
                }

                if (marcaOpaco) {
                    marcaTiempoGpu(FrameTimer.M_TERRENO_MAIN_FIN);
                }

                if (fadeSplit) {
                    final long tFade = FasesFrame.tDet();
                    RenderPipeline fadePipeline = pipelineManager.getPipeline(pipelineManager.ROLE_TERRAIN_FADE, terrainRenderType);
                    renderer.bindGraphicsPipeline(fadePipeline);
                    VTextureSelector.bindShaderTextures(fadePipeline);

                    if (normalAtlas != null)
                        VTextureSelector.bindTexture(4, normalAtlas);

                    boolean fadeUbosBound = false;

                    for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(isTranslucent); iterator.hasNext(); ) {
                        ChunkArea chunkArea = iterator.next();
                        var queue = chunkArea.sectionQueue;
                        DrawBuffers drawBuffers = chunkArea.drawBuffers;

                        if (drawBuffers.getAreaBuffer(terrainRenderType) != null && queue.size() > 0 && chunkArea.fadePending) {

                            drawBuffers.bindBuffers(Renderer.getCommandBuffer(), fadePipeline, terrainRenderType, camX, camY, camZ);
                            if (!fadeUbosBound) {
                                renderer.uploadAndBindUBOs(fadePipeline);
                                fadeUbosBound = true;
                            }

                            if (indirectDraw)
                                drawBuffers.buildDrawBatchesIndirect(indirectBuffers[currentFrame], queue, terrainRenderType, fadeNow, true, true, true);
                            else
                                drawBuffers.buildDrawBatchesDirect(queue, terrainRenderType, fadeNow, true);
                        }
                    }
                    FasesFrame.sumaDet(FasesFrame.D_FADE, tFade);
                }
            }
        }

        if (terrainRenderType == TerrainRenderType.CUTOUT || terrainRenderType == TerrainRenderType.TRIPWIRE) {
            indirectBuffers[currentFrame].submitUploads();

        }

        if (!indirectDraw) {
            VRenderSystem.setChunkOffset(0, 0, 0);
            renderer.pushConstants(pipeline);
        }

        // [DELTA] (2026-11-23) LOD BORRADO: se quita el dibujo del segundo terreno. El frame dibuja
        // SOLO los chunks reales (el "doble terreno" que se veia mal desaparece). (o_o)

        this.minecraft.getProfiler().pop();
        renderType.clearRenderState();

        VRenderSystem.applyMVP(RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix());
        // [DELTA] LUMINA PERF (2026-12-21): reparto de `terreno` por tipo de capa (detalle de `[fases]`). (o_-)
        FasesFrame.cuentaDet(FasesFrame.C_CAPAS);
        if (!allowedRenderTypes.contains(terrainRenderType)) {
            FasesFrame.sumaDet(FasesFrame.D_MUERTA, tDet);
            FasesFrame.cuentaDet(FasesFrame.C_MUERTAS);
        } else if (terrainRenderType == TerrainRenderType.TRANSLUCENT) {
            FasesFrame.sumaDet(FasesFrame.D_TRANSLUCIDA, tDet);
            FasesFrame.cuentaDet(FasesFrame.C_TRANSLUCIDAS);
        } else {
            FasesFrame.sumaDet(FasesFrame.D_OPACA, tDet);
            FasesFrame.cuentaDet(FasesFrame.C_OPACAS);
        }
        if (marcaOpaco) {
            marcaTiempoGpu(FrameTimer.M_TERRENO_FIN);
        }
        team.visceral.organellium.render.sonda.Perfil.suma(
                team.visceral.organellium.render.sonda.Perfil.TERRENO, tPerfil);
        net.vulkanmod.render.culling.CullProbe.suma(net.vulkanmod.render.culling.CullProbe.CMD, tCmdCull);
    }

    /** [DELTA] LUMINA PERF (2026-12-21): marca de tiempo GPU del frame actual (misma fuente que `FasesGpu`). (o_-) */
    private static void marcaTiempoGpu(int marca) {
        FrameTimer ft = FrameTimer.instance();
        if (ft == null) {
            return;
        }
        VkCommandBuffer cb = Renderer.getCommandBuffer();
        if (cb == null || !Renderer.isRecording()) {
            return;
        }
        ft.cmdMarca(cb, Renderer.getCurrentFrame(), marca);
    }

    public void renderMaterialTerrain(double camX, double camY, double camZ) {
        if (this.sectionGrid == null || this.sectionGrid.sections == null || this.sectionGraph == null)
            return;

        RenderPipeline pipeline = pipelineManager.getPipeline(PipelineManager.ROLE_MATERIAL, null);

        if (pipeline == null)
            return;

        Renderer renderer = Renderer.getInstance();
        VRenderSystem.setPrimitiveTopology(VertexFormat.Mode.TRIANGLES);
        IndexBuffer indexBuffer = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(Renderer.getCommandBuffer(), indexBuffer);

        try (RenderStateSnapshot snapshot = RenderStateSnapshot.capture()) {
            PipelineState.BlendInfo bi = PipelineState.blendInfo;

            VRenderSystem.depthTest = true;
            VRenderSystem.depthMask = true;
            VRenderSystem.depthFun = 515;
            VRenderSystem.cull = false;
            VRenderSystem.colorMask = PipelineState.ColorMask.getColorMask(true, true, true, true);
            bi.enabled = false;

            renderer.bindGraphicsPipeline(pipeline);
            VTextureSelector.bindShaderTextures(pipeline);

            final TerrainRenderType[] types = {
                    TerrainRenderType.CUTOUT_MIPPED, TerrainRenderType.CUTOUT, TerrainRenderType.TRANSLUCENT };

            for (TerrainRenderType terrainRenderType : types) {
                terrainRenderType.setCutoutUniform();
                final boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;

                for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(isTranslucent); iterator.hasNext(); ) {
                    ChunkArea chunkArea = iterator.next();
                    DrawBuffers drawBuffers = chunkArea.drawBuffers;
                    if (drawBuffers.getAreaBuffer(terrainRenderType) == null) {
                        continue;
                    }

                    boolean bound = false;
                    for (RenderSection section : chunkArea.sectionQueue) {
                        if (!section.hasReflective()) {
                            continue;
                        }
                        if (!bound) {
                            drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, terrainRenderType, camX, camY, camZ);
                            renderer.uploadAndBindUBOs(pipeline);
                            bound = true;
                        }
                        drawBuffers.drawSingleSection(section, terrainRenderType);
                    }
                }
            }

            VRenderSystem.setChunkOffset(0, 0, 0);
            renderer.pushConstants(pipeline);
        }
    }

    private static final double SHADOW_PRESPLIT_SLACK = 39.0;

    private final ArrayList<RenderSection> shadowSections = new ArrayList<>(1024);
    private final ArrayList<RenderSection>[] cascadeShadowSections = createCascadeShadowLists();
    private final float[] cascadeShadowRadius = new float[ShadowMap.CASCADES];
    private double shadowListCamX, shadowListCamZ;
    private int lastShadowSecX = Integer.MIN_VALUE, lastShadowSecY, lastShadowSecZ;
    private int lastShadowGeometryVersion = -1;

    @SuppressWarnings("unchecked")
    private static ArrayList<RenderSection>[] createCascadeShadowLists() {
        ArrayList<RenderSection>[] lists = new ArrayList[ShadowMap.CASCADES];

        for (int i = 0; i < lists.length; i++) {
            lists[i] = new java.util.ArrayList<>(1024);
        }

        return lists;
    }

    private void splitShadowCascade(int cascade, float radius) {
        ArrayList<RenderSection> list = this.cascadeShadowSections[cascade];
        list.clear();

        final double presplitRange = radius + SHADOW_PRESPLIT_SLACK;
        final double presplitRangeSq = presplitRange * presplitRange;

        for (RenderSection s : this.shadowSections) {
            double dx = (s.xOffset() + 8) - this.shadowListCamX;
            double dz = (s.zOffset() + 8) - this.shadowListCamZ;

            if (dx * dx + dz * dz > presplitRangeSq) continue;

            list.add(s);
        }

        this.cascadeShadowRadius[cascade] = radius;
    }

    private List<RenderSection> shadowSectionsForCascade(int cascade, float radius) {
        if (cascade < 0 || cascade >= this.cascadeShadowSections.length)
            return this.shadowSections;

        if (this.cascadeShadowRadius[cascade] != radius)
            splitShadowCascade(cascade, radius);

        return this.cascadeShadowSections[cascade];
    }

    private static int geometryVersion;

    public static void bumpGeometryVersion() {
        geometryVersion++;
    }

    public static int getGeometryVersion() {
        return geometryVersion;
    }

    // [DELTA] (2026-10-28) Cauce-V C3-lite: version del grafo (que secciones estan en la cola de
    // cada area). Se bumpea en cada SectionGraph.update; junto a geometryVersion define cuando la
    // lista de comandos indirectos de una capa opaca deja de ser valida. (o_o)
    private static int graphVersion;

    public static void bumpGraphVersion() {
        graphVersion++;
    }

    public static int getGraphVersion() {
        return graphVersion;
    }

    private final StaticQueue<RenderSection> shadowScratchQueue =
            new StaticQueue<>(4096);

    /** [DELTA] TAMIZ SOMBRAS (2026-12-25): lotes preparados por cascada y tipo (compute fuera del render pass). (o_-) */
    private final TableDraw.LoteSnap[][] shadowLotes =
            new TableDraw.LoteSnap[ShadowMap.CASCADES][TerrainRenderType.VALUES.length];
    /** [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): lote ordenado del translucido de sombras por cascada. (o_-) */
    private final TableDraw.LoteSnap[] shadowTintLotes = new TableDraw.LoteSnap[ShadowMap.CASCADES];
    private final int[] shadowTintFrame = {-1, -1, -1};
    private boolean loggedShadowTintLote;
    private boolean loggedShadowTintDraw;

    /**
     * [DELTA] TAMIZ SOMBRAS (2026-12-25): PREPARA (fuera del render pass) los lotes GPU de sombra
     * de UNA cascada: baja la lista de secciones candidatas, escribe visibles/metadata, y despacha
     * el cull compute con la MISMA tabla global de `TableDraw`. El draw se graba luego dentro del
     * render pass via `TableDraw.dibujarLote`. Si el lote no se puede preparar, el render pass cae
     * al camino CPU de siempre. (o_-)
     */
    public void prepararShadowLotes(VkCommandBuffer commandBuffer, double camX, double camY,
                                    double camZ, int cascade, float cascadeRadius) {
        if (this.sectionGrid == null || this.sectionGrid.sections == null
                || cascade < 0 || cascade >= ShadowMap.CASCADES) {
            return;
        }

        for (int t = 0; t < this.shadowLotes[cascade].length; t++) {
            this.shadowLotes[cascade][t] = null;
        }
        this.shadowTintLotes[cascade] = null;
        this.shadowTintFrame[cascade] = -1;

        if (!TableDraw.ENABLED) {
            return;
        }

        final net.vulkanmod.render.chunk.ChunkAreaManager areas = this.sectionGrid.getChunkAreaManager();

        if (areas == null || areas.size == 0) {
            return;
        }

        // La lista de sombras se refresca aqui (antes del render pass) con la misma cadencia que
        // usaba `renderShadowTerrain`; el metodo `renderShadowTerrain` la vuelve a pedir y no
        // reconstruye si no toca. (o_-)
        this.asegurarListaSombra(camX, camY, camZ);
        final java.util.List<RenderSection> cascadeSections = shadowSectionsForCascade(cascade, cascadeRadius);

        if (cascadeSections.isEmpty()) {
            return;
        }

        final TerrainRenderType[] types = {
                TerrainRenderType.SOLID, TerrainRenderType.CUTOUT_MIPPED, TerrainRenderType.CUTOUT };

        for (TerrainRenderType terrainRenderType : types) {
            if (!TableDraw.SOMBRAS) {
                break;
            }
            if (!TableDraw.puedeLote(terrainRenderType)) {
                continue;
            }

            TableDraw.iniciarLoteSombra(commandBuffer, areas.size,
                    areas.getChunkArea(0).sectionTable().slots(), this.sectionGrid.sections.length);

            int visibles = TableDraw.marcarVisiblesSecciones(cascadeSections);

            if (visibles <= 0) {
                continue;
            }

            // Una reserva por area distinta (la lista de candidatas viene ordenada por area.index):
            // sube la tabla sucia a su slice y escribe la metadata (origen relativo a camara).
            ChunkArea actual = null;
            int grupo = 0;
            boolean ok = true;

            for (int i = 0; i < cascadeSections.size(); i++) {
                RenderSection s = cascadeSections.get(i);
                ChunkArea area = s == null ? null : s.getChunkArea();

                if (area != actual) {
                    if (actual != null && grupo > 0
                            && TableDraw.reservar(actual, terrainRenderType, 0L, grupo) < 0) {
                        ok = false;
                        break;
                    }
                    actual = area;
                    grupo = 0;
                }

                if (area != null) {
                    grupo++;
                }
            }

            if (ok && actual != null && grupo > 0
                    && TableDraw.reservar(actual, terrainRenderType, 0L, grupo) < 0) {
                ok = false;
            }

            if (!ok || !TableDraw.despacharLote(commandBuffer)) {
                continue;
            }

            TableDraw.LoteSnap lote = TableDraw.capturarLote();
            this.shadowLotes[cascade][terrainRenderType.ordinal()] = lote;

            if (lote != null && !this.loggedShadowLote) {
                this.loggedShadowLote = true;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[tamiz] sombras tabla: primer lote listo cascada={} tipo={} visibles={} (compute fuera del pass, 1 draw indirecto)",
                        cascade, terrainRenderType, visibles); // (o_-)
            }
        }

        // [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): el translucido de sombras (renderShadowTint)
        // se prepara tambien aqui, fuera del render pass del tinte, con el kernel de emision
        // ordenada; el draw se graba dentro via `dibujarOrdenadoLote`. (o_-)
        this.prepararShadowTintLote(commandBuffer, camX, camY, camZ, cascade, cascadeRadius,
                cascadeSections, areas);
    }

    /**
     * [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): prepara el lote GPU del translucido de sombras de
     * UNA cascada (candidatas de `cascadeSections` dentro del radio de la cascada, con geometria
     * TRANSLUCENT). Mismo kernel ordenado que la capa translucida normal; el blend multiplicativo
     * de las sombras coloreadas conmuta, asi que el orden por area no cambia el resultado. (o_-)
     */
    private void prepararShadowTintLote(VkCommandBuffer commandBuffer, double camX, double camY,
                                        double camZ, int cascade, float cascadeRadius,
                                        java.util.List<RenderSection> cascadeSections,
                                        net.vulkanmod.render.chunk.ChunkAreaManager areas) {
        if (!TableDraw.TRANSLUCIDO || !TableDraw.puedeLoteTranslucidoSombra()) {
            return;
        }

        final TerrainRenderType type = TerrainRenderType.TRANSLUCENT;
        TableDraw.iniciarLoteTranslucido(commandBuffer, areas.size,
                areas.getChunkArea(0).sectionTable().slots(), this.sectionGrid.sections.length);

        ArrayList<RenderSection> orden = this.translucentScratch;
        orden.clear();

        final double cullRangeSq = (cascadeRadius + 16.0) * (cascadeRadius + 16.0);
        ChunkArea actual = null;
        int grupo = 0;
        boolean ok = true;

        for (int i = 0; i < cascadeSections.size(); i++) {
            RenderSection s = cascadeSections.get(i);
            ChunkArea area = s == null ? null : s.getChunkArea();
            boolean valida = false;

            if (s != null && area != null && s.tableSlot() >= 0
                    && s.getDrawParameters(type).indexCount() > 0) {
                double dx = (s.xOffset() + 8) - camX;
                double dz = (s.zOffset() + 8) - camZ;
                valida = dx * dx + dz * dz <= cullRangeSq;
            }

            if (area != actual) {
                if (actual != null && grupo > 0
                        && TableDraw.reservar(actual, type, 0L, grupo) < 0) {
                    ok = false;
                    break;
                }
                actual = area;
                grupo = 0;
            }

            if (valida) {
                orden.add(s);
                grupo++;
            }
        }

        if (ok && actual != null && grupo > 0
                && TableDraw.reservar(actual, type, 0L, grupo) < 0) {
            ok = false;
        }

        if (!ok || orden.isEmpty()) {
            return;
        }

        int visibles = TableDraw.marcarVisiblesSecciones(orden);

        if (visibles != orden.size() || !TableDraw.despacharLote(commandBuffer)) {
            return;
        }

        TableDraw.LoteSnap lote = TableDraw.capturarLote();

        if (lote != null) {
            this.shadowTintLotes[cascade] = lote;
            this.shadowTintFrame[cascade] = Renderer.getCurrentFrame();

            if (!this.loggedShadowTintLote) {
                this.loggedShadowTintLote = true;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[tamiz] sombras tinte tabla: primer lote listo cascada={} visibles={} (emision ordenada en GPU, 1 draw indirecto)",
                        cascade, visibles); // (o_-)
            }
        }
    }

    /** [DELTA] TAMIZ SOMBRAS (2026-12-25): traza one-shot del primer lote de sombra en tabla. (o_-) */
    private boolean loggedShadowLote;

    /** [DELTA] TAMIZ SOMBRAS (2026-12-25): refresca la lista de secciones de sombra si toca. (o_-) */
    private void asegurarListaSombra(double camX, double camY, double camZ) {
        int csx = (int) Math.floor(camX) >> 4;
        int csy = (int) Math.floor(camY) >> 4;
        int csz = (int) Math.floor(camZ) >> 4;

        // [DELTA] CULLING 2.0 F4 (2026-12-20): el barrido de la lista de sombras ya no se
        // rehace en CADA bump de geometryVersion (churn de T4/T10): si solo cambio la geometria,
        // se refresca como mucho cada 200 ms; si la camara cambio de seccion, inmediato. (o_-)
        boolean shadowCamMoved = csx != lastShadowSecX || csy != lastShadowSecY || csz != lastShadowSecZ;
        boolean shadowGeomChanged = this.lastShadowGeometryVersion != geometryVersion;
        long shadowNow = System.nanoTime();
        if (shadowCamMoved || (shadowGeomChanged
                && shadowNow - this.lastShadowListNanos >= 200_000_000L)) {
            this.lastShadowSecX = csx;
            this.lastShadowSecY = csy;
            this.lastShadowSecZ = csz;
            this.lastShadowGeometryVersion = geometryVersion;
            this.lastShadowListNanos = shadowNow;
            rebuildShadowSectionList(camX, camY, camZ);
            net.vulkanmod.render.culling.CullProbe.sombras(this.shadowSections.size(), 0, true);
        }
    }

    public void renderShadowTerrain(double camX, double camY, double camZ, int cascade, float cascadeRadius) {
        if (this.sectionGrid == null || this.sectionGrid.sections == null)
            return;

        final double cullRangeSq = (cascadeRadius + 16.0) * (cascadeRadius + 16.0);

        this.asegurarListaSombra(camX, camY, camZ);

        if (this.shadowSections.isEmpty())
            return;
        net.vulkanmod.render.culling.CullProbe.sombras(this.shadowSections.size(), 0, false);

        // [DELTA] CULLING 2.0 F4 (2026-12-20): frustum de ESTA cascada (capturedShadowMVP) en
        // coordenadas relativas a la camara; antes solo recortaba por radio. (o_-)
        float[] shadowPlanes = shadowCascadePlanes(cascade);

        Renderer renderer = Renderer.getInstance();
        IndexBuffer indexBuffer = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(Renderer.getCommandBuffer(), indexBuffer);

        final TerrainRenderType[] types = {
                TerrainRenderType.SOLID, TerrainRenderType.CUTOUT_MIPPED, TerrainRenderType.CUTOUT };

        final boolean indirectDraw = Initializer.CONFIG.indirectDraw && DeviceManager.supportsFastIndirectDraw();
        IndirectBuffer shadowIndirect = indirectDraw ? this.shadowIndirectBuffers[cascade][Renderer.getCurrentFrame()] : null;
        if (indirectDraw)
            shadowIndirect.reset();

        final java.util.List<RenderSection> cascadeSections = shadowSectionsForCascade(cascade, cascadeRadius);

        try (RenderStateSnapshot snapshot = RenderStateSnapshot.capture()) {
            for (TerrainRenderType terrainRenderType : types) {
                RenderType renderType = TerrainRenderType.getRenderType(terrainRenderType);
                renderType.setupRenderState();

                VRenderSystem.depthTest = true;
                VRenderSystem.depthMask = true;
                VRenderSystem.depthFun = 515;
                VRenderSystem.cull = (terrainRenderType == TerrainRenderType.SOLID);

                RenderPipeline pipeline = pipelineManager.getPipeline(PipelineManager.ROLE_SHADOW_TERRAIN, terrainRenderType);
                renderer.bindGraphicsPipeline(pipeline);
                VTextureSelector.bindShaderTextures(pipeline);
                terrainRenderType.setCutoutUniform();

                // [DELTA] TAMIZ SOMBRAS (2026-12-25): el opaco de sombras usa el lote ya preparado
                // fuera del render pass (compute de cull + tabla global) y graba UN draw indirecto;
                // si no hay lote, cae al camino CPU de debajo. (o_-)
                final TableDraw.LoteSnap loteSombra = this.shadowLotes[cascade][terrainRenderType.ordinal()];

                if (loteSombra != null
                        && DrawBuffers.bindSharedVertex(Renderer.getCommandBuffer(), pipeline,
                        terrainRenderType, camX, camY, camZ)) {
                    renderer.uploadAndBindUBOs(pipeline);
                    TableDraw.dibujarLote(Renderer.getCommandBuffer(), loteSombra);
                    renderType.clearRenderState();
                    continue;
                }

                if (indirectDraw) {
                    ChunkArea curArea = null;

                    this.shadowScratchQueue.clear();

                    for (RenderSection s : cascadeSections) {
                        double dx = (s.xOffset() + 8) - camX;
                        double dz = (s.zOffset() + 8) - camZ;

                        if (dx * dx + dz * dz > cullRangeSq) continue;
                        if (shadowPlanes != null && !net.vulkanmod.render.culling.FrustumPlanes.visible(
                                shadowPlanes,
                                (float) (s.xOffset() - camX), (float) (s.yOffset() - camY), (float) (s.zOffset() - camZ),
                                (float) (s.xOffset() + 16 - camX), (float) (s.yOffset() + 16 - camY), (float) (s.zOffset() + 16 - camZ))) {
                            continue;
                        }

                        ChunkArea area = s.getChunkArea();

                        if (area != curArea) {
                            flushShadowArea(curArea, terrainRenderType, pipeline, renderer, shadowIndirect, camX, camY, camZ);
                            this.shadowScratchQueue.clear();
                            curArea = area;
                        }

                        this.shadowScratchQueue.add(s);
                    }

                    flushShadowArea(curArea, terrainRenderType, pipeline, renderer, shadowIndirect, camX, camY, camZ);
                } else {
                    ChunkArea lastArea = null;
                    for (RenderSection s : cascadeSections) {
                        double dx = (s.xOffset() + 8) - camX;
                        double dz = (s.zOffset() + 8) - camZ;

                        if (dx * dx + dz * dz > cullRangeSq) continue;
                        if (shadowPlanes != null && !net.vulkanmod.render.culling.FrustumPlanes.visible(
                                shadowPlanes,
                                (float) (s.xOffset() - camX), (float) (s.yOffset() - camY), (float) (s.zOffset() - camZ),
                                (float) (s.xOffset() + 16 - camX), (float) (s.yOffset() + 16 - camY), (float) (s.zOffset() + 16 - camZ))) {
                            continue;
                        }

                        ChunkArea area = s.getChunkArea();
                        DrawBuffers drawBuffers = area.drawBuffers;
                        if (drawBuffers.getAreaBuffer(terrainRenderType) == null) continue;

                        if (area != lastArea) {
                            drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, terrainRenderType, camX, camY, camZ);
                            renderer.uploadAndBindUBOs(pipeline);
                            lastArea = area;
                        }

                        drawBuffers.drawSingleSection(s, terrainRenderType);
                    }
                }
                renderType.clearRenderState();
            }

            if (indirectDraw)
                shadowIndirect.submitUploads();

            VRenderSystem.setChunkOffset(0, 0, 0);
            renderer.pushConstants(pipelineManager.getPipeline(PipelineManager.ROLE_SHADOW_TERRAIN, TerrainRenderType.SOLID));
        }
    }

    public void renderShadowTint(int cascade, double camX, double camY, double camZ) {
        if (this.sectionGrid == null || this.sectionGrid.sections == null || this.shadowSections.isEmpty()) {
            return;
        }
        final float radius = net.vulkanmod.vulkan.pass.ShadowMap.cascadeRadius(cascade);
        final double cullRangeSq = (radius + 16.0) * (radius + 16.0);

        Renderer renderer = Renderer.getInstance();
        IndexBuffer indexBuffer = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(Renderer.getCommandBuffer(), indexBuffer);

        final TerrainRenderType type = TerrainRenderType.TRANSLUCENT;
        RenderType renderType = TerrainRenderType.getRenderType(type);
        renderType.setupRenderState();

        try (RenderStateSnapshot ignored = RenderStateSnapshot.capture()) {
            PipelineState.BlendInfo bi = PipelineState.blendInfo;

            VRenderSystem.depthTest = true;
            VRenderSystem.depthMask = false;
            VRenderSystem.depthFun = 515;
            VRenderSystem.cull = true;
            VRenderSystem.colorMask = PipelineState.ColorMask.getColorMask(true, true, true, true);

            bi.setMultiplyBlend();

            RenderPipeline pipeline = pipelineManager.getPipeline(PipelineManager.ROLE_SHADOW_TINT, type);
            renderer.bindGraphicsPipeline(pipeline);
            VTextureSelector.bindShaderTextures(pipeline);
            type.setCutoutUniform();

            final boolean indirectDraw = Initializer.CONFIG.indirectDraw && DeviceManager.supportsFastIndirectDraw();
            IndirectBuffer shadowIndirect = indirectDraw ? this.shadowTintIndirectBuffers[cascade][Renderer.getCurrentFrame()] : null;
            final List<RenderSection> cascadeSections = shadowSectionsForCascade(cascade, radius);

            // [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): si el lote GPU de esta cascada se preparo
            // en este mismo frame (fuera del render pass del tinte), se dibuja con UN indirecto y
            // se salta el bucle CPU por area. Si no, camino CPU de siempre. (o_-)
            final TableDraw.LoteSnap loteTinte = this.shadowTintLotes[cascade];
            final boolean usarTabla = loteTinte != null
                    && this.shadowTintFrame[cascade] == Renderer.getCurrentFrame()
                    && DrawBuffers.bindSharedVertex(Renderer.getCommandBuffer(), pipeline, type,
                    camX, camY, camZ);

            if (usarTabla) {
                renderer.uploadAndBindUBOs(pipeline);
                TableDraw.dibujarOrdenadoLote(Renderer.getCommandBuffer(), loteTinte);

                if (!this.loggedShadowTintDraw) {
                    this.loggedShadowTintDraw = true;
                    net.vulkanmod.Initializer.LOGGER.info(
                            "[tamiz] sombras tinte tabla: primer draw por tabla cascada={} comandos={}",
                            cascade, loteTinte.maxCommands); // (o_-)
                }
            } else if (indirectDraw) {
                shadowIndirect.reset();
                ChunkArea curArea = null;

                this.shadowScratchQueue.clear();

                for (RenderSection s : cascadeSections) {
                    double dx = (s.xOffset() + 8) - camX;
                    double dz = (s.zOffset() + 8) - camZ;

                    if (dx * dx + dz * dz > cullRangeSq) continue;
                    ChunkArea area = s.getChunkArea();

                    if (area != curArea) {
                        flushShadowArea(curArea, type, pipeline, renderer, shadowIndirect, camX, camY, camZ);
                        this.shadowScratchQueue.clear();
                        curArea = area;
                    }

                    this.shadowScratchQueue.add(s);
                }

                flushShadowArea(curArea, type, pipeline, renderer, shadowIndirect, camX, camY, camZ);
                shadowIndirect.submitUploads();
            } else {
                ChunkArea lastArea = null;

                for (RenderSection s : cascadeSections) {
                    double dx = (s.xOffset() + 8) - camX;
                    double dz = (s.zOffset() + 8) - camZ;

                    if (dx * dx + dz * dz > cullRangeSq) continue;

                    ChunkArea area = s.getChunkArea();
                    DrawBuffers drawBuffers = area.drawBuffers;

                    if (drawBuffers.getAreaBuffer(type) == null) continue;
                    if (area != lastArea) {
                        drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, type, camX, camY, camZ);
                        renderer.uploadAndBindUBOs(pipeline);
                        lastArea = area;
                    }

                    drawBuffers.drawSingleSection(s, type);
                }
            }

            renderType.clearRenderState();

            VRenderSystem.setChunkOffset(0, 0, 0);
            renderer.pushConstants(pipeline);
        }
    }

    private void flushShadowArea(ChunkArea area, TerrainRenderType terrainRenderType, RenderPipeline pipeline,
                                 Renderer renderer, IndirectBuffer shadowIndirect, double camX, double camY, double camZ) {
        if (area == null || this.shadowScratchQueue.size() == 0)
            return;
        DrawBuffers drawBuffers = area.drawBuffers;
        if (drawBuffers.getAreaBuffer(terrainRenderType) == null)
            return;

        drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, terrainRenderType, camX, camY, camZ);
        renderer.uploadAndBindUBOs(pipeline);
        drawBuffers.buildDrawBatchesIndirect(shadowIndirect, this.shadowScratchQueue, terrainRenderType);
    }

    private void rebuildShadowSectionList(double camX, double camY, double camZ) {
        final float range = ShadowMap.shadowRange();
        final float rangeSq = range * range;

        this.shadowSections.clear();

        for (RenderSection s : this.sectionGrid.sections) {
            if (s == null || !s.isCompiled() || s.isCompletelyEmpty()) continue;

            double dx = (s.xOffset() + 8) - camX;
            double dz = (s.zOffset() + 8) - camZ;

            if (dx * dx + dz * dz > rangeSq) continue;

            double dy = (s.yOffset() + 8) - camY;

            if (dy < -80.0 || dy > 80.0) continue;

            this.shadowSections.add(s);
        }
        this.shadowSections.sort(Comparator.comparingInt(a -> a.getChunkArea().index));

        this.shadowListCamX = camX;
        this.shadowListCamZ = camZ;
        for (int i = 0; i < this.cascadeShadowSections.length; i++) {
            splitShadowCascade(i, net.vulkanmod.vulkan.pass.ShadowMap.cascadeRadius(i));
        }
    }

    private void sortTranslucentSections(double camX, double camY, double camZ) {
        // [DELTA] (2026-10-29) G3: con el sort en GPU este camino NO corre. El sort lo hace
        // `sortTranslucentsAtFrameStart`, al principio del frame, que es el unico sitio donde se puede
        // grabar un despacho de computo. Dejar los dos encendidos seria escribir el mismo index buffer
        // desde dos sitios y que el orden dependiera de quien llegue tarde. (x_x)
        if (team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu.ENABLED) {
            return;
        }

        this.minecraft.getProfiler().push("translucent_sort");

        double d0 = camX - this.xTransparentOld;
        double d1 = camY - this.yTransparentOld;
        double d2 = camZ - this.zTransparentOld;

        if (d0 * d0 + d1 * d1 + d2 * d2 > 2.0D) {
            this.xTransparentOld = camX;
            this.yTransparentOld = camY;
            this.zTransparentOld = camZ;

            // [DELTA] (2026-10-28) DEFECTO ARREGLADO: el bucle viejo cortaba a 15 SECCIONES MIRADAS,
            // no a 15 reordenadas, y descartaba el retorno de resortTransparency. Como las NONE y
            // las STATIC (agua de un solo plano: la mayoria) no necesitan reorden pero SI consumian
            // slot, las 15 se gastaban en ellas y una DYNAMIC lejana podia no ordenarse nunca.
            // Ahora el presupuesto es de ACEPTADAS (15) con un techo de MIRADAS (64) para que el
            // coste de recorrer la cola siga acotado. (^-^)
            int accepted = 0;
            int inspected = 0;

            Iterator<RenderSection> iterator = this.sectionGraph.getSectionQueue().iterator(false);

            while (iterator.hasNext() && accepted < MAX_TRANSLUCENT_SORTS_PER_FRAME
                    && inspected < MAX_TRANSLUCENT_SORT_INSPECTIONS) {
                RenderSection section = iterator.next();
                inspected++;

                if (section.resortTransparency(this.taskDispatcher))
                    accepted++;
            }

            ChunkBuildStats.recordSort(accepted, inspected);
        }

        this.minecraft.getProfiler().pop();
    }

    /**
     * [DELTA] (2026-10-29) G3: punto de entrada del sort de translucidos en GPU, llamado desde
     * {@code Renderer} al principio del frame — FUERA del render pass principal.
     *
     * <p>La COLECCION y el DESPACHO van juntos a proposito: si se coleccionara en la capa de
     * translucidos y se despachara aqui, el trabajo seria del frame anterior y una seccion reconstruida
     * entre medias habria movido su rango de indices (se escribiria el orden de otra). Coleccionando
     * aqui, el orden es del MISMO frame y las secciones son las que se van a dibujar. (o_o)</p>
     */
    public void sortTranslucentsOnGpu(VkCommandBuffer commandBuffer) {
        if (!team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu.ENABLED) {
            return;
        }

        if (this.sectionGraph != null && this.cameraPos != null) {
            final double camX = this.cameraPos.x;
            final double camY = this.cameraPos.y;
            final double camZ = this.cameraPos.z;

            final double d0 = camX - this.xTransparentOld;
            final double d1 = camY - this.yTransparentOld;
            final double d2 = camZ - this.zTransparentOld;

            final boolean cameraMoved = d0 * d0 + d1 * d1 + d2 * d2 > 2.0D;

            // [DELTA] (2026-10-29) REINTENTO: si la pasada anterior no acepto NADA, la marca de camara
            // NO se consume y se vuelve a mirar cada 10 frames. Motivo medido en el gate: las secciones
            // DYNAMIC se construyen DESPUES de la primera pasada (el mundo sigue cargando), y con la
            // marca ya gastada no habia quien las ordenara: el analizador decia dynamic=1..3 y el sort
            // veia 0. De paso cierra el hueco de correctitud de la CPU: una seccion DYNAMIC construida
            // con la camara quieta se quedaba con el orden del mallado hasta el siguiente movimiento.
            // El reintento es cada 10 frames (no cada frame) para no recorrer la cola entera en todos
            // los frames de carga. (x_x)
            this.sortTicks++;

            if (!cameraMoved && !(this.translucentSortPending && this.sortTicks % 10 == 0)) {
                team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu.flush(commandBuffer);

                return;
            }

            int accepted = 0;
            int inspected = 0;

            Iterator<RenderSection> iterator = this.sectionGraph.getSectionQueue().iterator(false);

            while (iterator.hasNext() && accepted < MAX_TRANSLUCENT_SORTS_GPU
                    && inspected < MAX_TRANSLUCENT_INSPECTIONS_GPU) {
                RenderSection section = iterator.next();
                inspected++;

                // [DELTA] (2026-10-29) GPU primero, CPU si no puede (seccion con mas quads que el
                // limite del kernel, primer indice impar o formato raro). Las dos ramas escriben el
                // MISMO index buffer: aceptar en GPU cancela el trabajo de CPU pendiente para que
                // no haya carrera por el mismo buffer. (x_x)
                if (team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu
                        .submit(section, camX, camY, camZ)) {
                    section.cancelPendingSort();
                    accepted++;
                } else if (section.resortTransparency(this.taskDispatcher)) {
                    accepted++;
                }
            }

            if (accepted > 0) {
                this.xTransparentOld = camX;
                this.yTransparentOld = camY;
                this.zTransparentOld = camZ;
                this.translucentSortPending = false;
            } else if (inspected > 0) {
                this.translucentSortPending = true;
            }

            team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu.notePass(inspected, accepted);
            ChunkBuildStats.recordSort(accepted, inspected);
        }

        team.visceral.organellium.render.chunk.sorting.TranslucentSortGpu.flush(commandBuffer);
    }

    /**
     * Variante estatica segura para {@code Renderer}: antes del primer nivel no hay instancia y
     * llamarla a pelo seria un NPE en el arranque del cliente. (x_x)
     */
    public static void sortTranslucentsAtFrameStart(VkCommandBuffer commandBuffer) {
        final WorldRenderer instance = INSTANCE;

        if (instance != null) {
            instance.sortTranslucentsOnGpu(commandBuffer);
        }
    }

    public void renderBlockEntities(PoseStack poseStack, double camX, double camY, double camZ,
                                    Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress, float gameTime) {
        MultiBufferSource bufferSource = this.renderBuffers.bufferSource();
        // [DELTA] CULLING 2.0 F4 (2026-12-20): frustum VIVO del frame, no el congelado del ultimo
        // update del grafo (B2). (o_-)
        VFrustum frustum = net.vulkanmod.render.culling.VisibilityState.liveFrustum();
        if (frustum == null) {
            frustum = this.sectionGraph.getFrustum();
        }
        // [DELTA] VITRINA (2026-12-19): la politica de culling de BE (distancia propia, caja real
        // del renderer y sin duplicar los globales). Ver `team.visceral.organellium.render.be.Vitrina`. (o_-)
        // [DELTA] CULLING 2.0 F4 (2026-12-20): tope derivado de la vista (suelo 96, techo 512). (o_-)
        final double distanciaSq = team.visceral.organellium.render.be.Vitrina.distanciaCuadrada();
        final boolean cajaFina = team.visceral.organellium.render.be.Vitrina.cajaFina();
        final boolean saltarGlobales = team.visceral.organellium.render.be.Vitrina.saltarGlobales();
        final net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher beDispatcher =
                this.minecraft.getBlockEntityRenderDispatcher();
        // [DELTA] VITRINA CACHE (2026-12-19): los cofres cerrados se dibujan desde su malla
        // persistente (una por seccion); el resto de BE sigue el camino vivo de siempre. (o_-)
        team.visceral.organellium.render.be.VitrinaAlmacen.iniciarFrame(this.level, camX, camY, camZ,
                beDispatcher);
        final boolean cullingActivo = Initializer.CONFIG.blockEntityCulling;

        for (RenderSection renderSection : this.sectionGraph.getBlockEntitiesSections()) {
            List<BlockEntity> list = renderSection.getCompiledSection().getBlockEntities();

            if (!list.isEmpty()) {
                team.visceral.organellium.render.be.VitrinaAlmacen.CacheSeccion cacheVitrina =
                        team.visceral.organellium.render.be.VitrinaAlmacen.preparar(
                                renderSection, list, this.level, beDispatcher, destructionProgress);
                boolean cacheVisible = false;
                for (BlockEntity blockEntity : list) {
                    if (cacheVitrina != null) {
                        team.visceral.organellium.render.be.VitrinaAlmacen.Entrada entradaVitrina =
                                cacheVitrina.entrada(blockEntity);
                        if (entradaVitrina != null) {
                            // [DELTA] VITRINA CACHE (2026-12-19): cofre cerrado cacheado; solo se
                            // evalua visibilidad (y shouldRender del renderer real) y no se emite
                            // geometria en CPU. (o_-)
                            if (cacheVitrina.visible(entradaVitrina, cullingActivo, frustum, cajaFina)) {
                                cacheVisible = true;
                            }
                            continue;
                        }
                    }
                    BlockPos blockPos = blockEntity.getBlockPos();
                    if (Initializer.CONFIG.blockEntityCulling) {
                        // [DELTA] VITRINA (2026-12-19): los BE de render off-screen (baliza, portal
                        // del End...) los dibuja el bucle global de vanilla; aqui se saltan para no
                        // pintarlos DOS veces. (o_-)
                        net.minecraft.client.renderer.blockentity.BlockEntityRenderer<BlockEntity> rendererBe = null;
                        if (saltarGlobales || cajaFina) {
                            rendererBe = beDispatcher.getRenderer(blockEntity);
                        }
                        if (saltarGlobales && (rendererBe == null || rendererBe.shouldRenderOffScreen(blockEntity))) {
                            continue;
                        }

                        double dx = (double) blockPos.getX() + 0.5 - camX;
                        double dy = (double) blockPos.getY() + 0.5 - camY;
                        double dz = (double) blockPos.getZ() + 0.5 - camZ;

                        // [DELTA] VITRINA (2026-12-19): el tope sale de la perilla (default 96 =
                        // 9216, el mismo de antes). (o_-)
                        if (dx * dx + dy * dy + dz * dz > distanciaSq) {
                            net.vulkanmod.render.culling.CullProbe.blockEntity(false, true, false);
                            continue;
                        }
                        // [DELTA] CULLING 2.0 F4 (2026-12-20): Hi-Z del frame como veto adicional
                        // (solo fresco; desconocido = visible). (o_-)
                        if (net.vulkanmod.render.culling.CullFlags.BE
                                && net.vulkanmod.render.culling.VisibilityState.hizFresh(1)
                                && net.vulkanmod.render.culling.DepthOcclusion.hidden(
                                        blockPos.getX() - 1.0, blockPos.getY() - 1.0, blockPos.getZ() - 1.0,
                                        blockPos.getX() + 2.0, blockPos.getY() + 2.0, blockPos.getZ() + 2.0, 1.0)) {
                            net.vulkanmod.render.culling.CullProbe.blockEntity(false, false, true);
                            continue;
                        }

                        if (frustum != null) {
                            if (cajaFina) {
                                // [DELTA] VITRINA (2026-12-19): la caja REAL del renderer (respeta
                                // getRenderBoundingBox de cada BE y de los mods) en vez del cubo +-1.
                                // Una caja INFINITA es siempre visible (mismo contrato que Frustum). (o_-)
                                if (rendererBe == null) {
                                    continue;
                                }
                                net.minecraft.world.phys.AABB caja = rendererBe.getRenderBoundingBox(blockEntity);
                                if (!caja.isInfinite() && !frustum.isVisible(caja)) {
                                    net.vulkanmod.render.culling.CullProbe.blockEntity(true, false, false);
                                    continue;
                                }
                            } else {
                                float x1 = (float) (blockPos.getX() - 1);
                                float y1 = (float) (blockPos.getY() - 1);
                                float z1 = (float) (blockPos.getZ() - 1);
                                float x2 = (float) (blockPos.getX() + 2);
                                float y2 = (float) (blockPos.getY() + 2);
                                float z2 = (float) (blockPos.getZ() + 2);
                                if (!frustum.testFrustum(x1, y1, z1, x2, y2, z2)) {
                                    net.vulkanmod.render.culling.CullProbe.blockEntity(true, false, false);
                                    continue;
                                }
                            }
                        }
                    }

                    MultiBufferSource bufferSource1 = bufferSource;

                    poseStack.pushPose();
                    poseStack.translate((double) blockPos.getX() - camX, (double) blockPos.getY() - camY, (double) blockPos.getZ() - camZ);

                    SortedSet<BlockDestructionProgress> sortedset = destructionProgress.get(blockPos.asLong());

                    if (sortedset != null && !sortedset.isEmpty()) {
                        int j1 = sortedset.last().getProgress();

                        if (j1 >= 0) {
                            PoseStack.Pose pose = poseStack.last();

                            VertexConsumer vertexconsumer = new SheetedDecalTextureGenerator(this.renderBuffers.crumblingBufferSource().getBuffer(ModelBakery.DESTROY_TYPES.get(j1)), pose, 1.0f);

                            bufferSource1 = (renderType) -> {
                                VertexConsumer vertexConsumer2 = bufferSource.getBuffer(renderType);
                                return renderType.affectsCrumbling() ? VertexMultiConsumer.create(vertexconsumer, vertexConsumer2) : vertexConsumer2;
                            };
                        }
                    }

                    this.minecraft.getBlockEntityRenderDispatcher().render(blockEntity, gameTime, poseStack, bufferSource1);
                    poseStack.popPose();
                }
                if (cacheVisible) {
                    // [DELTA] VITRINA CACHE (2026-12-19): la seccion se anota una vez y sus lotes
                    // se dibujan agrupados por RenderType al final del bucle. (o_-)
                    team.visceral.organellium.render.be.VitrinaAlmacen.anotarVisible(renderSection,
                            cacheVitrina);
                }
            }
        }
        // [DELTA] VITRINA CACHE (2026-12-19): dibuja los lotes cacheados (cero generacion de
        // vertices; un pipeline por RenderType y una traslacion de ModelView por seccion). (o_-)
        team.visceral.organellium.render.be.VitrinaAlmacen.dibujar();
    }

    private MultiBufferSource.BufferSource shadowBufferSource;

    private MultiBufferSource.BufferSource shadowBufferSource() {
        if (this.shadowBufferSource == null) {
            this.shadowBufferSource = MultiBufferSource.immediate(
                    new ByteBufferBuilder(1536));
        }
        return this.shadowBufferSource;
    }

    public void renderShadowCasters(PoseStack poseStack, double camX, double camY, double camZ, float partialTick) {
        renderShadowEntities(poseStack, camX, camY, camZ, partialTick);
        renderShadowBlockEntities(poseStack, camX, camY, camZ, partialTick);
    }

    /** [DELTA] CULLING 2.0 F4: planos Gribb-Hartmann de la cascada de luz (relativos a camara). (o_-) */
    private static float[] shadowCascadePlanes(int cascade) {
        // [DELTA] CULLING 2.0 F6 (2026-12-20): fuente PROPIA declarada: las sombras trabajan en el
        // espacio de LUZ de SU cascada (capturedShadowMVP), no en la profundidad de camara. (o_-)
        net.vulkanmod.render.culling.FrameDepth.usar("sombras",
                net.vulkanmod.render.culling.FrameDepth.Fuente.CASCADA_SOMBRA,
                "casters y terreno de sombra usan capturedShadowMVP (depth de cascada) en espacio de luz, no la camara");
        if (!net.vulkanmod.render.culling.CullFlags.SHADOWS) {
            return null;
        }
        try {
            net.vulkanmod.vulkan.util.MappedBuffer mvp =
                    VRenderSystem.capturedShadowMVP[Math.max(0, Math.min(2, cascade))];
            float[] m = new float[16];
            for (int i = 0; i < 16; i++) {
                m[i] = mvp.getFloat(i * 4);
            }
            // [DELTA] CULLING 2.0 F4: sin matriz valida (identidad/NaN/zeros) no se recorta. (o_-)
            float suma = 0.0f;
            for (int i = 0; i < 16; i++) {
                if (Float.isNaN(m[i]) || Float.isInfinite(m[i])) {
                    return null;
                }
                suma += Math.abs(m[i]);
            }
            boolean identidad = m[0] == 1.0f && m[5] == 1.0f && m[10] == 1.0f && m[15] == 1.0f
                    && m[1] == 0.0f && m[2] == 0.0f && m[4] == 0.0f && m[8] == 0.0f
                    && m[12] == 0.0f && m[13] == 0.0f && m[14] == 0.0f;
            if (suma <= 1.0e-6f || identidad) {
                return null;
            }
            float[] planes = new float[24];
            net.vulkanmod.render.culling.FrustumPlanes.extract(m, planes);
            return planes;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void renderShadowEntities(PoseStack poseStack, double camX, double camY, double camZ, float partialTick) {
        if (this.level == null) {
            return;
        }
        EntityRenderDispatcher dispatcher = this.minecraft.getEntityRenderDispatcher();
        MultiBufferSource.BufferSource src = shadowBufferSource();
        ShadowCasterBufferSource filtered = new ShadowCasterBufferSource(src);

        final float range = ShadowMap.shadowRange();
        final float rangeSq = range * range;
        // [DELTA] CULLING 2.0 F4 (2026-12-20): las entidades solo entran a la cascada 0; se
        // filtran por SU frustum (matriz de luz) y no solo por radio de camara. (o_-)
        float[] shadowPlanes = shadowCascadePlanes(0);

        for (Entity entity : this.level.entitiesForRendering()) {
            if (entity.isInvisible() || entity.isSpectator()) {
                continue;
            }

            double ex = Mth.lerp(partialTick, entity.xOld, entity.getX());
            double ey = Mth.lerp(partialTick, entity.yOld, entity.getY());
            double ez = Mth.lerp(partialTick, entity.zOld, entity.getZ());

            double dx = ex - camX;
            double dz = ez - camZ;

            if (dx * dx + dz * dz > rangeSq)
                continue;

            double dy = ey - camY;
            if (dy < -80.0 || dy > 80.0)
                continue;

            if (shadowPlanes != null) {
                net.minecraft.world.phys.AABB caja = entity.getBoundingBox().inflate(1.0);
                if (!net.vulkanmod.render.culling.FrustumPlanes.visible(shadowPlanes,
                        (float) (caja.minX - camX), (float) (caja.minY - camY), (float) (caja.minZ - camZ),
                        (float) (caja.maxX - camX), (float) (caja.maxY - camY), (float) (caja.maxZ - camZ))) {
                    net.vulkanmod.render.culling.CullProbe.sombrasFuera();
                    continue;
                }
            }

            float yRot = Mth.lerp(partialTick, entity.yRotO, entity.getYRot());
            int packedLight = dispatcher.getPackedLightCoords(entity, partialTick);

            try {
                dispatcher.render(entity, ex - camX, ey - camY, ez - camZ, yRot, partialTick, poseStack, filtered, packedLight);
                net.vulkanmod.render.culling.CullProbe.sombras(0, 1, false);
            } catch (Throwable ignored) {}
        }
        src.endBatch();
    }

    private void renderShadowBlockEntities(PoseStack poseStack, double camX, double camY, double camZ, float partialTick) {
        MultiBufferSource.BufferSource src = shadowBufferSource();
        ShadowCasterBufferSource filtered = new ShadowCasterBufferSource(src);

        final float range = net.vulkanmod.vulkan.pass.ShadowMap.shadowRange();
        final float rangeSq = range * range;
        float[] shadowPlanes = shadowCascadePlanes(0);

        for (RenderSection renderSection : this.sectionGraph.getBlockEntitiesSections()) {
            List<BlockEntity> list = renderSection.getCompiledSection().getBlockEntities();

            if (list.isEmpty()) continue;

            for (BlockEntity blockEntity : list) {
                BlockPos blockPos = blockEntity.getBlockPos();

                double dx = (double) blockPos.getX() + 0.5 - camX;
                double dz = (double) blockPos.getZ() + 0.5 - camZ;

                if (dx * dx + dz * dz > rangeSq) continue;

                double dy = (double) blockPos.getY() + 0.5 - camY;

                if (dy < -80.0 || dy > 80.0) continue;

                if (shadowPlanes != null && !net.vulkanmod.render.culling.FrustumPlanes.visible(shadowPlanes,
                        (float) (blockPos.getX() - 1 - camX), (float) (blockPos.getY() - 1 - camY), (float) (blockPos.getZ() - 1 - camZ),
                        (float) (blockPos.getX() + 2 - camX), (float) (blockPos.getY() + 2 - camY), (float) (blockPos.getZ() + 2 - camZ))) {
                    net.vulkanmod.render.culling.CullProbe.sombrasFuera();
                    continue;
                }

                poseStack.pushPose();
                poseStack.translate((double) blockPos.getX() - camX, (double) blockPos.getY() - camY, (double) blockPos.getZ() - camZ);

                try {
                    this.minecraft.getBlockEntityRenderDispatcher().render(blockEntity, partialTick, poseStack, filtered);
                    net.vulkanmod.render.culling.CullProbe.sombras(0, 1, false);
                } catch (Throwable ignored) {}

                poseStack.popPose();
            }
        }
        src.endBatch();
    }

    private record ShadowCasterBufferSource(MultiBufferSource delegate) implements MultiBufferSource {
            private static final VertexConsumer NOOP = new NoOpVertexConsumer();

        @Override
        @NotNull
        public VertexConsumer getBuffer(RenderType renderType) {
            String full = renderType.toString();

            int lb = full.indexOf('[');
            int colon = full.indexOf(':', lb + 1);

            String type = (lb >= 0 && colon > lb) ? full.substring(lb + 1, colon) : full;

            boolean geom = type.contains("solid") || type.contains("cutout") || type.contains("translucent");
            boolean skip = type.contains("item_entity") || type.contains("eyes") || type.contains("glint")
                    || type.contains("outline") || type.contains("beacon") || type.contains("lines")
                    || type.contains("energy_swirl") || type.contains("breeze_wind") || type.contains("text")
                    || type.contains("leash") || type.contains("water_mask") || type.contains("weather");

            return (geom && !skip) ? this.delegate.getBuffer(renderType) : NOOP;
        }
    }

    private static final class NoOpVertexConsumer implements VertexConsumer {
        @Override @NotNull public VertexConsumer addVertex  (float x, float y, float z)     { return this; }
        @Override @NotNull public VertexConsumer setColor   (int r, int g, int b, int a)    { return this; }
        @Override @NotNull public VertexConsumer setUv      (float u, float v)              { return this; }
        @Override @NotNull public VertexConsumer setUv1     (int u, int v)                  { return this; }
        @Override @NotNull public VertexConsumer setUv2     (int u, int v)                  { return this; }
        @Override @NotNull public VertexConsumer setNormal  (float x, float y, float z)     { return this; }
    }

    public void scheduleGraphUpdate() {
        this.graphNeedsUpdate = true;
    }

    public boolean graphNeedsUpdate() {
        return this.graphNeedsUpdate;
    }

    public int getVisibleSectionsCount() {
        return this.sectionGraph.getSectionQueue().size();
    }

    public void setSectionDirty(int x, int y, int z, boolean flag) {
        // [DELTA] (2026-10-29) Paso 6 (H3): el flag de vanilla NO significa "lo toco el jugador",
        // significa "importante" (carga de luz, bloques cerca). El cambio de BLOQUES llega por
        // setBlocksDirty/setBlockDirty, que van con flag=false; por eso hay un ambito propio. (o_o)
        this.sectionGrid.setDirty(x, y, z, flag || this.blockChangeScope);

        this.renderRegionCache.remove(x, z);
    }

    // [DELTA] (2026-10-29) Paso 6: ambito de "esto es un cambio de bloques". Todo ocurre en el hilo
    // de render dentro de la misma llamada, asi que un campo basta y no hace falta ThreadLocal. (o_o)
    public void beginBlockChange() {
        this.blockChangeScope = true;
    }

    public void endBlockChange() {
        this.blockChangeScope = false;
    }

    public SectionGrid getSectionGrid() {
        return this.sectionGrid;
    }

    public ChunkAreaManager getChunkAreaManager() {
        return this.sectionGrid.chunkAreaManager;
    }

    public TaskDispatcher getTaskDispatcher() {
        return taskDispatcher;
    }

    public int getLastFrame() {
        return this.sectionGraph.getLastFrame();
    }

    public int getRenderDistance() {
        return this.renderDistance;
    }

    public String getChunkStatistics() {
        return this.sectionGraph.getStatistics();
    }

    public List<String> getChunkStatisticsAsList() {
        return this.sectionGraph.getStatisticsAsList();
    }

    public void cleanUp() {
        if (indirectBuffers != null)
            Arrays.stream(indirectBuffers).forEach(Buffer::freeBuffer);

        if (shadowIndirectBuffers != null)
            for (IndirectBuffer[] perCascade : shadowIndirectBuffers)
                Arrays.stream(perCascade).forEach(Buffer::freeBuffer);

        if (shadowTintIndirectBuffers != null)
            for (IndirectBuffer[] perCascade : shadowTintIndirectBuffers)
                Arrays.stream(perCascade).forEach(Buffer::freeBuffer);
    }

}
