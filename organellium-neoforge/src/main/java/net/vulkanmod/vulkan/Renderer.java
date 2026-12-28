// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.api.CalderaBridge;
import net.vulkanmod.compat.observer.CompatProfiler;
import net.vulkanmod.compat.observer.GuiRenderTrace;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.mixin.window.WindowAccessor;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.optimization.AdaptiveChunkUploadBudget;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.shader.*;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.util.VUtil;
import net.vulkanmod.vulkan.util.VkResult;
import team.visceral.organellium.render.bridge.cauce.vk.CauceFrameSync;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkStats;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.mojang.blaze3d.platform.GlConst.GL_COLOR_BUFFER_BIT;
import static com.mojang.blaze3d.platform.GlConst.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.opengl.GL11.GL_STENCIL_BUFFER_BIT;
import static net.vulkanmod.vulkan.Vulkan.*;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

public class Renderer {
    private static Renderer INSTANCE;

    private static VkDevice device;

    private static boolean swapChainUpdate = false;
    public static boolean skipRendering = false;
    private static boolean scissorEnabled = false;

    public static void initRenderer() {
        INSTANCE = new Renderer();
        INSTANCE.init();
    }

    public static Renderer getInstance() {
        return INSTANCE;
    }

    public static Drawer getDrawer() {
        return INSTANCE.drawer;
    }

    public static int getCurrentFrame() {
        return currentFrame;
    }

    public static int getCurrentImage() {
        return imageIndex;
    }

    private final Set<Pipeline> usedPipelines = new ObjectOpenHashSet<>();
    private Pipeline boundPipeline;
    private long boundPipelineHandle;

    private final float[] appliedBlendConstants = new float[4];
    private boolean blendConstantsApplied;
    private int appliedStencilRef;
    private int appliedStencilCompareMask;
    private int appliedStencilWriteMask;
    private boolean stencilStateApplied;

    private Drawer drawer;

    private int framesNum;
    private int imagesNum;
    private List<VkCommandBuffer> commandBuffers;
    private ArrayList<Long> imageAvailableSemaphores;
    private ArrayList<Long> renderFinishedSemaphores;
    private ArrayList<Long> inFlightFences;

    private Framebuffer boundFramebuffer;
    private RenderPass boundRenderPass;
    private int viewportLogicalWidth = 0;
    private int viewportLogicalHeight = 0;

    private static int currentFrame = 0;
    private static int imageIndex;
    private static int lastReset = -1;
    private VkCommandBuffer currentCmdBuffer;
    private boolean recordingCmds = false;
    private boolean frameTimestampArmed = false;

    private final List<Runnable> onResizeCallbacks = new ObjectArrayList<>();

    public MainPass mainPass;
    public PipelineManager pipelineManager;

    public Renderer() {
        device = Vulkan.getVkDevice();
        framesNum = Initializer.CONFIG.frameQueueSize;
        imagesNum = getSwapChain().getImagesNum();

        mainPass = DefaultMainPass.create();
        pipelineManager = RenderPipelines.active().pipelineManager().get();
    }

    public static void setLineWidth(float width) {
        if (INSTANCE.boundFramebuffer == null)
            return;

        vkCmdSetLineWidth(INSTANCE.currentCmdBuffer, width);
    }

    private void init() {
        MemoryManager.createInstance(Renderer.getFramesNum());
        Vulkan.createStagingBuffers();

        drawer = new Drawer();
        drawer.createResources(framesNum);

        Uniforms.setupDefaultUniforms();
        pipelineManager.initialize();
        UploadManager.createInstance();

        allocateCommandBuffers();
        createSyncObjects();

        FrameTimer.init(framesNum);
    }

    private void allocateCommandBuffers() {
        if (commandBuffers != null) {
            commandBuffers.forEach(commandBuffer -> vkFreeCommandBuffers(device, Vulkan.getCommandPool(), commandBuffer));
        }

        commandBuffers = new ArrayList<>(framesNum);

        try (MemoryStack stack = stackPush()) {

            VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack);
            allocInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            allocInfo.commandPool(getCommandPool());
            allocInfo.level(VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            allocInfo.commandBufferCount(framesNum);

            PointerBuffer pCommandBuffers = stack.mallocPointer(framesNum);

            int vkResult = vkAllocateCommandBuffers(device, allocInfo, pCommandBuffers);
            if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate command buffers: %s".formatted(VkResult.decode(vkResult)));
            }

            for (int i = 0; i < framesNum; i++) {
                commandBuffers.add(new VkCommandBuffer(pCommandBuffers.get(i), device));
            }
        }
    }

    private void createSyncObjects() {
        imageAvailableSemaphores = new ArrayList<>(framesNum);
        renderFinishedSemaphores = new ArrayList<>(framesNum);
        inFlightFences = new ArrayList<>(framesNum);

        try (MemoryStack stack = stackPush()) {

            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack);
            semaphoreInfo.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);

            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack);
            fenceInfo.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            fenceInfo.flags(VK_FENCE_CREATE_SIGNALED_BIT);

            LongBuffer pImageAvailableSemaphore = stack.mallocLong(1);
            LongBuffer pRenderFinishedSemaphore = stack.mallocLong(1);
            LongBuffer pFence = stack.mallocLong(1);

            for (int i = 0; i < framesNum; i++) {

                if (vkCreateSemaphore(device, semaphoreInfo, null, pImageAvailableSemaphore) != VK_SUCCESS
                        || vkCreateSemaphore(device, semaphoreInfo, null, pRenderFinishedSemaphore) != VK_SUCCESS
                        || vkCreateFence(device, fenceInfo, null, pFence) != VK_SUCCESS) {

                    throw new RuntimeException("Failed to create synchronization objects for the frame: " + i);
                }

                imageAvailableSemaphores.add(pImageAvailableSemaphore.get(0));
                renderFinishedSemaphores.add(pRenderFinishedSemaphore.get(0));
                inFlightFences.add(pFence.get(0));

            }

        }
    }

    public void beginFrame() {
        if (swapChainUpdate) {
            recreateSwapChain();
            swapChainUpdate = false;

            if (getSwapChain().getWidth() == 0 && getSwapChain().getHeight() == 0) {
                skipRendering = true;
                Minecraft.getInstance().noRender = true;
            } else {
                skipRendering = false;
                Minecraft.getInstance().noRender = false;
            }
        }

        if (skipRendering || recordingCmds)
            return;

        vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX);

        // [DELTA] (2026-10-28) Cauce-V C0: el submit de este frame ya termino => los semaforos que
        // espero no tienen operaciones pendientes y se pueden volver a senalar. (^-^)
        CauceFrameSync.onFrameWaited(inFlightFences.get(currentFrame));

        if (FrameTimer.instance() != null) {
            FrameTimer.instance().onBeginFrame(currentFrame);
            frameTimestampArmed = true;
        }

        MemoryManager.getInstance().initFrame(currentFrame);
        drawer.setCurrentFrame(currentFrame);

        resetDescriptors();

        currentCmdBuffer = commandBuffers.get(currentFrame);
        vkResetCommandBuffer(currentCmdBuffer, 0);

        try (MemoryStack stack = stackPush()) {

            IntBuffer pImageIndex = stack.mallocInt(1);

            int vkResult = vkAcquireNextImageKHR(device, Vulkan.getSwapChain().getId(), VUtil.UINT64_MAX,
                    imageAvailableSemaphores.get(currentFrame), VK_NULL_HANDLE, pImageIndex);

            if (vkResult == VK_SUBOPTIMAL_KHR || vkResult == VK_ERROR_OUT_OF_DATE_KHR || swapChainUpdate) {
                swapChainUpdate = true;
                skipRendering = true;
                beginFrame();

                return;
            } else if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Cannot acquire next swap chain image: %s".formatted(VkResult.decode(vkResult)));
            }

            imageIndex = pImageIndex.get(0);

            this.beginRenderPass(stack);
        }
    }

    private void beginRenderPass(MemoryStack stack) {
        VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack);
        beginInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
        beginInfo.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);

        VkCommandBuffer commandBuffer = currentCmdBuffer;

        int vkResult = vkBeginCommandBuffer(commandBuffer, beginInfo);
        if (vkResult != VK_SUCCESS) {
            throw new RuntimeException("Failed to begin recording command buffer: %s".formatted(VkResult.decode(vkResult)));
        }

        // must be outside a render pass; guard against flushCmds() re-entry moving it mid-frame
        if (frameTimestampArmed && FrameTimer.instance() != null) {
            FrameTimer.instance().cmdBeginTimestamp(commandBuffer, currentFrame);
            frameTimestampArmed = false;
        }

        // [DELTA] U1 R4: Gaussian AA (MSAA + VK_EXT_sample_locations) - sample locations
        // del frame. vkCmdSetSampleLocationsEXT es de command buffer (persiste hasta el
        // proximo set); advanceFrame() aplica el jitter GLOBAL acotado sobre el patron
        // fijo grid 1x1 (count=spp) = ciclado temporal sin saltos de media pantalla.
        if (net.vulkanmod.render.aa.GaussianAASampleLocations.enabled()) {
            net.vulkanmod.render.aa.GaussianAASampleLocations.advanceFrame();
            EXTSampleLocations.vkCmdSetSampleLocationsEXT(commandBuffer,
                    net.vulkanmod.render.aa.GaussianAASampleLocations.fillInfo(stack));
        }

        boolean frameStart = !recordingCmds;
        recordingCmds = true;
        if (frameStart) {
            CalderaBridge.onFrameBegin(commandBuffer);

            // [DELTA] (2026-10-29) G3: el sort de translucidos se despacha AQUI, con el trabajo de GPU
            // de inicio de frame, porque este es el UNICO punto del frame FUERA de un render pass: el
            // pase principal se abre en mainPass.begin (dos lineas mas abajo) y no se cierra hasta el
            // final. Un despacho de computo dentro de un pase es ilegal, y cerrar/reabrir el pase NO es
            // una opcion: sus loadOp son DONT_CARE, o sea que reabrirlo puede tirar lo ya dibujado.
            // Se hace al principio (y no en la capa de translucidos) por eso, y porque la cola del
            // grafo ya esta lista: el orden queda listo para el dibujo del MISMO frame. (x_x)
            net.vulkanmod.render.chunk.WorldRenderer.sortTranslucentsAtFrameStart(commandBuffer);
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): consumir resultados del compute de cubos
            // (copias GPU->GPU a la arena) y despachar los jobs pendientes; mismo punto que el sort
            // de translucidos: FUERA de render pass y con el fence del slot ya esperado. (o_-)
            team.visceral.organellium.render.tamiz.MesherGpu.alInicioDeFrame(commandBuffer);
        }
        mainPass.begin(commandBuffer, stack);

        resetDynamicState(commandBuffer);
    }

    public void endFrame() {
        if (skipRendering || !recordingCmds)
            return;

        // must be before mainPass.end(), that calls vkEndCommandBuffer
        if (FrameTimer.instance() != null)
            FrameTimer.instance().cmdEndTimestamp(currentCmdBuffer, currentFrame);

        mainPass.end(currentCmdBuffer);

        submitFrame();
        recordingCmds = false;

        if (FrameTimer.instance() != null)
            FrameTimer.instance().onEndFrameCpu();

        if (CompatProfiler.ENABLED || Initializer.CONFIG.adaptiveChunkUploads) {
            long duration = System.nanoTime() - net.vulkanmod.compat.observer.CompatProfiler.cpuFrameStart;
            float cpuRenderTimeMs = duration * 0.000001f;
            if (Initializer.CONFIG.adaptiveChunkUploads) {
                AdaptiveChunkUploadBudget.recordFrameTimeMs(cpuRenderTimeMs);
            }
            if (!net.vulkanmod.compat.observer.CompatProfiler.ENABLED) {
                return;
            }
            CompatProfiler.recordFrame(cpuRenderTimeMs);
            CompatProfiler.resetFrameCounters();
        }
    }

    private void submitFrame() {
        if (swapChainUpdate)
            return;

        try (MemoryStack stack = stackPush()) {
            int vkResult;

            VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack);
            submitInfo.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);

            // [DELTA] (2026-10-28) Cauce-V C0: la dependencia transfer->graphics viaja en el
            // submit como semaforo (senalizado por la cola de transferencia en ESTE frame), no
            // como espera de CPU. Sin la bandera el numero de semaforos extra es 0 y el submit
            // es identico al de antes. (^_^)
            CauceFrameSync frameSync = CauceFrameSync.enabled() ? CauceFrameSync.get() : null;
            int transferSemaphores = frameSync == null ? 0 : frameSync.pendingSemaphoreCount(currentFrame);

            if (transferSemaphores == 0) {
                submitInfo.waitSemaphoreCount(1);
                submitInfo.pWaitSemaphores(stack.longs(imageAvailableSemaphores.get(currentFrame)));
                submitInfo.pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT));
            } else {
                LongBuffer waitSemaphores = stack.mallocLong(1 + transferSemaphores);
                IntBuffer waitStages = stack.mallocInt(1 + transferSemaphores);

                waitSemaphores.put(0, imageAvailableSemaphores.get(currentFrame));
                waitStages.put(0, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);

                for (int i = 0; i < transferSemaphores; i++) {
                    waitSemaphores.put(1 + i, frameSync.pendingSemaphore(currentFrame, i));
                    waitStages.put(1 + i, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
                }

                submitInfo.waitSemaphoreCount(1 + transferSemaphores);
                submitInfo.pWaitSemaphores(waitSemaphores);
                submitInfo.pWaitDstStageMask(waitStages);
            }

            submitInfo.pSignalSemaphores(stack.longs(renderFinishedSemaphores.get(currentFrame)));

            submitInfo.pCommandBuffers(stack.pointers(currentCmdBuffer));

            vkResetFences(device, inFlightFences.get(currentFrame));

            if (CauceFrameSync.takeLegacyWait(currentFrame)) {
                Synchronization.INSTANCE.waitFences();
            }

            if ((vkResult = vkQueueSubmit(DeviceManager.getGraphicsQueue().queue(), submitInfo, inFlightFences.get(currentFrame))) != VK_SUCCESS) {
                vkResetFences(device, inFlightFences.get(currentFrame));
                throw new RuntimeException("Failed to submit draw command buffer: %s".formatted(VkResult.decode(vkResult)));
            }

            if (frameSync != null) {
                frameSync.clearPendingSemaphores(currentFrame, inFlightFences.get(currentFrame));
            }

            VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack);
            presentInfo.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);

            presentInfo.pWaitSemaphores(stack.longs(renderFinishedSemaphores.get(currentFrame)));

            presentInfo.swapchainCount(1);
            presentInfo.pSwapchains(stack.longs(Vulkan.getSwapChain().getId()));

            presentInfo.pImageIndices(stack.ints(imageIndex));

            vkResult = vkQueuePresentKHR(DeviceManager.getPresentQueue().queue(), presentInfo);

            if (vkResult == VK_ERROR_OUT_OF_DATE_KHR || vkResult == VK_SUBOPTIMAL_KHR || swapChainUpdate) {
                swapChainUpdate = true;
                return;
            } else if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to present rendered frame: %s".formatted(VkResult.decode(vkResult)));
            }

            currentFrame = (currentFrame + 1) % framesNum;
        }
    }

    public void flushCmds() {
        if (!this.recordingCmds)
            return;

        try (MemoryStack stack = stackPush()) {
            int vkResult;

            this.endRenderPass(currentCmdBuffer);
            vkEndCommandBuffer(currentCmdBuffer);

            VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack);
            submitInfo.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);

            submitInfo.pCommandBuffers(stack.pointers(currentCmdBuffer));

            // [DELTA] (2026-10-28) Cauce-V C0: misma dependencia por semaforo que submitFrame.
            // flushCmds tiene que esperar su propio fence igual (necesita el cb de vuelta). (^_^)
            CauceFrameSync frameSync = CauceFrameSync.enabled() ? CauceFrameSync.get() : null;
            int transferSemaphores = frameSync == null ? 0 : frameSync.pendingSemaphoreCount(currentFrame);

            if (transferSemaphores > 0) {
                LongBuffer waitSemaphores = stack.mallocLong(transferSemaphores);
                IntBuffer waitStages = stack.mallocInt(transferSemaphores);

                for (int i = 0; i < transferSemaphores; i++) {
                    waitSemaphores.put(i, frameSync.pendingSemaphore(currentFrame, i));
                    waitStages.put(i, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
                }

                submitInfo.waitSemaphoreCount(transferSemaphores);
                submitInfo.pWaitSemaphores(waitSemaphores);
                submitInfo.pWaitDstStageMask(waitStages);
            }

            vkResetFences(device, inFlightFences.get(currentFrame));

            if (CauceFrameSync.takeLegacyWait(currentFrame)) {
                Synchronization.INSTANCE.waitFences();
            }

            if ((vkResult = vkQueueSubmit(DeviceManager.getGraphicsQueue().queue(), submitInfo, inFlightFences.get(currentFrame))) != VK_SUCCESS) {
                vkResetFences(device, inFlightFences.get(currentFrame));
                throw new RuntimeException("Failed to submit draw command buffer: %s".formatted(VkResult.decode(vkResult)));
            }

            if (frameSync != null) {
                frameSync.clearPendingSemaphores(currentFrame, inFlightFences.get(currentFrame));
            }

            vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX);

            this.beginRenderPass(stack);
        }
    }

    public void endRenderPass() {
        endRenderPass(currentCmdBuffer);
    }

    public void endRenderPass(VkCommandBuffer commandBuffer) {
        // [DELTA] F-SUN (2026-10-19): el `boundRenderPass` puede ser NULL mientras el framebuffer SI
        // esta puesto (estado normal en FRAME_START: el framebuffer principal es el destino pero su
        // render pass todavia no se ha abierto). Antes esto reventaba con NPE
        // ("Cannot invoke RenderPass.endRendering because this.boundRenderPass is null") cuando se
        // llamaba desde ahi => el pase de entidades al shadow map (la silueta de los mobs) NUNCA
        // corria. Sin pass abierto no hay nada que cerrar => se sale igual.
        if (skipRendering || this.boundFramebuffer == null || this.boundRenderPass == null)
            return;

        // [DELTA] dynamic-as-base: un solo dispatch (el cierre KHR + la contabilidad de
        // layouts viven en RenderPass.endRendering; el clasico es byte-identico).
        this.boundRenderPass.endRendering(commandBuffer);

        this.boundRenderPass = null;
        this.boundFramebuffer = null;
        clearViewportScale();

        GlFramebuffer.resetBoundFramebuffer();
    }

    private final it.unimi.dsi.fastutil.ints.IntOpenHashSet loggedSkipSizes = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();

    private static boolean loggedDetachedClear = false;

    public boolean beginRendering(RenderPass renderPass, Framebuffer framebuffer) {
        if (skipRendering || !recordingCmds)
            return false;

        net.vulkanmod.vulkan.texture.VulkanImage color = framebuffer.getColorAttachment();
        if (color == null || color.getImageView() == 0L) {
            int key = framebuffer.getWidth() * 100000 + framebuffer.getHeight();
            if (loggedSkipSizes.add(key)) {
                Initializer.LOGGER.warn("Skipping render pass with freed/invalid color attachment (fb {}x{}, colorNull={})",
                        framebuffer.getWidth(), framebuffer.getHeight(), color == null);
            }
            return false;
        }

        if (this.boundFramebuffer != framebuffer) {
            this.endRenderPass(currentCmdBuffer);

            try (MemoryStack stack = stackPush()) {
                framebuffer.beginRenderPass(currentCmdBuffer, renderPass, stack);
            }

            this.boundFramebuffer = framebuffer;
        }
        return true;
    }

    public void preInitFrame() {
        if (net.vulkanmod.compat.observer.CompatProfiler.ENABLED || Initializer.CONFIG.adaptiveChunkUploads) {
            net.vulkanmod.compat.observer.CompatProfiler.cpuFrameStart = System.nanoTime();
        }

        // [DELTA] (2026-10-28) Cauce-V C0: espera ACOTADA del frame que se recicla, en vez del
        // pool global de 50 fences con UINT64_MAX. Si el presupuesto se agota la linea [sync]
        // lo canta como huerfano y se espera sin limite (no se puede reciclar staging en uso).
        // Sin la bandera: exactamente el guard de antes. (^_^)
        if (CauceFrameSync.enabled()) {
            CauceFrameSync.get().waitFrame(currentFrame, budgetNanos());
            // [DELTA] (2026-10-28) LA CARRERA HEREDADA, CERRADA AQUI (detras de vk.sync): las
            // subidas de este frame escriben en memoria que el uso ANTERIOR de esta ranura
            // todavia puede estar leyendo por la cola de graphics; su fence solo se esperaba en
            // `beginFrame`, que llega DESPUES de `uploadSections`. Se espera antes, y el
            // instrumento lo publica aparte (`graficos_*`) para que un frame atascado no se
            // esconda detras de un `espera_media_ms` limpio. Sin la bandera, nada de esto corre.
            // (^-^)
            esperarFenceGraficos(currentFrame);
        } else if (lastReset == currentFrame) {
            Synchronization.INSTANCE.waitFences();
        }

        lastReset = currentFrame;

        CauceVkStats.tick();

        // [DELTA] (2026-10-28) Cauce-V C2: las arenas del carril de subida se reciclan aqui, justo
        // despues de confirmar que las copias de este frame estan hechas. (^_^)
        UploadManager.INSTANCE.resetUploadFrame(currentFrame);

        drawer.resetBuffers(currentFrame);

        Vulkan.getStagingBuffer().reset();

        long _t = FrameTimer.instance() != null ? System.nanoTime() : 0;
        WorldRenderer.getInstance().uploadSections();
        UploadManager.INSTANCE.submitUploads();
        if (FrameTimer.instance() != null) FrameTimer.instance().addUploadNanos(System.nanoTime() - _t);
    }

    private static long budgetNanos() {
        return (long) (CauceVkConfig.SYNC_BUDGET_MS * 1_000_000.0d);
    }

    /**
     * [DELTA] (2026-10-28) Espera el fence de graphics de la ranura que se va a reescribir, con
     * un `vkGetFenceStatus` barato por delante: en regimen el fence ya esta senalado y esto no
     * cuesta nada; cuando la CPU va por delante, se paga lo que hay que pagar (no se puede
     * escribir memoria que la GPU lee). Los fences nacen senalados
     * (`VK_FENCE_CREATE_SIGNALED_BIT`), asi que el primer frame no bloquea. (^o^)
     */
    private void esperarFenceGraficos(int frame) {
        long fence = inFlightFences.get(frame);

        if (vkGetFenceStatus(device, fence) == VK_SUCCESS) {
            return;
        }

        long start = System.nanoTime();
        long consulta = budgetNanos();
        boolean huerfano = false;

        if (consulta > 0L) {
            huerfano = vkWaitForFences(device, fence, true, consulta) != VK_SUCCESS;
        }

        if (consulta == 0L || huerfano) {
            vkWaitForFences(device, fence, true, VUtil.UINT64_MAX);
        }

        CauceFrameSync.get().waitGraphicsFence(System.nanoTime() - start, huerfano);
    }

    public void addUsedPipeline(Pipeline pipeline) {
        usedPipelines.add(pipeline);
    }

    public void removeUsedPipeline(Pipeline pipeline) {
        usedPipelines.remove(pipeline);
    }

    private void resetDescriptors() {
        for (Pipeline pipeline : usedPipelines) {
            pipeline.resetDescriptorPool(currentFrame);
        }

        usedPipelines.clear();
        boundPipeline = null;
        boundPipelineHandle = 0;

        // force re-set on first pipeline bind of the new frame
        blendConstantsApplied = false;
        stencilStateApplied = false;
    }

    void waitForSwapChain() {
        vkResetFences(device, inFlightFences.get(currentFrame));

        try (MemoryStack stack = MemoryStack.stackPush()) {

            VkSubmitInfo info = VkSubmitInfo.calloc(stack)
                    .sType$Default()
                    .pWaitSemaphores(stack.longs(imageAvailableSemaphores.get(currentFrame)))
                    .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));

            vkQueueSubmit(DeviceManager.getGraphicsQueue().queue(), info, inFlightFences.get(currentFrame));
            vkWaitForFences(device, inFlightFences.get(currentFrame), true, -1);
        }
    }

    private void recreateSwapChain() {
        // [DELTA] (2026-10-28) Cauce-V C0: con el marco por frame hay que drenar TODOS los frames;
        // sin la bandera, el pool global de siempre. (^_^)
        if (CauceFrameSync.enabled()) {
            CauceFrameSync.get().waitAllFrames();
        } else {
            Synchronization.INSTANCE.waitFences();
        }

        Vulkan.waitIdle();

        commandBuffers.forEach(commandBuffer -> vkResetCommandBuffer(commandBuffer, 0));

        Vulkan.getSwapChain().recreate();

        destroySyncObjects();

        int newFramesNum = Initializer.CONFIG.frameQueueSize;
        imagesNum = getSwapChain().getImagesNum();

        if (framesNum != newFramesNum) {
            UploadManager.INSTANCE.submitUploads();

            framesNum = newFramesNum;
            MemoryManager.createInstance(newFramesNum);
            createStagingBuffers();
            allocateCommandBuffers();

            Pipeline.recreateDescriptorSets(framesNum);

            drawer.createResources(framesNum);

            // [DELTA] (2026-12-18) **EL FRAME TIMER SE REHACE CON EL TAMANO NUEVO.**
            // MEDIDO en la partida del General (log 18-12 19:02:38): subio la opcion `frameQueue`
            // (2 -> 4) y el cliente murio con `ArrayIndexOutOfBoundsException: Index 2 out of bounds
            // for length 2` en `FrameTimer.onBeginFrame`: `written[]` y el queryPool se crearon con
            // el framesNum del ARRANQUE y `currentFrame` pasa a recorrer el rango NUEVO. El device ya
            // esta en idle (waitIdle arriba) => se puede destruir y re-crear sin riesgo. (x_x)
            FrameTimer.destroy();
            FrameTimer.init(framesNum);
        }

        createSyncObjects();

        this.onResizeCallbacks.forEach(Runnable::run);
        ((WindowAccessor) (Object) Minecraft.getInstance().getWindow()).getEventHandler().resizeDisplay();

        currentFrame = 0;
    }

    public void cleanUpResources() {
        FrameTimer.destroy();

        destroySyncObjects();

        // [DELTA] (2026-10-28) Cauce-V C0/C2: el device ya esta idle (Vulkan.cleanUp), se pueden
        // soltar los semaforos del marco por frame y parar el carril de subida. (^_^)
        if (UploadManager.INSTANCE != null) {
            UploadManager.INSTANCE.shutdownUploadLanes();
        }

        if (CauceFrameSync.enabled()) {
            CauceFrameSync.get().destroy();
        }

        drawer.cleanUpResources();
        mainPass.cleanup();

        pipelineManager.destroyPipelines();
        VTextureSelector.getWhiteTexture().free();
    }

    private void destroySyncObjects() {
        for (int i = 0; i < framesNum; ++i) {
            vkDestroyFence(device, inFlightFences.get(i), null);
            vkDestroySemaphore(device, imageAvailableSemaphores.get(i), null);
            vkDestroySemaphore(device, renderFinishedSemaphores.get(i), null);
        }
    }

    public void setBoundFramebuffer(Framebuffer framebuffer) {
        this.boundFramebuffer = framebuffer;
    }

    public void setBoundRenderPass(RenderPass boundRenderPass) {
        this.boundRenderPass = boundRenderPass;
    }

    /** [DELTA v10] Limpia el framebuffer bindeado (sub-passes que cierran por su cuenta). */
    public void clearBoundFramebuffer() {
        this.boundFramebuffer = null;
    }

    public RenderPass getBoundRenderPass() {
        return boundRenderPass;
    }

    public void setMainPass(MainPass mainPass) {
        this.mainPass = mainPass;
    }

    public MainPass getMainPass() {
        return this.mainPass;
    }

    public PipelineManager getPipelineManager() {
        return this.pipelineManager;
    }

    public void addOnResizeCallback(Runnable runnable) {
        this.onResizeCallbacks.add(runnable);
    }

    public boolean bindGraphicsPipeline(net.vulkanmod.render.pipeline.RenderPipeline renderPipeline) {
        GraphicsPipeline pipeline = (GraphicsPipeline) renderPipeline;
        VkCommandBuffer commandBuffer = currentCmdBuffer;

        if (boundRenderPass == null) {
            return false;
        }

        PipelineState currentState = PipelineState.getCurrentPipelineState(boundRenderPass);
        // [DELTA] U1 R4: variante MSAA del pipeline si el framebuffer ligado tiene
        // samples>1 (Gaussian AA); samples=1 delega en el camino vanilla.
        final int samples = boundRenderPass.getFramebuffer() != null
                ? boundRenderPass.getFramebuffer().getSamples() : 1;
        final long handle = pipeline.getHandle(currentState, samples);

        if (handle == 0L) {
            return false;
        }

        if (boundPipelineHandle != handle) {
            vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            boundPipelineHandle = handle;
            boundPipeline = pipeline;
            addUsedPipeline(pipeline);
        }

        float blendR = VRenderSystem.blendColor.get(0);
        float blendG = VRenderSystem.blendColor.get(1);
        float blendB = VRenderSystem.blendColor.get(2);
        float blendA = VRenderSystem.blendColor.get(3);
        if (!blendConstantsApplied
                || blendR != appliedBlendConstants[0]
                || blendG != appliedBlendConstants[1]
                || blendB != appliedBlendConstants[2]
                || blendA != appliedBlendConstants[3]) {
            vkCmdSetBlendConstants(commandBuffer, VRenderSystem.blendColor);
            appliedBlendConstants[0] = blendR;
            appliedBlendConstants[1] = blendG;
            appliedBlendConstants[2] = blendB;
            appliedBlendConstants[3] = blendA;
            blendConstantsApplied = true;
        }

        if (currentState.stencilTestEnabled()
                && boundRenderPass != null
                && VulkanImage.hasStencilComponent(boundRenderPass.getFramebuffer().getDepthFormat())) {
            int stencilRef = VRenderSystem.stencilRef;
            int stencilCompareMask = VRenderSystem.stencilFuncMask;
            int stencilWriteMask = VRenderSystem.stencilWriteMask;
            if (!stencilStateApplied
                    || stencilRef != appliedStencilRef
                    || stencilCompareMask != appliedStencilCompareMask
                    || stencilWriteMask != appliedStencilWriteMask) {
                vkCmdSetStencilReference(commandBuffer, VK_STENCIL_FACE_FRONT_AND_BACK, stencilRef);
                vkCmdSetStencilCompareMask(commandBuffer, VK_STENCIL_FACE_FRONT_AND_BACK, stencilCompareMask);
                vkCmdSetStencilWriteMask(commandBuffer, VK_STENCIL_FACE_FRONT_AND_BACK, stencilWriteMask);
                appliedStencilRef = stencilRef;
                appliedStencilCompareMask = stencilCompareMask;
                appliedStencilWriteMask = stencilWriteMask;
                stencilStateApplied = true;
            }
        }

        return true;
    }

    public void uploadAndBindUBOs(net.vulkanmod.render.pipeline.RenderPipeline renderPipeline) {
        Pipeline pipeline = (Pipeline) renderPipeline;
        VkCommandBuffer commandBuffer = currentCmdBuffer;
        if (GuiRenderTrace.isActive()) {
            boolean hasColorModulator = pipeline.getBuffers().stream()
                    .flatMap(ubo -> ubo.getUniforms().stream())
                    .anyMatch(uniform -> "ColorModulator".equals(uniform.getName()));
            GuiRenderTrace.logUboUpload("pipeline=" + pipeline.name
                    + " ColorModulator=" + hasColorModulator
                    + " alpha=" + VRenderSystem.getShaderColor().getFloat(12));
        }
        pipeline.bindDescriptorSets(commandBuffer, currentFrame);
    }

    public void pushConstants(net.vulkanmod.render.pipeline.RenderPipeline renderPipeline) {
        Pipeline pipeline = (Pipeline) renderPipeline;
        VkCommandBuffer commandBuffer = currentCmdBuffer;

        PushConstants pushConstants = pipeline.getPushConstants();

        try (MemoryStack stack = stackPush()) {
            ByteBuffer buffer = stack.malloc(pushConstants.getSize());
            long ptr = MemoryUtil.memAddress0(buffer);
            pushConstants.update(ptr);

            nvkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, pushConstants.getSize(), ptr);
        }

    }

    public Pipeline getBoundPipeline() {
        return boundPipeline;
    }

    private static void resetDynamicState(VkCommandBuffer commandBuffer) {
        vkCmdSetDepthBias(commandBuffer, 0.0F, 0.0F, 0.0F);

        vkCmdSetLineWidth(commandBuffer, 1.0F);
    }

    public static void setDepthBias(float units, float factor) {
        VkCommandBuffer commandBuffer = INSTANCE.currentCmdBuffer;

        vkCmdSetDepthBias(commandBuffer, units, 0.0f, factor);
    }

    public static void clearAttachments(int v) {
        Renderer renderer = Renderer.getInstance();
        Framebuffer framebuffer = renderer.boundFramebuffer;

        // [DELTA v10] vkCmdClearAttachments SOLO es valido DENTRO de un render pass. El check
        // previo miraba unicamente `boundFramebuffer`; si el pass ya cerro (boundRenderPass
        // == null) pero el framebuffer quedo seteado, la llamada salia FUERA de pass => UB =>
        // crash del driver (medido en el gametest Vulkan: EXCEPTION_ACCESS_VIOLATION en
        // nvoglv64.dll llamando vkCmdClearAttachments desde VRenderSystem.clear).
        if (framebuffer == null || renderer.getBoundRenderPass() == null) {
            if (skipRendering || !isRecording())
                return;

            if (!loggedDetachedClear) {
                loggedDetachedClear = true;
                Initializer.LOGGER.warn("Clear requested with no active render pass; retargeting the main render target (mask {})", v);
            }

            renderer.mainPass.rebindMainTarget();
            framebuffer = renderer.boundFramebuffer;

            if (framebuffer == null)
                return;
        }

        clearAttachments(v, framebuffer.getWidth(), framebuffer.getHeight());
    }

    public static void clearAttachments(int v, int width, int height) {
        if (skipRendering)
            return;

        try (MemoryStack stack = stackPush()) {
            Framebuffer framebuffer = INSTANCE.boundFramebuffer;
            if (framebuffer == null)
                return;

            VkClearValue colorValue = VkClearValue.calloc(stack);
            colorValue.color().float32(VRenderSystem.clearColor);

            VkClearValue depthValue = VkClearValue.calloc(stack);
            depthValue.depthStencil().set(VRenderSystem.clearDepthValue, VRenderSystem.clearStencilValue);

            boolean clearColor = (v & GL_COLOR_BUFFER_BIT) != 0;
            boolean clearDepth = (v & GL_DEPTH_BUFFER_BIT) != 0;
            boolean clearStencil = (v & GL_STENCIL_BUFFER_BIT) != 0
                    && VulkanImage.hasStencilComponent(framebuffer.getDepthFormat());
            boolean clearDepthStencil = clearDepth || clearStencil;

            if (clearDepth) {
                // snapshot world depth before the clear wipes it
                INSTANCE.mainPass.onDepthClear(framebuffer, clearColor);
                // pass may want the depth kept for the resolve to sample; color still cleared
                if (INSTANCE.mainPass.suppressDepthClear(framebuffer)) {
                    clearDepth = false;
                    clearDepthStencil = clearStencil;
                }
            }

            int attachmentsCount = (clearColor ? 1 : 0) + (clearDepthStencil ? 1 : 0);
            if (attachmentsCount == 0)
                return;

            final VkClearAttachment.Buffer pAttachments = VkClearAttachment.malloc(attachmentsCount, stack);
            int attachmentIndex = 0;

            if (clearColor) {
                VkClearAttachment clearColorAttachment = pAttachments.get(attachmentIndex++);
                clearColorAttachment.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                clearColorAttachment.colorAttachment(0);
                clearColorAttachment.clearValue(colorValue);
            }

            if (clearDepthStencil) {
                int aspectMask = 0;
                if (clearDepth)
                    aspectMask |= VK_IMAGE_ASPECT_DEPTH_BIT;
                if (clearStencil)
                    aspectMask |= VK_IMAGE_ASPECT_STENCIL_BIT;

                VkClearAttachment clearDepthAttachment = pAttachments.get(attachmentIndex);
                clearDepthAttachment.aspectMask(aspectMask);
                clearDepthAttachment.colorAttachment(0);
                clearDepthAttachment.clearValue(depthValue);
            }

            if (width <= 0 || height <= 0) {
                if (Boolean.getBoolean("organellium.debug.clearTrace")) {
                    Initializer.LOGGER.warn("[clearTrace] SKIP clear con extent invalido {}x{} (v={})", width, height, v);
                }
                return;
            }

            VkRect2D renderArea = VkRect2D.malloc(stack);
            renderArea.offset().set(0, 0);
            renderArea.extent().set(width, height);

            VkClearRect.Buffer pRect = VkClearRect.malloc(1, stack);
            pRect.rect(renderArea);
            pRect.baseArrayLayer(0);
            pRect.layerCount(1);

            // [DELTA v10] Traza del estado del clear (para cazar el crash del gametest Vulkan:
            // EXCEPTION_ACCESS_VIOLATION en vkCmdClearAttachments). El ultimo log antes del
            // crash = el estado culpable. -Dorganellium.debug.clearTrace=true.
            if (Boolean.getBoolean("organellium.debug.clearTrace")) {
                Initializer.LOGGER.info("[clearTrace] v={} extent={}x{} pass={} fb={} attachments={} cmd={}",
                        v, width, height, INSTANCE.boundRenderPass != null,
                        INSTANCE.boundFramebuffer, attachmentsCount, INSTANCE.currentCmdBuffer);
            }

            vkCmdClearAttachments(INSTANCE.currentCmdBuffer, pAttachments, pRect);
        }
    }

    public static void setInvertedViewport(int x, int y, int width, int height) {
        setViewport(x, y + height, width, -height);
    }

    public static void setViewport(int x, int y, int width, int height) {
        try (MemoryStack stack = stackPush()) {
            setViewport(x, y, width, height, stack);
        }
    }

    public static void setViewport(int x, int y, int width, int height, MemoryStack stack) {
        if (!INSTANCE.recordingCmds)
            return;

        Framebuffer framebuffer = INSTANCE.boundFramebuffer;
        if (INSTANCE.shouldScaleViewportToBoundFramebuffer(framebuffer)) {
            x = INSTANCE.scaleViewportToBoundFramebuffer(x, INSTANCE.viewportLogicalWidth, framebuffer.getWidth());
            y = INSTANCE.scaleViewportToBoundFramebuffer(y, INSTANCE.viewportLogicalHeight, framebuffer.getHeight());
            width = INSTANCE.scaleViewportToBoundFramebuffer(width, INSTANCE.viewportLogicalWidth, framebuffer.getWidth());
            height = INSTANCE.scaleViewportToBoundFramebuffer(height, INSTANCE.viewportLogicalHeight, framebuffer.getHeight());
        }

        VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
        viewport.x(x);
        viewport.y(height + y);
        viewport.width(width);
        viewport.height(-height);
        viewport.minDepth(0.0f);
        viewport.maxDepth(1.0f);

        vkCmdSetViewport(INSTANCE.currentCmdBuffer, 0, viewport);
    }

    public static void setViewportScale(int logicalWidth, int logicalHeight) {
        INSTANCE.viewportLogicalWidth = logicalWidth;
        INSTANCE.viewportLogicalHeight = logicalHeight;
    }

    public static void clearViewportScale() {
        if (INSTANCE == null) {
            return;
        }

        INSTANCE.viewportLogicalWidth = 0;
        INSTANCE.viewportLogicalHeight = 0;
    }

    private boolean shouldScaleViewportToBoundFramebuffer(Framebuffer framebuffer) {
        return framebuffer != null
                && this.viewportLogicalWidth > 0
                && this.viewportLogicalHeight > 0
                && (framebuffer.getWidth() != this.viewportLogicalWidth
                || framebuffer.getHeight() != this.viewportLogicalHeight);
    }

    private int scaleViewportToBoundFramebuffer(int value, int logicalSize, int framebufferSize) {
        return Math.round(value * (framebufferSize / (float) logicalSize));
    }

    public static void resetViewport() {
        try (MemoryStack stack = stackPush()) {
            int width = getSwapChain().getWidth();
            int height = getSwapChain().getHeight();

            VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
            viewport.x(0.0f);
            viewport.y(height);
            viewport.width(width);
            viewport.height(-height);
            viewport.minDepth(0.0f);
            viewport.maxDepth(1.0f);

            vkCmdSetViewport(INSTANCE.currentCmdBuffer, 0, viewport);
        }
    }

    private static final int[] SCISSOR_BOX = new int[4];

    public static void setScissor(int x, int y, int width, int height) {

        SCISSOR_BOX[0] = x;
        SCISSOR_BOX[1] = y;
        SCISSOR_BOX[2] = width;
        SCISSOR_BOX[3] = height;

        if (INSTANCE == null || !INSTANCE.recordingCmds || INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            int framebufferWidth = INSTANCE.boundFramebuffer.getWidth();
            int framebufferHeight = INSTANCE.boundFramebuffer.getHeight();

            int left = Math.max(0, x);
            int bottom = Math.max(0, y);
            int right = Math.min(framebufferWidth, x + Math.max(0, width));
            int top = Math.min(framebufferHeight, y + Math.max(0, height));
            int scissorWidth = Math.max(0, right - left);
            int scissorHeight = Math.max(0, top - bottom);

            VkRect2D.Buffer scissor = VkRect2D.malloc(1, stack);
            scissor.offset().set(left, framebufferHeight - top);
            scissor.extent().set(scissorWidth, scissorHeight);

            vkCmdSetScissor(INSTANCE.currentCmdBuffer, 0, scissor);
        }
    }

    public static void resetScissor() {
        if (INSTANCE == null || !INSTANCE.recordingCmds || INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer scissor = INSTANCE.boundFramebuffer.scissor(stack);
            vkCmdSetScissor(INSTANCE.currentCmdBuffer, 0, scissor);
            scissorEnabled = false;
        }
    }

    public static void setScissorEnabled(boolean enabled) {
        scissorEnabled = enabled;
        if (!enabled) {
            resetScissor();
        }
    }

    public static boolean isScissorEnabled() {
        return scissorEnabled;
    }

    public static int getScissorBox(int component) {
        return (component >= 0 && component < SCISSOR_BOX.length) ? SCISSOR_BOX[component] : 0;
    }

    public static void pushDebugSection(String s) {
        if (Vulkan.ENABLE_VALIDATION_LAYERS) {
            VkCommandBuffer commandBuffer = INSTANCE.currentCmdBuffer;

            try (MemoryStack stack = stackPush()) {
                VkDebugUtilsLabelEXT markerInfo = VkDebugUtilsLabelEXT.calloc(stack);
                markerInfo.sType(VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT);
                ByteBuffer string = stack.UTF8(s);
                markerInfo.pLabelName(string);
                vkCmdBeginDebugUtilsLabelEXT(commandBuffer, markerInfo);
            }
        }
    }

    public static void popDebugSection() {
        if (Vulkan.ENABLE_VALIDATION_LAYERS) {
            VkCommandBuffer commandBuffer = INSTANCE.currentCmdBuffer;

            vkCmdEndDebugUtilsLabelEXT(commandBuffer);
        }
    }

    public static void popPushDebugSection(String s) {
        popDebugSection();
        pushDebugSection(s);
    }

    public static int getFramesNum() {
        return INSTANCE.framesNum;
    }

    public static VkCommandBuffer getCommandBuffer() {
        return INSTANCE.currentCmdBuffer;
    }

    public static boolean isRecording() {
        return INSTANCE.recordingCmds;
    }

    public static void scheduleSwapChainUpdate() {
        swapChainUpdate = true;
    }
}
