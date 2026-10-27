// [DELTA 2026-10-14] Cadena HQAA (SMAA + FXAA + fusion). Diseno y APIs verificadas:
// docs/architecture/hqaa-integration.md.
//
// Orden (el de HQAA):
//   mundo -> [1] smaa_edge -> edges (rg=bordes, b=luma, a=UMBRAL)
//         -> [2] smaa_weights (lee edges + AreaTex + SearchTex) -> weights
//         -> [3] fxaa (lee mundo + edges: usa el alfa del mapa como umbral = LA FUSION) -> temp
//         -> [4] smaa_blend (lee temp + weights) -> swapchain   [lo hace DrawUtil, en el present]
//
// Esta clase corre los 3 pases INTERMEDIOS; el 4to va al swapchain desde el present (que ya
// tiene su render pass abierto). El caller debe CERRAR su render pass antes de llamar aca.
package net.vulkanmod.render.aa;

import com.mojang.blaze3d.platform.NativeImage;
import net.vulkanmod.mixin.texture.image.NativeImageAccessor;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.io.InputStream;
import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.*;

public final class HqaaChain {

    private static final HqaaChain INSTANCE = new HqaaChain();

    public static HqaaChain instance() {
        return INSTANCE;
    }

    private HqaaChain() {
    }

    // Targets intermedios (se recrean si cambia el tamano).
    private VulkanImage edgesImage;
    private VulkanImage weightsImage;
    private VulkanImage tempImage;
    // [DELTA 2026-10-15] 4to target: la resolucion MSAA a 1x cuando el MSAA y la cadena
    // corren JUNTOS (MSAA 2x + SMAA/FXAA). El camino MSAA puro resuelve DIRECTO al swapchain
    // y retorna antes de blitToSwapchain; para combinar hay que resolver a un target 1x
    // intermedio y que la cadena lea ESE.
    private VulkanImage resolvedImage;
    private Framebuffer edgesFb;
    private Framebuffer weightsFb;
    private Framebuffer tempFb;
    private Framebuffer resolvedFb;
    private RenderPass edgesRp;
    private RenderPass weightsRp;
    private RenderPass tempRp;
    private RenderPass resolvedRp;
    private int width = -1;
    private int height = -1;

    // LUTs de SMAA (una sola vez).
    private VulkanImage areaTex;
    private VulkanImage searchTex;
    private boolean lutsTried;
    private boolean failed;
    private boolean logged;

    public VulkanImage tempImage() {
        return tempImage;
    }

    public VulkanImage weightsImage() {
        return weightsImage;
    }

    /** [DELTA 2026-10-14] Para el debug de bisecto: la salida del pase 1. */
    public VulkanImage edgesImage() {
        return edgesImage;
    }

    /** [DELTA 2026-10-15] El mundo ya resuelto a 1x cuando el MSAA y la cadena corren juntos. */
    public VulkanImage resolvedImage() {
        return resolvedImage;
    }

    public boolean failed() {
        return failed;
    }

    /**
     * Corre los 3 pases intermedios. El caller DEBE haber cerrado su render pass.
     * @return true si la cadena corrio completa (tempImage() y weightsImage() quedan listos).
     */
    public boolean runIntermediates(VkCommandBuffer cb, VulkanImage worldColor) {
        if (failed || worldColor == null) {
            return false;
        }
        int w = worldColor.width;
        int h = worldColor.height;
        if (w <= 0 || h <= 0) {
            return false;
        }

        ensureLuts();
        if (areaTex == null || searchTex == null) {
            failed = true;
            return false;
        }
        ensureTargets(w, h);
        if (edgesFb == null || weightsFb == null || tempFb == null || resolvedFb == null) {
            failed = true;
            return false;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // [1] bordes
            DepthEdgeUniforms.updateSmaaEdge(w, h);
            if (!drawPass(cb, stack, edgesImage, edgesFb, edgesRp,
                    PipelineManager.PIPELINE_SMAA_EDGE, SmaaEdgePipelineDef(), new VulkanImage[]{worldColor})) {
                return false;
            }
            // [2] pesos (lee edges + las 2 LUTs)
            DepthEdgeUniforms.updateSmaaWeights(w, h);
            if (!drawPass(cb, stack, weightsImage, weightsFb, weightsRp,
                    PipelineManager.PIPELINE_SMAA_WEIGHTS, SmaaWeightsPipelineDef(),
                    new VulkanImage[]{edgesImage, areaTex, searchTex})) {
                return false;
            }
            // [3] FXAA con el umbral del mapa de bordes (la fusion) -> temp
            DepthEdgeUniforms.updateFxaa();
            if (!drawPass(cb, stack, tempImage, tempFb, tempRp,
                    PipelineManager.PIPELINE_FXAA, FxaaPipelineDef(),
                    new VulkanImage[]{worldColor, edgesImage})) {
                return false;
            }
            logOnce(w, h);
            return true;
        }
    }

    // Los Class<?> van en metodos para no importar las clases de pipeline aca arriba
    // (el registro es LAZY y solo debe tocar estas clases si el tier corre).
    /**
     * [DELTA 2026-10-15] MSAA + cadena: resuelve las N muestras del color multi-sampled a un
     * target 1x para que la cadena pueda leerlo. Es EXACTAMENTE el mismo pipeline y los mismos
     * uniforms que el camino MSAA puro (blitMsaaSelectToScreen + updateMsaa), con UNA
     * diferencia: el render pass apunta a un framebuffer PROPIO en vez del swapchain. El camino
     * MSAA puro resuelve DIRECTO al swapchain y retorna antes de blitToSwapchain; por eso la
     * cadena nunca podia correr encima del MSAA.
     *
     * El caller debe haber CERRADO su render pass. Deja el target en SHADER_READ_ONLY.
     *
     * @return el target 1x ya resuelto, o null si no se pudo. Con null NO se abrio ningun
     *         render pass: el caller puede caer sin riesgo al camino MSAA puro de siempre.
     */
    public VulkanImage resolveMsaa(VkCommandBuffer cb, MemoryStack stack, VulkanImage msaaColor,
                                   VulkanImage msaaDepth, VulkanImage resolvedDepth,
                                   VulkanImage msaaNormal) {
        if (failed || msaaColor == null) {
            return null;
        }
        int w = msaaColor.width;
        int h = msaaColor.height;
        if (w <= 0 || h <= 0) {
            return null;
        }
        ensureTargets(w, h);
        if (resolvedFb == null || resolvedImage == null) {
            return null;
        }

        // Entradas a SHADER_READ_ONLY FUERA del render pass. La depth MSAA va a
        // DEPTH_STENCIL_READ_ONLY porque se samplea con sampler2DMS: si no, la lectura es
        // basura (todo cielo) -- mismo landmine que el camino MSAA puro ya documenta.
        msaaColor.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        if (msaaDepth != null) {
            msaaDepth.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL);
        }
        if (msaaNormal != null) {
            msaaNormal.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        resolvedImage.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        resolvedFb.beginRenderPass(cb, resolvedRp, stack);
        Renderer.clearViewportScale();
        Renderer.resetViewport();
        Renderer.resetScissor();

        VTextureSelector.bindTexture(0, msaaColor);
        VTextureSelector.bindTexture(1, msaaDepth != null ? msaaDepth : VTextureSelector.getWhiteTexture());
        VTextureSelector.bindTexture(2, resolvedDepth != null ? resolvedDepth : VTextureSelector.getWhiteTexture());
        VTextureSelector.bindTexture(3, msaaNormal != null ? msaaNormal : VTextureSelector.getWhiteTexture());

        // Mismos uniforms que el camino MSAA puro. Con el gate dormido (default de producto) el
        // shader PROMEDIA las N muestras = el "Alto" que el General midio como "se ve perfecto".
        DepthEdgeUniforms.updateMsaa();
        net.vulkanmod.vulkan.util.DrawUtil.blitMsaaSelectToScreen();
        Renderer.getInstance().endRenderPass(cb);

        resolvedImage.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        return resolvedImage;
    }

    private static Class<? extends net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition> SmaaEdgePipelineDef() {
        return net.vulkanmod.rendergraph.radiance.pipeline.SmaaEdgePipeline.class;
    }

    private static Class<? extends net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition> SmaaWeightsPipelineDef() {
        return net.vulkanmod.rendergraph.radiance.pipeline.SmaaWeightsPipeline.class;
    }

    private static Class<? extends net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition> FxaaPipelineDef() {
        return net.vulkanmod.rendergraph.radiance.pipeline.FxaaPipeline.class;
    }

    private void logOnce(int w, int h) {
        if (logged) {
            return;
        }
        logged = true;
        org.apache.logging.log4j.LogManager.getLogger("Volcanic").info(
                "[HQAA] cadena SMAA+FXAA corriendo ({}x{}): edges -> weights -> FXAA(fusion) -> blend",
                w, h);
    }

    /**
     * Un pase: transiciona entradas y salida FUERA del render pass, dibuja el fullscreen
     * triangle y deja la salida en SHADER_READ_ONLY.
     */
    private boolean drawPass(VkCommandBuffer cb, MemoryStack stack, VulkanImage target, Framebuffer fb,
                             RenderPass rp, String pipelineName,
                             Class<? extends net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition> defClass,
                             VulkanImage[] inputs) {
        try (MemoryStack inner = MemoryStack.stackPush()) {
            for (int i = 0; i < inputs.length; i++) {
                inputs[i].transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            target.transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        }

        fb.beginRenderPass(cb, rp, stack);
        Renderer.clearViewportScale();
        Renderer.resetViewport();
        Renderer.resetScissor();

        for (int i = 0; i < inputs.length; i++) {
            VTextureSelector.bindTexture(i, inputs[i]);
        }

        GraphicsPipeline pipeline = pipelineLazy(pipelineName, defClass);
        if (pipeline == null) {
            Renderer.getInstance().endRenderPass(cb);
            return false;
        }

        // CRITICO: usar DrawUtil.blit (no un bind+draw a mano). blit fija depthTest/depthMask
        // OFF, blend OFF y colorMask a ALL. Sin eso el colorMask puede quedar en 0 arrastrado
        // de un pase previo y el draw NO ESCRIBE NADA => el target queda NEGRO (bug medido:
        // "veo todo negro" con la cadena corriendo y el log limpio). blit hace bindGraphics-
        // Pipeline + uploadAndBindUBOs + vkCmdDraw(3) con ese estado.
        net.vulkanmod.vulkan.util.DrawUtil.blit(pipeline);
        Renderer.getInstance().endRenderPass(cb);

        try (MemoryStack inner = MemoryStack.stackPush()) {
            target.transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        return true;
    }

    private static GraphicsPipeline pipelineLazy(String name,
                                                Class<? extends net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition> defClass) {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(name);
        if (pipeline != null) {
            return pipeline;
        }
        try {
            PipelineRegistry.register(defClass);
            pipeline = PipelineRegistry.get(defClass);
            manager.registerPipeline(name, pipeline);
        } catch (Throwable t) {
            DepthEdgeAA.logPipelineFailure(t);
            return null;
        }
        return pipeline;
    }

    // ------------------------------------------------------------------ recursos

    private void ensureTargets(int w, int h) {
        if (edgesFb != null && width == w && height == h) {
            return;
        }
        freeTargets();

        // CRITICO: las imagenes son las DEL FRAMEBUFFER (getColorAttachment), NO imagenes
        // propias. Framebuffer.builder(...).build() crea su propia imagen de color: crear otra
        // aparte deja el draw escribiendo en la del FB y la lectura en una huerfana => NEGRO en
        // todas las etapas (bug medido: "todo negro" con el log limpio y el bisecto en negro).
        edgesFb = Framebuffer.builder(w, h, 1, false).setFormat(VK_FORMAT_R8G8B8A8_UNORM).build();
        weightsFb = Framebuffer.builder(w, h, 1, false).setFormat(VK_FORMAT_R8G8B8A8_UNORM).build();
        tempFb = Framebuffer.builder(w, h, 1, false).setFormat(VK_FORMAT_R8G8B8A8_UNORM).build();
        resolvedFb = Framebuffer.builder(w, h, 1, false).setFormat(VK_FORMAT_R8G8B8A8_UNORM).build();

        edgesImage = edgesFb.getColorAttachment();
        weightsImage = weightsFb.getColorAttachment();
        tempImage = tempFb.getColorAttachment();
        resolvedImage = resolvedFb.getColorAttachment();

        // LOAD (no CLEAR): cada target se escribe completo por su pase.
        edgesRp = passFor(edgesFb);
        weightsRp = passFor(weightsFb);
        tempRp = passFor(tempFb);
        resolvedRp = passFor(resolvedFb);

        width = w;
        height = h;
    }

    private static RenderPass passFor(Framebuffer fb) {
        RenderPass.Builder builder = RenderPass.builder(fb);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        return builder.build();
    }

    private void freeTargets() {
        // Las imagenes son del framebuffer: su cleanUp las libera. NO liberarlas por separado.
        if (edgesRp != null) edgesRp.cleanUp();
        if (weightsRp != null) weightsRp.cleanUp();
        if (tempRp != null) tempRp.cleanUp();
        if (resolvedRp != null) resolvedRp.cleanUp();
        if (edgesFb != null) edgesFb.cleanUp();
        if (weightsFb != null) weightsFb.cleanUp();
        if (tempFb != null) tempFb.cleanUp();
        if (resolvedFb != null) resolvedFb.cleanUp();
        edgesRp = weightsRp = tempRp = resolvedRp = null;
        edgesFb = weightsFb = tempFb = resolvedFb = null;
        edgesImage = weightsImage = tempImage = resolvedImage = null;
        width = -1;
        height = -1;
    }

    /** Carga las 2 LUTs de SMAA desde los recursos del mod (una sola vez). */
    private void ensureLuts() {
        if (lutsTried) {
            return;
        }
        lutsTried = true;
        try {
            areaTex = loadLut("/assets/vulkanmod/textures/aa/AreaTex.png");
            searchTex = loadLut("/assets/vulkanmod/textures/aa/SearchTex.png");
        } catch (Throwable t) {
            org.apache.logging.log4j.LogManager.getLogger("Volcanic").error(
                    "[HQAA] no se pudieron cargar las LUTs de SMAA: {}", t.toString());
            areaTex = null;
            searchTex = null;
        }
    }

    private static VulkanImage loadLut(String resourcePath) throws Exception {
        try (InputStream in = HqaaChain.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("recurso ausente: " + resourcePath);
            }
            NativeImage image = NativeImage.read(in);
            int w = image.getWidth();
            int h = image.getHeight();
            long ptr = ((NativeImageAccessor) (Object) image).getPixels();
            ByteBuffer pixels = MemoryUtil.memByteBuffer(ptr, w * h * 4);

            VulkanImage vk = VulkanImage.builder(w, h)
                    .setFormat(NativeImage.InternalGlFormat.RGBA)
                    .setLinearFiltering(false)
                    .setClamp(true)
                    .createVulkanImage();
            vk.uploadSubTextureAsync(0, w, h, 0, 0, 0, 0, w, pixels);
            image.close();
            return vk;
        }
    }
}
