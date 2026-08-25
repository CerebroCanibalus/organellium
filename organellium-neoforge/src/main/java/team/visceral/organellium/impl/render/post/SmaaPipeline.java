package team.visceral.organellium.impl.render.post;

import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL30C;

import team.visceral.organellium.impl.gl.GlObject;
import team.visceral.organellium.impl.gl.array.GlVertexArray;
import team.visceral.organellium.impl.gl.shader.GlProgram;
import team.visceral.organellium.impl.gl.shader.GlShader;
import team.visceral.organellium.impl.gl.shader.ShaderConstants;
import team.visceral.organellium.impl.gl.shader.ShaderLoader;
import team.visceral.organellium.impl.gl.shader.ShaderType;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformFloat4v;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformInt;
import team.visceral.organellium.impl.render.chunk.shader.ShaderBindingContext;

/**
 * SMAA (Subpixel Morphological Anti-Aliasing) post-processing pipeline.
 * <p>
 * Applies a 3-pass SMAA 1x filter: Edge Detection → Blending Weights → Neighborhood Blending.
 * Uses redmean color difference for edge detection (better than luma for Minecraft's flat colors).
 * </p>
 * <p>
 * FBO layout:
 * <ul>
 *   <li>Input: Minecraft's main framebuffer color texture (GL_RGBA8)</li>
 *   <li>edgesFbo: RG8 — horizontal/vertical edge intensity per pixel</li>
 *   <li>blendFbo: RGBA8 — 4-directional blend weights per pixel</li>
 *   <li>Output: Default framebuffer (0) — backbuffer</li>
 * </ul>
 * </p>
 */
// [DELTA] — Módulo SMAA: pipeline post-proceso SMAA 3-pass (edges→blend→weights).
// Crea los FBO/VAO/programas GL del paso, ejecuta los shaders sobre la imagen
// final y restaura el estado anterior. No hay cadena FBO formal todavía.
public class SmaaPipeline extends GlObject {

    // FBO handles
    private int edgesFbo = 0;
    private int edgesTexture = 0;
    private int blendFbo = 0;
    private int blendTexture = 0;

    // Shader programs
    private GlProgram<SmaaEdgePass> edgeProgram;
    private GlProgram<SmaaWeightPass> weightProgram;
    private GlProgram<SmaaBlendPass> blendProgram;

    // Fullscreen quad VAO (no vertex buffer — uses gl_VertexID)
    private GlVertexArray fullscreenVao;

    // Current viewport dimensions
    private int width, height;

    // Shader interface classes
    public static class SmaaEdgePass {
        public final GlUniformInt colorTex;
        public final GlUniformFloat4v rtMetrics;

        public SmaaEdgePass(ShaderBindingContext ctx) {
            this.colorTex = ctx.bindUniform("u_ColorTex", GlUniformInt::new);
            this.rtMetrics = ctx.bindUniform("u_RenderTargetMetrics", GlUniformFloat4v::new);
        }
    }

    public static class SmaaWeightPass {
        public final GlUniformInt edgesTex;
        public final GlUniformInt areaTex;
        public final GlUniformInt searchTex;
        public final GlUniformFloat4v rtMetrics;

        public SmaaWeightPass(ShaderBindingContext ctx) {
            this.edgesTex = ctx.bindUniform("u_EdgesTex", GlUniformInt::new);
            this.areaTex = ctx.bindUniform("u_AreaTex", GlUniformInt::new);
            this.searchTex = ctx.bindUniform("u_SearchTex", GlUniformInt::new);
            this.rtMetrics = ctx.bindUniform("u_RenderTargetMetrics", GlUniformFloat4v::new);
        }
    }

    public static class SmaaBlendPass {
        public final GlUniformInt colorTex;
        public final GlUniformInt blendTex;
        public final GlUniformFloat4v rtMetrics;

        public SmaaBlendPass(ShaderBindingContext ctx) {
            this.colorTex = ctx.bindUniform("u_ColorTex", GlUniformInt::new);
            this.blendTex = ctx.bindUniform("u_BlendWeightsTex", GlUniformInt::new);
            this.rtMetrics = ctx.bindUniform("u_RenderTargetMetrics", GlUniformFloat4v::new);
        }
    }

    // --- Lifecycle ---

    public void init(int width, int height) {
        this.width = width;
        this.height = height;

        // Create fullscreen quad VAO (attribute-less — vertex shader uses gl_VertexID)
        this.fullscreenVao = new GlVertexArray();

        // Create FBOs and their color attachments
        createFboTextures();
        compileShaders();
    }

    public void resize(int newWidth, int newHeight) {
        if (newWidth == this.width && newHeight == this.height) return;
        this.width = newWidth;
        this.height = newHeight;
        recreateFboTextures();
    }

    public void destroy() {
        if (edgesFbo != 0) {
            GL30C.glDeleteFramebuffers(edgesFbo);
            edgesFbo = 0;
        }
        if (edgesTexture != 0) {
            GL11.glDeleteTextures(edgesTexture);
            edgesTexture = 0;
        }
        if (blendFbo != 0) {
            GL30C.glDeleteFramebuffers(blendFbo);
            blendFbo = 0;
        }
        if (blendTexture != 0) {
            GL11.glDeleteTextures(blendTexture);
            blendTexture = 0;
        }
        if (fullscreenVao != null) {
            GL30C.glDeleteVertexArrays(fullscreenVao.handle());
            fullscreenVao = null;
        }
        if (edgeProgram != null) { edgeProgram.delete(); edgeProgram = null; }
        if (weightProgram != null) { weightProgram.delete(); weightProgram = null; }
        if (blendProgram != null) { blendProgram.delete(); blendProgram = null; }
    }

    // --- Apply SMAA to input texture ---

    /**
     * Applies SMAA to the given color texture and renders the result to the default framebuffer.
     *
     * @param colorTextureId OpenGL texture ID of the scene color (from Minecraft's main framebuffer)
     */
    public void apply(int colorTextureId) {
        if (!SmaaConfig.enabled() || this.edgeProgram == null) return;

        // NOTA: el pipeline asume el default framebuffer como destino final. No hay
        // cadena formal de post-procesos (FBO swap list) todavía — Fase 3 del plan.
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GlStateManager._viewport(0, 0, this.width, this.height);
        GlStateManager._disableDepthTest();
        GlStateManager._disableBlend();

        int oldProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int oldFbo = GL11C.glGetInteger(GL30C.GL_FRAMEBUFFER_BINDING);
        int oldVao = GL11C.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);

        float[] rtMetrics = new float[] {
            1.0f / this.width, 1.0f / this.height,
            (float) this.width, (float) this.height
        };

        // Pass 1: Edge Detection (colorTex → edgesFbo)
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, this.edgesFbo);
        GlStateManager._viewport(0, 0, this.width, this.height);
        edgeProgram.bind();
        edgeProgram.getInterface().colorTex.set(0);
        edgeProgram.getInterface().rtMetrics.set(rtMetrics);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        GlStateManager._bindTexture(colorTextureId);
        GL30C.glBindVertexArray(fullscreenVao.handle());
        GL11C.glDrawArrays(GL20C.GL_TRIANGLES, 0, 3);

        // Pass 2: Blending Weights (edgesTex → blendFbo)
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, this.blendFbo);
        GlStateManager._viewport(0, 0, this.width, this.height);
        weightProgram.bind();
        weightProgram.getInterface().edgesTex.set(0);
        weightProgram.getInterface().areaTex.set(1);
        weightProgram.getInterface().searchTex.set(2);
        weightProgram.getInterface().rtMetrics.set(rtMetrics);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        GlStateManager._bindTexture(this.edgesTexture);
        // ATENCIÓN: areaTex/searchTex se bindean a 0 (textura no cargada). El shader de
        // pesos necesita SMAA_AreaTex/SMAA_SearchTex reales para calidad completa; hoy
        // produce un resultado funcional pero subóptimo (sin área de búsqueda).
        GlStateManager._activeTexture(GL13C.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE2);
        GlStateManager._bindTexture(0);
        GL11C.glDrawArrays(GL20C.GL_TRIANGLES, 0, 3);

        // Pass 3: Neighborhood Blending (colorTex + blendTex → default FBO)
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GlStateManager._viewport(0, 0, this.width, this.height);
        blendProgram.bind();
        blendProgram.getInterface().colorTex.set(0);
        blendProgram.getInterface().blendTex.set(1);
        blendProgram.getInterface().rtMetrics.set(rtMetrics);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        GlStateManager._bindTexture(colorTextureId);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE1);
        GlStateManager._bindTexture(this.blendTexture);

        GL11C.glDrawArrays(GL20C.GL_TRIANGLES, 0, 3);

        // Restore state — via GlStateManager para mantener coherente el ProgramBindCache
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, oldFbo);
        GL30C.glBindVertexArray(oldVao);
        GlStateManager._glUseProgram(oldProgram);
    }

    // --- Internal ---

    private void createFboTextures() {
        // Edge detection output: RG8 (2 components × 8-bit)
        edgesTexture = GL11C.glGenTextures();
        GlStateManager._bindTexture(edgesTexture);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_RG8, this.width, this.height, 0,
                0x8227 /* GL_RG */, GL11C.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);

        edgesFbo = GL30C.glGenFramebuffers();
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, edgesFbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0,
                GL11C.GL_TEXTURE_2D, edgesTexture, 0);

        // Blend weights output: RGBA8 (4 directional weights)
        blendTexture = GL11C.glGenTextures();
        GlStateManager._bindTexture(blendTexture);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, this.width, this.height, 0,
                GL11.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);

        blendFbo = GL30C.glGenFramebuffers();
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, blendFbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0,
                GL11C.GL_TEXTURE_2D, blendTexture, 0);

        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
    }

    private void recreateFboTextures() {
        GL11.glDeleteTextures(edgesTexture);
        GL30C.glDeleteFramebuffers(edgesFbo);
        GL11.glDeleteTextures(blendTexture);
        GL30C.glDeleteFramebuffers(blendFbo);
        createFboTextures();
    }

    private void compileShaders() {
        // Edge detection
        ShaderConstants empty = ShaderConstants.builder().build();
        GlShader edgeFrag = ShaderLoader.loadShader(ShaderType.FRAGMENT,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_edges.fsh"),
                empty);
        GlShader fullscreenVert = ShaderLoader.loadShader(ShaderType.VERTEX,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/fullscreen_quad.vsh"),
                empty);

        edgeProgram = GlProgram.builder(
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_edges"))
                .attachShader(fullscreenVert)
                .attachShader(edgeFrag)
                .bindFragmentData("f_Edges", 0)
                .link(ctx -> new SmaaEdgePass(ctx));
        fullscreenVert.delete();
        edgeFrag.delete();

        // Blending weights
        fullscreenVert = ShaderLoader.loadShader(ShaderType.VERTEX,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/fullscreen_quad.vsh"),
                empty);
        GlShader weightFrag = ShaderLoader.loadShader(ShaderType.FRAGMENT,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_weights.fsh"),
                empty);

        weightProgram = GlProgram.builder(
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_weights"))
                .attachShader(fullscreenVert)
                .attachShader(weightFrag)
                .bindFragmentData("f_BlendWeights", 0)
                .link(ctx -> new SmaaWeightPass(ctx));
        fullscreenVert.delete();
        weightFrag.delete();

        // Neighborhood blending
        fullscreenVert = ShaderLoader.loadShader(ShaderType.VERTEX,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/fullscreen_quad.vsh"),
                empty);
        GlShader blendFrag = ShaderLoader.loadShader(ShaderType.FRAGMENT,
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_blend.fsh"),
                empty);

        blendProgram = GlProgram.builder(
                ResourceLocation.fromNamespaceAndPath("organellium", "post/smaa_blend"))
                .attachShader(fullscreenVert)
                .attachShader(blendFrag)
                .bindFragmentData("f_FragColor", 0)
                .link(ctx -> new SmaaBlendPass(ctx));
        fullscreenVert.delete();
        blendFrag.delete();
    }
}
