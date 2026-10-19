// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.gl.attribute.GlVertexAttributeBinding;
import team.visceral.organellium.render.gl.attribute.GlVertexFormat;
import team.visceral.organellium.render.gl.buffer.GlBuffer;
import team.visceral.organellium.render.gl.device.CommandList;
import team.visceral.organellium.render.gl.device.DrawCommandList;
import team.visceral.organellium.render.gl.device.MultiDrawBatch;
import team.visceral.organellium.render.gl.device.RenderDevice;
import team.visceral.organellium.render.gl.tessellation.GlIndexType;
import team.visceral.organellium.render.gl.tessellation.GlPrimitiveType;
import team.visceral.organellium.render.gl.tessellation.GlTessellation;
import team.visceral.organellium.render.gl.tessellation.TessellationBinding;
import team.visceral.organellium.render.model.quad.properties.ModelQuadFacing;
import team.visceral.organellium.render.chunk.data.SectionRenderDataStorage;
import team.visceral.organellium.render.chunk.data.SectionRenderDataUnsafe;
import team.visceral.organellium.render.chunk.lists.ChunkRenderListIterable;
import team.visceral.organellium.render.chunk.lists.ChunkRenderList;
import team.visceral.organellium.render.chunk.region.RenderRegion;
import team.visceral.organellium.render.chunk.shader.ChunkShaderBindingPoints;
import team.visceral.organellium.render.chunk.shader.ChunkShaderInterface;
import team.visceral.organellium.render.chunk.shader.ChunkShaderOptions;
import team.visceral.organellium.render.chunk.shader.SunDirectional;
import team.visceral.organellium.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.render.chunk.vertex.format.ChunkMeshAttribute;
import team.visceral.organellium.render.chunk.vertex.format.ChunkMeshFormats;
import team.visceral.organellium.render.chunk.vertex.format.ChunkVertexType;
import team.visceral.organellium.render.indirect.GlobalChunkGeometryBuffer;
import team.visceral.organellium.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.render.viewport.CameraTransform;
import team.visceral.organellium.common.util.BitwiseMath;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.util.Iterator;

public class DefaultChunkRenderer extends ShaderChunkRenderer {
    private static final long DEBUG_LOG_INTERVAL_MS = 8000L;
    private static final int MAX_INDIRECT_COMMANDS_PER_DRAW = 2048;

    // Q-1: buffers del termino direccional del sol (hilo de render; un solo caller).
    private static final Vector3f ORG_SUN_DIR_TMP = new Vector3f();
    private static final float[] ORG_SUN_DIR = new float[3];
    private static final float[] ORG_SUN_COLOR = new float[3];
    private static final float[] ORG_MOON_COLOR = new float[3];

    private final MultiDrawBatch batch;

    private final SharedQuadIndexBuffer sharedIndexBuffer;

    private final GlVertexAttributeBinding[] vertexAttributeBindings;

    private final @Nullable GlobalChunkGeometryBuffer globalGeometryBuffer;

    private GlTessellation globalTessellation;
    private GlTessellation globalIndexedTessellation;

    private boolean isIndexedPass;

    // Throttled debug statistics for indirect draw
    private long lastDebugLogTime = System.currentTimeMillis();
    private int debugFrameCounter;
    private int debugTotalVisibleRegions;
    private int debugTotalCommands;
    private int debugTotalPasses;

    public DefaultChunkRenderer(RenderDevice device, ChunkVertexType vertexType) {
        this(device, vertexType, null);
    }

    public DefaultChunkRenderer(RenderDevice device, ChunkVertexType vertexType, @Nullable GlobalChunkGeometryBuffer globalGeometryBuffer) {
        super(device, vertexType);

        this.batch = new MultiDrawBatch((ModelQuadFacing.COUNT * RenderRegion.REGION_SIZE) + 1);
        this.sharedIndexBuffer = new SharedQuadIndexBuffer(device.createCommandList(), SharedQuadIndexBuffer.IndexType.INTEGER);

        this.vertexAttributeBindings = getBindingsForType();

        this.globalGeometryBuffer = globalGeometryBuffer;

        if (this.globalGeometryBuffer != null) {
            this.globalGeometryBuffer.addResizeListener(this::invalidateGlobalTessellations);
        }
    }

    private void invalidateGlobalTessellations() {
        if (this.globalTessellation == null && this.globalIndexedTessellation == null) {
            return;
        }

        try (CommandList commandList = this.device.createCommandList()) {
            if (this.globalTessellation != null) {
                this.globalTessellation.delete(commandList);
                this.globalTessellation = null;
            }

            if (this.globalIndexedTessellation != null) {
                this.globalIndexedTessellation.delete(commandList);
                this.globalIndexedTessellation = null;
            }
        }

        if (IndirectDrawConfig.debug()) {
            Organellium.logger().info("Global chunk geometry buffer resized; invalidated global tessellations");
        }
    }

    private void recordDebugStats(int visibleRegions, int commandCount) {
        this.debugFrameCounter++;
        this.debugTotalVisibleRegions += visibleRegions;
        this.debugTotalCommands += commandCount;
        this.debugTotalPasses++;

        long now = System.currentTimeMillis();
        if (now - this.lastDebugLogTime >= DEBUG_LOG_INTERVAL_MS) {
            printDebugSummary();
            this.lastDebugLogTime = now;
            this.debugFrameCounter = 0;
            this.debugTotalVisibleRegions = 0;
            this.debugTotalCommands = 0;
            this.debugTotalPasses = 0;
        }
    }

    private void printDebugSummary() {
        if (this.debugFrameCounter == 0) {
            return;
        }

        float avgRegions = (float) this.debugTotalVisibleRegions / this.debugFrameCounter;
        float avgCommands = (float) this.debugTotalCommands / this.debugFrameCounter;

        Organellium.logger().info(
                "Indirect draw summary: {} frames, {} passes, ~{} regions/frame, ~{} commands/frame",
                this.debugFrameCounter, this.debugTotalPasses,
                String.format("%.1f", avgRegions), String.format("%.1f", avgCommands));
    }

    /**
     * Q-1: sube u_SunDirView/u_SunColor/u_SunStrength por frame. La direccion va
     * en ESPACIO DE VISTA (la normal de cara se deriva en vista con dFdx/dFdy y
     * se orienta a camara = independiente del winding). Con el flag OFF el define
     * no existe -> uniformes no-op (cero costo). Sin nivel (menu) o en
     * dimensiones con techo/sin cielo la fuerza es 0 = termino inerte (look
     * identico a vanilla).
     */
    private void setupSunUniforms(ChunkShaderInterface shader, Matrix4fc modelView) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            shader.setSunData(0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f, 0.0f);
            return;
        }
        float angle = SunDirectional.angleRad(level.getDayTime());
        float strength = level.dimensionType().hasSkyLight() && !level.dimensionType().hasCeiling()
                ? SunDirectional.strength(angle)
                : 0.0f;
        // Q-1b: termino lunar (mismas condiciones de dimension; la direccion es
        // -sol por identidad geometrica y vive en el shader).
        float moonStrength = strength > 0.0f
                ? 0.0f
                : (level.dimensionType().hasSkyLight() && !level.dimensionType().hasCeiling()
                        ? SunDirectional.moonElevation(angle)
                                * SunDirectional.moonFullness(level.getMoonPhase())
                                * SunDirectional.MOON_BASE
                        : 0.0f);
        SunDirectional.dir(angle, ORG_SUN_DIR);
        SunDirectional.color(angle, ORG_SUN_COLOR);
        SunDirectional.moonColor(ORG_MOON_COLOR);
        ORG_SUN_DIR_TMP.set(ORG_SUN_DIR[0], ORG_SUN_DIR[1], ORG_SUN_DIR[2]).mulDirection(modelView);
        shader.setSunData(ORG_SUN_DIR_TMP.x, ORG_SUN_DIR_TMP.y, ORG_SUN_DIR_TMP.z,
                ORG_SUN_COLOR[0], ORG_SUN_COLOR[1], ORG_SUN_COLOR[2], strength);
        shader.setMoonData(ORG_MOON_COLOR[0], ORG_MOON_COLOR[1], ORG_MOON_COLOR[2],
                moonStrength);

        // [DELTA] L4 (2026-10-19): luz DINAMICA render-only (antoncha/lanterna EN LA MANO).
        // Fuente GENERICA: si el item en la mano es un BlockItem se lee la emision de su BlockState
        // => cualquier bloque que emita luz, de CUALQUIER mod, sirve sin tabla de colores ni de ids.
        // Se manda la posicion en ESPACIO DE VISTA (el shader la compara contra v_FragViewPos).
        // Con intensidad 0 el termino del shader es INERTE => vanilla exacto.
        float dynIntensity = 0.0f;
        float dynX = 0.0f;
        float dynY = 0.0f;
        float dynZ = 0.0f;
        float[] dynColor = EmitterColor.WHITE;
        if (ORG_DYN_LIGHT_ENABLED) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                // [DELTA] L2: el color sale de PROMEDIAR la textura del bloque que se tiene en la mano
                // (EmitterColor) => cualquier bloque de cualquier mod emite SU color, sin tablas.
                net.minecraft.world.level.block.state.BlockState held = heldBlockState(mc.player);
                int emit = held == null ? 0 : held.getLightEmission();
                // [DELTA] L2d: ORIGEN de la fuente. Por defecto el pecho del jugador (item en la mano);
                // si la fuente resulta ser un bloque COLOCADO, se reemplaza por el CENTRO de ese bloque
                // -- la luz tiene que salir de donde esta la fogata, no de donde esta el jugador.
                double srcX = mc.player.getX();
                double srcY = mc.player.getY() + 0.9;
                double srcZ = mc.player.getZ();
                if (emit <= 0 && mc.level != null) {
                    // La mano no emite => el emisor COLOCADO mas cercano (fogata, linterna de mar,
                    // glowstone en el suelo). Escaneo acotado, re-hecho SOLO al cambiar de bloque.
                    net.minecraft.core.BlockPos src = WorldLightSource.nearest(mc.level, mc.player);
                    if (src != null) {
                        held = mc.level.getBlockState(src);
                        emit = held.getLightEmission();
                        srcX = src.getX() + 0.5;
                        srcY = src.getY() + 0.5;
                        srcZ = src.getZ() + 0.5;
                    }
                }
                if (emit > 0) {
                    var cam = mc.gameRenderer.getMainCamera().getPosition();
                    // Vector CAMARA -> fuente, transformado por la rotacion de la vista
                    // (`mulDirection` ignora la traslacion: exactamente lo que se quiere aca).
                    ORG_SUN_DIR_TMP.set(srcX - cam.x,
                            srcY - cam.y,
                            srcZ - cam.z).mulDirection(modelView);
                    dynX = ORG_SUN_DIR_TMP.x;
                    dynY = ORG_SUN_DIR_TMP.y;
                    dynZ = ORG_SUN_DIR_TMP.z;
                    dynIntensity = (emit / 15.0f) * ORG_DYN_LIGHT_GAIN;
                    dynColor = EmitterColor.of(held);
                }
            }
        }
        shader.setDynamicLight(dynX, dynY, dynZ, dynIntensity, ORG_DYN_LIGHT_RADIUS,
                dynColor[0], dynColor[1], dynColor[2]);
        // [DELTA] L2c: el MISMO dato va al estado compartido, que alimenta los shaders de VANILLA
        // (entidad, sombra, particula) desde el mixin de `ShaderInstance#apply`.
        DynLightState.set(dynX, dynY, dynZ, dynIntensity, dynColor[0], dynColor[1], dynColor[2]);
    }

    /** Flag de la luz dinamica. Default OFF (es un cambio de look). */
    private static final boolean ORG_DYN_LIGHT_ENABLED =
            Boolean.getBoolean("organellium.render.dynamicLight");

    /** Radio del aporte, en bloques. 8 alcanza para una antorcha en la mano y no lava la escena. */
    private static final float ORG_DYN_LIGHT_RADIUS = 8.0f;

    /**
     * [DELTA] L2b: GANANCIA de la luz dinamica. Es el unico perilla de brillo y se lee de una
     * propiedad para poder ajustarla SIN recompilar (la iteracion visual cuesta una corrida entera
     * por captura, asi que la perilla tiene que estar fuera del build).
     */
    private static final float ORG_DYN_LIGHT_GAIN =
            Float.parseFloat(System.getProperty("organellium.render.dynamicLight.gain", "0.45"));

    /**
     * [DELTA] L4/L2: el {@code BlockState} de lo que el jugador tiene en la mano, o {@code null}.
     * Generico a proposito: de aca salen TANTO la emision (brillo) como el color promedio de la
     * textura, asi que un bloque de un mod funciona sin ninguna lista hardcodeada.
     */
    private static net.minecraft.world.level.block.state.BlockState heldBlockState(
            net.minecraft.world.entity.player.Player player) {
        net.minecraft.world.level.block.state.BlockState best = null;
        int bestEmit = 0;
        for (net.minecraft.world.item.ItemStack stack : new net.minecraft.world.item.ItemStack[] {
                player.getMainHandItem(), player.getOffhandItem() }) {
            if (stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem) {
                net.minecraft.world.level.block.state.BlockState state =
                        blockItem.getBlock().defaultBlockState();
                int emit = state.getLightEmission();
                if (emit > bestEmit) {
                    bestEmit = emit;
                    best = state;
                }
            }
        }
        return best;
    }

    @Override
    public void render(ChunkRenderMatrices matrices,
                       CommandList commandList,
                       ChunkRenderListIterable renderLists,
                       TerrainRenderPass renderPass,
                       CameraTransform camera) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        profiler.beginFrame();

        super.begin(renderPass, this.globalGeometryBuffer != null && IndirectDrawConfig.enabled());

        boolean useBlockFaceCulling = Organellium.options().performance.useBlockFaceCulling;
        String passName = getPassName(renderPass);

        ChunkShaderInterface shader = this.activeProgram.getInterface();
        shader.setProjectionMatrix(matrices.projection());
        shader.setModelViewMatrix(matrices.modelView());

        // Camera fractional offset for smooth translation; used by indirect-draw path.
        // No-op when u_CameraFrac doesn't exist in the shader variant.
        shader.setCameraFrac(-camera.fracX, -camera.fracY, -camera.fracZ);

        // Q-1: termino direccional del sol (no-op sin el define USE_SUN_DIRECTIONAL).
        this.setupSunUniforms(shader, matrices.modelView());

        this.isIndexedPass = renderPass.isSorted();

        boolean profiling = profiler.isEnabled();

        if (this.globalGeometryBuffer != null && IndirectDrawConfig.enabled()) {
            if (profiling) profiler.startGpu("gpu_indirect_" + passName + "_draw");
            renderIndirect(commandList, renderLists, renderPass, camera, useBlockFaceCulling);
            if (profiling) profiler.endGpu();
        } else {
            if (profiling) profiler.startGpu("gpu_legacy_" + passName + "_draw");
            renderLegacy(shader, commandList, renderLists, renderPass, camera, useBlockFaceCulling);
            if (profiling) profiler.endGpu();
        }

        super.end(renderPass);
    }

    private void renderLegacy(ChunkShaderInterface shader,
                              CommandList commandList,
                              ChunkRenderListIterable renderLists,
                              TerrainRenderPass renderPass,
                              CameraTransform camera,
                              boolean useBlockFaceCulling) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        String passName = getPassName(renderPass);

        long passStart = profiler.start("legacy_" + passName + "_total");

        Iterator<ChunkRenderList> iterator = renderLists.iterator(renderPass.isReverseOrder());

        int visibleRegions = 0;
        int totalCommands = 0;

        while (iterator.hasNext()) {
            ChunkRenderList renderList = iterator.next();

            var region = renderList.getRegion();
            var storage = region.getStorage(renderPass);

            if (storage == null) {
                continue;
            }

            long fillStart = profiler.start("legacy_" + passName + "_fill");
            fillCommandBuffer(this.batch, region, storage, renderList, camera, renderPass, useBlockFaceCulling);
            profiler.end(fillStart, "legacy_" + passName + "_fill");

            if (this.batch.isEmpty()) {
                continue;
            }

            visibleRegions++;
            totalCommands += this.batch.size();

            if (!this.isIndexedPass) {
                this.sharedIndexBuffer.ensureCapacity(commandList, this.batch.getIndexBufferSize());
            }

            var tessellation = this.prepareTessellation(commandList, region);

            long uniformStart = profiler.start("legacy_" + passName + "_uniform");
            setModelMatrixUniforms(shader, region, camera);
            profiler.end(uniformStart, "legacy_" + passName + "_uniform");

            long drawStart = profiler.start("legacy_" + passName + "_draw");
            executeDrawBatch(commandList, tessellation, this.batch);
            profiler.end(drawStart, "legacy_" + passName + "_draw");
        }

        profiler.end(passStart, "legacy_" + passName + "_total");

        profiler.recordCounter("legacy_" + passName + "_regions", visibleRegions);
        profiler.recordCounter("legacy_" + passName + "_commands", totalCommands);
    }

    private static final int BASE_INSTANCE_X_BITS = 11;
    private static final int BASE_INSTANCE_Y_BITS = 10;
    private static final int BASE_INSTANCE_Z_BITS = 11;
    private static final int BASE_INSTANCE_X_BIAS = 1 << (BASE_INSTANCE_X_BITS - 1);
    private static final int BASE_INSTANCE_Y_BIAS = 1 << (BASE_INSTANCE_Y_BITS - 1);
    private static final int BASE_INSTANCE_Z_BIAS = 1 << (BASE_INSTANCE_Z_BITS - 1);
    private static final int BASE_INSTANCE_X_MASK = (1 << BASE_INSTANCE_X_BITS) - 1;
    private static final int BASE_INSTANCE_Y_MASK = (1 << BASE_INSTANCE_Y_BITS) - 1;
    private static final int BASE_INSTANCE_Z_MASK = (1 << BASE_INSTANCE_Z_BITS) - 1;
    private static final int BASE_INSTANCE_X_MAX = BASE_INSTANCE_X_BIAS - 1;
    private static final int BASE_INSTANCE_X_MIN = -BASE_INSTANCE_X_BIAS;
    private static final int BASE_INSTANCE_Y_MAX = BASE_INSTANCE_Y_BIAS - 1;
    private static final int BASE_INSTANCE_Y_MIN = -BASE_INSTANCE_Y_BIAS;
    private static final int BASE_INSTANCE_Z_MAX = BASE_INSTANCE_Z_BIAS - 1;
    private static final int BASE_INSTANCE_Z_MIN = -BASE_INSTANCE_Z_BIAS;

    private static int encodeBaseInstance(int dx, int dy, int dz) {
        int bx = Math.clamp(dx, BASE_INSTANCE_X_MIN, BASE_INSTANCE_X_MAX) + BASE_INSTANCE_X_BIAS;
        int by = Math.clamp(dy, BASE_INSTANCE_Y_MIN, BASE_INSTANCE_Y_MAX) + BASE_INSTANCE_Y_BIAS;
        int bz = Math.clamp(dz, BASE_INSTANCE_Z_MIN, BASE_INSTANCE_Z_MAX) + BASE_INSTANCE_Z_BIAS;
        return (bx & BASE_INSTANCE_X_MASK)
             | ((by & BASE_INSTANCE_Y_MASK) << BASE_INSTANCE_X_BITS)
             | ((bz & BASE_INSTANCE_Z_MASK) << (BASE_INSTANCE_X_BITS + BASE_INSTANCE_Y_BITS));
    }

    private void renderIndirect(CommandList commandList,
                                ChunkRenderListIterable renderLists,
                                TerrainRenderPass renderPass,
                                CameraTransform camera,
                                boolean useBlockFaceCulling) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        String passName = getPassName(renderPass);
        assert this.globalGeometryBuffer != null;

        long passStart = profiler.start("indirect_" + passName + "_total");

        Iterator<ChunkRenderList> iterator = renderLists.iterator(renderPass.isReverseOrder());

        // Phase 1: collect all draw commands + encode camera-relative region offset into baseInstance.
        // The vertex shader decodes gl_BaseInstanceARB (= baseInstance) directly.
        // gl_InstanceID does NOT include baseInstance per OpenGL spec!
        // Camera fractional part is set once per frame via u_CameraFrac uniform.
        this.globalGeometryBuffer.resetCommands();
        int totalCommands = 0;
        int visibleRegions = 0;
        int maxElementCount = 0;

        long fillTotalStart = profiler.start("indirect_" + passName + "_fill");

        while (iterator.hasNext()) {
            ChunkRenderList renderList = iterator.next();
            var region = renderList.getRegion();
            var storage = region.getStorage(renderPass);

            if (storage == null) {
                continue;
            }

            var sectionIterator = renderList.sectionsWithGeometryIterator(renderPass.isReverseOrder());
            if (sectionIterator == null) {
                continue;
            }

            int originX = region.getChunkX();
            int originY = region.getChunkY();
            int originZ = region.getChunkZ();

            // Encode camera-relative integer offset for this region (same for all sections in region).
            int dx = region.getOriginX() - camera.intX;
            int dy = region.getOriginY() - camera.intY;
            int dz = region.getOriginZ() - camera.intZ;
            int baseInstance = encodeBaseInstance(dx, dy, dz);

            visibleRegions++;

            while (sectionIterator.hasNext()) {
                int sectionIndex = sectionIterator.nextByteAsInt();

                int chunkX = originX + LocalSectionIndex.unpackX(sectionIndex);
                int chunkY = originY + LocalSectionIndex.unpackY(sectionIndex);
                int chunkZ = originZ + LocalSectionIndex.unpackZ(sectionIndex);

                var pMeshData = storage.getDataPointer(sectionIndex);

                int slices;
                if (useBlockFaceCulling && !renderPass.isSorted()) {
                    slices = getVisibleFaces(camera.intX, camera.intY, camera.intZ, chunkX, chunkY, chunkZ);
                } else {
                    slices = ModelQuadFacing.ALL;
                }

                slices &= SectionRenderDataUnsafe.getSliceMask(pMeshData);
                if (slices == 0) {
                    continue;
                }

                for (int facing = 0; facing < ModelQuadFacing.COUNT; facing++) {
                    if ((slices & (1 << facing)) == 0) continue;

                    int elementCount = SectionRenderDataUnsafe.getElementCount(pMeshData, facing);
                    if (elementCount == 0) continue;

                    int baseVertex = SectionRenderDataUnsafe.getVertexOffset(pMeshData, facing);
                    int rawIndexOffset = SectionRenderDataUnsafe.getIndexOffset(pMeshData, facing);

                    // Indirect draw firstIndex is an INDEX COUNT, not a byte offset.
                    // Legacy multiDrawElementsBaseVertex uses void* = byte offset.
                    // Sorted passes store byte offsets in SectionRenderDataUnsafe; convert here.
                    int firstIndex;
                    if (renderPass.isSorted()) {
                        firstIndex = rawIndexOffset / 4;  // byte offset -> index count (4 bytes per GL_UNSIGNED_INT)
                    } else {
                        firstIndex = 0;  // shared quad index buffer starts at 0
                    }

                    this.globalGeometryBuffer.addCommand(elementCount, firstIndex, baseVertex, baseInstance);
                    totalCommands++;
                    if (elementCount > maxElementCount) {
                        maxElementCount = elementCount;
                    }
                }
            }
        }

        profiler.end(fillTotalStart, "indirect_" + passName + "_fill");

        if (totalCommands == 0) {
            profiler.end(passStart, "indirect_" + passName + "_total");
            return;
        }

        // Phase 2: ensure shared quad index buffer can cover the largest draw.
        // Non-sorted passes draw indexed quads from a shared pattern buffer; without
        // this, the element array buffer is empty and the GPU page-faults/TDRs.
        if (!this.isIndexedPass) {
            long ensureStart = profiler.start("indirect_" + passName + "_ensure_idx");
            this.sharedIndexBuffer.ensureCapacity(commandList, maxElementCount);
            profiler.end(ensureStart, "indirect_" + passName + "_ensure_idx");
        }

        // Phase 3: upload indirect command buffer (all commands at once)
        long uploadStart = profiler.start("indirect_" + passName + "_upload");
        this.globalGeometryBuffer.uploadCommands(commandList);
        profiler.end(uploadStart, "indirect_" + passName + "_upload");

        // Phase 4: draw in batches to stay within GL limits. Each batch draws
        // up to MAX_INDIRECT_COMMANDS_PER_DRAW sections in a single indirect call.
        long tessStart = profiler.start("indirect_" + passName + "_tessellation");
        var tessellation = this.prepareGlobalTessellation(commandList, renderPass);
        profiler.end(tessStart, "indirect_" + passName + "_tessellation");

        long drawStart = profiler.start("indirect_" + passName + "_draw");
        int commandsRemaining = totalCommands;
        int commandOffset = 0;
        try (var drawCommandList = commandList.beginTessellating(tessellation)) {
            while (commandsRemaining > 0) {
                int batchCount = Math.min(commandsRemaining, MAX_INDIRECT_COMMANDS_PER_DRAW);
                drawCommandList.multiDrawElementsIndirect(this.globalGeometryBuffer, GlIndexType.UNSIGNED_INT, commandOffset, batchCount);
                commandOffset += batchCount;
                commandsRemaining -= batchCount;
            }
        }
        profiler.end(drawStart, "indirect_" + passName + "_draw");

        profiler.recordCounter("indirect_" + passName + "_regions", visibleRegions);
        profiler.recordCounter("indirect_" + passName + "_commands", totalCommands);

        profiler.end(passStart, "indirect_" + passName + "_total");

        if (IndirectDrawConfig.debug()) {
            recordDebugStats(visibleRegions, totalCommands);
        }
    }

    private static String getPassName(TerrainRenderPass pass) {
        if (pass.isSorted()) {
            return "translucent";
        } else if (pass.supportsFragmentDiscard()) {
            return "cutout";
        } else {
            return "opaque";
        }
    }

    private static void fillCommandBuffer(MultiDrawBatch batch,
                                          RenderRegion renderRegion,
                                          SectionRenderDataStorage renderDataStorage,
                                          ChunkRenderList renderList,
                                          CameraTransform camera,
                                          TerrainRenderPass pass,
                                          boolean useBlockFaceCulling) {
        batch.clear();

        var iterator = renderList.sectionsWithGeometryIterator(pass.isReverseOrder());

        if (iterator == null) {
            return;
        }

        int originX = renderRegion.getChunkX();
        int originY = renderRegion.getChunkY();
        int originZ = renderRegion.getChunkZ();

        int indexPointerMask = pass.isSorted() ? 0xFFFFFFFF : 0;

        while (iterator.hasNext()) {
            int sectionIndex = iterator.nextByteAsInt();

            int chunkX = originX + LocalSectionIndex.unpackX(sectionIndex);
            int chunkY = originY + LocalSectionIndex.unpackY(sectionIndex);
            int chunkZ = originZ + LocalSectionIndex.unpackZ(sectionIndex);

            var pMeshData = renderDataStorage.getDataPointer(sectionIndex);

            int slices;

            if (useBlockFaceCulling && !pass.isSorted()) {
                slices = getVisibleFaces(camera.intX, camera.intY, camera.intZ, chunkX, chunkY, chunkZ);
            } else {
                slices = ModelQuadFacing.ALL;
            }

            slices &= SectionRenderDataUnsafe.getSliceMask(pMeshData);

            if (slices != 0) {
                addDrawCommands(batch, pMeshData, slices, indexPointerMask);
            }
        }
    }

    private static void addDrawCommands(MultiDrawBatch batch, long pMeshData, int mask, int indexPointerMask) {
        final var pBaseVertex = batch.pBaseVertex;
        final var pElementCount = batch.pElementCount;
        final var pElementPointer = batch.pElementPointer;

        int size = batch.size;

        // Iterate all 7 facings (including UNASSIGNED for translucent geometry).
        // The mask filters which facings to include; elementCount==0 skips empty slots.
        for (int facing = 0; facing < ModelQuadFacing.COUNT; facing++) {
            if ((mask & (1 << facing)) == 0) continue;
            int elementCount = SectionRenderDataUnsafe.getElementCount(pMeshData, facing);
            if (elementCount == 0) continue;

            MemoryUtil.memPutInt(pBaseVertex + (size << 2), SectionRenderDataUnsafe.getVertexOffset(pMeshData, facing));
            MemoryUtil.memPutInt(pElementCount + (size << 2), elementCount);
            MemoryUtil.memPutAddress(pElementPointer + (size << 3), SectionRenderDataUnsafe.getIndexOffset(pMeshData, facing) & indexPointerMask);

            size++;
        }

        batch.size = size;
    }

    private static final int MODEL_UNASSIGNED = ModelQuadFacing.UNASSIGNED.ordinal();
    private static final int MODEL_POS_X      = ModelQuadFacing.POS_X.ordinal();
    private static final int MODEL_POS_Y      = ModelQuadFacing.POS_Y.ordinal();
    private static final int MODEL_POS_Z      = ModelQuadFacing.POS_Z.ordinal();

    private static final int MODEL_NEG_X      = ModelQuadFacing.NEG_X.ordinal();
    private static final int MODEL_NEG_Y      = ModelQuadFacing.NEG_Y.ordinal();
    private static final int MODEL_NEG_Z      = ModelQuadFacing.NEG_Z.ordinal();

    private static int getVisibleFaces(int originX, int originY, int originZ, int chunkX, int chunkY, int chunkZ) {
        int boundsMinX = (chunkX << 4), boundsMaxX = boundsMinX + 16;
        int boundsMinY = (chunkY << 4), boundsMaxY = boundsMinY + 16;
        int boundsMinZ = (chunkZ << 4), boundsMaxZ = boundsMinZ + 16;

        // the "unassigned" plane is always front-facing, since we can't check it
        int planes = (1 << MODEL_UNASSIGNED);

        planes |= BitwiseMath.greaterThan(originX, (boundsMinX - 3)) << MODEL_POS_X;
        planes |= BitwiseMath.greaterThan(originY, (boundsMinY - 3)) << MODEL_POS_Y;
        planes |= BitwiseMath.greaterThan(originZ, (boundsMinZ - 3)) << MODEL_POS_Z;

        planes |=    BitwiseMath.lessThan(originX, (boundsMaxX + 3)) << MODEL_NEG_X;
        planes |=    BitwiseMath.lessThan(originY, (boundsMaxY + 3)) << MODEL_NEG_Y;
        planes |=    BitwiseMath.lessThan(originZ, (boundsMaxZ + 3)) << MODEL_NEG_Z;

        return planes;
    }

    private static void setModelMatrixUniforms(ChunkShaderInterface shader, RenderRegion region, CameraTransform camera) {
        float x = getCameraTranslation(region.getOriginX(), camera.intX, camera.fracX);
        float y = getCameraTranslation(region.getOriginY(), camera.intY, camera.fracY);
        float z = getCameraTranslation(region.getOriginZ(), camera.intZ, camera.fracZ);

        shader.setRegionOffset(x, y, z);
    }

    private static float getCameraTranslation(int chunkBlockPos, int cameraBlockPos, float cameraPos) {
        return (chunkBlockPos - cameraBlockPos) - cameraPos;
    }

    private GlTessellation prepareTessellation(CommandList commandList, RenderRegion region) {
        var resources = region.getResources();
        var tessellation = this.isIndexedPass ? resources.getIndexedTessellation() : resources.getTessellation();

        if (tessellation == null) {
            tessellation = this.createRegionTessellation(commandList, resources);
            if (this.isIndexedPass) {
                resources.updateIndexedTessellation(commandList, tessellation);
            } else {
                resources.updateTessellation(commandList, tessellation);
            }
        }

        return tessellation;
    }

    private GlTessellation prepareGlobalTessellation(CommandList commandList, TerrainRenderPass pass) {
        GlTessellation tessellation = pass.isSorted() ? this.globalIndexedTessellation : this.globalTessellation;

        if (tessellation == null) {
            tessellation = this.createGlobalTessellation(commandList, pass);

            if (pass.isSorted()) {
                this.globalIndexedTessellation = tessellation;
            } else {
                this.globalTessellation = tessellation;
            }
        }

        return tessellation;
    }

    private GlVertexAttributeBinding[] getBindingsForType() {
        if(this.vertexType == ChunkMeshFormats.COMPACT) {
            return new GlVertexAttributeBinding[] {
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_POSITION_ID,
                            this.vertexFormat.getAttribute(ChunkMeshAttribute.POSITION_MATERIAL_MESH)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_COLOR,
                            this.vertexFormat.getAttribute(ChunkMeshAttribute.COLOR_SHADE)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_BLOCK_TEXTURE,
                            this.vertexFormat.getAttribute(ChunkMeshAttribute.BLOCK_TEXTURE)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_LIGHT_TEXTURE,
                            this.vertexFormat.getAttribute(ChunkMeshAttribute.LIGHT_TEXTURE))
            };
        } else if(this.vertexType == ChunkMeshFormats.VANILLA_LIKE) {
            GlVertexFormat<ChunkMeshAttribute> vanillaFormat = this.vertexFormat;
            return new GlVertexAttributeBinding[] {
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_POSITION_ID,
                            vanillaFormat.getAttribute(ChunkMeshAttribute.POSITION_MATERIAL_MESH)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_COLOR,
                            vanillaFormat.getAttribute(ChunkMeshAttribute.COLOR_SHADE)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_BLOCK_TEXTURE,
                            vanillaFormat.getAttribute(ChunkMeshAttribute.BLOCK_TEXTURE)),
                    new GlVertexAttributeBinding(ChunkShaderBindingPoints.ATTRIBUTE_LIGHT_TEXTURE,
                            vanillaFormat.getAttribute(ChunkMeshAttribute.LIGHT_TEXTURE)),
            };
        } else
            return null; // assume Oculus/Iris will take over
    }

    private GlTessellation createRegionTessellation(CommandList commandList, RenderRegion.DeviceResources resources) {
        return commandList.createTessellation(GlPrimitiveType.TRIANGLES, new TessellationBinding[] {
                TessellationBinding.forVertexBuffer(resources.getVertexBuffer(), this.vertexAttributeBindings),
                TessellationBinding.forElementBuffer(this.isIndexedPass ? resources.getIndexBuffer() : this.sharedIndexBuffer.getBufferObject())
        });
    }

    private GlTessellation createGlobalTessellation(CommandList commandList, TerrainRenderPass pass) {
        GlBuffer vertexBuffer = this.globalGeometryBuffer.getVertexBuffer();
        GlBuffer indexBuffer = this.isIndexedPass ? this.globalGeometryBuffer.getIndexBuffer() : this.sharedIndexBuffer.getBufferObject();

        return commandList.createTessellation(GlPrimitiveType.TRIANGLES, new TessellationBinding[] {
                TessellationBinding.forVertexBuffer(vertexBuffer, this.vertexAttributeBindings),
                TessellationBinding.forElementBuffer(indexBuffer)
        });
    }

    private static void executeDrawBatch(CommandList commandList, GlTessellation tessellation, MultiDrawBatch batch) {
        try (DrawCommandList drawCommandList = commandList.beginTessellating(tessellation)) {
            drawCommandList.multiDrawElementsBaseVertex(batch, GlIndexType.UNSIGNED_INT);
        }
    }

    @Override
    public void delete(CommandList commandList) {
        super.delete(commandList);

        this.sharedIndexBuffer.delete(commandList);
        this.batch.delete();

        if (this.globalTessellation != null) {
            this.globalTessellation.delete(commandList);
        }

        if (this.globalIndexedTessellation != null) {
            this.globalIndexedTessellation.delete(commandList);
        }
    }
}
