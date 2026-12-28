package net.vulkanmod.api;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.culling.CullFlags;
import net.vulkanmod.render.culling.CullProbe;
import net.vulkanmod.render.culling.FrameDepth;
import net.vulkanmod.render.culling.VisibilityState;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.render.DepthSnapshot;
import net.vulkanmod.render.HiZPyramid;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.AreaBuffer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.culling.DepthOcclusion;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.IndirectBuffer;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

public final class CalderaBridge {

    public static final int PASS_FLAT_OPAQUE = 0;
    public static final int PASS_TEX_OPAQUE = 1;
    public static final int PASS_FLAT_WATER = 2;
    public static final int PASS_TEX_WATER = 3;
    public static final int PASS_FLAT_OPAQUE_SOLID = 4;
    public static final int PASS_TEX_OPAQUE_SOLID = 5;

    private static final int INPUT_VERTEX_SIZE_BYTES = 16;
    private static final int INTERNAL_VERTEX_SIZE_BYTES = CustomVertexFormat.EXTERNAL_LOD.getVertexSize();

    private static final int INPUT_TEXTURED_VERTEX_SIZE_BYTES = 40;
    private static final int INTERNAL_TEXTURED_VERTEX_SIZE_BYTES = CustomVertexFormat.EXTERNAL_LOD_TEXTURED.getVertexSize();

    private static final int Y_BIAS = 2048;
    private static final int POSITION_MAX = 0xFFFF;

    private static final int ARENA_INDEX_SIZE_BYTES = 4;
    // [DELTA] (2026-10-29) L2: LA ARENA SUBE 4x. 4 MB -> 16 MB de vertices y 2 MB -> 8 MB de indices.
    //
    // POR QUE: el LOD del worldgen son **77.501 celdas** a 256 chunks y el vertice INTERNO de
    // `EXTERNAL_LOD` son 20 B (no 16), o sea 310.004 vertices en el caso mas barato posible — el
    // **148 %** de los 209.715 que cabian. Con 16 MB caben 838.860 y sobra para el productor externo
    // y para los faldones. El precio es un fijo de ~26 MB de VRAM (con la arena de agua), y la
    // alternativa era un pase instanciado NUEVO con origen en SSBO: 26 MB contra eso no es una
    // decision, es una cuenta. (o_o)
    // [DELTA] (2026-10-31) EL TAMANO DE LA ARENA DEL LOD, en MB.
    //
    // POR QUE 64 Y NO 16: MEDIDO 31-10, con 16 MB el anillo entero del LOD (17x17 columnas del
    // nivel mas grueso) costaba 1.445.000 vertices y la arena eran 838.860: SE PAGABA EL 172 %,
    // o sea que el 75 % del anillo se quedaba sin dibujar (los agujeros de la captura) y lo que si
    // cabia eran mesetas sueltas (el aspecto "buggeado"). Con 64 MB la arena paga el anillo entero
    // Y ADEMAS el detalle fino de la costura (los arboles, que son 1 bloque por voxel).
    //
    // La GPU del General tiene 6 GB (una GTX 1060), asi que 64 + 32 MB de indices no aprietan.
    // Se puede cambiar con `-Dorganellium.lod.arena.mb=N` (por defecto 64).
    // [DELTA] MERMA (2026-12-22): la arena por defecto sube a 192 MB: RD 128 con paso 2..16 pide
    // ~0.4-1.2 M de quads (cota inferior F0 + factor real), o sea hasta ~140 MB de vertices internos
    // (24 B) + indices. Sigue configurable con `-Dorganellium.lod.arena.mb=N`; se reserva solo al
    // primer upload (perezosa). El agua pasa de 1 MB a 16 MB por el mismo motivo. (o_-)
    private static final int OPAQUE_ARENA_VERTEX_BYTES =
            Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 192)) * 1024 * 1024;
    private static final int OPAQUE_ARENA_INDEX_BYTES = OPAQUE_ARENA_VERTEX_BYTES / 2;
    private static final int WATER_ARENA_VERTEX_BYTES = 16 * 1024 * 1024;
    private static final int WATER_ARENA_INDEX_BYTES = 8 * 1024 * 1024;

    private static final int ORIGIN_SLOTS = 1024;
    private static final int ORIGIN_STRIDE_BYTES = 16;
    private static final int MAX_BATCH_CELLS = ORIGIN_SLOTS - 1;
    private static final int INDIRECT_COMMAND_BYTES = 20;
    // [DELTA] MERMA (2026-12-23) item 1024: 1 MB de comandos por frame (52.000 comandos) para la
    // vista de 1024 chunks; los IndirectBuffer de todas formas crecen, esto evita el tiron inicial. (o_-)
    private static final int INDIRECT_BUFFER_BYTES = 1_048_576;

    private static final Matrix4f COMBINED_MATRIX_SCRATCH = new Matrix4f();
    private static final int LIGHTMAP_TEXTURE_SLOT = 0;
    private static final int LIGHTMAP_SOURCE_SLOT = 2;
    private static final int BLOCK_ATLAS_TEXTURE_SLOT = 3;

    private static final Int2ObjectOpenHashMap<MeshHandle> HANDLES = new Int2ObjectOpenHashMap<>();
    private static int nextHandle = 1;

    private static final LodArena[] ARENAS = new LodArena[4];

    private static final MappedBuffer CELL_ORIGINS = new MappedBuffer(ORIGIN_SLOTS * ORIGIN_STRIDE_BYTES);
    private static final MappedBuffer FOG_COLOR = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer FOG_PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final ByteBuffer BATCH_COMMANDS = MemoryUtil.memAlloc(MAX_BATCH_CELLS * INDIRECT_COMMAND_BYTES);
    private static final long BATCH_COMMANDS_PTR = MemoryUtil.memAddress0(BATCH_COMMANDS);
    private static final ByteBuffer BATCH_AABBS = MemoryUtil.memAlloc(MAX_BATCH_CELLS * LodCulling.AABB_STRIDE_BYTES);
    private static final long BATCH_AABBS_PTR = MemoryUtil.memAddress0(BATCH_AABBS);
    private static final Matrix4f CULL_MATRIX_SCRATCH = new Matrix4f();

    /**
     * [DELTA] (2026-10-31) LA CLAVE DE CADA CELDA DEL LOTE, en el MISMO orden que los comandos y
     * las cajas. El compute escribe la cobertura por INDICE de celda, asi que sin esta lista el
     * numero no se puede atar a ningun nodo del LOD (y un numero sin nombre no es una medida).
     * 0 = "esta celda no tiene clave" (el camino del LOD externo no la pasa). (o_-)
     */
    private static final long[] BATCH_KEYS = new long[MAX_BATCH_CELLS];

    /**
     * [DELTA] (2026-10-31) LA MEDIDA DEL FRAME ANTERIOR, por slot: claves y areas (dos floats por
     * celda, ancho y alto en pixeles). Se llenan al dibujar y se leen al principio del frame
     * siguiente, cuando el fence de ESE slot ya se espero (ver `coverageBeginFrame`). (o_-)
     */
    private static long[][] coverageKeys;
    private static int[] coverageKeyCount;
    private static int lastCoverageKeyFrame = -1;
    private static long[] coverageKeysPublish;
    private static float[] coverageAreas;
    private static int coverageAreasCount;

    static {
        MemoryUtil.memSet(CELL_ORIGINS.ptr, 0, ORIGIN_SLOTS * ORIGIN_STRIDE_BYTES);
        writeFogUniforms();
    }

    private static IndirectBuffer[] indirectBuffers;
    private static int lastIndirectFrame = -1;
    private static boolean arenaUploadsPending;

    private static boolean indexBoundsWarned = false;

    private static volatile float clipDistance = 0.0f;

    private static volatile float fogStartBlocks = Float.MAX_VALUE;
    private static volatile float fogEndBlocks = Float.MAX_VALUE;
    private static volatile float fadeBandStart = 0.0f;
    private static volatile float fadeBandEnd = 0.0f;
    private static volatile float fogRed = 0.0f;
    private static volatile float fogGreen = 0.0f;
    private static volatile float fogBlue = 0.0f;
    /** [DELTA] MERMA (2026-12-24): contador de fase del dither temporal (va en FogColor.w). (o_-) */
    private static int ditherFase = 0;

    private static boolean lodSessionActive;
    private static boolean pyramidReady;

    private static GraphicsPipeline batchPipeline;
    private static boolean batchIndirect;
    private static boolean batchCull;
    // [DELTA] MERMA (2026-12-23) item 5: pase COMPACTO como TAMIZ/TableDraw: la lista compacta de
    // comandos y su contador viven en VRAM y los decide la GPU; la CPU no sabe cuantas celdas se
    // dibujan (vkCmdDrawIndexedIndirectCount). (o_-)
    private static boolean batchCompact;
    // [DELTA] MERMA (2026-12-23) item 1024: 128 lotes compactos por frame; a 1024 chunks el
    // frustum tiene decenas de lotes de 1023 teselas (opaco + agua). (o_-)
    private static final int COMPACT_SLOTS = 128;
    private static IndirectBuffer[] compactSrc;
    private static IndirectBuffer[][] compactDst;
    private static IndirectBuffer[][] compactCount;
    private static int[] compactUsed;
    private static int lastCompactFrame = -1;
    private static long compactBatches;
    private static long compactCells;
    private static boolean compactLogged;
    private static int batchDrawCount;
    private static int batchBoundArena = -1;
    private static boolean batchTexturesSaved;
    private static boolean batchAtlasSaved;
    private static boolean batchWaterStateSaved;
    private static VulkanImage batchPrevSlot0;
    private static VulkanImage batchPrevSlot3;
    private static boolean batchPrevDepthTest;
    private static boolean batchPrevDepthMask;
    private static boolean batchPrevBlendEnabled;
    private static int batchPrevSrcRgb;
    private static int batchPrevDstRgb;
    private static int batchPrevSrcAlpha;
    private static int batchPrevDstAlpha;
    private static int batchPrevBlendOp;
    private static int batchPrevBlendOpRgb;
    private static int batchPrevBlendOpAlpha;
    private static double batchCamX;
    private static double batchCamY;
    private static double batchCamZ;

    private CalderaBridge() {
    }

    private record MeshHandle(int arena, int indexCount, int firstIndex, int vertexOffset,
                              float minX, float minY, float minZ, float maxX, float maxY, float maxZ,
                              int surfaceIndexCount, int surfaceNonDownIndexCount, int maxDownY) {
    }

    private static volatile boolean drawCaves = true;

    private static final class LodArena {
        final AreaBuffer vertexBuffer;
        final AreaBuffer indexBuffer;
        final int vertexSize;

        LodArena(int vertexSize, int vertexBytes, int indexBytes) {
            this.vertexSize = vertexSize;
            this.vertexBuffer = new AreaBuffer(AreaBuffer.Usage.VERTEX, vertexBytes / vertexSize, vertexSize);
            this.indexBuffer = new AreaBuffer(AreaBuffer.Usage.INDEX, indexBytes / ARENA_INDEX_SIZE_BYTES, ARENA_INDEX_SIZE_BYTES);
        }
    }

    public static MappedBuffer getCellOrigins() {
        return CELL_ORIGINS;
    }

    public static MappedBuffer getFogColor() {
        return FOG_COLOR;
    }

    public static MappedBuffer getFogParams() {
        return FOG_PARAMS;
    }


    private static final int OCCLUSION_REFRESH_INTERVAL = 4;
    private static long occlusionFrameCounter;
    private static boolean occlusionRefreshFrame;

    public static boolean isOcclusionRefreshFrame() {
        return occlusionRefreshFrame;
    }

    private static boolean conservadorLogged;
    private static boolean perFrameLogged;

    private static boolean esConservador() {
        boolean shaderpack = false;
        boolean post = false;
        boolean escalada = false;
        try {
            shaderpack = net.vulkanmod.render.sodium.SodiumShaderBridge.isActive();
            post = net.vulkanmod.vulkan.pass.DefaultMainPass.postShaderActive();
            escalada = post && "radiance".equals(Initializer.CONFIG.selectedShader);
        } catch (Throwable ignored) {
            return false;
        }
        return CullFlags.conservadorPorShader(shaderpack, post, escalada);
    }

    public static void onFrameBegin(VkCommandBuffer commandBuffer) {
        DepthSnapshot.beginFrame();
        // [DELTA] (2026-10-31) LA COBERTURA DEL FRAME ANTERIOR. (o_-)
        coverageBeginFrame();
        DepthOcclusion.refresh();

        boolean conservador = esConservador();
        if (conservador && !conservadorLogged) {
            conservadorLogged = true;
            Initializer.LOGGER.info("[cull] shader=conservador motivo=shaderpack/radiance/escala");
        }
        CullProbe.contexto(conservador ? "conservador" : "gpu",
                WorldRenderer.getInstance() != null ? WorldRenderer.getInstance().getRenderDistance() : 0, 0);

        // [DELTA] CULLING 2.0 F3/F6 (2026-12-20): Hi-Z y snapshot por frame en el camino gpu.
        // Con shaderpack/radiance manda el modo conservador: no se construye ni se usa Hi-Z. (o_-)
        boolean perFrame = CullFlags.HIZ_PER_FRAME && !conservador;
        int tick = (int) (occlusionFrameCounter++);
        boolean refreshFrame = perFrame || (tick % OCCLUSION_REFRESH_INTERVAL) == 0;
        occlusionRefreshFrame = refreshFrame;

        if (commandBuffer == null) {
            pyramidReady = false;
            VisibilityState.setHizState(false, Integer.MAX_VALUE, tick);
            return;
        }
        if (WorldRenderer.getInstance() == null || Minecraft.getInstance().level == null) {
            pyramidReady = false;
            VisibilityState.setHizState(false, Integer.MAX_VALUE, tick);
            return;
        }

        boolean snapshotWanted = !conservador && (Initializer.CONFIG.lodDepthSnapshot || perFrame);
        boolean cullWanted = !conservador && lodSessionActive
                && Initializer.CONFIG.lodGpuCulling
                && Initializer.CONFIG.indirectDraw
                && DeviceManager.supportsFastIndirectDraw()
                && LodCulling.isAvailable();
        if (!snapshotWanted && !cullWanted) {
            pyramidReady = false;
            CullProbe.hizGpu(false);
            VisibilityState.setHizState(false, Integer.MAX_VALUE, tick);
            // [DELTA] CULLING 2.0 F6: tambien en modo conservador se publica el FrameDepth del
            // frame (valid=false, conservative=true) para que todos los consumidores lo sepan. (o_-)
            int frame = Renderer.getCurrentFrame();
            Vec3 cam = WorldRenderer.getCameraPos();
            FrameDepth.publish(frame, false, 0, 0, null,
                    cam != null ? cam.x : 0.0, cam != null ? cam.y : 0.0, cam != null ? cam.z : 0.0,
                    conservador, conservador ? "shaderpack/radiance/escala" : "");
            return;
        }

        if (!refreshFrame) {
            pyramidReady = cullWanted && HiZPyramid.isReady();
            return;
        }

        boolean built;
        try {
            built = HiZPyramid.build(commandBuffer);
        } catch (Throwable t) {
            built = false;
            Initializer.LOGGER.error("[Caldera] HiZ pyramid build failed", t);
        }
        pyramidReady = built && cullWanted;
        CullProbe.hizGpu(built && HiZPyramid.isReady());
        if (perFrame && built && !perFrameLogged) {
            perFrameLogged = true;
            Initializer.LOGGER.info("[cull] Hi-Z por frame listo: {}x{} mips={} (FrameDepth)",
                    HiZPyramid.getWidth(), HiZPyramid.getHeight(), HiZPyramid.getMipCount());
        }

        if (built && snapshotWanted) {
            try {
                DepthSnapshot.record(commandBuffer);
            } catch (Throwable t) {
                Initializer.LOGGER.error("[Caldera] depth snapshot record failed", t);
            }
        }

        // [DELTA] CULLING 2.0 F6: una sola fuente de profundidad/Hi-Z por frame. (o_-)
        int frame = Renderer.getCurrentFrame();
        boolean hizOk = built && HiZPyramid.isReady();
        float[] vp = DepthSnapshot.viewProj();
        double[] cam = DepthSnapshot.cameraPos();
        Vec3 camara = WorldRenderer.getCameraPos();
        FrameDepth.publish(frame, hizOk, HiZPyramid.getWidth(), HiZPyramid.getHeight(),
                vp, cam != null ? cam[0] : (camara != null ? camara.x : 0.0),
                cam != null ? cam[1] : (camara != null ? camara.y : 0.0),
                cam != null ? cam[2] : (camara != null ? camara.z : 0.0),
                conservador, conservador ? "shaderpack/radiance/escala" : "");
        VisibilityState.setHizState(hizOk || DepthSnapshot.available(),
                DepthSnapshot.available() ? DepthSnapshot.ageFrames() : Integer.MAX_VALUE, frame);
    }

    public static boolean occlusionAvailable() {
        try {
            return DepthSnapshot.available();
        } catch (Throwable t) {
            return false;
        }
    }

    public static int occlusionGridWidth() {
        try {
            return DepthSnapshot.gridWidth();
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int occlusionGridHeight() {
        try {
            return DepthSnapshot.gridHeight();
        } catch (Throwable t) {
            return 0;
        }
    }

    public static float[] occlusionDepthGrid() {
        try {
            return DepthSnapshot.depthGrid();
        } catch (Throwable t) {
            return null;
        }
    }

    public static float[] occlusionViewProj() {
        try {
            return DepthSnapshot.viewProj();
        } catch (Throwable t) {
            return null;
        }
    }

    public static double[] occlusionCameraPos() {
        try {
            return DepthSnapshot.cameraPos();
        } catch (Throwable t) {
            return null;
        }
    }

    private static LodArena arenaFor(int pass) {
        LodArena arena = ARENAS[pass];
        if (arena == null) {
            boolean textured = pass == PASS_TEX_OPAQUE || pass == PASS_TEX_WATER;
            boolean water = pass == PASS_FLAT_WATER || pass == PASS_TEX_WATER;
            int vertexSize = textured ? INTERNAL_TEXTURED_VERTEX_SIZE_BYTES : INTERNAL_VERTEX_SIZE_BYTES;
            int vertexBytes = water ? WATER_ARENA_VERTEX_BYTES : OPAQUE_ARENA_VERTEX_BYTES;
            int indexBytes = water ? WATER_ARENA_INDEX_BYTES : OPAQUE_ARENA_INDEX_BYTES;
            arena = new LodArena(vertexSize, vertexBytes, indexBytes);
            ARENAS[pass] = arena;
        }
        return arena;
    }

    public static boolean isReady() {
        try {
            return Renderer.getInstance() != null && Renderer.isRecording();
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setClipDistance(float blocks) {
        clipDistance = blocks > 0.0f ? blocks : 0.0f;
    }

    public static void setLodFog(float startBlocks, float endBlocks, float r, float g, float b) {
        fogStartBlocks = startBlocks;
        fogEndBlocks = endBlocks;
        fogRed = r;
        fogGreen = g;
        fogBlue = b;
    }

    public static void setDrawCaves(boolean value) {
        drawCaves = value;
    }

    public static void setLodFadeBand(float startBlocks, float endBlocks) {
        fadeBandStart = startBlocks;
        fadeBandEnd = endBlocks;
    }

    public static void setSurfaceIndexCount(int handle, int surfaceIndexCount) {
        MeshHandle mesh = HANDLES.get(handle);
        if (mesh == null) {
            return;
        }
        int clamped = Math.max(0, Math.min(surfaceIndexCount, mesh.indexCount()));
        HANDLES.put(handle, new MeshHandle(mesh.arena(), mesh.indexCount(), mesh.firstIndex(), mesh.vertexOffset(),
                mesh.minX(), mesh.minY(), mesh.minZ(), mesh.maxX(), mesh.maxY(), mesh.maxZ(), clamped,
                Math.min(mesh.surfaceNonDownIndexCount(), clamped), mesh.maxDownY()));
    }

    public static void setLodIndexRanges(int handle, int surfaceNonDownIndexCount, int maxDownY) {
        MeshHandle mesh = HANDLES.get(handle);
        if (mesh == null) {
            return;
        }
        int clamped = Math.max(0, Math.min(surfaceNonDownIndexCount, mesh.surfaceIndexCount()));
        HANDLES.put(handle, new MeshHandle(mesh.arena(), mesh.indexCount(), mesh.firstIndex(), mesh.vertexOffset(),
                mesh.minX(), mesh.minY(), mesh.minZ(), mesh.maxX(), mesh.maxY(), mesh.maxZ(),
                mesh.surfaceIndexCount(), clamped, maxDownY));
    }

    public static int uploadMesh(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices) {
        try {
            return uploadMeshInternal(vertices, vertexCount, indices, indexCount, intIndices, PASS_FLAT_OPAQUE);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] uploadMesh failed", t);
            return 0;
        }
    }

    public static void drawMesh(int handle, double cellOriginX, double cellOriginZ) {
        try {
            drawMeshInternal(handle, cellOriginX, cellOriginZ);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawMesh failed", t);
        }
    }

    public static void freeMesh(int handle) {
        try {
            MeshHandle mesh = HANDLES.remove(handle);
            if (mesh != null) {
                LodArena arena = ARENAS[mesh.arena()];
                if (arena != null) {
                    MemoryManager.getInstance().addToFreeSegment(arena.vertexBuffer, mesh.vertexOffset());
                    MemoryManager.getInstance().addToFreeSegment(arena.indexBuffer, mesh.firstIndex());
                }
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] freeMesh failed", t);
        }
    }

    public static int uploadTexturedMesh(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices) {
        try {
            return uploadTexturedMeshInternal(vertices, vertexCount, indices, indexCount, intIndices, PASS_TEX_OPAQUE);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] uploadTexturedMesh failed", t);
            return 0;
        }
    }

    public static void drawTexturedMesh(int handle, double cellOriginX, double cellOriginZ) {
        try {
            drawTexturedMeshInternal(handle, cellOriginX, cellOriginZ);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawTexturedMesh failed", t);
        }
    }

    public static int uploadTexturedWaterMesh(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices) {
        try {
            return uploadTexturedMeshInternal(vertices, vertexCount, indices, indexCount, intIndices, PASS_TEX_WATER);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] uploadTexturedWaterMesh failed", t);
            return 0;
        }
    }

    public static void drawTexturedWaterMesh(int handle, double cellOriginX, double cellOriginZ) {
        try {
            drawTexturedWaterMeshInternal(handle, cellOriginX, cellOriginZ);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawTexturedWaterMesh failed", t);
        }
    }

    public static int uploadWaterMesh(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices) {
        try {
            return uploadMeshInternal(vertices, vertexCount, indices, indexCount, intIndices, PASS_FLAT_WATER);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] uploadWaterMesh failed", t);
            return 0;
        }
    }

    public static void drawWaterMesh(int handle, double cellOriginX, double cellOriginZ) {
        try {
            drawWaterMeshInternal(handle, cellOriginX, cellOriginZ);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawWaterMesh failed", t);
        }
    }

    public static boolean beginLodDraw(int pass) {
        try {
            return beginLodDrawInternal(pass);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] beginLodDraw failed", t);
            try {
                endLodDrawInternal();
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    public static void drawLodCell(int handle, double cellOriginX, double cellOriginZ) {
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, 0L, 0.0f);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawLodCell failed", t);
        }
    }

    /**
     * [DELTA] (2026-10-31) Igual, pero declarando QUE NODO es la celda.
     *
     * <p>La clave viaja con la celda hasta el compute (que mide su area en pantalla) y vuelve al
     * CPU atada a su nodo: es lo que permite decidir el nivel del LOD con la cobertura MEDIDA en vez
     * de con una formula geometrica. Ver `coverageAreas()`. (o_-)
     */
    public static void drawLodCell(int handle, double cellOriginX, double cellOriginZ, long clave) {
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, clave, 0.0f);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawLodCell failed", t);
        }
    }

    /**
     * [DELTA] MERMA (2026-12-24) APARICION: igual que el anterior, con el alpha de aparicion de
     * la celda (0 = sin animacion, opaca; en (0,1) = fraccion visible con dither Bayer, mismo
     * patron que el fade de chunks de vanilla). Viaja en el canal w de `CellOrigins` (vector) o
     * en el w del push constant (camino directo, sin instancias). (o_-)
     */
    public static void drawLodCell(int handle, double cellOriginX, double cellOriginZ,
                                   long clave, float aparicion) {
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, clave, aparicion);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] drawLodCell failed", t);
        }
    }

    public static void endLodDraw() {
        try {
            endLodDrawInternal();
        } catch (Throwable t) {
            Initializer.LOGGER.error("[Caldera] endLodDraw failed", t);
        }
    }

    private static boolean beginLodDrawInternal(int pass) {
        if (batchPipeline != null || batchTexturesSaved || batchWaterStateSaved) {
            batchDrawCount = 0;
            endLodDrawInternal();
        }
        if (!isReady()) {
            return false;
        }

        PipelineManager pipelineManager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = switch (pass) {
            case PASS_FLAT_OPAQUE -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD);
            case PASS_TEX_OPAQUE -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD_TEXTURED);
            case PASS_FLAT_WATER -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD_WATER);
            case PASS_TEX_WATER -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD_WATER_TEXTURED);
            case PASS_FLAT_OPAQUE_SOLID -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD_SOLID);
            case PASS_TEX_OPAQUE_SOLID -> pipelineManager.getPipeline(PipelineManager.PIPELINE_EXTERNAL_LOD_TEXTURED_SOLID);
            default -> null;
        };
        if (pipeline == null) {
            return false;
        }

        boolean textured = pass == PASS_TEX_OPAQUE || pass == PASS_TEX_WATER || pass == PASS_TEX_OPAQUE_SOLID;
        boolean water = pass == PASS_FLAT_WATER || pass == PASS_TEX_WATER;

        if (arenaUploadsPending) {
            UploadManager.INSTANCE.submitUploads();
            arenaUploadsPending = false;
        }

        Vec3 liveCam = WorldRenderer.getCameraPos();
        batchCamX = liveCam != null ? liveCam.x() : 0.0;
        batchCamY = liveCam != null ? liveCam.y() : 0.0;
        batchCamZ = liveCam != null ? liveCam.z() : 0.0;

        writeSharedUniforms();

        batchPrevSlot0 = VTextureSelector.getImage(LIGHTMAP_TEXTURE_SLOT);
        batchPrevSlot3 = textured ? VTextureSelector.getImage(BLOCK_ATLAS_TEXTURE_SLOT) : null;
        batchTexturesSaved = true;
        batchAtlasSaved = textured;
        bindLightmap();

        if (textured && !bindAtlas()) {
            endLodDrawInternal();
            return false;
        }

        if (water) {
            batchPrevDepthTest = VRenderSystem.depthTest;
            batchPrevDepthMask = VRenderSystem.depthMask;
            PipelineState.BlendInfo bi = PipelineState.blendInfo;
            batchPrevBlendEnabled = bi.enabled;
            batchPrevSrcRgb = bi.srcRgbFactor;
            batchPrevDstRgb = bi.dstRgbFactor;
            batchPrevSrcAlpha = bi.srcAlphaFactor;
            batchPrevDstAlpha = bi.dstAlphaFactor;
            batchPrevBlendOp = bi.blendOp;
            batchPrevBlendOpRgb = bi.blendOpRgb;
            batchPrevBlendOpAlpha = bi.blendOpAlpha;
            batchWaterStateSaved = true;

            VRenderSystem.depthTest = true;
            VRenderSystem.depthMask = false;
            bi.enabled = true;
            bi.srcRgbFactor = VK10.VK_BLEND_FACTOR_SRC_ALPHA;
            bi.dstRgbFactor = VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            bi.srcAlphaFactor = VK10.VK_BLEND_FACTOR_ONE;
            bi.dstAlphaFactor = VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            bi.blendOp = bi.blendOpRgb = bi.blendOpAlpha = VK10.VK_BLEND_OP_ADD;
        }

        Renderer renderer = Renderer.getInstance();
        if (!renderer.bindGraphicsPipeline(pipeline)) {
            endLodDrawInternal();
            return false;
        }

        boolean indirect = Initializer.CONFIG.indirectDraw && DeviceManager.supportsFastIndirectDraw();
        if (indirect) {
            prepareIndirectFrame();
            pushOrigin(pipeline, 0.0f, (float) (-batchCamY - Y_BIAS), 0.0f);
            batchDrawCount = 0;
            batchCull = Initializer.CONFIG.lodGpuCulling && LodCulling.isAvailable();
            batchCompact = batchCull && DeviceManager.supportsDrawIndirectCount();
        } else {
            CELL_ORIGINS.buffer.limit(ORIGIN_STRIDE_BYTES);
            renderer.uploadAndBindUBOs(pipeline);
            CELL_ORIGINS.buffer.limit(ORIGIN_SLOTS * ORIGIN_STRIDE_BYTES);
            batchCull = false;
            batchCompact = false;
        }

        batchIndirect = indirect;
        batchBoundArena = -1;
        batchPipeline = pipeline;
        return true;
    }

    private static void drawLodCellInternal(int handle, double cellOriginX, double cellOriginZ,
                                            long clave, float aparicion) {
        GraphicsPipeline pipeline = batchPipeline;
        if (pipeline == null) {
            return;
        }

        MeshHandle mesh = HANDLES.get(handle);
        if (mesh == null) {
            return;
        }

        int drawIndexCount = drawCaves ? mesh.indexCount()
                : (batchCamY >= mesh.maxDownY() ? mesh.surfaceNonDownIndexCount() : mesh.surfaceIndexCount());
        if (drawIndexCount <= 0) {
            return;
        }

        LodArena arena = ARENAS[mesh.arena()];
        if (arena == null) {
            return;
        }

        if (batchIndirect) {
            if (mesh.arena() != batchBoundArena) {
                flushBatch();
                bindArena(arena);
                batchBoundArena = mesh.arena();
            } else if (batchDrawCount == MAX_BATCH_CELLS) {
                flushBatch();
            }

            int slot = batchDrawCount + 1;
            int originOffset = slot * ORIGIN_STRIDE_BYTES;
            CELL_ORIGINS.putFloat(originOffset, (float) (cellOriginX - batchCamX));
            CELL_ORIGINS.putFloat(originOffset + 4, 0.0f);
            CELL_ORIGINS.putFloat(originOffset + 8, (float) (cellOriginZ - batchCamZ));
            // [DELTA] MERMA (2026-12-24) APARICION: alpha de aparicion de la celda en w (antes 0). (o_-)
            CELL_ORIGINS.putFloat(originOffset + 12, aparicion);

            long ptr = BATCH_COMMANDS_PTR + (long) batchDrawCount * INDIRECT_COMMAND_BYTES;
            MemoryUtil.memPutInt(ptr, drawIndexCount);
            MemoryUtil.memPutInt(ptr + 4, 1);
            MemoryUtil.memPutInt(ptr + 8, mesh.firstIndex());
            MemoryUtil.memPutInt(ptr + 12, mesh.vertexOffset());
            MemoryUtil.memPutInt(ptr + 16, slot);

            // [DELTA] (2026-10-31) La clave del nodo, en el MISMO indice que el comando y la caja:
            // asi la cobertura que mida el compute se puede atar a su nodo sin ambiguedad. (o_-)
            BATCH_KEYS[batchDrawCount] = clave;

            if (batchCull) {
                long aabbPtr = BATCH_AABBS_PTR + (long) batchDrawCount * LodCulling.AABB_STRIDE_BYTES;
                float baseX = (float) (cellOriginX - batchCamX);
                float baseZ = (float) (cellOriginZ - batchCamZ);
                MemoryUtil.memPutFloat(aabbPtr, baseX + mesh.minX());
                MemoryUtil.memPutFloat(aabbPtr + 4, (float) (mesh.minY() - batchCamY));
                MemoryUtil.memPutFloat(aabbPtr + 8, baseZ + mesh.minZ());
                MemoryUtil.memPutFloat(aabbPtr + 12, 0.0f);
                MemoryUtil.memPutFloat(aabbPtr + 16, baseX + mesh.maxX());
                MemoryUtil.memPutFloat(aabbPtr + 20, (float) (mesh.maxY() - batchCamY));
                MemoryUtil.memPutFloat(aabbPtr + 24, baseZ + mesh.maxZ());
                MemoryUtil.memPutFloat(aabbPtr + 28, 0.0f);
            }

            batchDrawCount++;
            return;
        }

        if (mesh.arena() != batchBoundArena) {
            bindArena(arena);
            batchBoundArena = mesh.arena();
        }

        pushOrigin(pipeline, (float) (cellOriginX - batchCamX), (float) (-batchCamY - Y_BIAS),
                (float) (cellOriginZ - batchCamZ), aparicion);
        VK10.vkCmdDrawIndexed(Renderer.getCommandBuffer(), drawIndexCount, 1, mesh.firstIndex(), mesh.vertexOffset(), 0);
    }

    private static void pushOrigin(GraphicsPipeline pipeline, float x, float y, float z) {
        pushOrigin(pipeline, x, y, z, 0.0f);
    }

    private static void pushOrigin(GraphicsPipeline pipeline, float x, float y, float z, float w) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer pushData = stack.malloc(16);
            pushData.putFloat(0, x);
            pushData.putFloat(4, y);
            pushData.putFloat(8, z);
            // [DELTA] MERMA (2026-12-24) APARICION: w = alpha de aparicion (0 = sin animacion);
            // los shaders de MERMA lo leen como respaldo del camino directo (sin instancias). (o_-)
            pushData.putFloat(12, w);
            VK10.vkCmdPushConstants(Renderer.getCommandBuffer(), pipeline.getLayout(), VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, pushData);
        }
    }

    private static void bindArena(LodArena arena) {
        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.nvkCmdBindVertexBuffers(commandBuffer, 0, 1, stack.npointer(arena.vertexBuffer.getId()), stack.npointer(0L));
        }
        VK10.vkCmdBindIndexBuffer(commandBuffer, arena.indexBuffer.getId(), 0, VK10.VK_INDEX_TYPE_UINT32);
    }

    private static void prepareIndirectFrame() {
        int framesNum = Renderer.getFramesNum();
        if (indirectBuffers == null || indirectBuffers.length != framesNum) {
            if (indirectBuffers != null) {
                for (IndirectBuffer buffer : indirectBuffers) {
                    buffer.freeBuffer();
                }
            }
            indirectBuffers = new IndirectBuffer[framesNum];
            for (int i = 0; i < framesNum; i++) {
                indirectBuffers[i] = new IndirectBuffer(INDIRECT_BUFFER_BYTES, MemoryTypes.HOST_MEM);
            }
            lastIndirectFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();
        if (frame != lastIndirectFrame) {
            indirectBuffers[frame].reset();
            lastIndirectFrame = frame;
        }
    }

    private static void flushBatch() {
        if (batchDrawCount == 0) {
            return;
        }

        CELL_ORIGINS.buffer.limit((batchDrawCount + 1) * ORIGIN_STRIDE_BYTES);
        Renderer.getInstance().uploadAndBindUBOs(batchPipeline);
        CELL_ORIGINS.buffer.limit(ORIGIN_SLOTS * ORIGIN_STRIDE_BYTES);

        if (batchCompact && flushCompact(batchDrawCount)) {
            batchDrawCount = 0;
            return;
        }

        IndirectBuffer indirectBuffer = indirectBuffers[Renderer.getCurrentFrame()];
        BATCH_COMMANDS.position(0);
        BATCH_COMMANDS.limit(batchDrawCount * INDIRECT_COMMAND_BYTES);
        indirectBuffer.recordCopyCmd(BATCH_COMMANDS);
        BATCH_COMMANDS.clear();

        long indirectOffset = indirectBuffer.getOffset();
        if (dispatchCull(indirectBuffer, indirectOffset, batchDrawCount)) {
            pushOrigin(batchPipeline, 0.0f, (float) (-batchCamY - Y_BIAS), 0.0f);
        }

        VK10.vkCmdDrawIndexedIndirect(Renderer.getCommandBuffer(), indirectBuffer.getId(), indirectOffset, batchDrawCount, INDIRECT_COMMAND_BYTES);
        batchDrawCount = 0;
    }

    /**
     * [DELTA] MERMA (2026-12-23) item 5: EL PASE COMPACTO (mismo modelo que TAMIZ/TableDraw).
     *
     * <p>Los comandos del lote y sus cajas se suben como siempre; el kernel compartido
     * (`LodCulling.prepareCompact`: frustum + Hi-Z) descarta lo invisible y escribe la lista
     * COMPACTA y su contador en VRAM. El draw es un `vkCmdDrawIndexedIndirectCount` con el tope
     * `drawCount` en CPU: cuantas celdas se dibujan lo decide la GPU (la CPU no lo sabe). (o_-)</p>
     */
    private static boolean flushCompact(int drawCount) {
        try {
            prepareCompactFrame();
            int frame = Renderer.getCurrentFrame();
            int slot = compactUsed[frame];
            if (slot >= COMPACT_SLOTS) {
                return false;
            }
            IndirectBuffer src = compactSrc[frame];
            BATCH_COMMANDS.position(0);
            BATCH_COMMANDS.limit(drawCount * INDIRECT_COMMAND_BYTES);
            src.recordCopyCmd(BATCH_COMMANDS);
            BATCH_COMMANDS.clear();
            long srcOffset = src.getOffset();

            IndirectBuffer dst = compactDst[frame][slot];
            IndirectBuffer cnt = compactCount[frame][slot];
            compactUsed[frame] = slot + 1;

            BATCH_AABBS.position(0);
            BATCH_AABBS.limit(drawCount * LodCulling.AABB_STRIDE_BYTES);
            long aabbOffset = LodCulling.uploadAabbs(BATCH_AABBS);
            BATCH_AABBS.clear();

            FloatBuffer mvpSrc = VRenderSystem.getExternalLodMVP().buffer.asFloatBuffer();
            mvpSrc.position(0);
            CULL_MATRIX_SCRATCH.set(mvpSrc);

            int flags = pyramidReady ? LodCulling.FLAG_OCCLUSION : 0;
            int coverageBase = LodCulling.reserveCoverage(drawCount);
            boolean ok = LodCulling.prepareCompact(Renderer.getCommandBuffer(),
                    LodCulling.getAabbBuffer(), aabbOffset, src, srcOffset,
                    dst, 0L, cnt, 0L, drawCount, CULL_MATRIX_SCRATCH, flags, coverageBase);
            if (!ok) {
                if (coverageBase >= 0) {
                    LodCulling.releaseCoverage(drawCount);
                }
                return false;
            }
            if (coverageBase >= 0) {
                recordCoverageKeys(coverageBase, drawCount);
            }
            pushOrigin(batchPipeline, 0.0f, (float) (-batchCamY - Y_BIAS), 0.0f);
            org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount(Renderer.getCommandBuffer(),
                    dst.getId(), 0L, cnt.getId(), 0L, drawCount, INDIRECT_COMMAND_BYTES);
            compactBatches++;
            compactCells += drawCount;
            if (!compactLogged) {
                compactLogged = true;
                Initializer.LOGGER.info("[Caldera] LOD compact: lista y contador en VRAM, "
                        + "1 drawIndexedIndirectCount por lote (la GPU decide cuantas celdas)");
            }
            return true;
        } catch (Throwable t) {
            batchCompact = false;
            Initializer.LOGGER.error("[Caldera] LOD compact fallo; se sigue por indirect", t);
            return false;
        }
    }

    private static void prepareCompactFrame() {
        int framesNum = Math.max(1, Renderer.getFramesNum());
        if (compactSrc == null || compactSrc.length != framesNum) {
            if (compactSrc != null) {
                for (IndirectBuffer b : compactSrc) {
                    b.freeBuffer();
                }
                for (int i = 0; i < compactDst.length; i++) {
                    for (IndirectBuffer b : compactDst[i]) {
                        b.freeBuffer();
                    }
                    for (IndirectBuffer b : compactCount[i]) {
                        b.freeBuffer();
                    }
                }
            }
            compactSrc = new IndirectBuffer[framesNum];
            compactDst = new IndirectBuffer[framesNum][COMPACT_SLOTS];
            compactCount = new IndirectBuffer[framesNum][COMPACT_SLOTS];
            compactUsed = new int[framesNum];
            for (int i = 0; i < framesNum; i++) {
                compactSrc[i] = new IndirectBuffer(INDIRECT_BUFFER_BYTES, MemoryTypes.HOST_MEM);
                for (int s = 0; s < COMPACT_SLOTS; s++) {
                    compactDst[i][s] = new IndirectBuffer(
                            MAX_BATCH_CELLS * INDIRECT_COMMAND_BYTES, MemoryTypes.HOST_MEM);
                    compactCount[i][s] = new IndirectBuffer(16, MemoryTypes.HOST_MEM);
                }
            }
            lastCompactFrame = -1;
        }
        int frame = Renderer.getCurrentFrame();
        if (frame != lastCompactFrame) {
            lastCompactFrame = frame;
            compactSrc[frame].reset();
            compactUsed[frame] = 0;
        }
    }

    /** true si el pase compacto (contador en GPU) llego a usarse en este proceso. (o_-) */
    public static boolean compactLodActivo() {
        return compactBatches > 0;
    }

    private static boolean dispatchCull(IndirectBuffer indirectBuffer, long indirectOffset, int drawCount) {
        if (!batchCull) {
            return false;
        }

        // [DELTA] (2026-10-31) EL HUECO DE LA COBERTURA, ANTES DEL DESPACHO: el kernel necesita
        // saber donde escribir (`pyramid.w`). Si no cabe se manda -1 y este lote no se mide; el LOD
        // sigue dibujando igual (la medida es un extra, no un requisito). (o_-)
        int coverageBase = LodCulling.reserveCoverage(drawCount);

        try {
            BATCH_AABBS.position(0);
            BATCH_AABBS.limit(drawCount * LodCulling.AABB_STRIDE_BYTES);
            long aabbOffset = LodCulling.uploadAabbs(BATCH_AABBS);
            BATCH_AABBS.clear();

            FloatBuffer mvpSrc = VRenderSystem.getExternalLodMVP().buffer.asFloatBuffer();
            mvpSrc.position(0);
            CULL_MATRIX_SCRATCH.set(mvpSrc);

            int flags = pyramidReady ? LodCulling.FLAG_OCCLUSION : 0;
            boolean ok = LodCulling.prepare(Renderer.getCommandBuffer(), LodCulling.getAabbBuffer(), aabbOffset,
                    indirectBuffer, indirectOffset, drawCount, CULL_MATRIX_SCRATCH, flags, coverageBase);

            // [DELTA] (2026-10-31) LA RESERVA SE DESHACE SI EL DESPACHO NO CORRIO: si no, el cursor
            // se queda alto y las claves de los lotes siguientes caen en huecos que nadie escribio
            // (una medida fantasma es peor que ninguna: decide el nivel con un numero viejo). (x_x)
            if (coverageBase >= 0) {
                if (ok) {
                    recordCoverageKeys(coverageBase, drawCount);
                } else {
                    LodCulling.releaseCoverage(drawCount);
                }
            }

            return ok;
        } catch (Throwable t) {
            if (coverageBase >= 0) {
                LodCulling.releaseCoverage(drawCount);
            }
            batchCull = false;
            Initializer.LOGGER.error("[Caldera] LOD cull dispatch failed", t);
            return false;
        }
    }

    /**
     * [DELTA] (2026-10-31) APUNTA LA CLAVE DE CADA CELDA EN SU INDICE DE COBERTURA.
     *
     * <p>`base` es el indice GLOBAL del frame (el cursor de `LodCulling`), asi que la clave cae en
     * el mismo sitio que el `vec2` que escribira el compute: no hay que emparejar nada despues.
     * (o_-)</p>
     */
    private static void recordCoverageKeys(int base, int count) {
        int frame = Renderer.getCurrentFrame();
        int framesNum = Math.max(1, Renderer.getFramesNum());

        if (coverageKeys == null || coverageKeys.length != framesNum) {
            coverageKeys = new long[framesNum][];
            coverageKeyCount = new int[framesNum];
            lastCoverageKeyFrame = -1;
        }

        if (frame < 0 || frame >= coverageKeys.length) {
            return;
        }

        if (frame != lastCoverageKeyFrame) {
            lastCoverageKeyFrame = frame;
            coverageKeyCount[frame] = 0;
        }

        long[] dst = coverageKeys[frame];

        if (dst == null) {
            dst = new long[LodCulling.coverageCapacity()];
            coverageKeys[frame] = dst;
        }

        int max = Math.min(count, dst.length - base);

        for (int i = 0; i < max; i++) {
            dst[base + i] = BATCH_KEYS[i];
        }

        if (base + max > coverageKeyCount[frame]) {
            coverageKeyCount[frame] = base + max;
        }
    }

    /**
     * [DELTA] (2026-10-31) LA COBERTURA DEL FRAME ANTERIOR, LEIDA AL EMPEZAR ESTE.
     *
     * <p>Se lee aqui (y no al dibujar) porque aqui el fence de ESTE slot ya se espero: en
     * `Renderer` la espera va antes de `onFrameBegin`, igual que para `DepthSnapshot`. O sea, lo
     * que se lee es lo que la GPU escribio la ultima vez que uso este slot. (o_-)</p>
     */
    private static void coverageBeginFrame() {
        coverageAreasCount = 0;

        int frame = Renderer.getCurrentFrame();

        if (coverageKeys == null || coverageKeyCount == null
                || frame < 0 || frame >= coverageKeys.length) {
            return;
        }

        int n = coverageKeyCount[frame];

        if (n <= 0) {
            return;
        }

        float[] areas = LodCulling.readCoverage(n);

        if (areas == null || areas.length < n * 2) {
            return;
        }

        if (coverageAreas == null || coverageAreas.length < n * 2) {
            coverageAreas = new float[n * 2];
        }

        if (coverageKeysPublish == null || coverageKeysPublish.length < n) {
            coverageKeysPublish = new long[n];
        }

        System.arraycopy(areas, 0, coverageAreas, 0, n * 2);
        // [DELTA] (2026-10-31) LAS CLAVES SE COPIAN AQUI, junto a las areas: si se leyeran del
        // array por slot, el dibujo de ESTE frame las pisaria antes de que el CPU las leyera y el
        // par clave/area saldria desalineado (un nivel decidido con el area de otra celda). (x_x)
        System.arraycopy(coverageKeys[frame], 0, coverageKeysPublish, 0, n);
        coverageAreasCount = n;
    }

    /**
     * [DELTA] (2026-10-31) LA COBERTURA MEDIDA, lista para el CPU: `count` claves y, por cada una,
     * dos floats (ancho y alto de su caja proyectada, en PIXELES). 0 en las dos = "sin medida" (la
     * celda no estaba en el frustum). El array vale hasta el frame siguiente. (o_-)
     */
    public static long[] coverageKeys() {
        return coverageAreasCount > 0 ? coverageKeysPublish : null;
    }

    /** [DELTA] (2026-10-31) Ver `coverageKeys()`. (o_-) */
    public static float[] coverageAreas() {
        return coverageAreas;
    }

    /** [DELTA] (2026-10-31) Cuantas celdas traen medida este frame. (o_-) */
    public static int coverageCount() {
        return coverageAreasCount;
    }

    private static void endLodDrawInternal() {
        if (batchIndirect) {
            flushBatch();
            batchIndirect = false;
        }
        batchCull = false;
        batchCompact = false;
        batchBoundArena = -1;
        batchPipeline = null;
        if (batchWaterStateSaved) {
            batchWaterStateSaved = false;
            VRenderSystem.depthTest = batchPrevDepthTest;
            VRenderSystem.depthMask = batchPrevDepthMask;
            PipelineState.BlendInfo bi = PipelineState.blendInfo;
            bi.enabled = batchPrevBlendEnabled;
            bi.srcRgbFactor = batchPrevSrcRgb;
            bi.dstRgbFactor = batchPrevDstRgb;
            bi.srcAlphaFactor = batchPrevSrcAlpha;
            bi.dstAlphaFactor = batchPrevDstAlpha;
            bi.blendOp = batchPrevBlendOp;
            bi.blendOpRgb = batchPrevBlendOpRgb;
            bi.blendOpAlpha = batchPrevBlendOpAlpha;
        }
        if (batchTexturesSaved) {
            batchTexturesSaved = false;
            VTextureSelector.bindTexture(LIGHTMAP_TEXTURE_SLOT, batchPrevSlot0);
            if (batchAtlasSaved) {
                batchAtlasSaved = false;
                VTextureSelector.bindTexture(BLOCK_ATLAS_TEXTURE_SLOT, batchPrevSlot3);
            }
            batchPrevSlot0 = null;
            batchPrevSlot3 = null;
        }
    }

    private static int uploadMeshInternal(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices, int pass) {
        if (vertices == null || indices == null || vertexCount <= 0 || indexCount <= 0 || indexCount % 3 != 0) {
            return 0;
        }

        ByteBuffer vertexSrc = vertices.duplicate();
        vertexSrc.order(ByteOrder.LITTLE_ENDIAN);
        if (vertexSrc.remaining() < vertexCount * INPUT_VERTEX_SIZE_BYTES) {
            return 0;
        }

        int indexSize = intIndices ? 4 : 2;
        int indexBytesNeeded = indexCount * indexSize;
        ByteBuffer indexSrc = indices.duplicate();
        if (indexSrc.remaining() < indexBytesNeeded) {
            return 0;
        }

        ByteBuffer indexScan = indexSrc.duplicate();
        indexScan.order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < indexCount; i++) {
            int idx = intIndices ? indexScan.getInt() : (indexScan.getShort() & 0xFFFF);
            if (idx < 0 || idx >= vertexCount) {
                if (!indexBoundsWarned) {
                    indexBoundsWarned = true;
                    Initializer.LOGGER.error("[Caldera] uploadMesh: index {} out of bounds (vertexCount={})", idx, vertexCount);
                }
                return 0;
            }
        }

        int vertexOffset;
        int firstIndex;

        float boundMinX = Float.POSITIVE_INFINITY;
        float boundMinY = Float.POSITIVE_INFINITY;
        float boundMinZ = Float.POSITIVE_INFINITY;
        float boundMaxX = Float.NEGATIVE_INFINITY;
        float boundMaxY = Float.NEGATIVE_INFINITY;
        float boundMaxZ = Float.NEGATIVE_INFINITY;

        ByteBuffer internalVertices = MemoryUtil.memAlloc(vertexCount * INTERNAL_VERTEX_SIZE_BYTES);
        try {
            internalVertices.order(ByteOrder.LITTLE_ENDIAN);

            for (int i = 0; i < vertexCount; i++) {
                float x = vertexSrc.getFloat();
                float y = vertexSrc.getFloat();
                float z = vertexSrc.getFloat();
                int c = vertexSrc.getInt();
                boundMinX = Math.min(boundMinX, x);
                boundMinY = Math.min(boundMinY, y);
                boundMinZ = Math.min(boundMinZ, z);
                boundMaxX = Math.max(boundMaxX, x);
                boundMaxY = Math.max(boundMaxY, y);
                boundMaxZ = Math.max(boundMaxZ, z);
                int light = (c >>> 24) & 0xFF;
                byte r = (byte) ((c >> 16) & 0xFF);
                byte g = (byte) ((c >>  8) & 0xFF);
                byte b = (byte) ( c        & 0xFF);

                internalVertices.putShort((short) quantizeXZ(x));
                internalVertices.putShort((short) quantizeY(y));
                internalVertices.putShort((short) quantizeXZ(z));
                internalVertices.putShort((short) light);
                internalVertices.put(r).put(g).put(b).put((byte) 0xFF);
            }
            internalVertices.position(0);

            ByteBuffer internalIndices = MemoryUtil.memAlloc(indexCount * ARENA_INDEX_SIZE_BYTES);
            try {
                writeArenaIndices(internalIndices, indexSrc, indexCount, intIndices);
                internalIndices.position(0);

                LodArena arena = arenaFor(pass);
                vertexOffset = arena.vertexBuffer.upload(internalVertices, -1, new DrawBuffers.DrawParameters()).getOffset() / INTERNAL_VERTEX_SIZE_BYTES;
                firstIndex = arena.indexBuffer.upload(internalIndices, -1, new DrawBuffers.DrawParameters()).getOffset() / ARENA_INDEX_SIZE_BYTES;
            } finally {
                MemoryUtil.memFree(internalIndices);
            }
        } finally {
            MemoryUtil.memFree(internalVertices);
        }
        arenaUploadsPending = true;

        int handle = nextHandle++;
        if (nextHandle == 0) {
            nextHandle = 1;
        }
        HANDLES.put(handle, new MeshHandle(pass, indexCount, firstIndex, vertexOffset,
                boundMinX, boundMinY, boundMinZ, boundMaxX, boundMaxY, boundMaxZ, indexCount, indexCount, Integer.MIN_VALUE));
        lodSessionActive = true;
        return handle;
    }

    private static void writeArenaIndices(ByteBuffer dst, ByteBuffer src, int indexCount, boolean intIndices) {
        dst.order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer indices = src.duplicate();
        indices.order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < indexCount; i++) {
            dst.putInt(intIndices ? indices.getInt() : (indices.getShort() & 0xFFFF));
        }
    }

    private static void drawMeshInternal(int handle, double cellOriginX, double cellOriginZ) {
        if (!beginLodDrawInternal(PASS_FLAT_OPAQUE)) {
            return;
        }
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, 0L, 0.0f);
        } finally {
            endLodDrawInternal();
        }
    }

    private static int uploadTexturedMeshInternal(ByteBuffer vertices, int vertexCount, ByteBuffer indices, int indexCount, boolean intIndices, int pass) {
        if (vertices == null || indices == null || vertexCount <= 0 || indexCount <= 0 || indexCount % 3 != 0) {
            return 0;
        }

        ByteBuffer vertexSrc = vertices.duplicate();
        vertexSrc.order(ByteOrder.LITTLE_ENDIAN);
        if (vertexSrc.remaining() < vertexCount * INPUT_TEXTURED_VERTEX_SIZE_BYTES) {
            return 0;
        }

        int indexSize = intIndices ? 4 : 2;
        int indexBytesNeeded = indexCount * indexSize;
        ByteBuffer indexSrc = indices.duplicate();
        if (indexSrc.remaining() < indexBytesNeeded) {
            return 0;
        }

        ByteBuffer indexScan = indexSrc.duplicate();
        indexScan.order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < indexCount; i++) {
            int idx = intIndices ? indexScan.getInt() : (indexScan.getShort() & 0xFFFF);
            if (idx < 0 || idx >= vertexCount) {
                if (!indexBoundsWarned) {
                    indexBoundsWarned = true;
                    Initializer.LOGGER.error("[Caldera] uploadTexturedMesh: index {} out of bounds (vertexCount={})", idx, vertexCount);
                }
                return 0;
            }
        }

        int vertexOffset;
        int firstIndex;

        float boundMinX = Float.POSITIVE_INFINITY;
        float boundMinY = Float.POSITIVE_INFINITY;
        float boundMinZ = Float.POSITIVE_INFINITY;
        float boundMaxX = Float.NEGATIVE_INFINITY;
        float boundMaxY = Float.NEGATIVE_INFINITY;
        float boundMaxZ = Float.NEGATIVE_INFINITY;

        ByteBuffer internalVertices = MemoryUtil.memAlloc(vertexCount * INTERNAL_TEXTURED_VERTEX_SIZE_BYTES);
        try {
            internalVertices.order(ByteOrder.LITTLE_ENDIAN);

            for (int i = 0; i < vertexCount; i++) {
                float x = vertexSrc.getFloat();
                float y = vertexSrc.getFloat();
                float z = vertexSrc.getFloat();
                int c = vertexSrc.getInt();
                boundMinX = Math.min(boundMinX, x);
                boundMinY = Math.min(boundMinY, y);
                boundMinZ = Math.min(boundMinZ, z);
                boundMaxX = Math.max(boundMaxX, x);
                boundMaxY = Math.max(boundMaxY, y);
                boundMaxZ = Math.max(boundMaxZ, z);
                float u0 = vertexSrc.getFloat();
                float v0 = vertexSrc.getFloat();
                float u1 = vertexSrc.getFloat();
                float v1 = vertexSrc.getFloat();
                float tileU = vertexSrc.getFloat();
                float tileV = vertexSrc.getFloat();

                int light = (c >>> 24) & 0xFF;
                byte r = (byte) ((c >> 16) & 0xFF);
                byte g = (byte) ((c >>  8) & 0xFF);
                byte b = (byte) ( c        & 0xFF);

                internalVertices.putShort((short) quantizeXZ(x));
                internalVertices.putShort((short) quantizeY(y));
                internalVertices.putShort((short) quantizeXZ(z));
                internalVertices.putShort((short) light);
                internalVertices.put(r).put(g).put(b).put((byte) 0xFF);
                internalVertices.putShort(unorm16(u0));
                internalVertices.putShort(unorm16(v0));
                internalVertices.putShort(unorm16(u1));
                internalVertices.putShort(unorm16(v1));
                internalVertices.putShort((short) (Math.round(tileU) + Y_BIAS));
                internalVertices.putShort((short) (Math.round(tileV) + Y_BIAS));
            }
            internalVertices.position(0);

            ByteBuffer internalIndices = MemoryUtil.memAlloc(indexCount * ARENA_INDEX_SIZE_BYTES);
            try {
                writeArenaIndices(internalIndices, indexSrc, indexCount, intIndices);
                internalIndices.position(0);

                LodArena arena = arenaFor(pass);
                vertexOffset = arena.vertexBuffer.upload(internalVertices, -1, new DrawBuffers.DrawParameters()).getOffset() / INTERNAL_TEXTURED_VERTEX_SIZE_BYTES;
                firstIndex = arena.indexBuffer.upload(internalIndices, -1, new DrawBuffers.DrawParameters()).getOffset() / ARENA_INDEX_SIZE_BYTES;
            } finally {
                MemoryUtil.memFree(internalIndices);
            }
        } finally {
            MemoryUtil.memFree(internalVertices);
        }
        arenaUploadsPending = true;

        int handle = nextHandle++;
        if (nextHandle == 0) {
            nextHandle = 1;
        }
        HANDLES.put(handle, new MeshHandle(pass, indexCount, firstIndex, vertexOffset,
                boundMinX, boundMinY, boundMinZ, boundMaxX, boundMaxY, boundMaxZ, indexCount, indexCount, Integer.MIN_VALUE));
        lodSessionActive = true;
        return handle;
    }

    private static void drawTexturedMeshInternal(int handle, double cellOriginX, double cellOriginZ) {
        if (!beginLodDrawInternal(PASS_TEX_OPAQUE)) {
            return;
        }
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, 0L, 0.0f);
        } finally {
            endLodDrawInternal();
        }
    }

    private static void drawTexturedWaterMeshInternal(int handle, double cellOriginX, double cellOriginZ) {
        if (!beginLodDrawInternal(PASS_TEX_WATER)) {
            return;
        }
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, 0L, 0.0f);
        } finally {
            endLodDrawInternal();
        }
    }

    private static void drawWaterMeshInternal(int handle, double cellOriginX, double cellOriginZ) {
        if (!beginLodDrawInternal(PASS_FLAT_WATER)) {
            return;
        }
        try {
            drawLodCellInternal(handle, cellOriginX, cellOriginZ, 0L, 0.0f);
        } finally {
            endLodDrawInternal();
        }
    }

    private static short unorm16(float value) {
        float clamped = value < 0.0f ? 0.0f : (value > 1.0f ? 1.0f : value);
        return (short) Math.round(clamped * 65535.0f);
    }

    private static int quantizeXZ(float value) {
        long raw = Math.round(value);
        if (raw < 0) {
            raw = 0;
        } else if (raw > POSITION_MAX) {
            raw = POSITION_MAX;
        }
        return (int) raw;
    }

    private static int quantizeY(float value) {
        long raw = Math.round(value) + Y_BIAS;
        if (raw < 0) {
            raw = 0;
        } else if (raw > POSITION_MAX) {
            raw = POSITION_MAX;
        }
        return (int) raw;
    }

    private static void writeSharedUniforms() {
        FloatBuffer mvpSrc = VRenderSystem.getExternalLodMVP().buffer.asFloatBuffer();
        mvpSrc.position(0);
        COMBINED_MATRIX_SCRATCH.set(mvpSrc);

        FloatBuffer combinedDst = ExternalTerrainRenderBridge.getCombinedMatrix().buffer.asFloatBuffer();
        combinedDst.position(0);
        COMBINED_MATRIX_SCRATCH.get(combinedDst);

        float clip = clipDistance;
        MappedBuffer renderParams = ExternalTerrainRenderBridge.getRenderParams();
        renderParams.putFloat(0, 0.0f);
        renderParams.putFloat(4, clip > 0.0f ? clip : 0.0f);
        renderParams.putFloat(8, 0.0f);
        renderParams.putFloat(12, clip > 0.0f ? 1.0f : 0.0f);

        writeFogUniforms();
    }

    private static void writeFogUniforms() {
        MappedBuffer shaderFog = VRenderSystem.getShaderFogColor();
        FOG_COLOR.putFloat(0, shaderFog.getFloat(0));
        FOG_COLOR.putFloat(4, shaderFog.getFloat(4));
        FOG_COLOR.putFloat(8, shaderFog.getFloat(8));
        // [DELTA] MERMA (2026-12-24): fase temporal del dither en el canal w de ExternalLodFogColor
        // (ningun shader usaba ese canal): gira cada lote de dibujo con la razon aurea para que la
        // trama ordenada no quede fija a la pantalla. (o_-)
        ditherFase++;
        FOG_COLOR.putFloat(12, (float) ((ditherFase * 0.61803398875) % 1.0));

        float start = fogStartBlocks;
        float end = fogEndBlocks;
        boolean validCalderaFog = end > start && end < Float.MAX_VALUE * 0.25f;
        if (!validCalderaFog) {
            if (clipDistance > 0.0f) {
                start = clipDistance;
                end = clipDistance * 3.0f;
            } else {
                start = Float.MAX_VALUE * 0.5f;
                end = Float.MAX_VALUE;
            }
        }
        FOG_PARAMS.putFloat(0, start);
        FOG_PARAMS.putFloat(4, end);
        FOG_PARAMS.putFloat(8, fadeBandStart);
        FOG_PARAMS.putFloat(12, fadeBandEnd);
    }

    private static void bindLightmap() {
        VulkanImage lightmap = VTextureSelector.getImage(LIGHTMAP_SOURCE_SLOT);
        if (lightmap != null) {
            VTextureSelector.bindTexture(LIGHTMAP_TEXTURE_SLOT, lightmap);
        }
    }

    private static boolean bindAtlas() {
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(InventoryMenu.BLOCK_ATLAS);
        if (atlas == null) {
            return false;
        }

        GlTexture glTexture = GlTexture.getTexture(atlas.getId());
        VulkanImage atlasImage = glTexture != null ? glTexture.getVulkanImage() : null;
        if (atlasImage == null) {
            return false;
        }

        VTextureSelector.bindTexture(BLOCK_ATLAS_TEXTURE_SLOT, atlasImage);
        // [DELTA] MERMA (2026-12-23): atlas 1x1 promedio por sprite (F4). La bandera en
        // ExternalLodRenderParams.x dice al shader si puede leerlo (si no, promedio de 4 tomas). (o_-)
        boolean prom = AtlasPromedioLod.asegurar(atlas, atlasImage);
        ExternalTerrainRenderBridge.getRenderParams().putFloat(0, prom ? 1.0f : 0.0f);
        return true;
    }
}
