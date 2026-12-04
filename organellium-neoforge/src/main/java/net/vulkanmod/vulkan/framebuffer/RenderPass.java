// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.framebuffer;

import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;

public class RenderPass {
    Framebuffer framebuffer;
    long id;

    private static int creations;

    public static int consumeCreations() {
        int value = creations;
        creations = 0;
        return value;
    }

    final int attachmentCount;
    private final int compatibilityKey;
    private final int colorFormat;
    private final int colorFormat2;
    private final int depthAttachmentFormat;
    private final int colorFinalLayout;
    private final int depthFinalLayout;
    private final int fbColorAttachmentCount;
    private final int fbDepthFormat;
    // [DELTA] U1 R4: samples MSAA leidos del framebuffer (parte de la clave de
    // compatibilidad: sin esto los VkFramebuffer cacheados colisionan entre 1x y Nx).
    private final int msaaSamples;
    AttachmentInfo colorAttachmentInfo;
    AttachmentInfo colorAttachmentInfo2;
    AttachmentInfo depthAttachmentInfo;

    private static int formatOf(AttachmentInfo info) {
        return info != null ? info.format : VK_FORMAT_UNDEFINED;
    }

    private static int finalLayoutOf(AttachmentInfo info) {
        return info != null ? info.finalLayout : VK_IMAGE_LAYOUT_UNDEFINED;
    }

    private static int colorAttachmentCountOf(Framebuffer framebuffer) {
        return framebuffer != null ? framebuffer.getColorAttachmentCount() : 0;
    }

    private static int depthFormatOf(Framebuffer framebuffer) {
        return framebuffer != null ? framebuffer.getDepthFormat() : VK_FORMAT_UNDEFINED;
    }

    public int getCompatibilityKey() {
        return this.compatibilityKey;
    }

    // [DELTA 2026-10-14] sampleCount con el que se construyo este pass (capturado en el
    // constructor). Lo usa DefaultMainPass para detectar STALEZ: si el framebuffer cambio
    // de muestras (cambio de nivel de AA en vivo) el pass viejo bindearia
    // getMsaaColor() == null => NPE (crash-2026-10-14_14.29.22-client.txt).
    public int getMsaaSamples() {
        return this.msaaSamples;
    }

    public static boolean compatible(RenderPass a, RenderPass b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }

        return a.attachmentCount == b.attachmentCount
                && a.colorFormat == b.colorFormat
                && a.colorFormat2 == b.colorFormat2
                && a.depthAttachmentFormat == b.depthAttachmentFormat
                && a.colorFinalLayout == b.colorFinalLayout
                && a.depthFinalLayout == b.depthFinalLayout
                && a.fbColorAttachmentCount == b.fbColorAttachmentCount
                && a.fbDepthFormat == b.fbDepthFormat
                && a.msaaSamples == b.msaaSamples;
    }

    public RenderPass(Framebuffer framebuffer, AttachmentInfo colorAttachmentInfo, AttachmentInfo colorAttachmentInfo2, AttachmentInfo depthAttachmentInfo) {
        this.framebuffer = framebuffer;
        this.colorAttachmentInfo = colorAttachmentInfo;
        this.colorAttachmentInfo2 = colorAttachmentInfo2;
        this.depthAttachmentInfo = depthAttachmentInfo;

        int count = 0;
        if (colorAttachmentInfo != null)
            count++;
        if (colorAttachmentInfo2 != null)
            count++;
        if (depthAttachmentInfo != null)
            count++;

        this.attachmentCount = count;
        this.colorFormat = formatOf(colorAttachmentInfo);
        this.colorFormat2 = formatOf(colorAttachmentInfo2);
        this.depthAttachmentFormat = formatOf(depthAttachmentInfo);
        this.colorFinalLayout = finalLayoutOf(colorAttachmentInfo);
        this.depthFinalLayout = finalLayoutOf(depthAttachmentInfo);
        this.fbColorAttachmentCount = colorAttachmentCountOf(framebuffer);
        this.fbDepthFormat = depthFormatOf(framebuffer);
        // [DELTA] U1 R4: samples MSAA del framebuffer (1 = vanilla).
        this.msaaSamples = framebuffer != null ? Math.max(1, framebuffer.getSamples()) : 1;
        this.compatibilityKey = java.util.Objects.hash(count, this.colorFormat, this.colorFormat2,
                this.depthAttachmentFormat, this.colorFinalLayout, this.depthFinalLayout,
                this.fbColorAttachmentCount, this.fbDepthFormat, this.msaaSamples);

        if (!Vulkan.DYNAMIC_RENDERING) {
            framebuffer.addRenderPass(this);

            createRenderPass();
        }

    }

    private void createRenderPass() {
        creations++;

        // [DELTA] U1 R4: el camino MSAA usa la API "2" (vkCreateRenderPass2, core 1.2)
        // porque VkSubpassDescriptionDepthStencilResolve SOLO cuelga de
        // VkSubpassDescription2 (vk.xml: structextends="VkSubpassDescription2"; la v1
        // no tiene pNext). samples=1 => camino clasico original byte-identico.
        if (this.msaaSamples > 1) {
            createRenderPassMsaa();
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(attachmentCount, stack);

            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS);

            int colorCount = (colorAttachmentInfo != null ? 1 : 0) + (colorAttachmentInfo2 != null ? 1 : 0);
            VkAttachmentReference.Buffer colorRefs = colorCount > 0 ? VkAttachmentReference.calloc(colorCount, stack) : null;
            int i = 0;
            int c = 0;

            if (colorAttachmentInfo != null) {
                attachments.get(i).format(colorAttachmentInfo.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(colorAttachmentInfo.loadOp)
                        .storeOp(colorAttachmentInfo.storeOp)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .finalLayout(colorAttachmentInfo.finalLayout);
                colorRefs.get(c++).attachment(i).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                ++i;
            }

            if (colorAttachmentInfo2 != null) {
                attachments.get(i).format(colorAttachmentInfo2.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(colorAttachmentInfo2.loadOp)
                        .storeOp(colorAttachmentInfo2.storeOp)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .finalLayout(colorAttachmentInfo2.finalLayout);
                colorRefs.get(c++).attachment(i).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                ++i;
            }

            if (colorCount > 0) {
                subpass.colorAttachmentCount(colorCount);
                subpass.pColorAttachments(colorRefs);
            }

            if (depthAttachmentInfo != null) {
                attachments.get(i).format(depthAttachmentInfo.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(depthAttachmentInfo.loadOp)
                        .storeOp(depthAttachmentInfo.storeOp)
                        .stencilLoadOp(depthAttachmentInfo.loadOp)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .finalLayout(depthAttachmentInfo.finalLayout);

                VkAttachmentReference depthAttachmentRef = VkAttachmentReference.calloc(stack)
                        .attachment(i)
                        .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

                subpass.pDepthStencilAttachment(depthAttachmentRef);
            }

            VkRenderPassCreateInfo renderPassInfo = VkRenderPassCreateInfo.calloc(stack);
            renderPassInfo.sType$Default()
                    .pAttachments(attachments)
                    .pSubpasses(subpass);

            switch (colorAttachmentInfo.finalLayout) {
                case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> {
                    VkSubpassDependency.Buffer subpassDependencies = VkSubpassDependency.calloc(1, stack);
                    subpassDependencies.get(0)
                            .srcSubpass(VK_SUBPASS_EXTERNAL)
                            .dstSubpass(0)
                            .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                            .dstStageMask(VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
                            .srcAccessMask(0)
                            .dstAccessMask(0);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
                case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                    int srcStages = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
                    int srcAccess = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
                    if (depthAttachmentInfo != null && depthAttachmentInfo.finalLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                        srcStages |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
                        srcAccess |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                    }
                    VkSubpassDependency.Buffer subpassDependencies = VkSubpassDependency.calloc(1, stack);
                    subpassDependencies.get(0)
                            .srcSubpass(0)
                            .dstSubpass(VK_SUBPASS_EXTERNAL)
                            .srcStageMask(srcStages)
                            .dstStageMask(VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
                            .srcAccessMask(srcAccess)
                            .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
            }

            LongBuffer pRenderPass = stack.mallocLong(1);

            if (vkCreateRenderPass(Vulkan.getVkDevice(), renderPassInfo, null, pRenderPass) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create render pass");
            }

            id = pRenderPass.get(0);
        }
    }

    /**
     * [DELTA] U1 R4: camino MSAA (Gaussian AA) via API "2" (vkCreateRenderPass2, core
     * 1.2). Los attachments de color/depth van con samples=N y se ANADEN resolve
     * attachments (samples=1): color via pResolveAttachments y depth via
     * VkSubpassDescriptionDepthStencilResolve (AVERAGE). El orden de attachments DEBE
     * coincidir con el del Framebuffer:
     * [msaaColor, msaaColor2?, msaaDepth?, color, color2?, depth?].
     */
    private void createRenderPassMsaa() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final int msaaBit = net.vulkanmod.render.aa.GaussianAASampleLocations.samplesBit(this.msaaSamples);

            int colorCount = (colorAttachmentInfo != null ? 1 : 0) + (colorAttachmentInfo2 != null ? 1 : 0);
            int resolveCount = colorCount + (depthAttachmentInfo != null ? 1 : 0);
            int totalAttachments = attachmentCount + resolveCount;

            VkAttachmentDescription2.Buffer attachments = VkAttachmentDescription2.calloc(totalAttachments, stack);

            int colorIdx = -1, color2Idx = -1, depthIdx = -1;
            int colorResolveIdx = -1, color2ResolveIdx = -1, depthResolveIdx = -1;
            int i = 0;
            if (colorAttachmentInfo != null) colorIdx = i++;
            if (colorAttachmentInfo2 != null) color2Idx = i++;
            if (depthAttachmentInfo != null) depthIdx = i++;
            if (colorAttachmentInfo != null) colorResolveIdx = i++;
            if (colorAttachmentInfo2 != null) color2ResolveIdx = i++;
            if (depthAttachmentInfo != null) depthResolveIdx = i++;

            if (colorAttachmentInfo != null) {
                attachments.get(colorIdx).format(colorAttachmentInfo.format)
                        .samples(msaaBit)
                        .loadOp(colorAttachmentInfo.loadOp)
                        .storeOp(colorAttachmentInfo.storeOp)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        // el MSAA se queda en COLOR_ATTACHMENT_OPTIMAL; el resolve carga
                        // la finalLayout original del color.
                        .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            }

            if (colorAttachmentInfo2 != null) {
                attachments.get(color2Idx).format(colorAttachmentInfo2.format)
                        .samples(msaaBit)
                        .loadOp(colorAttachmentInfo2.loadOp)
                        .storeOp(colorAttachmentInfo2.storeOp)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            }

            if (depthAttachmentInfo != null) {
                attachments.get(depthIdx).format(depthAttachmentInfo.format)
                        .samples(msaaBit)
                        .loadOp(depthAttachmentInfo.loadOp)
                        // el AVERAGE resolve LEE el depth MSAA -> STORE obligatorio.
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(depthAttachmentInfo.loadOp)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }

            if (colorAttachmentInfo != null) {
                attachments.get(colorResolveIdx).format(colorAttachmentInfo.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .finalLayout(colorAttachmentInfo.finalLayout);
            }

            if (colorAttachmentInfo2 != null) {
                attachments.get(color2ResolveIdx).format(colorAttachmentInfo2.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .finalLayout(colorAttachmentInfo2.finalLayout);
            }

            if (depthAttachmentInfo != null) {
                attachments.get(depthResolveIdx).format(depthAttachmentInfo.format)
                        .samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                        .finalLayout(depthAttachmentInfo.finalLayout);
            }

            VkSubpassDescription2.Buffer subpass = VkSubpassDescription2.calloc(1, stack);
            subpass.pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS);

            VkAttachmentReference2.Buffer colorRefs = colorCount > 0 ? VkAttachmentReference2.calloc(colorCount, stack) : null;
            VkAttachmentReference2.Buffer resolveRefs = colorCount > 0 ? VkAttachmentReference2.calloc(colorCount, stack) : null;
            int c = 0;

            if (colorAttachmentInfo != null) {
                colorRefs.get(c).attachment(colorIdx).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                resolveRefs.get(c).attachment(colorResolveIdx).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                ++c;
            }

            if (colorAttachmentInfo2 != null) {
                colorRefs.get(c).attachment(color2Idx).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                resolveRefs.get(c).attachment(color2ResolveIdx).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                ++c;
            }

            if (colorCount > 0) {
                subpass.colorAttachmentCount(colorCount);
                subpass.pColorAttachments(colorRefs);
                subpass.pResolveAttachments(resolveRefs);
            }

            if (depthAttachmentInfo != null) {
                int depthAspect = VulkanImage.hasStencilComponent(depthAttachmentInfo.format)
                        ? (VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT)
                        : VK_IMAGE_ASPECT_DEPTH_BIT;

                VkAttachmentReference2 depthAttachmentRef = VkAttachmentReference2.calloc(stack)
                        .attachment(depthIdx)
                        .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .aspectMask(depthAspect);

                subpass.pDepthStencilAttachment(depthAttachmentRef);

                // Depth resolve AVERAGE (VkSubpassDescriptionDepthStencilResolve, core
                // 1.2): el depth resuelto 1x es el que despues samplea Volcanic
                // (Hi-Z, captures, post-shaders).
                VkAttachmentReference2 depthResolveRef = VkAttachmentReference2.calloc(stack)
                        .attachment(depthResolveIdx)
                        .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL)
                        .aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                VkSubpassDescriptionDepthStencilResolve depthResolve =
                        VkSubpassDescriptionDepthStencilResolve.calloc(stack);
                depthResolve.sType$Default();
                depthResolve.depthResolveMode(VK12.VK_RESOLVE_MODE_AVERAGE_BIT);
                depthResolve.stencilResolveMode(VK12.VK_RESOLVE_MODE_SAMPLE_ZERO_BIT);
                depthResolve.pDepthStencilResolveAttachment(depthResolveRef);
                subpass.pNext(depthResolve.address());
            }

            VkRenderPassCreateInfo2 renderPassInfo = VkRenderPassCreateInfo2.calloc(stack);
            renderPassInfo.sType$Default()
                    .pAttachments(attachments)
                    .pSubpasses(subpass);

            switch (colorAttachmentInfo.finalLayout) {
                case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> {
                    VkSubpassDependency2.Buffer subpassDependencies = VkSubpassDependency2.calloc(1, stack);
                    subpassDependencies.get(0).sType$Default()
                            .srcSubpass(VK_SUBPASS_EXTERNAL)
                            .dstSubpass(0)
                            .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                            .dstStageMask(VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
                            .srcAccessMask(0)
                            .dstAccessMask(0);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
                case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                    int srcStages = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
                    int srcAccess = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
                    if (depthAttachmentInfo != null && depthAttachmentInfo.finalLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                        srcStages |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
                        srcAccess |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                    }
                    VkSubpassDependency2.Buffer subpassDependencies = VkSubpassDependency2.calloc(1, stack);
                    subpassDependencies.get(0).sType$Default()
                            .srcSubpass(0)
                            .dstSubpass(VK_SUBPASS_EXTERNAL)
                            .srcStageMask(srcStages)
                            .dstStageMask(VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
                            .srcAccessMask(srcAccess)
                            .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
            }

            LongBuffer pRenderPass = stack.mallocLong(1);

            if (VK12.vkCreateRenderPass2(Vulkan.getVkDevice(), renderPassInfo, null, pRenderPass) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create MSAA render pass");
            }

            id = pRenderPass.get(0);
        }
    }

    public void beginRenderPass(VkCommandBuffer commandBuffer, long framebufferId, MemoryStack stack) {

        // [DELTA] U1 R4: con MSAA las transiciones de layout van sobre las IMAGENES
        // multi-sampled (las resueltas 1x transicionan por sus finalLayouts aqui y en
        // endRenderPass, igual que antes); samples=1 = camino original byte-identico.
        final boolean msaa = this.msaaSamples > 1;
        if (colorAttachmentInfo != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaColor() : framebuffer.getColorAttachment(),
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (colorAttachmentInfo2 != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaColor2() : framebuffer.getColorAttachment2(),
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (depthAttachmentInfo != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaDepth() : framebuffer.getDepthAttachment(),
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.calloc(stack);
        renderPassInfo.sType$Default();
        renderPassInfo.renderPass(this.id);
        renderPassInfo.framebuffer(framebufferId);

        VkRect2D renderArea = VkRect2D.malloc(stack);
        renderArea.offset().set(0, 0);
        renderArea.extent().set(framebuffer.getWidth(), framebuffer.getHeight());
        renderPassInfo.renderArea(renderArea);

        // [DELTA] U1 R4: los clear values se indexan por INDICE DE ATTACHMENT; en MSAA
        // los clears van en los attachments multi-sampled (los resolve son DONT_CARE).
        int totalAttachments = attachmentCount + (msaa
                ? (colorAttachmentInfo != null ? 1 : 0) + (colorAttachmentInfo2 != null ? 1 : 0) + (depthAttachmentInfo != null ? 1 : 0)
                : 0);
        VkClearValue.Buffer clearValues = VkClearValue.malloc(totalAttachments, stack);
        int colorIdx = 0;
        int depthIdx = (colorAttachmentInfo != null ? 1 : 0) + (colorAttachmentInfo2 != null ? 1 : 0);
        if (colorAttachmentInfo != null)
            clearValues.get(colorIdx).color().float32(VRenderSystem.clearColor);
        if (colorAttachmentInfo2 != null)
            clearValues.get(colorIdx + 1).color().float32(stack.floats(0.0f, 0.0f, 0.0f, 0.0f));
        if (depthAttachmentInfo != null)
            clearValues.get(depthIdx).depthStencil().set(VRenderSystem.clearDepthValue, VRenderSystem.clearStencilValue);

        renderPassInfo.pClearValues(clearValues);

        vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);

        Renderer.getInstance().setBoundRenderPass(this);
    }

    private static void transitionIfNeeded(MemoryStack stack, VkCommandBuffer commandBuffer,
                                           VulkanImage image, int layout) {
        if (image == null || image.getCurrentLayout() == layout) {
            return;
        }
        image.transitionImageLayout(stack, commandBuffer, layout);
    }

    public void endRenderPass(VkCommandBuffer commandBuffer) {
        vkCmdEndRenderPass(commandBuffer);

        if (colorAttachmentInfo != null)
            framebuffer.getColorAttachment().setCurrentLayout(colorAttachmentInfo.finalLayout);

        if (colorAttachmentInfo2 != null)
            framebuffer.getColorAttachment2().setCurrentLayout(colorAttachmentInfo2.finalLayout);

        if (depthAttachmentInfo != null)
            framebuffer.getDepthAttachment().setCurrentLayout(depthAttachmentInfo.finalLayout);

        Renderer.getInstance().setBoundRenderPass(null);
    }

    /**
     * [DELTA] dynamic-as-base (2026-10-12): espejo FIEL de {@link #beginRenderPass} para el
     * backend VK_KHR_dynamic_rendering. El port original de Volcanic omitia tres cosas que
     * el clasico SI hace y que son obligatorias para que el camino ON sea CORRECTO (no
     * solo "no crashea"); D-3 se valido ANTES de U1-AA, asi que el path AA nunca corrio aqui:
     *   (1) transiciones de layout (en el clasico las hace beginRenderPass);
     *   (2) MSAA (Gaussian AA): bindear las imagenes multi-sampled con RESOLVE a las 1x
     *       (antes se bindeaba la 1x con pipelines samples=N => VU roto);
     *   (3) segundo color attachment (gnormal de los shaders radiance), que antes se perdia.
     * Ademas el clear sale de VRenderSystem (igual que el clasico), no del (0,0,0,1) fijo.
     */
    public void beginDynamicRendering(VkCommandBuffer commandBuffer, MemoryStack stack) {
        final boolean msaa = this.msaaSamples > 1;

        // mismas transiciones que beginRenderPass(): con MSAA van sobre las imagenes
        // multi-sampled (las resueltas 1x transicionan por sus finalLayouts externos).
        if (colorAttachmentInfo != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaColor() : framebuffer.getColorAttachment(),
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (colorAttachmentInfo2 != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaColor2() : framebuffer.getColorAttachment2(),
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        if (depthAttachmentInfo != null)
            transitionIfNeeded(stack, commandBuffer, msaa ? framebuffer.getMsaaDepth() : framebuffer.getDepthAttachment(),
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

        VkRect2D renderArea = VkRect2D.malloc(stack);
        renderArea.offset().set(0, 0);
        renderArea.extent().set(framebuffer.getWidth(), framebuffer.getHeight());

        // [0]=color, [1]=color2, [2]=depth/stencil (mismo mapeo que el clasico).
        VkClearValue.Buffer clearValues = VkClearValue.malloc(3, stack);
        clearValues.get(0).color().float32(VRenderSystem.clearColor);
        clearValues.get(1).color().float32(stack.floats(0.0f, 0.0f, 0.0f, 0.0f));
        clearValues.get(2).depthStencil().set(VRenderSystem.clearDepthValue, VRenderSystem.clearStencilValue);

        VkRenderingInfo renderingInfo = VkRenderingInfo.calloc(stack);
        renderingInfo.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_INFO_KHR);
        renderingInfo.renderArea(renderArea);
        renderingInfo.layerCount(1);

        int colorCount = (colorAttachmentInfo != null ? 1 : 0) + (colorAttachmentInfo2 != null ? 1 : 0);
        if (colorCount > 0) {
            VkRenderingAttachmentInfo.Buffer colorAttachments = VkRenderingAttachmentInfo.calloc(colorCount, stack);
            int c = 0;
            if (colorAttachmentInfo != null) {
                fillColorAttachment(colorAttachments.get(c++), colorAttachmentInfo,
                        msaa ? framebuffer.getMsaaColor() : framebuffer.getColorAttachment(),
                        msaa ? framebuffer.getColorAttachment() : null,
                        clearValues.get(0));
            }
            if (colorAttachmentInfo2 != null) {
                fillColorAttachment(colorAttachments.get(c++), colorAttachmentInfo2,
                        msaa ? framebuffer.getMsaaColor2() : framebuffer.getColorAttachment2(),
                        msaa ? framebuffer.getColorAttachment2() : null,
                        clearValues.get(1));
            }
            renderingInfo.pColorAttachments(colorAttachments);
        }

        if (depthAttachmentInfo != null) {
            VulkanImage depthImage = msaa ? framebuffer.getMsaaDepth() : framebuffer.getDepthAttachment();
            VulkanImage depthResolve = msaa ? framebuffer.getDepthAttachment() : null;

            renderingInfo.pDepthAttachment(
                    depthAttachment(stack, depthAttachmentInfo, depthImage, depthResolve, clearValues.get(2)));

            if (VulkanImage.hasStencilComponent(depthAttachmentInfo.format)) {
                // solo se resuelve DEPTH (AVERAGE); el stencil queda en NONE (no lo leemos
                // resuelto y AVERAGE no es un stencil resolve mode valido en la mayoria de GPUs).
                renderingInfo.pStencilAttachment(
                        depthAttachment(stack, depthAttachmentInfo, depthImage, null, clearValues.get(2)));
            }
        }

        KHRDynamicRendering.vkCmdBeginRenderingKHR(commandBuffer, renderingInfo);
    }

    // [DELTA] dynamic-as-base: un VkRenderingAttachmentInfo de color (con resolve si es MSAA).
    private static void fillColorAttachment(VkRenderingAttachmentInfo attachment, AttachmentInfo info,
                                            VulkanImage image, VulkanImage resolveImage, VkClearValue clearValue) {
        attachment.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR);
        attachment.imageView(image.getImageView());
        attachment.imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        attachment.loadOp(info.loadOp);
        attachment.storeOp(info.storeOp);
        attachment.clearValue(clearValue);

        if (resolveImage != null) {
            attachment.resolveMode(VK12.VK_RESOLVE_MODE_AVERAGE_BIT);
            attachment.resolveImageView(resolveImage.getImageView());
            attachment.resolveImageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        }
    }

    // [DELTA] dynamic-as-base: VkRenderingAttachmentInfo de depth (con resolve AVERAGE si es MSAA).
    private static VkRenderingAttachmentInfo depthAttachment(MemoryStack stack, AttachmentInfo info,
                                                            VulkanImage image, VulkanImage resolveImage, VkClearValue clearValue) {
        VkRenderingAttachmentInfo attachment = VkRenderingAttachmentInfo.calloc(stack);
        attachment.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR);
        attachment.imageView(image.getImageView());
        attachment.imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        attachment.loadOp(info.loadOp);
        attachment.storeOp(info.storeOp);
        attachment.clearValue(clearValue);

        if (resolveImage != null) {
            attachment.resolveMode(VK12.VK_RESOLVE_MODE_AVERAGE_BIT);
            attachment.resolveImageView(resolveImage.getImageView());
            attachment.resolveImageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        }
        return attachment;
    }

    public void endDynamicRendering(VkCommandBuffer commandBuffer) {
        KHRDynamicRendering.vkCmdEndRenderingKHR(commandBuffer);

        // [DELTA] dynamic-as-base: misma contabilidad de layouts que el endRenderPass
        // clasico; sin esto las transiciones del proximo begin irian con oldLayout erroneo.
        // Las imagenes MSAA quedan donde las dejo el begin (igual que en el clasico).
        if (colorAttachmentInfo != null)
            framebuffer.getColorAttachment().setCurrentLayout(colorAttachmentInfo.finalLayout);

        if (colorAttachmentInfo2 != null)
            framebuffer.getColorAttachment2().setCurrentLayout(colorAttachmentInfo2.finalLayout);

        if (depthAttachmentInfo != null)
            framebuffer.getDepthAttachment().setCurrentLayout(depthAttachmentInfo.finalLayout);

        Renderer.getInstance().setBoundRenderPass(null);
    }

    /**
     * [DELTA] dynamic-as-base: dispatch unico de cierre (clasico vs KHR). Lo usan
     * {@code Renderer.endRenderPass} y los sub-passes que cierran por su cuenta
     * (ShadowMap): con el kill-switch OFF es exactamente el endRenderPass clasico.
     */
    public void endRendering(VkCommandBuffer commandBuffer) {
        // [DELTA] (2026-10-31) LA SONDA DEL FRAME (docs/plans/multipass.md, escalon 0): un pass
        // cerrado. Con el flag apagado el JIT pliega la rama (SondaFrame.ON es static final).
        if (team.visceral.organellium.render.sonda.SondaFrame.ON) {
            team.visceral.organellium.render.sonda.SondaFrame.cierre();
        }

        if (Vulkan.DYNAMIC_RENDERING)
            endDynamicRendering(commandBuffer);
        else
            endRenderPass(commandBuffer);

        // [DELTA v10] Estado del Renderer: si ESTE pass era el bindeado, se limpia. Los
        // sub-passes (ShadowMap: endTintPass/endEntityPass) cierran ACA DIRECTO, no via
        // Renderer.endRenderPass, y sin esto el boundRenderPass quedaba apuntando a un pass
        // YA CERRADO => un endRenderPass posterior (rebindMainTarget) mandaba
        // vkCmdEndRenderingKHR SIN begin => UB => crash del driver (medido: crash del
        // gametest Vulkan via TestUtils.obtainScreenshot -> MainTarget.bindWrite ->
        // rebindMainTarget -> endRenderPass -> vkCmdEndRenderingKHR, pc en nvoglv64).
        Renderer renderer = Renderer.getInstance();
        if (renderer != null && renderer.getBoundRenderPass() == this) {
            renderer.setBoundRenderPass(null);
            renderer.clearBoundFramebuffer();
        }
    }

    public Framebuffer getFramebuffer() {
        return framebuffer;
    }

    public void cleanUp() {

        if (!Vulkan.DYNAMIC_RENDERING)
            MemoryManager.getInstance().addFrameOp(
                    () -> vkDestroyRenderPass(Vulkan.getVkDevice(), this.id, null));

    }

    public long getId() {
        return id;
    }

    public static class AttachmentInfo {
        final Type type;
        final int format;
        int finalLayout;
        int loadOp;
        int storeOp;

        public AttachmentInfo(Type type, int format) {
            this.type = type;
            this.format = format;
            this.finalLayout = type.defaultLayout;

            this.loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            this.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        }

        public AttachmentInfo setOps(int loadOp, int storeOp) {
            this.loadOp = loadOp;
            this.storeOp = storeOp;

            return this;
        }

        public AttachmentInfo setLoadOp(int loadOp) {
            this.loadOp = loadOp;

            return this;
        }

        public AttachmentInfo setFinalLayout(int finalLayout) {
            this.finalLayout = finalLayout;

            return this;
        }

        public enum Type {
            COLOR(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL),
            DEPTH(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            final int defaultLayout;

            Type(int layout) {
                defaultLayout = layout;
            }
        }
    }

    public static Builder builder(Framebuffer framebuffer) {
        return new Builder(framebuffer);
    }

    public static class Builder {
        Framebuffer framebuffer;
        AttachmentInfo colorAttachmentInfo;
        AttachmentInfo colorAttachmentInfo2;
        AttachmentInfo depthAttachmentInfo;

        public Builder(Framebuffer framebuffer) {
            this.framebuffer = framebuffer;

            if (framebuffer.hasColorAttachment)
                colorAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.COLOR, framebuffer.format).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
            if (framebuffer.format2 != 0)
                colorAttachmentInfo2 = new AttachmentInfo(AttachmentInfo.Type.COLOR, framebuffer.format2).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
            if (framebuffer.hasDepthAttachment)
                depthAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.DEPTH, framebuffer.depthFormat).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_DONT_CARE);
        }

        /**
         * [DELTA] (2026-10-31) UN PASS **SIN** EL ATTACHMENT DE PROFUNDIDAD.
         *
         * <p><b>POR QUE</b> (docs/plans/multipass.md, escalon 1b): en Vulkan no se puede samplear
         * una imagen que sea attachment del render pass abierto. La profundidad del mundo lo es =>
         * el pase que la necesita solo podia leer una COPIA de pantalla completa (8,3 MB/frame a
         * 1080p). Si el pass que la dibuja NO lleva el attachment de profundidad, la imagen se
         * puede samplear EN SITIO (con el pass principal cerrado y la imagen en
         * {@code SHADER_READ_ONLY_OPTIMAL}) => 0 copias.</p>
         *
         * <p><b>SOLO CON DYNAMIC RENDERING</b>: en la via clasica (VkRenderPass + VkFramebuffer) el
         * VkFramebuffer tiene que declarar los MISMOS attachments que el pass, y el del framebuffer
         * incluye la profundidad => haria falta otro VkFramebuffer. Con dynamic rendering (que es el
         * defecto) los attachments se deciden al abrir el pass => no hace falta nada mas.</p>
         *
         * <p>El pipeline de este pass tiene que ser COMPATIBLE: sin estado de depth (o con el test
         * de depth desactivado), porque no hay attachment contra el que testear.</p>
         */
        public Builder sinDepth() {
            this.depthAttachmentInfo = null;
            return this;
        }

        public RenderPass build() {
            return new RenderPass(framebuffer, colorAttachmentInfo, colorAttachmentInfo2, depthAttachmentInfo);
        }

        public Builder setLoadOp(int loadOp) {
            if (colorAttachmentInfo != null) {
                colorAttachmentInfo.setLoadOp(loadOp);
            }
            if (depthAttachmentInfo != null) {
                depthAttachmentInfo.setLoadOp(loadOp);
            }

            return this;
        }

        public AttachmentInfo getColorAttachmentInfo() {
            return colorAttachmentInfo;
        }

        public AttachmentInfo getColorAttachmentInfo2() {
            return colorAttachmentInfo2;
        }

        public AttachmentInfo getDepthAttachmentInfo() {
            return depthAttachmentInfo;
        }
    }
}
