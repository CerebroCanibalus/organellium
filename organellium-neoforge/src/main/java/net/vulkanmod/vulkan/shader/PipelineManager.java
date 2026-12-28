// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.shader;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.vulkanmod.render.pipeline.RenderPipeline;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

public abstract class PipelineManager {
    public VertexFormat TERRAIN_VERTEX_FORMAT;

    public static final String ROLE_TERRAIN_MAIN = "terrain.main";
    public static final String ROLE_TERRAIN_FADE = "terrain.fade";
    public static final String ROLE_SHADOW_TERRAIN = "terrain.shadow";
    public static final String ROLE_SHADOW_TINT = "terrain.shadow_tint";
    public static final String ROLE_MATERIAL = "terrain.material";

    public static final String PIPELINE_FAST_BLIT = "core.fast_blit";
    public static final String PIPELINE_RENDER_SCALE_BLIT = "core.render_scale_blit";
    public static final String PIPELINE_VSR_UPSCALE = "core.vsr_upscale";
    // [DELTA] DepthEdgeAA: present fullscreen guiado por depth resuelta 1x (lazy,
    // solo se construye con organellium.render.depthEdgeAA=true).
    public static final String PIPELINE_DEPTH_EDGE_PRESENT = "core.depth_edge_present";
    // [DELTA v13] MSAA + seleccion: resolve que lee las N muestras del color multi-sampled
    // (sampler2DMS) y selecciona una por pixel (lazy, solo con los modos MSAA).
    public static final String PIPELINE_MSAA_SELECT = "core.msaa_select";
    // [DELTA 2026-10-14] FXAA (tier BAJO): post-proceso espacial, port de HQAA (FXAA 3.11 con
    // luma por canal dominante + spans diagonales). Lazy: solo se compila si el tier corre.
    public static final String PIPELINE_FXAA = "core.fxaa";
    // [DELTA 2026-10-14] Cadena HQAA (tier MEDIA completo): los 3 pases de SMAA + la fusion.
    public static final String PIPELINE_SMAA_EDGE = "core.smaa_edge";
    public static final String PIPELINE_SMAA_WEIGHTS = "core.smaa_weights";
    public static final String PIPELINE_SMAA_BLEND = "core.smaa_blend";
    // [DELTA] L3-Vulkan: post-proceso Dual-Kawase (glow/bloom). Lazy: sin los flags
    // organellium.render.glow|bloom encendidos NUNCA se compila el SPIR-V.
    public static final String PIPELINE_KAWASE_DOWN = "core.kawase_down";
    public static final String PIPELINE_KAWASE_UP = "core.kawase_up";
    public static final String PIPELINE_KAWASE_COMPOSITE = "core.kawase_composite";
    public static final String PIPELINE_EXTERNAL_LOD = "core.external_lod";
    public static final String PIPELINE_EXTERNAL_LOD_TEXTURED = "core.external_lod_textured";
    public static final String PIPELINE_EXTERNAL_LOD_WATER = "core.external_lod_water";
    public static final String PIPELINE_EXTERNAL_LOD_WATER_TEXTURED = "core.external_lod_water_textured";
    public static final String PIPELINE_EXTERNAL_LOD_SOLID = "core.external_lod_solid";
    public static final String PIPELINE_EXTERNAL_LOD_TEXTURED_SOLID = "core.external_lod_textured_solid";
    // [DELTA] (2026-10-30) LA NIEBLA: el pase de pantalla completa que aplica la niebla a TODA la
    // imagen (docs/plans/niebla-gpu.md). Lazy: sin el flag organellium.fog.pas NUNCA se compila el
    // SPIR-V ni existe la variante en el camino.
    public static final String PIPELINE_NIEBLA = "core.niebla";
    // [DELTA] GRANO (2026-12-19): el pase de dither de cuantizacion del present (render/post).
    public static final String PIPELINE_GRANO = "core.grano";

    protected final Map<String, Function<TerrainRenderType, GraphicsPipeline>> terrainRoleProviders = new HashMap<>();
    private final Map<String, GraphicsPipeline> namedPipelines = new HashMap<>();

    protected Function<TerrainRenderType, GraphicsPipeline> shaderGetter;

    private ClassLoader resourceClassLoader;

    public abstract void init();

    public abstract void setDefaultShader();

    public final void setResourceClassLoader(ClassLoader resourceClassLoader) {
        this.resourceClassLoader = resourceClassLoader;
    }

    public final void initialize() {
        SPIRVUtils.withResourceClassLoader(resourceClassLoader, this::init);

        // [DELTA] (2026-10-28) Cierre de la ventana de la cache de SPIR-V: aqui ya se pidieron
        // todos los shaders de esta recarga, que es la unica granularidad util para leer el
        // acierto (una linea por recarga, no una por shader). (⌒‿⌒)
        SpirvCache.logSummary();
    }

    public void registerTerrainRole(String role, Function<TerrainRenderType, GraphicsPipeline> provider) {
        terrainRoleProviders.put(role, provider);
    }

    public RenderPipeline getPipeline(String role, TerrainRenderType renderType) {
        Function<TerrainRenderType, GraphicsPipeline> provider = terrainRoleProviders.get(role);
        if (provider == null)
            throw new IllegalStateException("No pipeline registered for role: " + role);
        return provider.apply(renderType);
    }

    public void registerPipeline(String key, GraphicsPipeline pipeline) {
        namedPipelines.put(key, pipeline);
    }

    public GraphicsPipeline getPipeline(String key) {
        return namedPipelines.get(key);
    }

    public void setTerrainVertexFormat(VertexFormat format) {
        TERRAIN_VERTEX_FORMAT = format;
    }

    public void setShaderGetter(Function<TerrainRenderType, GraphicsPipeline> consumer) {
        shaderGetter = consumer;
    }

    public void destroyPipelines() {
        PipelineRegistry.cleanUp();
    }
}
