// [DELTA] GRANO (2026-12-19) - Module: neoforge
//
// LA CADENA DEL GRANO: UN solo pase de pantalla completa que cuantiza la escena a 8 bits CON
// dither. Se engancha al present (`DefaultMainPass.resolveScaledFramebufferToSwapchain`) y
// devuelve la imagen ya granada para que el present de siempre la copie al swapchain.
//
// Contrato (mismo que HqaaChain/KawasePostChain):
//   - el caller CIERRA el render pass del mundo y deja la escena en SHADER_READ_ONLY;
//   - `correr()` crea los recursos LAZY, dibuja y deja el resultado en SHADER_READ_ONLY;
//   - si algo falla (shader o pipeline), devuelve null y el present sigue con la escena tal cual
//     (kill-switch suave: nunca un frame negro por culpa del grano).
//
// OJO (landmine de la casa, Kawase 2026-11-21): el pipeline se construye ANTES de bindear la
// textura (la primera compilacion mueve el selector de texturas) y los render targets llevan
// profundidad (`hasDepthAttachment = true`): sin ella el draw se perdia en silencio. (o_-)
package team.visceral.organellium.render.post;

import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
import static org.lwjgl.vulkan.VK10.VK_ATTACHMENT_STORE_OP_STORE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

/**
 * [DELTA] GRANO (2026-12-19) La cadena de un pase que ditheriza la escena antes del present. (^_^)
 */
public final class GranoChain {

    private static final GranoChain INSTANCE = new GranoChain();
    private static final Logger LOGGER = LogManager.getLogger("Volcanic");

    /** El target es RGBA8: ES AQUI donde se cuantiza (y donde el dither trabaja). (o_-) */
    private static final int FORMATO = VK_FORMAT_R8G8B8A8_UNORM;

    private int width = -1;
    private int height = -1;
    private Framebuffer fb;
    private RenderPass rp;
    private VulkanImage imagen;
    private boolean fallo;
    private boolean logueado;

    private GranoChain() {
    }

    public static GranoChain instance() {
        return INSTANCE;
    }

    /**
     * Corre el pase de grano sobre `escena` y devuelve la imagen resultante (en SHADER_READ_ONLY),
     * o `null` si el pase no esta disponible (el caller presenta la escena sin grano). (o_-)
     */
    public VulkanImage correr(VkCommandBuffer cb, VulkanImage escena) {
        if (fallo || escena == null) {
            return null;
        }
        int w = escena.width;
        int h = escena.height;
        if (w <= 0 || h <= 0) {
            return null;
        }
        asegurar(w, h);

        // El pipeline se construye ANTES de bindear la textura (ver cabecera). (o_-)
        GraphicsPipeline pipeline = pipelineLazy();
        if (pipeline == null) {
            fallo = true;
            return null;
        }

        Grano.fijarUniforms(w, h);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            imagen.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

            fb.beginRenderPass(cb, rp, stack);
            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();

            VTextureSelector.bindTexture(0, escena);
            net.vulkanmod.vulkan.util.DrawUtil.blit(pipeline);
            Renderer.getInstance().endRenderPass(cb);

            imagen.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        if (!logueado) {
            logueado = true;
            LOGGER.info("[grano] dither de cuantizacion activo escena={}x{} fuerza={} superficie=RGBA8 hdr={}",
                    width, height, Grano.fuerza(), Grano.hdr());
        }
        return imagen;
    }

    public void liberar() {
        if (rp != null) {
            rp.cleanUp();
            rp = null;
        }
        if (fb != null) {
            fb.cleanUp();
            fb = null;
        }
        imagen = null;
        width = -1;
        height = -1;
        fallo = false;
    }

    private void asegurar(int w, int h) {
        if (fb != null && width == w && height == h) {
            return;
        }
        if (rp != null) {
            rp.cleanUp();
            rp = null;
        }
        if (fb != null) {
            fb.cleanUp();
            fb = null;
        }
        fb = Framebuffer.builder(w, h, 1, true).setFormat(FORMATO).build();
        imagen = fb.getColorAttachment();
        RenderPass.Builder builder = RenderPass.builder(fb);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        rp = builder.build();
        width = w;
        height = h;
    }

    private static GraphicsPipeline pipelineLazy() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_GRANO);
        if (pipeline != null) {
            return pipeline;
        }
        try {
            PipelineRegistry.register(GranoPipeline.class);
            pipeline = PipelineRegistry.get(GranoPipeline.class);
            manager.registerPipeline(PipelineManager.PIPELINE_GRANO, pipeline);
        } catch (Throwable t) {
            LOGGER.error("[grano] no se pudo construir el pipeline ({})", t.toString());
            return null;
        }
        return pipeline;
    }
}
