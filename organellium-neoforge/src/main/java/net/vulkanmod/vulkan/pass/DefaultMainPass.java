// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.pass;

import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.api.CalderaBridge;
import net.vulkanmod.config.RenderScale;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.render.framegraph.FrameGraph;
import net.vulkanmod.render.framegraph.FrameGraphImpl;
import net.vulkanmod.render.framegraph.Phase;
import net.vulkanmod.render.pack.PackPipeline;
import net.vulkanmod.render.pack.ShaderPack;
import net.vulkanmod.rendergraph.radiance.pipeline.RadianceOpaqueTintPipeline;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.RenderPipelineProvider;
import net.vulkanmod.vulkan.shader.RenderPipelines;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.vulkan.util.DrawUtil;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;

import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;

public class DefaultMainPass implements MainPass {

    public static DefaultMainPass create() {
        return new DefaultMainPass();
    }

    private final SwapChain swapChain;
    private Framebuffer mainFramebuffer;
    private Framebuffer scaledFramebuffer;
    // [DELTA] GRANO (2026-12-19): el target escalado se construyo con el formato de 16F (clave
    // de reconstruccion, como samples/scale). (o_-)
    private boolean scaledFramebufferHdr;

    private VulkanImage capturedWorldDepth;
    private VulkanImage coloredShadowDepth;
    private VulkanImage capturedOpaqueDepth;
    // [DELTA] (2026-10-30) LA NIEBLA (docs/plans/niebla-gpu.md): las dos copias que lee el pase
    // de pantalla completa (el color del mundo y la profundidad). Son copias propias porque el
    // pase LEE el color mientras ESCRIBE sobre el attachment del framebuffer (leer y escribir el
    // mismo attachment es ilegal en Vulkan).
    private VulkanImage nieblaColor;
    private VulkanImage nieblaDepth;
    private int nieblaFallos;
    private boolean nieblaAvisado;
    /** [DELTA] (2026-10-30) El "una vez" del log de que el pase corre (distinto del aviso de fallo). */
    private boolean nieblaLogueado;
    /** [DELTA] (2026-10-30) El volcado del UBO (una vez): sin el no se sabe si la matriz llega. */
    private boolean nieblaVolcado;
    /**
     * [DELTA] (2026-10-30) LA NIEBLA SE APLICA UNA SOLA VEZ POR FRAME.
     *
     * <p>El frame de 1.21.1 hace VARIOS clears de profundidad (el de antes de la mano, y los de
     * antes/despues de la GUI). El pase tiene que correr SOLO en el primero (el que todavia tiene
     * el mundo): en los siguientes la profundidad ya esta limpia y el color ya lleva la GUI =&gt; la
     * niebla se acumularia varias veces (el velo se lavaria) y el HUD recibiria niebla.</p>
     *
     * <p>Se arma al empezar el frame y se consume en el primer clear (el mismo patron que
     * {@code depthEdgeWantWorldDepth}).</p>
     */
    private boolean nieblaWantDepth;
    private VulkanImage capturedForegroundDepth;
    // [DELTA] DepthEdgeAA: copia de la depth del mundo tomada ANTES del clear de
    // profundidad pre-GUI (GameRenderer.render lo borra tras el mundo) para que el
    // present pueda samplear la depth REAL aunque el buffer vivo ya este a 1.0.
    private VulkanImage depthEdgeWorldDepth;
    // [DELTA v6] evidencia one-shot: el present corre el shader con depth? (diagnostico)
    private boolean depthEdgePresentLogged;
    private boolean depthEdgePresentWarned;
    // [DELTA v7] solo se copia la PRIMERA depth-only clear por frame (la pre-mano, con
    // el terreno); se re-arma en el present. Ver DepthEdgeAA.shouldSnapshotWorldDepth.
    private boolean depthEdgeWantWorldDepth = true;
    // [DELTA v8] Historial del acumulador TAA. [DELTA v9] Ahora realimenta su PROPIA
    // [DELTA v10] Anillo temporal de 4 frames CRUDOS (cada uno jitterizado en otra
    // sub-posicion) = las muestras temporales del resolve por SELECCION. NO hay acumulado:
    // la seleccion NO promedia (docs/architecture/aa-gaussian.md).
    private final VulkanImage[] taaRing = new VulkanImage[4];
    private int taaRingFrame;
    private int scaledDepthClears;
    private boolean liveDepthIsForeground;

    private Framebuffer materialFramebuffer;
    private RenderPass materialRenderPass;
    private int materialW = -1, materialH = -1;
    private final Matrix4f materialModelView = new Matrix4f();
    private final Matrix4f materialProjection = new Matrix4f();
    private double materialCamX, materialCamY, materialCamZ;
    private boolean materialViewReady;

    private final ShadowMap shadowMap = new ShadowMap();
    public static boolean inEntityShadowPass = false;

    private static final double SHADOW_MOVE_THRESHOLD_SQ = 0.35 * 0.35;
    private static final float SHADOW_DRIFT_TOLERANCE = 1.15f;
    private double lastShadowCamX, lastShadowCamY, lastShadowCamZ;
    private float lastShadowLx, lastShadowLy, lastShadowLz;
    private int shadowRefreshFrames;
    private int lastShadowGeometryVersion = -1;
    private int lastShadowQuality = -1, lastShadowDistance = -1;
    private boolean shadowRenderedOnce;

    private RenderPass mainRenderPass;
    private RenderPass auxRenderPass;
    private RenderPass presentRenderPass;

    private RenderPass swapMainRenderPass;
    private RenderPass swapAuxRenderPass;
    private RenderPass scaledMainRenderPass;
    private RenderPass scaledAuxRenderPass;

    private int scaledFramebufferWidth = -1;
    private int scaledFramebufferHeight = -1;
    private int scaledFramebufferScale = RenderScale.DEFAULT;
    // [DELTA v13] samples MSAA del framebuffer escalado (clave de reconstruccion).
    private int scaledFramebufferSamples = 1;
    // [DELTA v13] evidencia one-shot del resolve MSAA.
    private boolean msaaResolveLogged;
    // [DELTA 2026-10-15] evidencia one-shot del combo MSAA + cadena HQAA.
    private boolean msaaHqaaLogged;
    // [DELTA 2026-10-15] ultimo nivel de AA logueado (para loguear en cada CAMBIO).
    private int aaDiagLastMode = -1;
    // [DELTA 2026-10-15] evidencia one-shot de que la AA forzo el offscreen a renderScale=100.
    private static boolean aaPathForcedLogged;
    private int scaledColorAttachmentGlId = -1;
    private int scaledDepthAttachmentGlId = -1;
    private boolean renderScaleResolvedThisFrame;
    private boolean mainTargetResolvedThisFrame;
    private boolean scaledFramebufferPendingDispose;
    private static int targetSwitches;

    public FrameGraphImpl frameGraph;
    private final Map<String, FrameGraphImpl> pluginFrameGraphs = new HashMap<>();

    DefaultMainPass() {
        this.swapChain = Vulkan.getSwapChain();
        this.mainFramebuffer = this.swapChain;
        this.frameGraph = RenderPipelines.active().frameGraph().get();

        // [DELTA] U1 R4: MSAA (Gaussian AA) - el conteo es constante por sesion; se
        // fija en el framebuffers ANTES de construir los render passes (1x = no-op).
        this.swapChain.setSamples(net.vulkanmod.render.aa.GaussianAASampleLocations.msaaSamples());

        bindRenderPasses();
        createPresentRenderPass();
    }

    private RenderPass[] buildRenderPasses(Framebuffer framebuffer) {
        RenderPass.Builder builder = RenderPass.builder(framebuffer);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getDepthAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_STORE);

        if (builder.getColorAttachmentInfo2() != null) {
            builder.getColorAttachmentInfo2().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            builder.getColorAttachmentInfo2().setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
        }

        RenderPass main = builder.build();

        builder = RenderPass.builder(framebuffer);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getDepthAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        if (builder.getColorAttachmentInfo2() != null) {
            builder.getColorAttachmentInfo2().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            builder.getColorAttachmentInfo2().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        }

        return new RenderPass[]{main, builder.build()};
    }

    private void bindRenderPasses() {
        if (this.scaledFramebuffer != null && this.mainFramebuffer == this.scaledFramebuffer) {
            if (this.scaledMainRenderPass == null) {
                RenderPass[] passes = buildRenderPasses(this.scaledFramebuffer);
                this.scaledMainRenderPass = passes[0];
                this.scaledAuxRenderPass = passes[1];
            }

            this.mainRenderPass = this.scaledMainRenderPass;
            this.auxRenderPass = this.scaledAuxRenderPass;
            return;
        }

        if (this.swapMainRenderPass == null) {
            RenderPass[] passes = buildRenderPasses(this.swapChain);
            this.swapMainRenderPass = passes[0];
            this.swapAuxRenderPass = passes[1];
        }

        this.mainRenderPass = this.swapMainRenderPass;
        this.auxRenderPass = this.swapAuxRenderPass;
    }

    private void createPresentRenderPass() {
        RenderPass.Builder builder = RenderPass.builder(this.swapChain);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getDepthAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_DONT_CARE);

        this.presentRenderPass = builder.build();
    }

    // [DELTA 2026-10-14] FIX del NPE al cambiar de nivel de AA en vivo (menu ->
    // reloadResourcePacks -> AaRuntime.applyOnReload -> swapChain.setSamples). Los
    // RenderPass CACHES capturan msaaSamples en el CONSTRUCTOR; al bajar a 1 sample
    // freeMsaaImages() deja getMsaaColor() en null y el pass viejo seguia bindeando la
    // imagen multi-sampled => NPE en RenderPass.fillColorAttachment (crash del
    // 14:29:22). Reconstruir TODO lo cacheado. Seguro: con DYNAMIC_RENDERING
    // cleanUp() es no-op y esto corre ENTRE frames (boundRenderPass se limpia por
    // frame, Renderer:427 => la identidad nueva no rompe las comparaciones ==).
    public void invalidateRenderPasses() {
        if (this.swapMainRenderPass != null) {
            this.swapMainRenderPass.cleanUp();
            this.swapMainRenderPass = null;
        }
        if (this.swapAuxRenderPass != null) {
            this.swapAuxRenderPass.cleanUp();
            this.swapAuxRenderPass = null;
        }
        if (this.scaledMainRenderPass != null) {
            this.scaledMainRenderPass.cleanUp();
            this.scaledMainRenderPass = null;
        }
        if (this.scaledAuxRenderPass != null) {
            this.scaledAuxRenderPass.cleanUp();
            this.scaledAuxRenderPass = null;
        }
        if (this.presentRenderPass != null) {
            this.presentRenderPass.cleanUp();
            this.presentRenderPass = null;
        }
        this.mainRenderPass = null;
        this.auxRenderPass = null;

        bindRenderPasses();
        createPresentRenderPass();
    }

    private void setMainFramebuffer(Framebuffer framebuffer) {
        if (this.mainFramebuffer == framebuffer) {
            return;
        }

        targetSwitches++;

        this.mainFramebuffer = framebuffer;
        bindRenderPasses();
    }

    private void ensureMainFramebuffer() {
        if (this.mainTargetResolvedThisFrame) {
            return;
        }

        resolveMainFramebuffer();
    }

    private void resolveMainFramebuffer() {
        this.mainTargetResolvedThisFrame = true;

        // [DELTA v10/v11] Render scale efectivo: override de sesion (smoke/A-B) o el
        // supermuestreo IMPLICITO del nivel de AA. Las muestras ESPACIALES del dither EXIGEN
        // render a Sx (a 1x las sub-posiciones caen dentro del mismo texel => sin info nueva).
        // Se toma el MAYOR para no pisar un renderScale del usuario (FSR) mas alto.
        int cfgScale = Integer.getInteger("organellium.render.renderScale", Initializer.CONFIG.renderScale);
        int scale = RenderScale.clamp(Math.max(cfgScale,
                net.vulkanmod.render.aa.GaussianAA.supersampleScale()));

        if (!shouldUseScaledFramebuffer(scale)) {
            setMainFramebuffer(this.swapChain);
            this.scaledFramebufferPendingDispose = true;
            return;
        }

        this.scaledFramebufferPendingDispose = false;

        int scaledWidth = RenderScale.scaleDimension(this.swapChain.getWidth(), scale);
        int scaledHeight = RenderScale.scaleDimension(this.swapChain.getHeight(), scale);

        // [DELTA v13] Los SAMPLES MSAA entran en la clave del framebuffer: cambiar de modo
        // MSAA 2x <-> 4x (mismo scale) DEBE reconstruir el attachment multi-sampled.
        int msaaSamples = net.vulkanmod.render.aa.GaussianAASampleLocations.msaaSamples();
        // [DELTA] GRANO (2026-12-19): con el grano encendido la escena se pinta en RGBA16F (el
        // gradiente llega con precision al pase de dither y las bandas NO se han horneado ya en
        // 8 bits). El formato entra en la clave: girar el flag reconstruye el target. (o_-)
        boolean granoHdr = team.visceral.organellium.render.post.Grano.hdr();
        if (this.scaledFramebuffer == null
                || this.scaledFramebufferWidth != scaledWidth
                || this.scaledFramebufferHeight != scaledHeight
                || this.scaledFramebufferScale != scale
                || this.scaledFramebufferSamples != msaaSamples
                || this.scaledFramebufferHdr != granoHdr) {
            disposeScaledFramebuffer();

            Framebuffer.Builder scaledBuilder = Framebuffer.builder(scaledWidth, scaledHeight, 1, true)
                    .setLinearFiltering(true)
                    .setColorAttachment2Format(VK_FORMAT_R16G16B16A16_SFLOAT)
                    .setDepthFormat(org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT)
                    // [DELTA] U1 R4: MSAA en el target escalado (Gaussian AA; 1x = no-op).
                    .setSamples(msaaSamples);
            if (granoHdr) {
                scaledBuilder.setFormat(VK_FORMAT_R16G16B16A16_SFLOAT);
            }
            this.scaledFramebuffer = scaledBuilder.build();
            this.scaledFramebufferHdr = granoHdr;
            this.scaledColorAttachmentGlId = GlTexture.genTextureId();
            GlTexture.bindIdToImage(this.scaledColorAttachmentGlId, this.scaledFramebuffer.getColorAttachment());
            this.scaledDepthAttachmentGlId = GlTexture.genTextureId();
            GlTexture.bindIdToImage(this.scaledDepthAttachmentGlId, this.scaledFramebuffer.getDepthAttachment());
            this.scaledFramebufferWidth = scaledWidth;
            this.scaledFramebufferHeight = scaledHeight;
            this.scaledFramebufferScale = scale;
            this.scaledFramebufferSamples = msaaSamples;
            // [DELTA 2026-10-14] disposeScaledFramebuffer() destruyo los passes escalados;
            // re-vincular para reconstruirlos con el sampleCount NUEVO. Sin esto,
            // mainRenderPass queda apuntando al objeto viejo (conteo stale) y bindea
            // getMsaaColor()==null cuando el nivel baja a 1x => NPE (mismo bug del
            // crash 14:29:22, rama escalada).
            bindRenderPasses();
        }

        setMainFramebuffer(this.scaledFramebuffer);
    }

    private boolean shouldUseScaledFramebuffer(int scale) {
        Minecraft minecraft = Minecraft.getInstance();

        boolean base = this.swapChain.getWidth() > 0
                && this.swapChain.getHeight() > 0
                && minecraft.level != null;

        if (postShaderActive())
            return base;

        // [DELTA] DepthEdgeAA: con el flag ON el mundo renderiza offscreen aunque
        // renderScale==100 (mismo tamano de pantalla) para que el present pueda
        // samplear color + depth resuelta. Sin flag = condicion original intacta.
        if (net.vulkanmod.render.aa.DepthEdgeAA.active()) {
            if (!RenderScale.isScaled(scale)) {
                // solo cuenta como "forzado" cuando el flag metio el offscreen
                // (con renderScale<100 el path ya era offscreen)
                net.vulkanmod.render.aa.DepthEdgeAA.logPathForced(scale);
            }
            return base;
        }

        // [DELTA] L3-Vulkan: glow/bloom (Dual-Kawase) viven en el camino OFFScreen (el present
        // que lee la escena resuelta). Con renderScale==100 se fuerza el offscreen del MISMO
        // tamano para que el post corra. Con los flags OFF no se fuerza: camino intacto.
        if (net.vulkanmod.render.post.KawaseOptions.active()) {
            return base;
        }

        // [DELTA] GRANO (2026-12-19): el pase de dither vive en el present (camino offscreen), igual
        // que Kawase/DepthEdge: con renderScale=100 y AA apagado hay que forzar el offscreen del
        // mismo tamano o el grano no correria nunca. (o_-)
        if (team.visceral.organellium.render.post.Grano.activo()) {
            return base;
        }

        // [DELTA 2026-10-15] La AA entera (TAA / MorphAA / MSAA) vive DENTRO del camino
        // offscreen: resolveScaledFramebufferToSwapchain() solo corre si
        // isUsingScaledFramebuffer() (scaledFramebuffer != null && mainFramebuffer ==
        // scaledFramebuffer). Con renderScale==100 no habia offscreen => NINGUN modo de AA
        // corria. MEDIDO con [AA-DIAG]: cfgRenderScale=100 isScaled=false scaledFb=false
        // con prop.hqaa=true prop.msaa=2 msaa()=true hqaa()=true => los flags y los gates
        // estaban BIEN y aun asi no corria nada. Mismo patron que el branch de DepthEdgeAA
        // de arriba: forzar el offscreen (mismo tamano de pantalla).
        // Con aaLevel=0 (Off, el default del config) NO se fuerza: camino intacto.
        // [DELTA 2026-10-15] La condicion incluye los OVERRIDES de sesion (msaa() cubre el flag
        // -Dorganellium.render.msaa=N y el nivel Alto; hqaa() cubre -Dorganellium.render.hqaa).
        // Sin esto el combo con aaLevel=0 (Off + flags, el caso que veniamos usando para probar)
        // quedaba bloqueado por el propio gate: el offscreen no se forzaba y la AA no corria.
        if (net.vulkanmod.render.aa.AaOptions.mode() != net.vulkanmod.render.aa.AaOptions.OFF
                || net.vulkanmod.render.aa.AaOptions.msaa()
                || net.vulkanmod.render.aa.AaOptions.hqaa()) {
            if (!RenderScale.isScaled(scale) && !aaPathForcedLogged) {
                aaPathForcedLogged = true;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[AA] offscreen forzado por la AA con renderScale={} (la AA vive en el camino offscreen)", scale);
            }
            return base;
        }

        return RenderScale.isScaled(scale) && base && minecraft.screen == null;
    }

    public static boolean postShaderActive() {
        return Initializer.CONFIG.shadersEnabled && !"off".equals(Initializer.CONFIG.selectedShader)
                && !net.vulkanmod.render.sodium.SodiumShaderBridge.isActive();
    }

    private void disposeScaledFramebuffer() {
        if (this.scaledFramebuffer == null) {
            return;
        }

        // [DELTA 2026-10-14] FIX del VK_ERROR_DEVICE_LOST al cambiar de nivel de AA en
        // vivo (menu -> reloadResourcePacks -> applyOnReload): este FB (con msaaColor/
        // msaaDepth) se destruye al inicio del frame SIGUIENTE con los command buffers
        // del frame anterior todavia EN VUELO referenciandolo => el submit fallaba con
        // DEVICE_LOST. Drenar la cola antes de liberar (mismo criterio que
        // SwapChain.setSamples y Vulkan.cleanUp).
        Vulkan.waitIdle();

        if (this.scaledMainRenderPass != null) {
            this.scaledMainRenderPass.cleanUp();
            this.scaledMainRenderPass = null;
        }
        if (this.scaledAuxRenderPass != null) {
            this.scaledAuxRenderPass.cleanUp();
            this.scaledAuxRenderPass = null;
        }

        this.scaledFramebuffer.cleanUp();
        this.scaledFramebuffer = null;

        if (this.capturedWorldDepth != null) {
            this.capturedWorldDepth.free();
            this.capturedWorldDepth = null;
        }
        if (this.coloredShadowDepth != null) {
            this.coloredShadowDepth.free();
            this.coloredShadowDepth = null;
        }
        if (this.capturedOpaqueDepth != null) {
            this.capturedOpaqueDepth.free();
            this.capturedOpaqueDepth = null;
        }

        // [DELTA] (2026-10-30) LA NIEBLA: sus dos copias (el color y la profundidad).
        if (this.nieblaColor != null) {
            this.nieblaColor.free();
            this.nieblaColor = null;
        }
        if (this.nieblaDepth != null) {
            this.nieblaDepth.free();
            this.nieblaDepth = null;
        }

        if (this.capturedForegroundDepth != null) {
            this.capturedForegroundDepth.free();
            this.capturedForegroundDepth = null;
        }

        // [DELTA] DepthEdgeAA: la copia de depth vive con el scaledFramebuffer.
        if (this.depthEdgeWorldDepth != null) {
            this.depthEdgeWorldDepth.free();
            this.depthEdgeWorldDepth = null;
        }

        if (this.scaledColorAttachmentGlId != -1) {
            GlTexture.setVulkanImage(this.scaledColorAttachmentGlId, null);
            this.scaledColorAttachmentGlId = -1;
        }

        if (this.scaledDepthAttachmentGlId != -1) {
            GlTexture.setVulkanImage(this.scaledDepthAttachmentGlId, null);
            this.scaledDepthAttachmentGlId = -1;
        }

        this.scaledFramebufferWidth = -1;
        this.scaledFramebufferHeight = -1;
        this.scaledFramebufferScale = RenderScale.DEFAULT;
        this.scaledFramebufferSamples = 1;
        this.scaledFramebufferHdr = false;
        // [DELTA] GRANO (2026-12-19): el target del dither se recrea en el siguiente present. (o_-)
        team.visceral.organellium.render.post.GranoChain.instance().liberar();
    }

    private boolean isUsingScaledFramebuffer() {
        return this.scaledFramebuffer != null && this.mainFramebuffer == this.scaledFramebuffer;
    }

    public static int consumeTargetSwitches() {
        int value = targetSwitches;
        targetSwitches = 0;
        return value;
    }

    @Override
    public int renderTargetWidth() {
        return this.mainFramebuffer.getWidth();
    }

    @Override
    public int renderTargetHeight() {
        return this.mainFramebuffer.getHeight();
    }

    @Override
    public String renderScaleStatus() {
        String target = this.scaledFramebuffer == null
                ? "none"
                : this.scaledFramebufferWidth + "x" + this.scaledFramebufferHeight;

        return String.format("scaledTarget=%s  swapchain=%dx%d  postShader=%b",
                target, this.swapChain.getWidth(), this.swapChain.getHeight(), postShaderActive());
    }

    @Override
    public void begin(VkCommandBuffer commandBuffer, MemoryStack stack) {
        this.renderScaleResolvedThisFrame = false;
        this.mainTargetResolvedThisFrame = false;
        this.scaledDepthClears = 0;
        this.liveDepthIsForeground = false;
        // [DELTA] (2026-10-30) LA NIEBLA: se arma para el PRIMER clear de profundidad del frame (el
        // que todavia tiene el mundo). Sin esto, el pase correria en los 3-4 clears (la niebla se
        // acumularia y el HUD la recibiria).
        this.nieblaWantDepth = true;

        if (this.scaledFramebufferPendingDispose) {
            disposeScaledFramebuffer();
            this.scaledFramebufferPendingDispose = false;
        }

        resolveMainFramebuffer();

        frameGraph.get().execute(
                Phase.FRAME_START, commandBuffer, stack, name -> null, () -> {});

        VulkanImage colorAttachment = this.mainFramebuffer.getColorAttachment();
        colorAttachment.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        this.mainFramebuffer.beginRenderPass(commandBuffer, this.mainRenderPass, stack);

        if (isUsingScaledFramebuffer()) {
            Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
        } else {
            Renderer.clearViewportScale();
        }

        VkViewport.Buffer pViewport = this.mainFramebuffer.viewport(stack);
        vkCmdSetViewport(commandBuffer, 0, pViewport);

        VkRect2D.Buffer pScissor = this.mainFramebuffer.scissor(stack);
        vkCmdSetScissor(commandBuffer, 0, pScissor);
    }

    @Override
    public void end(VkCommandBuffer commandBuffer) {
        // [DELTA 2026-10-15] Diagnostico del gate de la AA. Va ACA y no dentro de
        // resolveScaledFramebufferToSwapchain: ese metodo solo corre si el gate YA paso, asi
        // que un log adentro es circular (no aparece nunca justo cuando mas se lo necesita).
        logAaDiag();
        Renderer.getInstance().endRenderPass(commandBuffer);

        try(MemoryStack stack = MemoryStack.stackPush()) {
            SwapChain swapChain = Vulkan.getSwapChain();

            if (isUsingScaledFramebuffer()) {
                resolveScaledFramebufferToSwapchain(commandBuffer, false);
            }

            swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        }

        int result = vkEndCommandBuffer(commandBuffer);
        if(result != VK_SUCCESS) {
            throw new RuntimeException("Failed to record command buffer:" + result);
        }
    }

    @Override
    public void resolveRenderScaleForGui() {
        if (!isUsingScaledFramebuffer() || this.renderScaleResolvedThisFrame) {
            return;
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);
        resolveScaledFramebufferToSwapchain(commandBuffer, true);
        this.renderScaleResolvedThisFrame = true;
        setMainFramebuffer(this.swapChain);
    }

    public void renderShadowMap(VkCommandBuffer commandBuffer, MemoryStack stack) {
        Minecraft mc = Minecraft.getInstance();
        // [DELTA] F-SUN (2026-10-19): el gate original era `shadowsEnabled && postShaderActive()`.
        // `postShaderActive()` es el camino de POST-PROCESO DEL VENDOR (Camille/radiance), que en la
        // config de Organellium esta APAGADO => el pase de sombras del sol nunca corria. Ahora el
        // camino de Organellium (el terreno con su propio campo de luz) puede pedirlo con su propio
        // flag, y el camino del vendor se queda EXACTAMENTE igual.
        if (!Initializer.CONFIG.shadowsEnabled || mc.level == null) {
            return;
        }
        if (!postShaderActive() && !team.visceral.organellium.render.lighting.SunShadow.ENABLED) {
            return;
        }
        float a = net.vulkanmod.vulkan.VRenderSystem.smoothTimeOfDay(mc) * ((float) Math.PI * 2.0f);

        float lx = -(float) Math.sin(a);
        float lh = (float) Math.cos(a);
        float ly = lh * net.vulkanmod.vulkan.VRenderSystem.SUN_TILT_COS;
        float lz = lh * net.vulkanmod.vulkan.VRenderSystem.SUN_TILT_SIN;

        if (ly < 0.0f) { lx = -lx; ly = -ly; lz = -lz; }

        if (ly <= 0.02f) {
            this.shadowRenderedOnce = false;
            return;
        }

        Vec3 camPos = mc.gameRenderer.getMainCamera().getPosition();

        double dx = camPos.x - this.lastShadowCamX;
        double dy = camPos.y - this.lastShadowCamY;
        double dz = camPos.z - this.lastShadowCamZ;

        double movedSq = dx * dx + dy * dy + dz * dz;

        float dlx = lx - this.lastShadowLx;
        float dly = ly - this.lastShadowLy;
        float dlz = lz - this.lastShadowLz;
        float drift = (float) Math.sqrt(dlx * dlx + dly * dly + dlz * dlz);
        float driftThreshold = SHADOW_DRIFT_TOLERANCE * 2.0f / ShadowMap.currentResolution();

        int geometryVersion = net.vulkanmod.render.chunk.WorldRenderer.getGeometryVersion();
        int shadowQuality = Initializer.CONFIG.shadowQuality;
        int shadowDistance = Initializer.CONFIG.shadowDistance;

        boolean changed = !this.shadowRenderedOnce
                || Initializer.CONFIG.windEnabled
                || Initializer.CONFIG.entityShadows
                // [DELTA] F-SUN (2026-10-19): con nuestro flag, el mapa se refresca SIEMPRE. Las
                // imagenes de las cascadas son POR FRAME (`cascadeFb[i][Renderer.getCurrentFrame()]`):
                // si el pase se salta, el slot del frame actual guarda el contenido de un frame viejo
                // mientras el MVP capturado es el nuevo => sombra corrida (un frame de retraso).
                || team.visceral.organellium.render.lighting.SunShadow.ENABLED
                || drift > driftThreshold
                || movedSq > SHADOW_MOVE_THRESHOLD_SQ
                || geometryVersion != this.lastShadowGeometryVersion
                || shadowQuality != this.lastShadowQuality
                || shadowDistance != this.lastShadowDistance;
        if (changed) {
            this.shadowRefreshFrames = net.vulkanmod.vulkan.Renderer.getFramesNum();
        }
        if (this.shadowRefreshFrames <= 0) {
            return;
        }
        this.shadowRefreshFrames--;

        this.shadowMap.render(commandBuffer, stack, lx, ly, lz);
        // [DELTA] F-SUN (2026-10-19): las ENTIDADES en el shadow map, ANTES de que se dibuje el
        // terreno. El vendor las mete al FINAL del render del nivel (para su camino de post-proceso,
        // que se dibuja despues) => en nuestro camino (el terreno se dibuja con el mapa) llegarian
        // TARDE y la SILUETA de un mob no se veria en el suelo. Aqui van justo detras del terreno del
        // mapa => el terreno ya las ve.
        //
        // POR QUE ES SEGURO AQUI: en FRAME_START no hay ningun render pass abierto (el principal se
        // abre despues) => `endRenderPass` (que llama `renderEntityShadows`) no hace nada.
        //
        // NOTA: las entidades solo entran en la CASCADA 0 (la de cerca, 24 bloques) => su silueta se
        // ve cerca del jugador y no mas lejos. Es el diseno del vendor.
        if (team.visceral.organellium.render.lighting.SunShadow.ENABLED) {
            renderEntityCasters(camPos);
        }
        this.lastShadowCamX = camPos.x;
        this.lastShadowCamY = camPos.y;
        this.lastShadowCamZ = camPos.z;
        this.lastShadowLx = lx;
        this.lastShadowLy = ly;
        this.lastShadowLz = lz;
        this.lastShadowGeometryVersion = geometryVersion;
        this.lastShadowQuality = shadowQuality;
        this.lastShadowDistance = shadowDistance;
        this.shadowRenderedOnce = true;
    }

    // [DELTA] F-SUN (2026-10-19): acceso a la imagen de PROFUNDIDAD de una cascada del CSM del sol.
    // El vendor las usaba solo en su camino de radiancia (y las bindeaba a mano a los slots 4/5/6);
    // Organellium las lee en su propio pipeline del terreno (slots 7/8/9). Son POR FRAME
    // (`Renderer.getCurrentFrame()`) => hay que re-bindearlas cada frame.
    public net.vulkanmod.vulkan.texture.VulkanImage getCascadeDepthImage(int i) {
        return this.shadowMap.getCascadeDepthImage(i);
    }

    /**
     * [DELTA] F-SUN (2026-10-19): mete las ENTIDADES en el shadow map del sol.
     *
     * <p>El vendor lo hace al final del render del nivel (para su camino de post-proceso). En nuestro
     * camino el terreno se dibuja ANTES, con el mapa => las entidades tienen que estar antes.
     *
     * <p>La lista sale de `level.entitiesForRendering()` (el nivel la mantiene siempre) => se puede
     * en cualquier momento del frame. Los buffers de la entidad son los del frame anterior => la
     * silueta va un frame tarde (imperceptible: el mob se mueve centimetros por frame).
     */
    private void renderEntityCasters(Vec3 camPos) {
        try {
            net.vulkanmod.render.chunk.WorldRenderer worldRenderer =
                    net.vulkanmod.render.chunk.WorldRenderer.getInstance();
            if (worldRenderer == null || Minecraft.getInstance().level == null) {
                return;
            }
            final com.mojang.blaze3d.vertex.PoseStack pose = new com.mojang.blaze3d.vertex.PoseStack();
            final float partialTick =
                    Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
            Runnable casters = () -> worldRenderer.renderShadowCasters(
                    pose, camPos.x, camPos.y, camPos.z, partialTick);
            // El tint (sombras coloreadas) es del camino de post-proceso del vendor: aqui no hace falta.
            renderEntityShadows(casters, null);
        } catch (RuntimeException e) {
            // [DELTA] 2026-10-19: el aviso sale UNA VEZ. Con 60 frames por segundo llenaba el log
            // entero y tapaba todo lo demas (y hacia el fallo invisible).
            if (!entityCasterWarned) {
                entityCasterWarned = true;
                net.vulkanmod.Initializer.LOGGER.warn(
                        "[F-SUN] no se pudieron meter las entidades en el shadow map (la silueta de "
                                + "los mobs NO saldra): {}", e.toString());
            }
        }
    }

    private static boolean entityCasterWarned;

    @Override
    public void renderEntityShadows(Runnable casters, java.util.function.IntConsumer tintCascade) {
        if (!this.shadowMap.isReady() || (casters == null && tintCascade == null)) {
            return;
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();

        final boolean sDepthTest = VRenderSystem.depthTest, sDepthMask = VRenderSystem.depthMask, sCull = VRenderSystem.cull;
        final int sDepthFun = VRenderSystem.depthFun, sCullFace = VRenderSystem.cullFace, sFrontFace = VRenderSystem.frontFace;
        final int sTopology = VRenderSystem.topology, sPolygonMode = VRenderSystem.polygonMode, sColorMask = VRenderSystem.colorMask;
        final PipelineState.BlendInfo bi = net.vulkanmod.vulkan.shader.PipelineState.blendInfo;
        final boolean sBlendEnabled = bi.enabled;
        final int sSrcRgb = bi.srcRgbFactor, sDstRgb = bi.dstRgbFactor, sSrcA = bi.srcAlphaFactor, sDstA = bi.dstAlphaFactor;
        final int sBlendOp = bi.blendOp, sBlendOpRgb = bi.blendOpRgb, sBlendOpAlpha = bi.blendOpAlpha;

        MappedBuffer mvBuf = VRenderSystem.modelViewMatrix;
        MappedBuffer pBuf = VRenderSystem.projectionMatrix;
        long mvBackupPtr = org.lwjgl.system.MemoryUtil.nmemAlloc(64);
        long pBackupPtr = MemoryUtil.nmemAlloc(64);
        MemoryUtil.memCopy(mvBuf.ptr, mvBackupPtr, 64L);
        MemoryUtil.memCopy(pBuf.ptr, pBackupPtr, 64L);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            Renderer.getInstance().endRenderPass(commandBuffer);

            if (casters != null) {
                this.shadowMap.beginEntityPass(commandBuffer, stack);

                VRenderSystem.colorMask = PipelineState.ColorMask.getColorMask(true, true, true, true);
                VRenderSystem.depthTest = true;
                VRenderSystem.depthMask = true;
                VRenderSystem.depthFun = 515;

                inEntityShadowPass = true;
                try {
                    casters.run();
                } finally {
                    inEntityShadowPass = false;
                }

                this.shadowMap.endEntityPass(commandBuffer, stack);
            }

            if (tintCascade != null) {
                for (int c = 0; c < ShadowMap.CASCADES; c++) {
                    this.shadowMap.beginTintPass(c, commandBuffer, stack);
                    tintCascade.accept(c);
                    this.shadowMap.endTintPass(commandBuffer, stack);
                }
            }
        }

        VRenderSystem.depthTest = sDepthTest; VRenderSystem.depthMask = sDepthMask; VRenderSystem.depthFun = sDepthFun;
        VRenderSystem.cull = sCull; VRenderSystem.cullFace = sCullFace; VRenderSystem.frontFace = sFrontFace;
        VRenderSystem.topology = sTopology; VRenderSystem.polygonMode = sPolygonMode; VRenderSystem.colorMask = sColorMask;
        bi.enabled = sBlendEnabled; bi.srcRgbFactor = sSrcRgb; bi.dstRgbFactor = sDstRgb;
        bi.srcAlphaFactor = sSrcA; bi.dstAlphaFactor = sDstA;
        bi.blendOp = sBlendOp; bi.blendOpRgb = sBlendOpRgb; bi.blendOpAlpha = sBlendOpAlpha;

        rebindMainTarget();
        MemoryUtil.memCopy(mvBackupPtr, mvBuf.ptr, 64L);
        MemoryUtil.memCopy(pBackupPtr, pBuf.ptr, 64L);
        VRenderSystem.calculateMVP();
        MemoryUtil.nmemFree(mvBackupPtr);
        MemoryUtil.nmemFree(pBackupPtr);
    }

    @Override
    public void captureOpaqueDepth() {
        if (postShaderActive() && isUsingScaledFramebuffer()
                && "radiance".equals(Initializer.CONFIG.selectedShader)) {
            this.capturedOpaqueDepth = snapshotScaledDepth(this.capturedOpaqueDepth);
            return;
        }

        boolean perFrame = net.vulkanmod.render.culling.CullFlags.HIZ_PER_FRAME
                && !net.vulkanmod.render.culling.CullFlags.conservadorPorShader(
                        net.vulkanmod.render.sodium.SodiumShaderBridge.isActive(), postShaderActive(), true);
        if (this.mainFramebuffer == null) return;
        if (!Initializer.CONFIG.lodDepthSnapshot && !perFrame) return;

        if (!perFrame && !CalderaBridge.isOcclusionRefreshFrame()) return;

        this.capturedOpaqueDepth = snapshotDepth(this.capturedOpaqueDepth, this.mainFramebuffer);
    }

    @Override
    public VulkanImage getCapturedOpaqueDepth() {
        if (postShaderActive() && isUsingScaledFramebuffer()
                && "radiance".equals(Initializer.CONFIG.selectedShader)) {
            return this.capturedOpaqueDepth;
        }

        boolean perFrame = net.vulkanmod.render.culling.CullFlags.HIZ_PER_FRAME
                && !net.vulkanmod.render.culling.CullFlags.conservadorPorShader(
                        net.vulkanmod.render.sodium.SodiumShaderBridge.isActive(), postShaderActive(), true);
        if (!Initializer.CONFIG.lodDepthSnapshot && !perFrame)
            return null;

        return this.capturedOpaqueDepth;
    }

    private boolean glassMaterialActive() {
        return postShaderActive() && isUsingScaledFramebuffer()
                && "radiance".equals(Initializer.CONFIG.selectedShader)
                && Initializer.CONFIG.glassReflections;
    }

    private void ensureMaterialTarget(int w, int h) {
        if (this.materialFramebuffer != null && this.materialW == w && this.materialH == h)
            return;

        if (this.materialFramebuffer != null) {
            this.materialFramebuffer.cleanUp();
            this.materialFramebuffer = null;
        }

        if (this.materialRenderPass != null) {
            this.materialRenderPass.cleanUp();
            this.materialRenderPass = null;
        }

        this.materialFramebuffer = Framebuffer.builder(w, h, 1, true)
                .setFormat(VK_FORMAT_R8_UNORM)
                .setDepthFormat(VK_FORMAT_D32_SFLOAT)
                .setLinearFiltering(false)
                .setDepthLinearFiltering(false)
                .build();

        RenderPass.Builder builder = RenderPass.builder(this.materialFramebuffer);
        builder.getColorAttachmentInfo()
                .setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE)
                .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        builder.getDepthAttachmentInfo()
                .setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE)
                .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        this.materialRenderPass = builder.build();

        this.materialW = w;
        this.materialH = h;
    }

    @Override
    public void prepareMaterialBuffer(double camX, double camY, double camZ, Matrix4f modelView, Matrix4f projection) {
        this.materialCamX = camX;
        this.materialCamY = camY;
        this.materialCamZ = camZ;
        this.materialModelView.set(modelView);
        this.materialProjection.set(projection);
        this.materialViewReady = true;
    }

    public void renderMaterialBuffer() {
        boolean ready = this.materialViewReady;
        this.materialViewReady = false;
        if (!ready || !glassMaterialActive()) {
            clearMaterialBuffer();
            return;
        }
        WorldRenderer worldRenderer = WorldRenderer.getInstance();
        if (worldRenderer == null) {
            clearMaterialBuffer();
            return;
        }

        VulkanImage depthSrc = this.scaledFramebuffer.getDepthAttachment();
        ensureMaterialTarget(depthSrc.width, depthSrc.height);
        if (this.materialFramebuffer == null) {
            return;
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.materialFramebuffer.getColorAttachment().transitionImageLayout(
                    stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            this.materialFramebuffer.getDepthAttachment().transitionImageLayout(
                    stack, commandBuffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            Renderer.clearViewportScale();
            float cr = VRenderSystem.clearColor.get(0), cg = VRenderSystem.clearColor.get(1);
            float cb = VRenderSystem.clearColor.get(2), ca = VRenderSystem.clearColor.get(3);
            VRenderSystem.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            this.materialFramebuffer.beginRenderPass(commandBuffer, this.materialRenderPass, stack);
            VRenderSystem.setClearColor(cr, cg, cb, ca);

            VkViewport.Buffer viewport = this.materialFramebuffer.viewport(stack);
            vkCmdSetViewport(commandBuffer, 0, viewport);
            VkRect2D.Buffer scissor = this.materialFramebuffer.scissor(stack);
            vkCmdSetScissor(commandBuffer, 0, scissor);

            VRenderSystem.applyMVP(this.materialModelView, this.materialProjection);
            worldRenderer.renderMaterialTerrain(this.materialCamX, this.materialCamY, this.materialCamZ);

            Renderer.getInstance().endRenderPass(commandBuffer);

            this.scaledFramebuffer.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
        }
    }

    private void clearMaterialBuffer() {
        if (this.materialFramebuffer == null || this.materialRenderPass == null) {
            return;
        }
        if (!postShaderActive() || !isUsingScaledFramebuffer()
                || !"radiance".equals(Initializer.CONFIG.selectedShader)) {
            return;
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.materialFramebuffer.getColorAttachment().transitionImageLayout(
                    stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            this.materialFramebuffer.getDepthAttachment().transitionImageLayout(
                    stack, commandBuffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            Renderer.clearViewportScale();
            float cr = VRenderSystem.clearColor.get(0), cg = VRenderSystem.clearColor.get(1);
            float cb = VRenderSystem.clearColor.get(2), ca = VRenderSystem.clearColor.get(3);
            VRenderSystem.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            this.materialFramebuffer.beginRenderPass(commandBuffer, this.materialRenderPass, stack);
            VRenderSystem.setClearColor(cr, cg, cb, ca);
            Renderer.getInstance().endRenderPass(commandBuffer);

            this.scaledFramebuffer.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
        }
    }

    @Override
    public void applyColoredShadow() {
        if (!Initializer.CONFIG.coloredShadows || !Initializer.CONFIG.shadowsEnabled
                || !this.shadowMap.isReady() || !postShaderActive() || !isUsingScaledFramebuffer()) {
            return;
        }
        VulkanImage tint0 = this.shadowMap.getTintImage(0);
        VulkanImage tint1 = this.shadowMap.getTintImage(1);
        VulkanImage tint2 = this.shadowMap.getTintImage(2);
        if (tint0 == null || tint1 == null || tint2 == null) {
            return;
        }

        VulkanImage opaqueDepth = this.capturedOpaqueDepth != null
                ? this.capturedOpaqueDepth
                : (this.coloredShadowDepth = snapshotScaledDepth(this.coloredShadowDepth));

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();

        final boolean sDepthTest = VRenderSystem.depthTest, sDepthMask = VRenderSystem.depthMask, sCull = VRenderSystem.cull;
        final int sColorMask = VRenderSystem.colorMask, sTopology = VRenderSystem.topology;
        final PipelineState.BlendInfo bi = net.vulkanmod.vulkan.shader.PipelineState.blendInfo;
        final boolean sBlend = bi.enabled;
        final int sSrcRgb = bi.srcRgbFactor, sDstRgb = bi.dstRgbFactor, sSrcA = bi.srcAlphaFactor, sDstA = bi.dstAlphaFactor;
        final int sBlendOp = bi.blendOp, sBlendOpRgb = bi.blendOpRgb, sBlendOpAlpha = bi.blendOpAlpha;

        VRenderSystem.depthTest = false;
        VRenderSystem.depthMask = false;
        VRenderSystem.cull = false;
        VRenderSystem.colorMask = net.vulkanmod.vulkan.shader.PipelineState.ColorMask.getColorMask(true, true, true, true);
        VRenderSystem.setPrimitiveTopologyGL(org.lwjgl.opengl.GL11.GL_TRIANGLES);
        bi.enabled = true;
        bi.srcRgbFactor = VK_BLEND_FACTOR_DST_COLOR;
        bi.dstRgbFactor = VK_BLEND_FACTOR_ZERO;
        bi.srcAlphaFactor = VK_BLEND_FACTOR_ONE;
        bi.dstAlphaFactor = VK_BLEND_FACTOR_ZERO;
        bi.blendOp = bi.blendOpRgb = bi.blendOpAlpha = VK_BLEND_OP_ADD;

        VTextureSelector.bindTexture(0, opaqueDepth);
        VTextureSelector.bindTexture(1, tint0);
        VTextureSelector.bindTexture(2, tint1);
        VTextureSelector.bindTexture(3, tint2);
        VTextureSelector.bindTexture(4, this.shadowMap.getCascadeDepthImage(0));
        VTextureSelector.bindTexture(5, this.shadowMap.getCascadeDepthImage(1));
        VTextureSelector.bindTexture(6, this.shadowMap.getCascadeDepthImage(2));

        GraphicsPipeline pipeline =
                PipelineRegistry.getOrNull(
                        RadianceOpaqueTintPipeline.class);
        if (pipeline != null) {
            Renderer.getInstance().bindGraphicsPipeline(pipeline);
            Renderer.getInstance().uploadAndBindUBOs(pipeline);
            vkCmdDraw(commandBuffer, 3, 1, 0, 0);
        }

        VRenderSystem.depthTest = sDepthTest; VRenderSystem.depthMask = sDepthMask; VRenderSystem.cull = sCull;
        VRenderSystem.colorMask = sColorMask; VRenderSystem.topology = sTopology;
        bi.enabled = sBlend; bi.srcRgbFactor = sSrcRgb; bi.dstRgbFactor = sDstRgb;
        bi.srcAlphaFactor = sSrcA; bi.dstAlphaFactor = sDstA;
        bi.blendOp = sBlendOp; bi.blendOpRgb = sBlendOpRgb; bi.blendOpAlpha = sBlendOpAlpha;
    }

    private void updateVsrState() {
        Framebuffer source = this.mainFramebuffer;
        int backend = net.vulkanmod.render.vsr.Vsr.clampBackend(Initializer.CONFIG.vsrBackend);

        // [DELTA v9] El TAA ya NO usa la ruta Vsr.VTU: se hace en un resolve propio en el
        // punto pre-mano (resolveTaa), que SI realimenta su propia salida. Dejar VTU aca
        // seria un SEGUNDO acumulador encadenado (doble TAA).

        boolean oneToOne = source.getWidth() == this.swapChain.getWidth()
                && source.getHeight() == this.swapChain.getHeight();

        if (oneToOne && backend == net.vulkanmod.render.vsr.Vsr.FSR1) {
            backend = net.vulkanmod.render.vsr.Vsr.SHARPEN_ONLY;
        }

        if (!postShaderActive() && backend == net.vulkanmod.render.vsr.Vsr.VTU
                && !net.vulkanmod.render.aa.GaussianAA.taaActive()) {
            // [DELTA v8] VTU degradado a FSR1 SOLO si el TAA no esta pedido. El TAA
            // (jitter+acumulador) ES el VTU: degradarlo dejaba el jitter sin acumulador.
            backend = net.vulkanmod.render.vsr.Vsr.FSR1;
        }

        net.vulkanmod.render.vsr.Vsr.update(source.getWidth(), source.getHeight(),
                source.getWidth(), source.getHeight(),
                this.swapChain.getWidth(), this.swapChain.getHeight(),
                backend, Initializer.CONFIG.vsrSharpness);
    }

    private void blitToSwapchain(VulkanImage depthEdgeDepth, VulkanImage scene) {
        // [DELTA] L3-Vulkan: glow/bloom (post-proceso Dual-Kawase). Precedencia MAXIMA: es el
        // post mas EXTERNO (se aplica sobre la escena ya resuelta). Con los flags OFF
        // KawaseOptions.active() es false y este branch NO corre => present byte-identico.
        if (net.vulkanmod.render.post.KawaseOptions.active()) {
            blitKawaseGlowBloom(scene);
            return;
        }

        // [DELTA 2026-10-14] HQAA (tier MEDIA completo): cadena SMAA+FXAA. Precedencia maxima.
        // El caller ya abrio el render pass del swapchain => se CIERRA, corren los 3 pases
        // intermedios, y se REABRE para la mezcla final (mismo patron que resolveTaa).
        if (net.vulkanmod.render.aa.AaOptions.hqaa()) {
            net.vulkanmod.render.aa.HqaaChain chain = net.vulkanmod.render.aa.HqaaChain.instance();
            // [DELTA] GRANO (2026-12-19): la escena puede venir ya granada (GranoChain) en vez de
            // ser el color crudo del framebuffer escalado. (o_-)
            VulkanImage worldColor = scene;
            VkCommandBuffer cb = Renderer.getCommandBuffer();

            Renderer.getInstance().endRenderPass(cb);
            boolean ok = chain.runIntermediates(cb, worldColor);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                this.swapChain.getColorAttachment().transitionImageLayout(stack, cb,
                        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                this.swapChain.beginRenderPass(cb, this.presentRenderPass, stack);
                Renderer.clearViewportScale();
                Renderer.resetViewport();
                Renderer.resetScissor();

                if (ok) {
                    // [DELTA 2026-10-14] BISECTO: -Dorganellium.render.hqaa.debug=edges|weights|fxaa
                    // pinta esa etapa intermedia como color (copia plana) para ver DONDE se pierde
                    // la imagen. Sin el flag corre la mezcla normal.
                    String dbg = System.getProperty("organellium.render.hqaa.debug", "");
                    if (!dbg.isEmpty()) {
                        VulkanImage stage = switch (dbg.trim().toLowerCase()) {
                            case "edges" -> chain.edgesImage();
                            case "weights" -> chain.weightsImage();
                            default -> chain.tempImage();
                        };
                        if (stage != null) {
                            VTextureSelector.bindTexture(0, stage);
                            DrawUtil.blitRenderScaleToScreen();
                            return;
                        }
                    }
                    VTextureSelector.bindTexture(0, chain.tempImage());
                    VTextureSelector.bindTexture(1, chain.weightsImage());
                    net.vulkanmod.render.aa.DepthEdgeUniforms.updateSmaaBlend(
                            worldColor.width, worldColor.height);
                    DrawUtil.blitSmaaBlendToScreen();
                } else {
                    // Kill-switch suave: si la cadena no arranco, FXAA solo (el tier sigue vivo).
                    VTextureSelector.bindTexture(0, worldColor);
                    net.vulkanmod.render.aa.DepthEdgeUniforms.updateFxaa();
                    DrawUtil.blitFxaaToScreen();
                }
            }
            return;
        }

        // [DELTA 2026-10-14] FXAA (tier BAJO): post-proceso espacial sobre el color del mundo
        // (slot 0 ya bindeado por el caller). Tiene precedencia sobre los otros caminos.
        if (net.vulkanmod.render.aa.AaOptions.fxaa()) {
            net.vulkanmod.render.aa.DepthEdgeUniforms.updateFxaa();
            DrawUtil.blitFxaaToScreen();
            return;
        }

        // [DELTA v7] frontera de frame (el present es la ultima operacion del frame):
        // re-armar la copia de la depth del mundo para el frame siguiente. La captura
        // la hace el PRIMER clear depth-only tras renderLevel (ver onDepthClear).
        this.depthEdgeWantWorldDepth = true;

        // [DELTA] DepthEdgeAA: con depth resuelta presente se usa el pipeline
        // depth_edge_present (color slot 0 ya bindeado por el caller + depth slot 1);
        // VSR queda fuera de este path mientras el flag este ON. Sin depth = camino
        // original byte-identico.
        if (depthEdgeDepth != null) {
            // [DELTA v6] evidencia one-shot (sin depender de una captura del cliente).
            if (!this.depthEdgePresentLogged) {
                this.depthEdgePresentLogged = true;
                float[] k = net.vulkanmod.render.aa.DepthEdgeAA.kernel();
                net.vulkanmod.render.aa.DepthEdgeAA.logPresentActive(k[0], k[1]);
            }
            net.vulkanmod.render.aa.DepthEdgeUniforms.update();
            VTextureSelector.bindTexture(1, depthEdgeDepth);
            DrawUtil.blitDepthEdgeToScreen();
            // El resto del frame asume slot 1 = white (contrato de blitVsrToScreen).
            VTextureSelector.bindTexture(1, VTextureSelector.getWhiteTexture());
            return;
        }

        // [DELTA v6] evidencia: AA pedido pero sin depth => el present no suaviza.
        // [DELTA v8] Con el TAA ON el present depth_edge NO corre a proposito => no avisar.
        if (net.vulkanmod.render.aa.DepthEdgeAA.active()
                && !net.vulkanmod.render.aa.GaussianAA.taaActive()
                && !this.depthEdgePresentWarned) {
            this.depthEdgePresentWarned = true;
            net.vulkanmod.render.aa.DepthEdgeAA.logPresentMissingDepth();
        }

        updateVsrState();
        // [DELTA v9] El present ya NO acumula (lo hace resolveTaa en pre-mano): solo
        // presenta el mundo ya resuelto + la GUI.
        VTextureSelector.bindTexture(1, VTextureSelector.getWhiteTexture());
        VTextureSelector.bindTexture(2, VTextureSelector.getWhiteTexture());
        DrawUtil.blitVsrToScreen();
    }

    /**
     * [DELTA] L3-Vulkan: corre la cadena Dual-Kawase (glow y/o bloom) sobre la escena y
     * presenta el composite (escena + glow*gainGlow + bloom*gainBloom) al swapchain. Mismo
     * patron que la rama HQAA: el caller ya abrio el render pass del swapchain y bindeo el
     * slot 0 = mundo, asi que se CIERRA, corre la cadena y se REABRE para el composite final.
     *
     * Kill-switch suave: si la cadena o el composite no se pudieron construir, se presenta la
     * escena tal cual (sin romper el frame). El render pass queda ABIERTO (el caller lo cierra
     * con keepRendering, igual que las otras ramas del present).
     */
    private void blitKawaseGlowBloom(VulkanImage scene) {
        net.vulkanmod.render.post.KawasePostChain chain =
                net.vulkanmod.render.post.KawasePostChain.instance();
        VulkanImage worldColor = scene;
        VkCommandBuffer cb = Renderer.getCommandBuffer();

        Renderer.getInstance().endRenderPass(cb);
        boolean ok = chain.run(cb, worldColor);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.swapChain.getColorAttachment().transitionImageLayout(stack, cb,
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            this.swapChain.beginRenderPass(cb, this.presentRenderPass, stack);
            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();

            // Lazy DESPUES del begin: el pipeline de dynamic rendering toma los formatos del
            // framebuffer BINDEADO (aqui, el swapchain), no de los targets intermedios.
            GraphicsPipeline composite = ok ? chain.compositePipeline() : null;

            if (composite != null) {
                VulkanImage glow = chain.glowResult();
                VulkanImage bloom = chain.bloomResult();
                VTextureSelector.bindTexture(0, worldColor);
                VTextureSelector.bindTexture(1, glow != null ? glow : worldColor);
                VTextureSelector.bindTexture(2, bloom != null ? bloom : worldColor);
                net.vulkanmod.render.post.KawaseUniforms.updateComposite();
                DrawUtil.blit(composite);
            } else {
                // Fallback: la escena sin post (byte-equivalente al present normal de 1 pase).
                VTextureSelector.bindTexture(0, worldColor);
                DrawUtil.blitRenderScaleToScreen();
            }
        }
    }

    /**
     * [DELTA 2026-10-15] DIAGNOSTICO del camino MSAA/combo: imprime los valores CRUDOS en el
     * punto de decision. Existe porque el log VACIO de la corrida del combo dejo DOS candidatos
     * sin distinguir: (a) el flag no llego al juego, (b) el flag llego pero el branch se salto
     * (getMsaaColor()==null con samples=2). Sin esto, cualquier prueba del combo mide humo.
     * One-shot: una linea por sesion.
     */
    private void logAaDiag() {
        // Sin mundo cargado el estado NO es el que importa (en el menu screen != null y no hay
        // offscreen): se espera al primer frame in-world.
        net.minecraft.client.Minecraft mc = null;
        try {
            mc = net.minecraft.client.Minecraft.getInstance();
        } catch (Throwable ignored) {
        }
        if (mc == null || mc.level == null) {
            return;
        }
        // [DELTA 2026-10-15] Se loguea en cada CAMBIO de nivel, NO one-shot. Motivo medido hoy:
        // en una sesion de prueba de modos el one-shot solo confirmaba el estado INICIAL, asi
        // que no habia forma de saber QUE nivel estaba activo en cada observacion del General
        // (y eso obligo a repetir corridas). Ahora cada switch del menu deja su linea.
        int modeNow = net.vulkanmod.render.aa.AaOptions.mode();
        if (modeNow == this.aaDiagLastMode) {
            return;
        }
        this.aaDiagLastMode = modeNow;

        // OJO CON LA LECTURA: este metodo corre en end(), o sea DESPUES de que el GUI resolvio el
        // render scale (resolveRenderScaleForGui hace el trabajo de AA y RECIEN DESPUES cambia el
        // framebuffer principal). Por eso `main==scaled` e `isUsingScaledFramebuffer` salen FALSE
        // aunque la AA haya corrido: reportan el estado TARDIO. El dato que prueba que el camino
        // existe es `scaledFb` (y el [HQAA]/[MSAA+HQAA] que salen cuando corre).
        boolean scaledFb = this.scaledFramebuffer != null;
        boolean mainIsScaled = this.mainFramebuffer == this.scaledFramebuffer;
        int cfgScale = net.vulkanmod.Initializer.CONFIG != null ? net.vulkanmod.Initializer.CONFIG.renderScale : -1;
        boolean isScaled = net.vulkanmod.config.RenderScale.isScaled(cfgScale);
        String screen = mc.screen != null ? mc.screen.getClass().getSimpleName() : "null";
        boolean using = this.isUsingScaledFramebuffer();

        net.vulkanmod.Initializer.LOGGER.info(
                "[AA-DIAG] scaledFb={} main==scaled={} cfgRenderScale={} isScaled={} screen={} isUsingScaledFramebuffer={} | prop.hqaa={} prop.msaa={} prop.aaLevel={} | mode={} msaa()={} hqaa()={}",
                scaledFb, mainIsScaled, cfgScale, isScaled, screen, using,
                System.getProperty("organellium.render.hqaa"),
                System.getProperty("organellium.render.msaa"),
                System.getProperty("organellium.render.aaLevel"),
                net.vulkanmod.render.aa.AaOptions.mode(),
                net.vulkanmod.render.aa.AaOptions.msaa(),
                net.vulkanmod.render.aa.AaOptions.hqaa());
    }

    private void resolveScaledFramebufferToSwapchain(VkCommandBuffer commandBuffer, boolean keepRendering) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // [DELTA v13] MSAA + seleccion: el resolve lee las N muestras del color
            // multi-sampled (mundo + MANO, mismo instante, resolucion NATIVA) y SELECCIONA
            // una por pixel. Corre aca (limite de la GUI, post-mano) => la mano tambien
            // recibe AA y la GUI (dibujada despues, a 1x) queda nitida.
            if (net.vulkanmod.render.aa.AaOptions.msaa() && this.scaledFramebuffer != null
                    && this.scaledFramebuffer.getMsaaColor() != null) {
                VulkanImage msaa = this.scaledFramebuffer.getMsaaColor();

                // [DELTA 2026-10-15] MSAA + cadena HQAA (la combinacion que el General pidio
                // medir): MSAA = cobertura de geometria exacta; SMAA/FXAA = aliasing de TEXTURAS
                // (que el MSAA no puede ver: sombrea 1 vez por pixel) + hojas/pasto (que el MSAA
                // no cubre sin alpha-to-coverage). El camino MSAA puro resuelve DIRECTO al
                // swapchain y retorna antes de blitToSwapchain; aca se resuelve a un target 1x y
                // la cadena corre ENCIMA. Si resolveMsaa() devuelve null NO se abrio ningun
                // render pass => se cae sin riesgo al camino MSAA puro de abajo.
                //
                // ATENCION (2026-10-15): este combo se creyo culpable de la RENDIJA y se
                // revirtio; era FALSO. La rendija la causaba PlaneEdgeAA activo por defecto
                // (ya arreglado: default OFF). Ver AGENTS.md + hqaa-integration.md CORRECCION.
                if (net.vulkanmod.render.aa.AaOptions.hqaa()) {
                    net.vulkanmod.render.aa.HqaaChain chain = net.vulkanmod.render.aa.HqaaChain.instance();
                    // re-armar la copia de la depth del mundo para el frame siguiente (mismo
                    // motivo que el camino MSAA puro: sin esto el shader bindea blanco y TODO
                    // se clasifica como cielo).
                    this.depthEdgeWantWorldDepth = true;
                    VulkanImage resolved = chain.resolveMsaa(commandBuffer, stack, msaa,
                            this.scaledFramebuffer.getMsaaDepth(), this.depthEdgeWorldDepth,
                            this.scaledFramebuffer.getMsaaColor2());
                    if (resolved != null) {
                        boolean ok = chain.runIntermediates(commandBuffer, resolved);
                        // Evidencia one-shot (objetiva, sin depender del ojo): que el combo
                        // CORRIO y con cuantas muestras. Si esta linea aparece con samples=N,
                        // el MSAA se resolvio a 1x y la cadena corrio encima.
                        if (!this.msaaHqaaLogged) {
                            this.msaaHqaaLogged = true;
                            net.vulkanmod.Initializer.LOGGER.info(
                                    "[MSAA+HQAA] resolve MSAA a 1x + cadena SMAA+FXAA: samples={} mundo={}x{} cadenaOk={}",
                                    this.scaledFramebuffer.getSamples(), resolved.width, resolved.height, ok);
                        }
                        this.swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer,
                                VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                        this.swapChain.beginRenderPass(commandBuffer, this.presentRenderPass, stack);
                        Renderer.clearViewportScale();
                        Renderer.resetViewport();
                        Renderer.resetScissor();
                        if (ok) {
                            VTextureSelector.bindTexture(0, chain.tempImage());
                            VTextureSelector.bindTexture(1, chain.weightsImage());
                            net.vulkanmod.render.aa.DepthEdgeUniforms.updateSmaaBlend(
                                    resolved.width, resolved.height);
                            DrawUtil.blitSmaaBlendToScreen();
                        } else {
                            // kill-switch suave: sin cadena queda el MSAA resuelto (el "Alto").
                            VTextureSelector.bindTexture(0, resolved);
                            DrawUtil.blitRenderScaleToScreen();
                        }
                        if (!keepRendering) {
                            Renderer.getInstance().endRenderPass(commandBuffer);
                        }
                        return;
                    }
                }
                // [DELTA v13] La depth MSAA se SAMPLEA (sampler2DMS) => transicion obligatoria
                // a DEPTH_STENCIL_READ_ONLY_OPTIMAL (si no, la lectura es basura: todo cielo).
                // beginDynamicRendering la devuelve a ATTACHMENT por transitionIfNeeded.
                VulkanImage msaaDepth = this.scaledFramebuffer.getMsaaDepth();
                if (msaaDepth != null) {
                    msaaDepth.transitionImageLayout(stack, commandBuffer,
                            VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL);
                }
                // [DELTA v13] Evidencia one-shot: el resolve MSAA CORRE (objetivo, sin depender
                // del ojo del usuario). Si esta linea aparece, el camino se ejecuta; el debug
                // del shader (DepthEdgeProj.z) pinta R=dither / G=indice para ver la seleccion.
                if (!this.msaaResolveLogged) {
                    this.msaaResolveLogged = true;
                    net.vulkanmod.Initializer.LOGGER.info(
                            "[MSAA] resolve corriendo: samples={} msaaColor={}x{} respuesta={} debug={}",
                            this.scaledFramebuffer.getSamples(), msaa.width, msaa.height,
                            net.vulkanmod.render.aa.DepthEdgeAA.responseSelect()
                                    ? "SELECCION (dither)" : "PROMEDIO (suave)",
                            net.vulkanmod.render.aa.DepthEdgeAA.parseDebugMode(
                                    System.getProperty(net.vulkanmod.render.aa.DepthEdgeAA.DEBUG_FLAG, "off")));
                }
                msaa.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                // [DELTA] GRANO (2026-12-19): el dither va antes del present (aqui, fuera del render
                // pass del swapchain; el pase del grano abre y cierra el suyo). (o_-)
                VulkanImage msaaEscena = msaa;
                if (team.visceral.organellium.render.post.Grano.activo()) {
                    VulkanImage granada = team.visceral.organellium.render.post.GranoChain
                            .instance().correr(commandBuffer, msaa);
                    if (granada != null) {
                        msaaEscena = granada;
                    }
                }
                this.swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                this.swapChain.beginRenderPass(commandBuffer, this.presentRenderPass, stack);
                Renderer.clearViewportScale();
                Renderer.resetViewport();
                Renderer.resetScissor();
                VTextureSelector.bindTexture(0, msaaEscena);
                // [DELTA v13] slot 1 = MUESTRAS de depth del msaaDepth (sampler2DMS): el
                // discriminador compara la profundidad de las N muestras.
                VTextureSelector.bindTexture(1, msaaDepth != null
                        ? msaaDepth : VTextureSelector.getWhiteTexture());
                // [DELTA v13] slot 2 = depth RESUELTA 1x (mismo tamano) SOLO para textureSize
                // (textureSize no tiene overload para sampler2DMS).
                VTextureSelector.bindTexture(2, this.depthEdgeWorldDepth != null
                        ? this.depthEdgeWorldDepth : VTextureSelector.getWhiteTexture());
                // [DELTA PlaneEdgeAA 2026-10-14] slot 3 = MUESTRAS de la IDENTIDAD DE PLANO
                // (2o attachment, RGBA16F, sampleable). El clasificador nuevo lee el plano
                // de cada pixel y de sus vecinos; el centinela (0,0,0,0) = "sin info".
                // Transicion obligatoria fuera del render pass (mismo patron que msaaDepth).
                VulkanImage msaaNormal = this.scaledFramebuffer.getMsaaColor2();
                if (msaaNormal != null) {
                    msaaNormal.transitionImageLayout(stack, commandBuffer,
                            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                } else if (net.vulkanmod.render.aa.PlaneEdgeAA.active()) {
                    net.vulkanmod.render.aa.PlaneEdgeAA.logMissingBuffer();
                }
                VTextureSelector.bindTexture(3, msaaNormal != null
                        ? msaaNormal : VTextureSelector.getWhiteTexture());
                // [DELTA v13] CRITICO: re-armar la copia de la depth del mundo para el frame
                // siguiente. Lo hace blitToSwapchain() en el camino normal, pero el camino
                // MSAA retorna ANTES => sin esto depthEdgeWorldDepth queda null => el shader
                // bindea blanco (depth=1.0) => TODO se clasifica como cielo (mascara 0, cero AA).
                this.depthEdgeWantWorldDepth = true;
                net.vulkanmod.render.aa.DepthEdgeUniforms.updateMsaa();
                DrawUtil.blitMsaaSelectToScreen();
                if (!keepRendering) {
                    Renderer.getInstance().endRenderPass(commandBuffer);
                }
                return;
            }

            this.mainFramebuffer.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (this.scaledFramebuffer != null && this.scaledFramebuffer.getColorAttachment2() != null) {
                this.scaledFramebuffer.getColorAttachment2().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            // [DELTA] GRANO (2026-12-19): el dither de cuantizacion corre aqui, sobre la escena ya
            // resuelta y ANTES lo que sea que presente (blit directo, AA, VSR o Kawase). Su resultado
            // es la nueva "escena" del present; si falla (null) se presenta la original. (o_-)
            VulkanImage escenaPresent = this.mainFramebuffer.getColorAttachment();
            if (team.visceral.organellium.render.post.Grano.activo()) {
                VulkanImage granada = team.visceral.organellium.render.post.GranoChain
                        .instance().correr(commandBuffer, escenaPresent);
                if (granada != null) {
                    escenaPresent = granada;
                }
            }

            if (postShaderActive()) {
                resolvePostShader(commandBuffer, stack, keepRendering);
                return;
            }

            // [DELTA] DepthEdgeAA: la depth resuelta 1x pasa a SHADER_READ_ONLY para
            // el sampler del present (mismo patron de transicion que el color arriba;
            // fuera de render pass, el pass del mundo ya termino).
            VulkanImage depthEdgeDepth = depthEdgePresentDepth();
            if (depthEdgeDepth != null) {
                depthEdgeDepth.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            this.swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            this.swapChain.beginRenderPass(commandBuffer, this.presentRenderPass, stack);
            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();
            VTextureSelector.bindTexture(0, escenaPresent);
            blitToSwapchain(depthEdgeDepth, escenaPresent);
            if (!keepRendering) {
                Renderer.getInstance().endRenderPass(commandBuffer);
            }
        }
    }

    /**
     * [DELTA] DepthEdgeAA: depth del mundo a bindear en el present; null si el
     * feature esta off, si el present es el de un post-shader (ese dueño del present)
     * o si el target activo no es el offscreen nuestro (nunca muestrear la depth del
     * swapchain que se esta escribiendo). Es la COPIA hecha por onDepthClear antes del
     * clear pre-GUI: el buffer de depth vivo ya esta a 1.0 en el momento del present.
     */
    private VulkanImage depthEdgePresentDepth() {
        // [DELTA] CULLING 2.0 F6 (2026-12-20): fuente PROPIA declarada. DepthEdgeAA corre en el
        // present post-GUI sobre el render target escalado; necesita la copia de depth de ESE
        // target (misma resolucion que el color que va a suavizar) tomada antes del clear. (o_-)
        net.vulkanmod.render.culling.FrameDepth.usar("depth_edge_aa",
                net.vulkanmod.render.culling.FrameDepth.Fuente.COPIA_POST,
                "present post-GUI lee la copia de depth del render target escalado tomada antes del clear");
        if (postShaderActive() || !net.vulkanmod.render.aa.DepthEdgeAA.active()
                || net.vulkanmod.render.aa.GaussianAA.taaActive()) {
            return null;
        }
        if (!isUsingScaledFramebuffer() || this.scaledFramebuffer == null) {
            return null;
        }
        return this.depthEdgeWorldDepth;
    }

    private void resolvePostShader(VkCommandBuffer commandBuffer, MemoryStack stack, boolean keepRendering) {
        VulkanImage worldDepth = null;
        VulkanImage fgDepth = null;
        if (this.capturedWorldDepth != null) {
            worldDepth = this.capturedWorldDepth;
            if (this.liveDepthIsForeground) {
                fgDepth = this.scaledFramebuffer.getDepthAttachment();
            } else {
                fgDepth = this.capturedForegroundDepth != null ? this.capturedForegroundDepth : this.capturedWorldDepth;
            }
        }
        boolean depthShader = worldDepth != null;
        if (depthShader) {
            worldDepth.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            fgDepth.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        if (depthShader && "radiance".equals(Initializer.CONFIG.selectedShader)
                && resolveRadianceGraph(commandBuffer, stack, keepRendering, worldDepth, fgDepth)) {
            return;
        }

        if (depthShader && !"radiance".equals(Initializer.CONFIG.selectedShader)
                && resolvePluginFrameGraph(commandBuffer, stack, keepRendering, worldDepth, fgDepth)) {
            return;
        }

        if (depthShader && !"radiance".equals(Initializer.CONFIG.selectedShader)
                && resolveShaderPack(commandBuffer, stack, keepRendering, worldDepth, fgDepth)) {
            return;
        }

        this.swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        this.swapChain.beginRenderPass(commandBuffer, this.presentRenderPass, stack);
        Renderer.clearViewportScale();
        Renderer.resetViewport();
        Renderer.resetScissor();
        VTextureSelector.bindTexture(0, this.mainFramebuffer.getColorAttachment());
        // [DELTA] DepthEdgeAA: el present de un post-shader es suyo; sin depth.
        // [DELTA] GRANO (2026-12-19): con el shaderpack activo el grano NO corre (el pack posee el
        // present), asi que aqui la escena es la del framebuffer. (o_-)
        blitToSwapchain(null, this.mainFramebuffer.getColorAttachment());
        if (!keepRendering) {
            Renderer.getInstance().endRenderPass(commandBuffer);
        }
    }

    private VulkanImage resolveEngineResource(String name, VulkanImage worldDepth, VulkanImage fgDepth) {
        boolean shadowsOn = Initializer.CONFIG.shadowsEnabled && this.shadowMap.isReady();
        return switch (name) {
            case "scene" -> this.mainFramebuffer.getColorAttachment();
            case "depthtex" -> worldDepth;
            case "fgdepth" -> fgDepth;
            case "shadowtex0" -> shadowsOn ? this.shadowMap.getCascadeDepthImage(0) : worldDepth;
            case "shadowtex1" -> shadowsOn ? this.shadowMap.getCascadeDepthImage(1) : worldDepth;
            case "shadowtex2" -> shadowsOn ? this.shadowMap.getCascadeDepthImage(2) : worldDepth;
            case "opaquedepth" -> this.capturedOpaqueDepth != null ? this.capturedOpaqueDepth : worldDepth;
            case "material" -> this.materialFramebuffer != null ? this.materialFramebuffer.getColorAttachment() : VTextureSelector.getWhiteTexture();
            case "gnormal" -> (this.scaledFramebuffer != null && this.scaledFramebuffer.getColorAttachment2() != null) ? this.scaledFramebuffer.getColorAttachment2() : worldDepth;
            case "materialdepth" -> this.materialFramebuffer != null ? this.materialFramebuffer.getDepthAttachment() : worldDepth;
            default -> null;
        };
    }

    private Runnable presentBeginCallback(VkCommandBuffer commandBuffer, MemoryStack stack) {
        return () -> {
            this.swapChain.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            this.swapChain.beginRenderPass(commandBuffer, this.presentRenderPass, stack);

            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();
        };
    }

    private boolean resolveRadianceGraph(VkCommandBuffer commandBuffer, MemoryStack stack, boolean keepRendering,
                                         VulkanImage worldDepth, VulkanImage fgDepth) {
        FrameGraph graph = frameGraph.get();

        if (!graph.pipelinesReady()) {
            return false;
        }

        graph.setTargetScale("light", Initializer.CONFIG.optimizedShadows ? 0.5f : 1.0f);
        graph.setTargetScale("vtu", this.mainFramebuffer.getWidth() > 0
                ? (float) this.swapChain.getWidth() / this.mainFramebuffer.getWidth()
                : 1.0f);
        graph.resize(commandBuffer, stack, this.mainFramebuffer.getWidth(), this.mainFramebuffer.getHeight());

        if (!graph.targetsReady()) {
            return false;
        }

        updateVsrState();

        boolean ran = graph.execute(Phase.POST_PROCESS, commandBuffer, stack,
                name -> resolveEngineResource(name, worldDepth, fgDepth),
                presentBeginCallback(commandBuffer, stack));

        if (!ran) return false;
        if (!keepRendering)
            Renderer.getInstance().endRenderPass(commandBuffer);

        return true;
    }

    /**
     * Runs the selected shader as a compiled-in {@link RenderPipelines} plugin's {@link FrameGraphImpl}
     */
    public boolean resolvePluginFrameGraph(VkCommandBuffer commandBuffer, MemoryStack stack, boolean keepRendering,
                                            VulkanImage worldDepth, VulkanImage fgDepth) {
        String id = Initializer.CONFIG.selectedShader;
        RenderPipelineProvider provider = RenderPipelines.get(id);
        if (provider == null) {
            return false;
        }

        FrameGraphImpl impl = this.pluginFrameGraphs.computeIfAbsent(id, k -> {
            provider.pipelineManager().get().initialize();
            return provider.frameGraph().get();
        });

        FrameGraph graph = impl.get();

        frameGraph = impl;

        if (!graph.pipelinesReady()) {
            return false;
        }

        graph.resize(commandBuffer, stack, this.mainFramebuffer.getWidth(), this.mainFramebuffer.getHeight());

        if (!graph.targetsReady()) {
            return false;
        }

        boolean ran = graph.execute(Phase.POST_PROCESS, commandBuffer, stack,
                name -> resolveEngineResource(name, worldDepth, fgDepth),
                presentBeginCallback(commandBuffer, stack));

        if (!ran) return false;
        if (!keepRendering)
            Renderer.getInstance().endRenderPass(commandBuffer);

        return true;
    }

    private boolean resolveShaderPack(VkCommandBuffer commandBuffer, MemoryStack stack, boolean keepRendering,
                                      VulkanImage worldDepth, VulkanImage fgDepth) {
        ShaderPack pack = PackPipeline.get(Initializer.CONFIG.selectedShader);
        if (pack == null || !PackPipeline.structureValid(pack)) {
            return false;
        }

        PackPipeline.ensureTargets(pack, commandBuffer, stack, this.mainFramebuffer.getWidth(), this.mainFramebuffer.getHeight());

        if (!PackPipeline.pipelinesReady(pack) || !PackPipeline.targetsReady(pack)) {
            return false;
        }

        boolean ran = PackPipeline.runFrame(pack, commandBuffer, stack,
                name -> resolveEngineResource(name, worldDepth, fgDepth),
                presentBeginCallback(commandBuffer, stack));

        if (!ran) return false;
        if (!keepRendering)
            Renderer.getInstance().endRenderPass(commandBuffer);

        return true;
    }

    @Override
    public FrameGraphImpl getFrameGraph() {
        return this.frameGraph;
    }

    @Override
    public void onDepthClear(Framebuffer framebuffer, boolean colorClear) {
        // [DELTA v7] DepthEdgeAA: el frame 1.21.1 hace VARIOS clears depth-only
        // (GameRenderer): 1276 pre-MANO (depth = TERRENO, justo tras renderLevel) y
        // luego 1038/1074 pre/post-GUI (depth ya sin terreno). Copiar en TODOS =
        // quedarse con el ULTIMO => el present leia todo "cielo" y no suavizaba nada.
        // Se copia SOLO la PRIMERA de cada frame (wantWorldDepth, re-armado en el
        // present) y solo en un clear depth-only (el de inicio de mundo lleva color =>
        // colorClear=true lo descarta). Con el flag OFF esta rama es falsa =>
        // comportamiento post-shader intacto.
        boolean aaNeedsWorldDepth = net.vulkanmod.render.aa.DepthEdgeAA.active()
                || net.vulkanmod.render.aa.GaussianAA.taaActive();
        if (net.vulkanmod.render.aa.DepthEdgeAA.shouldSnapshotWorldDepth(
                aaNeedsWorldDepth, postShaderActive(), colorClear,
                this.depthEdgeWantWorldDepth)
                && framebuffer == this.scaledFramebuffer
                && isUsingScaledFramebuffer()) {
            this.depthEdgeWorldDepth = snapshotScaledDepth(this.depthEdgeWorldDepth);
            // [DELTA v13] MSAA: el resolve NO va pre-mano (excluiria la MANO, que tambien
            // debe recibir AA). Va en el limite de la GUI
            // (resolveScaledFramebufferToSwapchain) => entran mundo+mano y la GUI queda nitida.
            if (net.vulkanmod.render.aa.GaussianAA.taaActive()
                    && !net.vulkanmod.render.aa.AaOptions.msaa()) {
                // [DELTA v9] Resolve TAA en el punto PRE-MANO. El historial DEBE ser la
                // salida ACUMULADA (antes se copiaba el render CRUDO => blend de 2 frames,
                // no TAA). Se lee color crudo + depth + acumulado previo; se escribe el
                // ACUMULADO al color del mundo y se copia al historial del frame siguiente.
                int ringSlot = this.taaRingFrame & 3;
                this.taaRing[ringSlot] = snapshotColor(this.taaRing[ringSlot], this.scaledFramebuffer);
                this.resolveTaa();
            }
            // Los clears posteriores del frame ya no contienen el mundo: no re-copiar.
            this.depthEdgeWantWorldDepth = false;
        }

        // [DELTA] (2026-10-30) LA NIEBLA: el pase de pantalla completa (docs/plans/niebla-gpu.md).
        //
        // POR QUE AQUI Y SOLO EN UN CLEAR **SIN COLOR**: el frame de 1.21.1 hace VARIOS clears de
        // profundidad. El PRIMERO (al cargar el mundo) **limpia tambien el COLOR** (`colorClear`=
        // true) => en ese momento no hay NADA dibujado (ni el terreno ni el cielo): si el pase
        // corre ahi, la niebla se aplica a un framebuffer vacio y el mundo se dibuja ENCIMA
        // (sin niebla). MEDIDO 30-10: el pase velaba el cielo y el terreno salia limpio.
        // El que sirve es el clear **SIN color** (el "pre-mano", ya con el mundo dibujado y todavia
        // sin la mano ni la GUI). Es el mismo criterio que usa el vendor para su copia de la
        // profundidad (`shouldSnapshotWorldDepth`: "solo en un clear depth-only; el de inicio de
        // mundo lleva color => colorClear=true lo descarta").
        //
        // Y en ese clear la profundidad TODAVIA tiene el mundo (el `vkCmdClearAttachments` del
        // llamador va despues: `Renderer.clearAttachments` llama a `onDepthClear` ANTES).
        //
        // SOLO UNA VEZ POR FRAME (`nieblaWantDepth`): en los siguientes clears la profundidad ya
        // esta limpia y el color ya lleva la GUI => la niebla se acumularia y el HUD la recibiria.
        if (this.nieblaWantDepth
                && !colorClear
                && team.visceral.organellium.render.fog.Niebla.pasActivo()
                && framebuffer != null && framebuffer == this.mainFramebuffer) {
            this.nieblaWantDepth = false;
            this.aplicarNiebla(framebuffer);
            if (!this.nieblaLogueado) {
                // [DELTA] (2026-10-30) LA PRUEBA DE QUE EL PASE CORRE Y EN QUE CLEAR: el log.
                // Sin esta linea no se puede distinguir "el pase no corre" de "el pase corre y no
                // se nota" (que es EXACTAMENTE lo que paso: corria en el clear del inicio del
                // mundo, con el framebuffer vacio, y velaba solo el cielo).
                this.nieblaLogueado = true;
                Initializer.LOGGER.info("[niebla] pase de pantalla completa ACTIVO "
                        + "(clear sin color = el pre-mano; una vez por sesion)");
            }
        }

        // [DELTA v10] Los snapshots/resolve de arriba cierran el render pass (endRenderPass)
        // y NO lo reabren => el vkCmdClearAttachments del LLAMADOR salia FUERA de pass => UB =>
        // crash del driver (medido en el gametest Vulkan; traza clearTrace: pass=false fb=null).
        // Se reabre el pass original antes de devolver el control.
        Renderer renderer = Renderer.getInstance();
        if (framebuffer != null && renderer.getBoundRenderPass() == null) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                framebuffer.beginRenderPass(Renderer.getCommandBuffer(), this.auxRenderPass, stack);
                if (isUsingScaledFramebuffer())
                    Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
                else
                    Renderer.clearViewportScale();
            }
        }

        if (!postShaderActive() || framebuffer != this.scaledFramebuffer || !isUsingScaledFramebuffer()) {
            return;
        }
        this.scaledDepthClears++;
        if (this.scaledDepthClears == 2) {
            net.vulkanmod.vulkan.VRenderSystem.captureWorldReconstruction();
            this.capturedWorldDepth = snapshotScaledDepth(this.capturedWorldDepth);
        } else if (this.scaledDepthClears == 3) {
            this.liveDepthIsForeground = true;
        }
    }

    @Override
    public boolean suppressDepthClear(Framebuffer framebuffer) {
        return postShaderActive()
                && isUsingScaledFramebuffer()
                && framebuffer == this.scaledFramebuffer
                && this.scaledDepthClears >= 3;
    }

    private VulkanImage snapshotScaledDepth(VulkanImage target) {
        return snapshotDepth(target, this.scaledFramebuffer);
    }

    private VulkanImage snapshotDepth(VulkanImage target, Framebuffer source) {
        VulkanImage src = source.getDepthAttachment();

        int w = src.width;
        int h = src.height;

        if (target == null || target.width != w || target.height != h || target.format != src.format) {
            if (target != null) target.free();

            target = VulkanImage.createDepthImage(
                    src.format, w, h,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    false, true);
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            target.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);

            region.srcSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
            region.srcOffset().set(0, 0, 0);
            region.dstSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
            region.dstOffset().set(0, 0, 0);
            region.extent().set(w, h, 1);

            vkCmdCopyImage(commandBuffer,
                    src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    target.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region);

            target.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            source.beginRenderPass(commandBuffer, this.auxRenderPass, stack);

            if (isUsingScaledFramebuffer())
                Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
            else
                Renderer.clearViewportScale();
        }
        return target;
    }

    /**
     * [DELTA v8] Copia el COLOR del target offscreen a una imagen propia (mismo patron que
     * snapshotDepth, pero aspecto COLOR). Es el HISTORIAL del acumulador TAA: se toma en el
     * punto pre-mano (color = mundo, sin GUI ni mano) y lo consume Vsr.VTU en el slot 2.
     */
    private VulkanImage snapshotColor(VulkanImage target, Framebuffer source) {
        VulkanImage src = source.getColorAttachment();

        int w = src.width;
        int h = src.height;

        if (target == null || target.width != w || target.height != h || target.format != src.format) {
            if (target != null) target.free();

            target = VulkanImage.builder(w, h)
                    .setFormat(src.format)
                    .setUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .setLinearFiltering(false)
                    .setClamp(true)
                    .createVulkanImage();
        }

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            target.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);

            region.srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            region.srcOffset().set(0, 0, 0);
            region.dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            region.dstOffset().set(0, 0, 0);
            region.extent().set(w, h, 1);

            vkCmdCopyImage(commandBuffer,
                    src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    target.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region);

            target.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

            source.beginRenderPass(commandBuffer, this.auxRenderPass, stack);

            if (isUsingScaledFramebuffer())
                Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
            else
                Renderer.clearViewportScale();
        }
        return target;
    }

    /**
     * [DELTA v9] Resolve TAA: lee color crudo + depth + ACUMULADO previo, reproyecta y
     * escribe el acumulado al COLOR DEL MUNDO (se ejecuta pre-mano, asi la mano/GUI
     * dibujan encima). Luego copia el acumulado al historial del frame siguiente
     * (ping-pong) => history_{N+1} = resultado_N (el lazo cerrado que faltaba).
     */
    private void resolveTaa() {
        // [DELTA] CULLING 2.0 F6 (2026-12-20): fuente PROPIA declarada. El resolve temporal
        // (pre-mano) lee color + depth del render target escalado del frame y su anillo de 4. (o_-)
        net.vulkanmod.render.culling.FrameDepth.usar("taa",
                net.vulkanmod.render.culling.FrameDepth.Fuente.COPIA_POST,
                "resolve temporal pre-mano lee color+depth del render target escalado y su anillo de 4");
        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(commandBuffer);

        int cur = this.taaRingFrame & 3;

        // [DELTA v10] Con supersampling (renderScale > 100) el mundo vive a Sx: el resolve
        // DEBE escribir a la resolucion FINAL (mainFramebuffer, la que lee el present) para
        // que el dither no lo promedie el downsample. Con renderScale == 100 el target sigue
        // siendo scaledFramebuffer (comportamiento sin cambios).
        boolean ss = RenderScale.isSupersampling(Initializer.CONFIG.renderScale);
        var target = ss ? this.mainFramebuffer : this.scaledFramebuffer;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Anillo: slot 0 = frame actual; slots 2..5 = los 3 frames previos (muestras
            // temporales del dither). El shader SELECCIONA una por pixel.
            VTextureSelector.bindTexture(0, this.taaRing[cur]);
            VTextureSelector.bindTexture(1, this.depthEdgeWorldDepth);
            VTextureSelector.bindTexture(2, this.taaRing[(cur + 3) & 3]);
            VTextureSelector.bindTexture(3, this.taaRing[(cur + 2) & 3]);
            VTextureSelector.bindTexture(4, this.taaRing[(cur + 1) & 3]);
            VTextureSelector.bindTexture(5, this.taaRing[cur]); // slot 5 (binding 6) reservado
            net.vulkanmod.render.aa.DepthEdgeUniforms.update();

            target.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            Renderer.clearViewportScale();
            DrawUtil.blitDepthEdgeToScreen();
            Renderer.getInstance().endRenderPass(commandBuffer);
        }

        // [DELTA 2026-10-14] LAZO CERRADO del TAA: el historial del frame siguiente DEBE ser la
        // SALIDA ACUMULADA (no el render crudo). El caller copio el CRUDO al ring slot antes
        // del resolve (slot 0 = ColorSampler del frame actual); aca se re-copia la salida ya
        // resuelta para que el proximo frame lea la acumulacion. Sin esto el blend es de 2
        // frames y no hay TAA (es el bug que dejaba la estela / cero AA).
        this.taaRing[cur] = snapshotColor(this.taaRing[cur], this.scaledFramebuffer);

        this.taaRingFrame++;
    }

    /**
     * [DELTA] (2026-10-30) EL PASE DE LA NIEBLA (docs/plans/niebla-gpu.md).
     *
     * <p>Es el MISMO molde que {@code resolveTaa} (que resuelve el TAA en el mismo punto): se
     * copian el COLOR y la PROFUNDIDAD (las copias cierran y reabren el pase por su cuenta), se
     * cierra el pase, se abre el auxiliar (que CARGA el color: la mano y la GUI se dibujan
     * encima) y se dibuja el triangulo de pantalla completa con la niebla ya aplicada.</p>
     *
     * <p>POR QUE HACE FALTA COPIAR EL COLOR: el pase LEE el color mientras ESCRIBE sobre el
     * attachment del framebuffer, y leer y escribir el mismo attachment es ilegal en Vulkan
     * (lo mismo que hace el TAA con su anillo).</p>
     *
     * <p>Si algo falla, el frame sigue SIN niebla (una niebla rota es peor que ninguna): el
     * error se cuenta y se avisa UNA vez.</p>
     */
    private void aplicarNiebla(Framebuffer framebuffer) {
        try {
            // [DELTA] CULLING 2.0 F6 (2026-12-20): fuente PROPIA declarada. El pase de niebla
            // (WORLD_POST) lee las copias de color y profundidad del framebuffer del mundo del
            // mismo frame; necesita esa copia porque lee mientras escribe en el mundo. (o_-)
            net.vulkanmod.render.culling.FrameDepth.usar("niebla",
                    net.vulkanmod.render.culling.FrameDepth.Fuente.COPIA_POST,
                    "pase fullscreen WORLD_POST lee copias de color y profundidad del framebuffer del mundo del mismo frame");
            this.nieblaDepth = snapshotDepth(this.nieblaDepth, framebuffer);
            this.nieblaColor = snapshotColor(this.nieblaColor, framebuffer);

            VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
            Renderer.getInstance().endRenderPass(commandBuffer);

            // [DELTA] (2026-10-30) EL UBO DE LA NIEBLA, AQUI: la inversa de la vista-proyeccion
            // tiene que ser la de ESTE frame (en un evento de hace 10 ms el `MVP` de VRenderSystem
            // es del frame anterior) => se calcula justo antes de dibujar.
            team.visceral.organellium.render.fog.NieblaUniforms.actualizar();

            // El volcado, UNA vez, y solo en un frame CON MUNDO (en el menu no hay camara ni
            // matriz => un volcado ahi no dice nada: MEDIDO 30-10, salia todo a cero/NaN).
            if (!this.nieblaVolcado && team.visceral.organellium.render.fog.Niebla.vista() > 0.0f) {
                this.nieblaVolcado = true;
                var rayo = team.visceral.organellium.render.fog.NieblaUniforms.rayo();
                var ab = team.visceral.organellium.render.fog.NieblaUniforms.ab();
                var cam = team.visceral.organellium.render.fog.NieblaUniforms.camara();
                Initializer.LOGGER.info(
                        "[niebla] UBO: rayo=(yaw {} pitch {} tanFov {} asp {}) ab=({} {}) cam=({} {} {}) ojos={}",
                        rayo.getFloat(0), rayo.getFloat(4), rayo.getFloat(8), rayo.getFloat(12),
                        ab.getFloat(0), ab.getFloat(4),
                        cam.getFloat(0), cam.getFloat(4), cam.getFloat(8),
                        cam.getFloat(12));
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VTextureSelector.bindTexture(0, this.nieblaColor);
                VTextureSelector.bindTexture(1, this.nieblaDepth);

                framebuffer.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
                if (isUsingScaledFramebuffer())
                    Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
                else
                    Renderer.clearViewportScale();

                DrawUtil.blitNiebla();

                Renderer.getInstance().endRenderPass(commandBuffer);
            }
        } catch (Throwable t) {
            this.nieblaFallos++;
            if (!this.nieblaAvisado) {
                this.nieblaAvisado = true;
                Initializer.LOGGER.error("[niebla] el pase fallo ({} fallos); el frame sigue sin niebla",
                        this.nieblaFallos, t);
            }
        }
    }

    public void rebindMainTarget() {
        ensureMainFramebuffer();
        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();

        RenderPass boundRenderPass = Renderer.getInstance().getBoundRenderPass();
        if(boundRenderPass == this.mainRenderPass || boundRenderPass == this.auxRenderPass)
            return;

        if (boundRenderPass != null)
            Renderer.getInstance().endRenderPass(commandBuffer);

        try(MemoryStack stack = MemoryStack.stackPush()) {
            this.mainFramebuffer.beginRenderPass(commandBuffer, this.auxRenderPass, stack);

            if (isUsingScaledFramebuffer())
                Renderer.setViewportScale(this.swapChain.getWidth(), this.swapChain.getHeight());
            else
                Renderer.clearViewportScale();
        }

    }

    @Override
    public void bindAsTexture() {
        ensureMainFramebuffer();
        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();

        RenderPass boundRenderPass = Renderer.getInstance().getBoundRenderPass();

        if (boundRenderPass == this.mainRenderPass || boundRenderPass == this.auxRenderPass)
            Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.mainFramebuffer.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        VTextureSelector.bindTexture(this.mainFramebuffer.getColorAttachment());
    }

    public int getColorAttachmentGlId() {
        ensureMainFramebuffer();

        if (isUsingScaledFramebuffer())
            return this.scaledColorAttachmentGlId;

        return Vulkan.getSwapChain().getColorAttachmentGlId();
    }

    @Override
    public int getDepthAttachmentGlId() {
        ensureMainFramebuffer();

        if (isUsingScaledFramebuffer())
            return this.scaledDepthAttachmentGlId;

        return Vulkan.getSwapChain().getDepthAttachmentGlId();
    }
}
