package net.vulkanmod.rendergraph.radiance;

import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.sodium.SodiumShaderBridge;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.rendergraph.radiance.pipeline.*;
import net.vulkanmod.rendergraph.radiance.pipeline.composite.RadianceCompositePipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.lod.*;
import net.vulkanmod.rendergraph.radiance.pipeline.shadow.ShadowTerrainCutoutPipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.shadow.ShadowTerrainSolidPipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.shadow.ShadowTerrainTintPipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainEarlyZPipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainFadePipeline;
import net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainPipeline;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;

public class RadiancePipeline extends PipelineManager {
    private GraphicsPipeline terrainShaderEarlyZ, terrainShader, terrainFadeShader, fastBlitPipeline, renderScaleBlitPipeline, vsrUpscalePipeline, externalLodPipeline, externalLodTexturedPipeline, externalLodWaterPipeline, externalLodWaterTexturedPipeline, externalLodSolidPipeline, externalLodTexturedSolidPipeline;
    private GraphicsPipeline shadowTerrainSolidPipeline, shadowTerrainCutoutPipeline, shadowTerrainTintPipeline;
    private GraphicsPipeline materialPipeline;

    @Override
    public void init() {
        // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): formato de 16 B por defecto; kill-switch
        // `organellium.mesher.tamiz.v16=false` vuelve al de 20 B (debe coincidir con el define de
        // shaders fijado antes de `new Initializer`). (o_-)
        final boolean v16 = CustomVertexFormat.terrain16Activo();
        // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): el `define` se fija AQUI y no solo en el
        // setup del mod: `Renderer.init()` corre en el hilo de render ANTES de que llegue
        // `FMLClientSetupEvent` (medido: v16 02:45:00, onModSetup 02:45:02, worker) y los
        // pipelines ya compilan shaders en ese momento. (o_-)
        net.vulkanmod.vulkan.shader.SPIRVUtils.setTerrain16(v16);
        setTerrainVertexFormat(v16
                ? CustomVertexFormat.COMPRESSED_TERRAIN16 : CustomVertexFormat.COMPRESSED_TERRAIN);
        net.vulkanmod.Initializer.LOGGER.info(
                "[tamiz] v16 formato={} stride={} define={}", v16 ? "16B" : "20B",
                TERRAIN_VERTEX_FORMAT.getVertexSize(),
                net.vulkanmod.vulkan.shader.SPIRVUtils.orgDefines().contains("ORG_TERRAIN16"));
        createBasicPipelines();
        setDefaultShader();
        ThreadBuilderPack.defaultTerrainBuilderConstructor();
    }

    @Override
    public void setDefaultShader() {
        setShaderGetter(renderType -> terrainShader);
    }

    private void createBasicPipelines() {
        PipelineRegistry.register(
                TerrainPipeline.class,
                TerrainEarlyZPipeline.class,
                TerrainFadePipeline.class,
                FastBlitPipeline.class,
                RenderScaleBlitPipeline.class,
                VsrUpscalePipeline.class,
                VtuPresentPipeline.class,
                ShadowTerrainSolidPipeline.class,
                ShadowTerrainCutoutPipeline.class,
                ShadowTerrainTintPipeline.class,
                RadianceLightPipeline.class,
                RadianceReflectionPipeline.class,
                RadianceMaterialPipeline.class,
                RadianceGlassReflectionPipeline.class,
                RadianceCompositePipeline.class,
                RadianceAaPipeline.class,
                RadianceOpaqueTintPipeline.class
        );

        terrainShaderEarlyZ = PipelineRegistry.get(TerrainEarlyZPipeline.class);
        terrainShader = PipelineRegistry.get(TerrainPipeline.class);
        terrainFadeShader = PipelineRegistry.get(TerrainFadePipeline.class);
        fastBlitPipeline = PipelineRegistry.get(FastBlitPipeline.class);
        renderScaleBlitPipeline = PipelineRegistry.get(RenderScaleBlitPipeline.class);
        vsrUpscalePipeline = PipelineRegistry.get(VsrUpscalePipeline.class);
        shadowTerrainSolidPipeline = PipelineRegistry.get(ShadowTerrainSolidPipeline.class);
        shadowTerrainCutoutPipeline = PipelineRegistry.get(ShadowTerrainCutoutPipeline.class);
        shadowTerrainTintPipeline = PipelineRegistry.get(ShadowTerrainTintPipeline.class);
        materialPipeline = PipelineRegistry.get(RadianceMaterialPipeline.class);

        registerTerrainRole(ROLE_TERRAIN_MAIN, this::getTerrainShader);
        registerTerrainRole(ROLE_TERRAIN_FADE, renderType -> terrainFadeShader);
        registerTerrainRole(ROLE_SHADOW_TERRAIN, this::getShadowTerrainShader);
        registerTerrainRole(ROLE_SHADOW_TINT, renderType -> shadowTerrainTintPipeline);
        registerTerrainRole(ROLE_MATERIAL, renderType -> materialPipeline);

        registerPipeline(PIPELINE_FAST_BLIT, fastBlitPipeline);
        registerPipeline(PIPELINE_RENDER_SCALE_BLIT, renderScaleBlitPipeline);
        registerPipeline(PIPELINE_VSR_UPSCALE, vsrUpscalePipeline);

        PipelineRegistry.register(ExternalLodPipeline.class);
        externalLodPipeline = PipelineRegistry.get(ExternalLodPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD, externalLodPipeline);

        PipelineRegistry.register(ExternalLodTexturedPipeline.class);
        externalLodTexturedPipeline = PipelineRegistry.get(ExternalLodTexturedPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD_TEXTURED, externalLodTexturedPipeline);

        PipelineRegistry.register(ExternalLodWaterPipeline.class);
        externalLodWaterPipeline = PipelineRegistry.get(ExternalLodWaterPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD_WATER, externalLodWaterPipeline);

        PipelineRegistry.register(ExternalLodWaterTexturedPipeline.class);
        externalLodWaterTexturedPipeline = PipelineRegistry.get(ExternalLodWaterTexturedPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD_WATER_TEXTURED, externalLodWaterTexturedPipeline);

        PipelineRegistry.register(ExternalLodSolidPipeline.class);
        externalLodSolidPipeline = PipelineRegistry.get(ExternalLodSolidPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD_SOLID, externalLodSolidPipeline);

        PipelineRegistry.register(ExternalLodTexturedSolidPipeline.class);
        externalLodTexturedSolidPipeline = PipelineRegistry.get(ExternalLodTexturedSolidPipeline.class);
        registerPipeline(PIPELINE_EXTERNAL_LOD_TEXTURED_SOLID, externalLodTexturedSolidPipeline);
    }

    public GraphicsPipeline getTerrainShader(TerrainRenderType renderType) {
        GraphicsPipeline sodiumPipeline = SodiumShaderBridge.getPipeline(renderType);
        return sodiumPipeline != null ? sodiumPipeline : shaderGetter.apply(renderType);
    }

    public GraphicsPipeline getShadowTerrainShader(TerrainRenderType renderType) {
        return renderType == TerrainRenderType.SOLID ? shadowTerrainSolidPipeline : shadowTerrainCutoutPipeline;
    }
}
