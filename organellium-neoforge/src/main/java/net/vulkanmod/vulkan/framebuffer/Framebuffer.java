// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.framebuffer;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2LongArrayMap;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.apache.commons.lang3.Validate;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.Arrays;

import static net.vulkanmod.vulkan.Vulkan.DYNAMIC_RENDERING;
import static org.lwjgl.vulkan.VK10.*;

public class Framebuffer {
    public static final int DEFAULT_FORMAT = VK_FORMAT_R8G8B8A8_UNORM;

//    private long id;

    protected int format;
    protected int format2;
    protected int depthFormat;
    protected int width, height;
    protected boolean linearFiltering;
    protected boolean depthLinearFiltering;
    protected int attachmentCount;

    boolean hasColorAttachment;
    boolean hasDepthAttachment;

    private VulkanImage colorAttachment;
    private VulkanImage colorAttachment2;
    protected VulkanImage depthAttachment;

    // [DELTA] U1 R4: muestras MSAA (Gaussian AA). msaaColor/msaaColor2/msaaDepth son
    // las imagenes multi-sampled; colorAttachment/depthAttachment quedan como
    // target de RESOLVE (1x, sampleables) en el camino MSAA.
    protected int samples = 1;
    protected VulkanImage msaaColor;
    protected VulkanImage msaaColor2;
    protected VulkanImage msaaDepth;

    private final ObjectArrayList<RenderPass> renderPasses = new ObjectArrayList<>();

    private final Reference2LongArrayMap<RenderPass> framebufferIds = new Reference2LongArrayMap<>();

    //SwapChain
    protected Framebuffer() {}

    public Framebuffer(Builder builder) {
        this.format = builder.format;
        this.format2 = builder.format2;
        this.depthFormat = builder.depthFormat;
        this.width = builder.width;
        this.height = builder.height;
        this.linearFiltering = builder.linearFiltering;
        this.depthLinearFiltering = builder.depthLinearFiltering;
        this.hasColorAttachment = builder.hasColorAttachment;
        this.hasDepthAttachment = builder.hasDepthAttachment;
        this.samples = builder.samples;

        if (builder.createImages)
            this.createImages();
        else {
            this.colorAttachment = builder.colorAttachment;
            this.depthAttachment = builder.depthAttachment;
        }
    }

    public void addRenderPass(RenderPass renderPass) {
        this.renderPasses.add(renderPass);
    }

    public void createImages() {
        if (this.hasColorAttachment) {
            this.colorAttachment = VulkanImage.builder(this.width, this.height)
                    .setFormat(format)
                    .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .setLinearFiltering(linearFiltering)
                    .setClamp(true)
                    .createVulkanImage();
        }

        if (this.format2 != 0) {
            this.colorAttachment2 = VulkanImage.builder(this.width, this.height)
                    .setFormat(format2)
                    .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .setLinearFiltering(false)
                    .setClamp(true)
                    .createVulkanImage();
        }

        if (this.hasDepthAttachment) {
            this.depthAttachment = VulkanImage.createDepthImage(depthFormat, this.width, this.height,
                    VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    depthLinearFiltering, true);

            this.attachmentCount++;
        }

        // [DELTA] U1 R4: imagenes MSAA (Gaussian AA). Uso SOLO attachment (nunca
        // SAMPLED); los logicos de arriba quedan como target de resolve 1x.
        if (this.samples > 1) {
            if (this.hasColorAttachment) {
                // [DELTA v13] MSAA+seleccion: msaaColor ADEMAS es sampleable (sampler2DMS)
                // para el resolve por SELECCION (en vez del AVERAGE de pResolveAttachments).
                this.msaaColor = VulkanImage.builder(this.width, this.height)
                        .setFormat(format)
                        .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT)
                        .setSamples(this.samples)
                        .setSampleableMsaa(true)
                        .createVulkanImage();
            }

            if (this.format2 != 0) {
                // [DELTA PlaneEdgeAA 2026-10-14] msaaColor2 ADEMAS es sampleable
                // (sampler2DMS): el resolve lee la IDENTIDAD DE PLANO por muestra (el
                // resolve automatico PROMEDIA, y en un pixel mezclado hoja/fondo el
                // promedio seria un plano basura; por muestra es el valor real).
                this.msaaColor2 = VulkanImage.builder(this.width, this.height)
                        .setFormat(format2)
                        .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT)
                        .setSamples(this.samples)
                        .setSampleableMsaa(true)
                        .createVulkanImage();
            }

            if (this.hasDepthAttachment) {
                // [DELTA v13] msaaDepth ADEMAS sampleable: el discriminador lee las MUESTRAS
                // de profundidad (sampler2DMS) para distinguir costura coplanar (misma depth)
                // de borde real (depth distinta). Requiere storeOp STORE (ya lo fija
                // buildRenderPasses) y TRANSICION a DEPTH_STENCIL_READ_ONLY al samplearla.
                this.msaaDepth = VulkanImage.createDepthImage(depthFormat, this.width, this.height,
                        VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        this.samples, false, true);
            }
        }
    }

    public void resize(int newWidth, int newHeight) {
        this.width = newWidth;
        this.height = newHeight;

        this.cleanUp();

        this.createImages();
    }

    private long createFramebuffer(RenderPass renderPass) {

        try (MemoryStack stack = MemoryStack.stackPush()) {

            LongBuffer attachments;
            if (colorAttachment == null) {
                throw new IllegalStateException();
            }
            // [DELTA] U1 R4: en MSAA el orden DEBE ser identico al de
            // RenderPass.createRenderPass: primero los multi-sampled, despues los
            // de resolve (1x). Con samples=1 el orden clasico NO cambia.
            else if (this.samples > 1 && colorAttachment2 != null && msaaDepth != null && depthAttachment != null) {
                attachments = stack.longs(msaaColor.getAttachmentView(), msaaColor2.getAttachmentView(), msaaDepth.getAttachmentView(),
                        colorAttachment.getAttachmentView(), colorAttachment2.getAttachmentView(), depthAttachment.getAttachmentView());
            } else if (this.samples > 1 && colorAttachment2 != null && depthAttachment != null) {
                attachments = stack.longs(msaaColor.getAttachmentView(), msaaDepth.getAttachmentView(),
                        colorAttachment.getAttachmentView(), colorAttachment2.getAttachmentView(), depthAttachment.getAttachmentView());
            } else if (this.samples > 1 && colorAttachment2 != null) {
                attachments = stack.longs(msaaColor.getAttachmentView(), msaaColor2.getAttachmentView(),
                        colorAttachment.getAttachmentView(), colorAttachment2.getAttachmentView());
            } else if (this.samples > 1 && depthAttachment != null) {
                attachments = stack.longs(msaaColor.getAttachmentView(), msaaDepth.getAttachmentView(),
                        colorAttachment.getAttachmentView(), depthAttachment.getAttachmentView());
            } else if (this.samples > 1) {
                attachments = stack.longs(msaaColor.getAttachmentView(), colorAttachment.getAttachmentView());
            } else if (colorAttachment2 != null && depthAttachment != null) {
                attachments = stack.longs(colorAttachment.getAttachmentView(), colorAttachment2.getAttachmentView(), depthAttachment.getAttachmentView());
            } else if (colorAttachment2 != null) {
                attachments = stack.longs(colorAttachment.getAttachmentView(), colorAttachment2.getAttachmentView());
            } else if (depthAttachment != null) {
                attachments = stack.longs(colorAttachment.getAttachmentView(), depthAttachment.getAttachmentView());
            } else {
                attachments = stack.longs(colorAttachment.getAttachmentView());
            }

            LongBuffer pFramebuffer = stack.mallocLong(1);

            VkFramebufferCreateInfo framebufferInfo = VkFramebufferCreateInfo.calloc(stack);
            framebufferInfo.sType$Default();
            framebufferInfo.renderPass(renderPass.getId());
            framebufferInfo.width(this.width);
            framebufferInfo.height(this.height);
            framebufferInfo.layers(1);
            framebufferInfo.pAttachments(attachments);

            if (VK10.vkCreateFramebuffer(Vulkan.getVkDevice(), framebufferInfo, null, pFramebuffer) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create framebuffer");
            }

            return pFramebuffer.get(0);
        }
    }

    public void beginRenderPass(VkCommandBuffer commandBuffer, RenderPass renderPass, MemoryStack stack) {
        if (!DYNAMIC_RENDERING) {
            long framebufferId = this.getFramebufferId(renderPass);
            renderPass.beginRenderPass(commandBuffer, framebufferId, stack);
        } else {
            renderPass.beginDynamicRendering(commandBuffer, stack);
        }

        Renderer.getInstance().setBoundRenderPass(renderPass);
        Renderer.getInstance().setBoundFramebuffer(this);

        Renderer.setViewport(0, 0, this.width, this.height);
        Renderer.setScissor(0, 0, this.width, this.height);
    }

    protected long getFramebufferId(RenderPass renderPass) {
        return this.framebufferIds.computeIfAbsent(renderPass, renderPass1 -> createFramebuffer(renderPass));
    }

    public VkViewport.Buffer viewport(MemoryStack stack) {
        VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
        viewport.x(0.0f);
        viewport.y(this.height);
        viewport.width(this.width);
        viewport.height(-this.height);
        viewport.minDepth(0.0f);
        viewport.maxDepth(1.0f);

        return viewport;
    }

    public VkRect2D.Buffer scissor(MemoryStack stack) {
        VkRect2D.Buffer scissor = VkRect2D.malloc(1, stack);
        scissor.offset().set(0, 0);
        scissor.extent().set(this.width, this.height);

        return scissor;
    }

    public void cleanUp() {
        cleanUp(true);
    }

    public void cleanUp(boolean cleanImages) {
        if (cleanImages) {
            if (this.colorAttachment != null)
                this.colorAttachment.free();

            if (this.colorAttachment2 != null)
                this.colorAttachment2.free();

            if (this.depthAttachment != null)
                this.depthAttachment.free();

            // [DELTA] U1 R4: liberation de las imagenes MSAA (resize/disposal siguen
            // el mismo patron que los attachments logicos).
            if (this.msaaColor != null) {
                this.msaaColor.free();
                this.msaaColor = null;
            }
            if (this.msaaColor2 != null) {
                this.msaaColor2.free();
                this.msaaColor2 = null;
            }
            if (this.msaaDepth != null) {
                this.msaaDepth.free();
                this.msaaDepth = null;
            }
        }

        final VkDevice device = Vulkan.getVkDevice();
        final var ids = framebufferIds.values().toLongArray();

        MemoryManager.getInstance().addFrameOp(
                () -> Arrays.stream(ids).forEach(id ->
                        vkDestroyFramebuffer(device, id, null))
        );


        framebufferIds.clear();
    }

    public long getDepthImageView() {
        return depthAttachment.getImageView();
    }

    public VulkanImage getDepthAttachment() {
        return depthAttachment;
    }

    public VulkanImage getColorAttachment() {
        return colorAttachment;
    }

    public VulkanImage getColorAttachment2() {
        return colorAttachment2;
    }

    // [DELTA] U1 R4: acceso a las muestras MSAA (los3 multi-sampled; null en 1x).
    public int getSamples() {
        return this.samples;
    }

    public void setSamples(int samples) {
        this.samples = samples;
    }

    public VulkanImage getMsaaColor() {
        return this.msaaColor;
    }

    public VulkanImage getMsaaColor2() {
        return this.msaaColor2;
    }

    public VulkanImage getMsaaDepth() {
        return this.msaaDepth;
    }

    public int getColorAttachmentCount() {
        return this.colorAttachment2 != null ? 2 : (this.colorAttachment != null ? 1 : 0);
    }

    public int getWidth() {
        return this.width;
    }

    public int getHeight() {
        return this.height;
    }

    public int getFormat() {
        return this.format;
    }

    // [DELTA] dynamic-as-base: formato del 2do color attachment (0 = no hay). Necesario
    // porque en KHR el pipeline declara sus formatos de attachment (VkRenderingCreateInfo).
    public int getFormat2() {
        return this.format2;
    }

    public int getDepthFormat() {
        return this.depthFormat;
    }

    public static Builder builder(int width, int height, int colorAttachments, boolean hasDepthAttachment) {
        return new Builder(width, height, colorAttachments, hasDepthAttachment);
    }

    public static Builder builder(VulkanImage colorAttachment, VulkanImage depthAttachment) {
        return new Builder(colorAttachment, depthAttachment);
    }

    public static class Builder {
        final boolean createImages;
        final int width, height;
        int format, format2, depthFormat;

        VulkanImage colorAttachment;
        VulkanImage depthAttachment;

//        int colorAttachments;
        boolean hasColorAttachment;
        boolean hasDepthAttachment;

        boolean linearFiltering;
        boolean depthLinearFiltering;

        // [DELTA] U1 R4: samples MSAA por frame (1 = vanilla).
        int samples = 1;

        public Builder(int width, int height, int colorAttachments, boolean hasDepthAttachment) {
            Validate.isTrue(colorAttachments > 0 || hasDepthAttachment, "At least 1 attachment needed");

            //TODO multi color attachments
            Validate.isTrue(colorAttachments <= 1, "Not supported");

            this.createImages = true;
            this.format = DEFAULT_FORMAT;
            this.depthFormat = Vulkan.getDefaultDepthFormat();
            this.linearFiltering = true;
            this.depthLinearFiltering = false;

            this.width = width;
            this.height = height;
            this.hasColorAttachment = colorAttachments == 1;
            this.hasDepthAttachment = hasDepthAttachment;
        }

        public Builder(VulkanImage colorAttachment, VulkanImage depthAttachment) {
            this.createImages = false;
            this.colorAttachment = colorAttachment;
            this.depthAttachment = depthAttachment;

            this.format = colorAttachment.format;

            this.width = colorAttachment.width;
            this.height = colorAttachment.height;
            this.hasColorAttachment = true;
            this.hasDepthAttachment = depthAttachment != null;

            this.depthFormat = this.hasDepthAttachment ? depthAttachment.format : 0;
            this.linearFiltering = true;
            this.depthLinearFiltering = false;
        }

        public Framebuffer build() {
            return new Framebuffer(this);
        }

        public Builder setFormat(int format) {
            this.format = format;

            return this;
        }

        public Builder setColorAttachment2Format(int format) {
            this.format2 = format;

            return this;
        }

        public Builder setLinearFiltering(boolean b) {
            this.linearFiltering = b;

            return this;
        }

        public Builder setDepthFormat(int format) {
            this.depthFormat = format;

            return this;
        }

        public Builder setDepthLinearFiltering(boolean b) {
            this.depthLinearFiltering = b;

            return this;
        }

        // [DELTA] U1 R4: MSAA - decide las imagenes MSAA del framebuffer.
        public Builder setSamples(int samples) {
            this.samples = samples;

            return this;
        }

    }
}
