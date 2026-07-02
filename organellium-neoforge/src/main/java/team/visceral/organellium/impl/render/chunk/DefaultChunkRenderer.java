package team.visceral.organellium.impl.render.chunk;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.gl.attribute.GlVertexAttributeBinding;
import team.visceral.organellium.impl.gl.attribute.GlVertexFormat;
import team.visceral.organellium.impl.gl.buffer.GlBuffer;
import team.visceral.organellium.impl.gl.device.CommandList;
import team.visceral.organellium.impl.gl.device.DrawCommandList;
import team.visceral.organellium.impl.gl.device.MultiDrawBatch;
import team.visceral.organellium.impl.gl.device.RenderDevice;
import team.visceral.organellium.impl.gl.tessellation.GlIndexType;
import team.visceral.organellium.impl.gl.tessellation.GlPrimitiveType;
import team.visceral.organellium.impl.gl.tessellation.GlTessellation;
import team.visceral.organellium.impl.gl.tessellation.TessellationBinding;
import team.visceral.organellium.impl.model.quad.properties.ModelQuadFacing;
import team.visceral.organellium.impl.render.chunk.data.SectionRenderDataStorage;
import team.visceral.organellium.impl.render.chunk.data.SectionRenderDataUnsafe;
import team.visceral.organellium.impl.render.chunk.lists.ChunkRenderListIterable;
import team.visceral.organellium.impl.render.chunk.lists.ChunkRenderList;
import team.visceral.organellium.impl.render.chunk.region.RenderRegion;
import team.visceral.organellium.impl.render.chunk.shader.ChunkShaderBindingPoints;
import team.visceral.organellium.impl.render.chunk.shader.ChunkShaderInterface;
import team.visceral.organellium.impl.render.chunk.shader.ChunkShaderOptions;
import team.visceral.organellium.impl.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkMeshAttribute;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkMeshFormats;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;
import team.visceral.organellium.impl.render.indirect.GlobalChunkGeometryBuffer;
import team.visceral.organellium.impl.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.impl.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.impl.render.viewport.CameraTransform;
import team.visceral.organellium.impl.util.BitwiseMath;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.Iterator;

public class DefaultChunkRenderer extends ShaderChunkRenderer {
    private static final long DEBUG_LOG_INTERVAL_MS = 8000L;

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

    private void renderIndirect(CommandList commandList,
                                ChunkRenderListIterable renderLists,
                                TerrainRenderPass renderPass,
                                CameraTransform camera,
                                boolean useBlockFaceCulling) {
        RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
        String passName = getPassName(renderPass);

        long passStart = profiler.start("indirect_" + passName + "_total");

        ChunkShaderInterface shader = this.activeProgram.getInterface();
        Iterator<ChunkRenderList> iterator = renderLists.iterator(renderPass.isReverseOrder());

        int totalCommands = 0;
        int visibleRegions = 0;

        long fillTotalStart = profiler.start("indirect_" + passName + "_fill");
        long ensureTotalStart = profiler.start("indirect_" + passName + "_ensure_idx");
        long tessTotalStart = profiler.start("indirect_" + passName + "_tessellation");
        long uniformTotalStart = profiler.start("indirect_" + passName + "_uniform");
        long drawTotalStart = profiler.start("indirect_" + passName + "_draw");

        while (iterator.hasNext()) {
            ChunkRenderList renderList = iterator.next();
            var region = renderList.getRegion();
            var storage = region.getStorage(renderPass);

            if (storage == null) {
                continue;
            }

            fillCommandBuffer(this.batch, region, storage, renderList, camera, renderPass, useBlockFaceCulling);

            if (this.batch.isEmpty()) {
                continue;
            }

            visibleRegions++;

            if (!this.isIndexedPass) {
                long ensureStart = profiler.start("indirect_" + passName + "_ensure_idx");
                this.sharedIndexBuffer.ensureCapacity(commandList, this.batch.getIndexBufferSize());
                profiler.end(ensureStart, "indirect_" + passName + "_ensure_idx");
            }

            long tessStart = profiler.start("indirect_" + passName + "_tessellation");
            var tessellation = this.prepareGlobalTessellation(commandList, renderPass);
            profiler.end(tessStart, "indirect_" + passName + "_tessellation");

            long uniformStart = profiler.start("indirect_" + passName + "_uniform");
            setModelMatrixUniforms(shader, region, camera);
            profiler.end(uniformStart, "indirect_" + passName + "_uniform");

            long drawStart = profiler.start("indirect_" + passName + "_draw");
            executeDrawBatch(commandList, tessellation, this.batch);
            profiler.end(drawStart, "indirect_" + passName + "_draw");

            totalCommands += this.batch.size();
        }

        // Stop the parent aggregate tokens (they measured nothing directly, but provide grouping)
        profiler.end(fillTotalStart, "indirect_" + passName + "_fill");
        profiler.end(ensureTotalStart, "indirect_" + passName + "_ensure_idx");
        profiler.end(tessTotalStart, "indirect_" + passName + "_tessellation");
        profiler.end(uniformTotalStart, "indirect_" + passName + "_uniform");
        profiler.end(drawTotalStart, "indirect_" + passName + "_draw");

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

        for (int facing = 0; facing < ModelQuadFacing.COUNT; facing++) {
            MemoryUtil.memPutInt(pBaseVertex + (size << 2), SectionRenderDataUnsafe.getVertexOffset(pMeshData, facing));
            MemoryUtil.memPutInt(pElementCount + (size << 2), SectionRenderDataUnsafe.getElementCount(pMeshData, facing));
            MemoryUtil.memPutAddress(pElementPointer + (size << 3), SectionRenderDataUnsafe.getIndexOffset(pMeshData, facing) & indexPointerMask);

            size += (mask >> facing) & 1;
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
