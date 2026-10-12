// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.gl.attribute.GlVertexFormat;
import team.visceral.organellium.impl.gl.device.CommandList;
import team.visceral.organellium.impl.gl.device.RenderDevice;
import team.visceral.organellium.impl.gl.shader.*;
import team.visceral.organellium.impl.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.impl.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.impl.render.chunk.shader.*;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkMeshAttribute;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;
import net.minecraft.resources.ResourceLocation;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public abstract class ShaderChunkRenderer implements ChunkRenderer {
    private static final Set<String> LOGGED_SHADER_VARIANTS = Collections.newSetFromMap(new ConcurrentHashMap<>());

    // Q-1: flag de SESION (REQUIRES_GAME_RESTART como las opciones del menu) ->
    // leerlo una vez; entra a la clave de cache del programa via ChunkShaderOptions.
    private static final boolean SUN_DIRECTIONAL = Boolean.getBoolean("organellium.render.sunDirectional");

    private final Map<ChunkShaderOptions, GlProgram<ChunkShaderInterface>> programs = new Object2ObjectOpenHashMap<>();

    protected final ChunkVertexType vertexType;
    protected final GlVertexFormat<ChunkMeshAttribute> vertexFormat;

    protected final RenderDevice device;

    protected GlProgram<ChunkShaderInterface> activeProgram;

    public ShaderChunkRenderer(RenderDevice device, ChunkVertexType vertexType) {
        this.device = device;
        this.vertexType = vertexType;
        this.vertexFormat = vertexType.getVertexFormat();
    }

    protected GlProgram<ChunkShaderInterface> compileProgram(ChunkShaderOptions options) {
        GlProgram<ChunkShaderInterface> program = this.programs.get(options);

        if (program == null) {
            this.programs.put(options, program = this.createShader("blocks/block_layer_opaque", options));
        }

        return program;
    }

    private GlProgram<ChunkShaderInterface> createShader(String path, ChunkShaderOptions options) {
        ShaderConstants constants = options.constants();

        if (RenderPipelineProfiler.getInstance().isLightDebug()) {
            String variantKey = options.toString() + " -> " + constants.getDefineStrings();
            if (LOGGED_SHADER_VARIANTS.add(variantKey)) {
                Organellium.logger().info("[LightDebug] Compiling chunk shader variant: {} with constants: {}",
                        options, constants.getDefineStrings());
            }
        }

        GlShader vertShader = ShaderLoader.loadShader(ShaderType.VERTEX,
                ResourceLocation.fromNamespaceAndPath(Organellium.MODID, path + ".vsh"), constants);

        GlShader fragShader = ShaderLoader.loadShader(ShaderType.FRAGMENT,
                ResourceLocation.fromNamespaceAndPath(Organellium.MODID, path + ".fsh"), constants);

        try {
            return GlProgram.builder(ResourceLocation.fromNamespaceAndPath(Organellium.MODID, "chunk_shader"))
                    .attachShader(vertShader)
                    .attachShader(fragShader)
                    .bindAttribute("a_PosId", ChunkShaderBindingPoints.ATTRIBUTE_POSITION_ID)
                    .bindAttribute("a_Color", ChunkShaderBindingPoints.ATTRIBUTE_COLOR)
                    .bindAttribute("a_TexCoord", ChunkShaderBindingPoints.ATTRIBUTE_BLOCK_TEXTURE)
                    .bindAttribute("a_LightCoord", ChunkShaderBindingPoints.ATTRIBUTE_LIGHT_TEXTURE)
                    .bindFragmentData("fragColor", ChunkShaderBindingPoints.FRAG_COLOR)
                    .link((shader) -> new ChunkShaderInterface(shader, options));
        } finally {
            vertShader.delete();
            fragShader.delete();
        }
    }

    protected void begin(TerrainRenderPass pass, boolean indirectDraw) {
        pass.startDrawing();

        ChunkShaderOptions options = new ChunkShaderOptions(ChunkFogMode.SMOOTH, pass, this.vertexType, indirectDraw,
                RenderPipelineProfiler.getInstance().isLightDebug(), SUN_DIRECTIONAL);

        this.activeProgram = this.compileProgram(options);
        this.activeProgram.bind();
        this.activeProgram.getInterface()
                .setupState();
    }

    /**
     * Legacy entry point that compiles the shader without indirect-draw constants.
     */
    protected void begin(TerrainRenderPass pass) {
        this.begin(pass, false);
    }

    protected void end(TerrainRenderPass pass) {
        this.activeProgram.unbind();
        this.activeProgram = null;

        pass.endDrawing();
    }

    @Override
    public void delete(CommandList commandList) {
        this.programs.values()
                .forEach(GlProgram::delete);
    }

    @Override
    public ChunkVertexType getVertexType() {
        return this.vertexType;
    }
}
