// [DELTA] Organellium (2026-10-22): el estado de transparencia se guarda COMPACTADO
// (compactForStorage: NONE/STATIC sueltan sus centros; el orden STATIC ya esta en el index buffer).
// (o_O)
package net.vulkanmod.render.chunk.build.task;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.BlockRenderer;
import net.vulkanmod.render.material.MaterialRegistry;
import net.vulkanmod.render.chunk.build.LiquidRenderer;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.vertex.TerrainBufferBuilder;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.render.profiling.ChunkBuildStats;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

public class BuildTask extends ChunkTask {
    @Nullable
    protected RenderRegion region;

    // [DELTA] (2026-10-29) Paso 6: se capturan al CONSTRUIR la tarea, que es el unico momento
    // anterior a que la seccion se marque limpia. Leerlas al aplicar daria 0 y false. (o_o)
    private final long dirtySinceNanos;
    private final boolean fromPlayer;

    public BuildTask(RenderSection renderSection, RenderRegion renderRegion, boolean highPriority) {
        super(renderSection);
        this.region = renderRegion;
        this.highPriority = highPriority;
        this.dirtySinceNanos = renderSection.dirtySinceNanos();
        this.fromPlayer = renderSection.isDirtyFromPlayer();
    }

    public String name() {
        return "rend_chk_rebuild";
    }

    public Result runTask(BuilderResources builderResources) {
        long startTime = System.nanoTime();

        if (this.cancelled.get()) {
            this.clearPayload();
            return Result.CANCELLED;
        }

        try {
            Vec3 vec3 = WorldRenderer.getCameraPos();
            float x = (float) vec3.x;
            float y = (float) vec3.y;
            float z = (float) vec3.z;
            CompileResult compileResult = this.compile(x, y, z, builderResources);

            // [DELTA] (2026-10-28) El cronometro cierra AQUI, no despues de entregar el resultado.
            // scheduleSectionUpdate() BLOQUEA con la cola llena (128 resultados), asi que medir
            // despues de esa llamada metia la presion de vuelta dentro del "coste de meshing" y el
            // numero mentia justo cuando el sistema iba cargado (ley L5/L13: un wait se atribuye a
            // su componente). Este cronometro mide el MESHER y nada mas. (o_o)
            long compileNanos = System.nanoTime() - startTime;

            CompiledSection compiledSection = new CompiledSection();
            compiledSection.blockEntities.addAll(compileResult.blockEntities);
            // [DELTA] (2026-10-22) NONE/STATIC sueltan sus centros: el estado retenido por seccion
            // baja a cero para esos niveles (el orden STATIC ya esta escrito en el index buffer). (^-^)
            compiledSection.transparencyState = compileResult.transparencyState == null
                    ? null
                    : compileResult.transparencyState.compactForStorage();
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): un resultado de GPU no trae capas CPU; la
            // vacuidad real la fija el contador de quads al aplicar (aqui queda provisional). (o_-)
            compiledSection.isCompletelyEmpty = compileResult.renderedLayers.isEmpty()
                    && (compileResult.extraccionGpu == null || compileResult.extraccionGpu.quads == 0);
            compileResult.compiledSection = compiledSection;

            if (this.cancelled.get()) {
                compileResult.releaseBuffers();
                return Result.CANCELLED;
            }

            taskDispatcher.scheduleSectionUpdate(compileResult);

            float buildTime = compileNanos * 0.000001f;
            if (BENCH) {
                // [DELTA] (2026-10-28) Mismo arreglo para el overlay: antes sumaba la espera de la
                // cola y el "Builders time" inflaba con carga. (u_u)
                builderResources.updateBuildStats((int) buildTime);
            }

            // [DELTA] (2026-10-28) Puerta 1 del track de render: la linea [build]. Cuesta una suma
            // y un incremento por seccion; la ventana la cierra el hilo de render. (^_^)
            // [DELTA] (2026-10-29) `empty` = la region venia nula (seccion sin nada que meshear):
            // se cuenta aparte, porque en la primera corrida mas de la mitad de las construcciones
            // eran de esas y hundian la media. (o_o)
            ChunkBuildStats.recordBuild(compileNanos, this.region == null);

            return Result.SUCCESSFUL;
        } finally {
            this.clearPayload();
            builderResources.clearRegion();
        }
    }

    private CompileResult compile(float camX, float camY, float camZ, BuilderResources builderResources) {
        CompileResult compileResult = new CompileResult(this.section, true);
        compileResult.dirtySinceNanos = this.dirtySinceNanos;
        compileResult.fromPlayer = this.fromPlayer;
        compileResult.scheduledNanos = this.scheduledNanos;

        BlockPos startBlockPos = new BlockPos(section.xOffset(), section.yOffset(), section.zOffset()).immutable();
        VisGraph visGraph = new VisGraph();

        if (this.region == null) {
            compileResult.visibilitySet = visGraph.resolve();
            return compileResult;
        }

        this.region.loadBlockStates();
        // [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): el cache de tinte TIENE que existir ANTES de
        // la extraccion GPU: las plantillas con tinte (grass_block, hojas, plantas) llaman a
        // `BlockColors.getColor(..., region, pos, 0)` y `region.getBlockTint` reventaba con NPE
        // (`this.tintCache` nulo) matando al hilo Builder -> las secciones dejaban de construirse
        // y el jugador veia las teselas degradadas de MERMA en vez de los chunks de calidad. (x_x)
        this.region.initTintCache(builderResources.tintCache);

        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): antes de montar modelos en CPU, intenta la
        // extraccion para el mesher de GPU (secciones "solo cubos"). Si sale, el compile acaba
        // aqui: modelos/AO/luz/UV/color los calcula `terrain_build.csh`. OJO: va ANTES de
        // `setupBufferBuilders`, que deja los builders en `building=true`; salir despues mataba al
        // worker con "Already building!" en la siguiente seccion CPU. (x_x)
        team.visceral.organellium.render.tamiz.ExtraccionMalla.Datos datosGpu = null;
        boolean gpuListo = team.visceral.organellium.render.tamiz.MesherGpu.puedeIntentar();
        if (!gpuListo) {
            // [DELTA] TAMIZ GPU-100 (2026-12-28): instrumento de la caida a CPU. (^o^)
            team.visceral.organellium.render.tamiz.MesherGpu.notaSinGpu();
        }
        if (gpuListo) {
            datosGpu = team.visceral.organellium.render.tamiz.ExtraccionMalla.intentar(this.region, this.section);
            if (datosGpu != null && !team.visceral.organellium.render.tamiz.MesherGpu.VERIFICAR) {
                // [DELTA] TAMIZ T7 BLOCK ENTITIES (2026-12-26): el modelo estatico lo hace el
                // compute; los BLOCK ENTITIES de la seccion (cofre, spawner, colmena...) se
                // recogen igual que en el camino CPU para que sus renderers sigan dibujandose.
                // (o_-)
                if (datosGpu.hayBe) {
                    BlockPos.MutableBlockPos bpBe = new BlockPos.MutableBlockPos();
                    for (int y = 0; y < 16; ++y) {
                        for (int z = 0; z < 16; ++z) {
                            for (int x = 0; x < 16; ++x) {
                                int wx = section.xOffset() + x;
                                int wy = section.yOffset() + y;
                                int wz = section.zOffset() + z;
                                if (!this.region.getBlockStateRaw(wx, wy, wz).hasBlockEntity()) {
                                    continue;
                                }
                                bpBe.set(wx, wy, wz);
                                BlockEntity be = this.region.getBlockEntity(bpBe);
                                if (be != null) {
                                    this.handleBlockEntity(compileResult, be);
                                }
                            }
                        }
                    }
                }
                compileResult.extraccionGpu = datosGpu;
                compileResult.visibilitySet = datosGpu.visibilidad;
                compileResult.hasReflective = datosGpu.reflectivo;
                return compileResult;
            }
            if (datosGpu != null) {
                team.visceral.organellium.render.tamiz.ExtraccionMalla.verificarCeldas(
                        this.region, this.section, datosGpu);
            }
        }

        Vector3f pos = new Vector3f();
        ThreadBuilderPack bufferBuilders = builderResources.builderPack;
        setupBufferBuilders(bufferBuilders);

        builderResources.update(this.region, this.section);

        BlockRenderer blockRenderer = builderResources.blockRenderer;

        LiquidRenderer liquidRenderer = builderResources.liquidRenderer;

        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

        for (int y = 0; y < 16; ++y) {
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    blockPos.set(section.xOffset() + x, section.yOffset() + y, section.zOffset() + z);

                    BlockState blockState = this.region.getBlockState(blockPos);

                    // [DELTA] (2026-10-28) H1.3: fast-path de AIRE. Sin esto, un bloque de aire paga
                    // isSolidRender + hasBlockEntity + getFluidState + materialId para no escribir
                    // nada: en una seccion de cueva o de altura es casi todo el bucle. Es identico
                    // por construccion: el aire no es solido (no toca el VisGraph), no tiene block
                    // entity, su fluido es EMPTY, su forma de render es INVISIBLE y su material es
                    // NONE. (o_o)
                    if (blockState.isAir()) {
                        continue;
                    }

                    if (!compileResult.hasReflective && MaterialRegistry.materialId(blockState) != 0) {
                        compileResult.hasReflective = true;
                    }
                    if (blockState.isSolidRender(this.region, blockPos)) {
                        visGraph.setOpaque(blockPos);
                    }

                    if (blockState.hasBlockEntity()) {
                        BlockEntity blockEntity = this.region.getBlockEntity(blockPos);
                        if (blockEntity != null) {
                            this.handleBlockEntity(compileResult, blockEntity);
                        }
                    }

                    FluidState fluidState = blockState.getFluidState();
                    TerrainRenderType renderType;
                    TerrainBufferBuilder bufferBuilder;
                    if (!fluidState.isEmpty()) {
                        renderType = TerrainRenderType.get(ItemBlockRenderTypes.getRenderLayer(fluidState));

                        bufferBuilder = getBufferBuilder(bufferBuilders, renderType);
                        bufferBuilder.setBlockAttributes(blockState);

                        liquidRenderer.renderLiquid(blockState, fluidState, blockPos, bufferBuilder);
                    }

                    if (blockState.getRenderShape() == RenderShape.MODEL) {
                        BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(blockState);
                        ModelData modelData = getModelData(blockPos, blockState, model);
                        // [DELTA] (2026-10-28) H1.1: una instancia por HILO en vez de una por bloque.
                        // El codigo creaba RandomSource.create() (LegacyRandomSource con semilla
                        // unica) y en la linea siguiente la pisaba con setSeed, asi que la semilla
                        // unica se tiraba y solo quedaba la asignacion. Misma clase, misma semilla,
                        // misma secuencia: paridad por construccion. (⌒‿⌒)
                        RandomSource randomSource = builderResources.randomSource;
                        randomSource.setSeed(blockState.getSeed(blockPos));
                        ChunkRenderTypeSet renderTypes = model.getRenderTypes(blockState, randomSource, modelData);

                        for (RenderType chunkRenderType : renderTypes) {
                            renderType = TerrainRenderType.get(chunkRenderType);

                            bufferBuilder = getBufferBuilder(bufferBuilders, renderType);
                            bufferBuilder.setBlockAttributes(blockState);

                            pos.set(blockPos.getX() & 15, blockPos.getY() & 15, blockPos.getZ() & 15);
                            blockRenderer.renderBlock(blockState, blockPos, pos, bufferBuilder, model, modelData, chunkRenderType);
                        }
                    }
                }
            }
        }

        TerrainBufferBuilder translucentBufferBuilder = bufferBuilders.builder(TerrainRenderType.TRANSLUCENT);
        if (!translucentBufferBuilder.isCurrentBatchEmpty()) {
            translucentBufferBuilder.setupQuadSortingPoints();
            translucentBufferBuilder.setupQuadSorting(camX - (float) startBlockPos.getX(), camY - (float) startBlockPos.getY(), camZ - (float) startBlockPos.getZ());
            compileResult.transparencyState = translucentBufferBuilder.getSortState();
        }

        for (TerrainRenderType renderType : TerrainRenderType.VALUES) {
            TerrainBufferBuilder builderCapa = bufferBuilders.builder(renderType);
            // [DELTA] FASE A TAMIZ (2026-12-24): greedy de la capa opaca (flag OFF por defecto;
            // el translucido va ordenado por el sorter y no se toca). (o_-)
            if (renderType != TerrainRenderType.TRANSLUCENT
                    && renderType != TerrainRenderType.TRIPWIRE) {
                builderCapa.aplicarGreedy();
            }
            TerrainBufferBuilder.RenderedBuffer renderedBuffer = builderCapa.end();
            if (renderedBuffer != null) {
                UploadBuffer uploadBuffer = new UploadBuffer(renderedBuffer);
                compileResult.renderedLayers.put(renderType, uploadBuffer);
                renderedBuffer.release();
            }
        }

        compileResult.visibilitySet = visGraph.resolve();

        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): modo VERIFICAR: se ha construido TAMBIEN la
        // malla de CPU (misma seccion, mismos datos). Se guardan sus vertices y se sueltan las
        // capas: la seccion sigue su camino GPU normal y al volver el readback se comparan los
        // quads GPU contra los CPU. (o_-)
        if (datosGpu != null) {
            net.vulkanmod.render.vertex.TerrainRenderType tipo =
                    net.vulkanmod.render.vertex.TerrainRenderType.VALUES[datosGpu.tipo];
            if (compileResult.visibilitySet != null) {
                datosGpu.cpuVis = ((net.vulkanmod.interfaces.VisibilitySetExtended) compileResult.visibilitySet)
                        .getVisibility();
            }
            compileResult.hasReflective = datosGpu.reflectivo;
            net.vulkanmod.render.chunk.build.UploadBuffer ub = compileResult.renderedLayers.get(tipo);
            byte[] capturado = new byte[0];
            if (ub != null && ub.getVertexBuffer() != null) {
                java.nio.ByteBuffer vb = ub.getVertexBuffer().duplicate();
                capturado = new byte[vb.remaining()];
                vb.get(capturado);
            }
            datosGpu.cpuVerts = capturado;
            datosGpu.cpuQuads = capturado.length / 64;
            datosGpu.cpuTipo = tipo.ordinal();
            // [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): segunda capa TRANSLUCENT del CPU. (o_-)
            if (datosGpu.quadsB > 0 && datosGpu.tipoB >= 0) {
                net.vulkanmod.render.vertex.TerrainRenderType tipoB =
                        net.vulkanmod.render.vertex.TerrainRenderType.VALUES[datosGpu.tipoB];
                net.vulkanmod.render.chunk.build.UploadBuffer ubB =
                        compileResult.renderedLayers.get(tipoB);
                byte[] capB = new byte[0];
                if (ubB != null && ubB.getVertexBuffer() != null) {
                    java.nio.ByteBuffer vbB = ubB.getVertexBuffer().duplicate();
                    capB = new byte[vbB.remaining()];
                    vbB.get(capB);
                }
                datosGpu.cpuVertsB = capB;
                datosGpu.cpuQuadsB = capB.length / 64;
                datosGpu.cpuTipoB = tipoB.ordinal();
            }
            compileResult.releaseBuffers();
            compileResult.visibilitySet = datosGpu.visibilidad;
            compileResult.extraccionGpu = datosGpu;
        }
        return compileResult;
    }

    @Override
    protected void clearPayload() {
        this.region = null;
    }

    private ModelData getModelData(BlockPos blockPos, BlockState blockState, BakedModel model) {
        ModelData modelData = ModelData.EMPTY;
        if (blockState.hasBlockEntity() && this.region != null) {
            BlockEntity blockEntity = this.region.getBlockEntity(blockPos);
            if (blockEntity != null) {
                modelData = blockEntity.getModelData();
            }
        }

        return model.getModelData(this.region, blockPos, blockState, modelData);
    }

    private void setupBufferBuilders(ThreadBuilderPack builderPack) {
        for (TerrainRenderType renderType : TerrainRenderType.VALUES) {
            TerrainBufferBuilder bufferBuilder = builderPack.builder(renderType);
            bufferBuilder.begin();
        }
    }

    private TerrainBufferBuilder getBufferBuilder(ThreadBuilderPack bufferBuilders, TerrainRenderType renderType) {
        renderType = compactRenderTypes(renderType);
        return bufferBuilders.builder(renderType);
    }

    private TerrainRenderType compactRenderTypes(TerrainRenderType renderType) {
        if (Initializer.CONFIG.uniqueOpaqueLayer) {
            renderType = switch (renderType) {
                case SOLID, CUTOUT, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
                case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
            };
        } else {
            renderType = switch (renderType) {
                case SOLID, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
                case CUTOUT -> TerrainRenderType.CUTOUT;
                case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
            };
        }

        return renderType;
    }

    private <E extends BlockEntity> void handleBlockEntity(CompileResult compileResult, E blockEntity) {
        BlockEntityRenderer<E> blockEntityRenderer = Minecraft.getInstance().getBlockEntityRenderDispatcher().getRenderer(blockEntity);
        if (blockEntityRenderer != null) {
            compileResult.blockEntities.add(blockEntity);
            if (blockEntityRenderer.shouldRenderOffScreen(blockEntity)) {
                compileResult.globalBlockEntities.add(blockEntity);
            }
        }

    }
}
