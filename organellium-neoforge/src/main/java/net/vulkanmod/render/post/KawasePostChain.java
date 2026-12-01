// [DELTA] L3-Vulkan: cadena de post-proceso DUAL-KAWASE del backend Vulkan (canonico) para
// GLOW y BLOOM de la iluminacion. Se engancha al present existente (DefaultMainPass.
// blitToSwapchain), con el MISMO patron que HqaaChain: cerrar el render pass, correr los pases
// intermedios sobre targets propios, reabrir el swapchain y presentar el composite.
//
// Diseno (docs/plans/luz-vigente.md 2.3 / 7, docs/architecture/light-quality.md 2.5): Dual-Kawase
// = cadena de DOWNSAMPLE + UPSAMPLE con filtro dual de 5 taps; costo INDEPENDIENTE del radio
// (el mejor blur para radios grandes, nacio para bloom).
//
//   escena -> [down xN] (la 1a pasada aplica el umbral de brillo)
//          -> [up x(N-1)] aditivo (filtra el nivel menor + suma el nivel actual)
//          -> up[0] = resultado (a media resolucion)
//   escena + glow*gainGlow + bloom*gainBloom -> swapchain  (pase de composite)
//
// GLOW  = radio chico (GLOW_LEVELS),  umbral de brillo ALTO,  ganancia media.
// BLOOM = radio grande (BLOOM_LEVELS), umbral BAJO,            ganancia MUY baja.
//
// Con los flags OFF el caller NUNCA llama a run(): no se crea ningun target ni se compila
// ningun shader => present byte-identico.
package net.vulkanmod.render.post;

import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.*;

public final class KawasePostChain {

    private static final KawasePostChain INSTANCE = new KawasePostChain();

    public static KawasePostChain instance() {
        return INSTANCE;
    }

    // Formato de los targets intermedios.
    //
    // [DELTA] S4-decies-quinquies (2026-11-21) **RGBA8, NO RGBA16F.** Estaba en
    // `VK_FORMAT_R16G16B16A16_SFLOAT` "para que la suma del upsample no recorte", y la cadena NO
    // ESCRIBIA NADA: el atlas que se componia era el color de limpieza de una imagen que nunca se
    // relleno (medido: un color CONSTANTE 50,55,100 en toda la pantalla, con seis manchas sueltas, y
    // cero en las antorchas; con umbral 0 la imagen se lavaba porque aun asi sumaba basura). La cadena
    // coincide linea a linea con `HqaaChain.drawPass`, que SI funciona, y la unica diferencia es el
    // formato: esta en RGBA8. La escena es LDR (maximo 0,8 medido), asi que 8 bits por canal es lo que
    // hay; el "headroom" del float no se estaba usando para nada.
    private static final int TARGET_FORMAT = VK_FORMAT_R8G8B8A8_UNORM;

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");

    private final Effect glow = new Effect(KawaseOptions.GLOW_LEVELS);
    private final Effect bloom = new Effect(KawaseOptions.BLOOM_LEVELS);

    private int width = -1;
    private int height = -1;
    private boolean failed;
    private boolean logged;
    // [DELTA] Resultados por frame: un efecto que no corrio NO expone su target (evita bindear
    // una imagen sin inicializar en el composite).
    private boolean glowRan;
    private boolean bloomRan;

    private KawasePostChain() {
    }

    public boolean failed() {
        return failed;
    }

    /** Resultado del glow (media resolucion), o null si el efecto no corrio este frame. */
    public VulkanImage glowResult() {
        return glowRan ? glow.result() : null;
    }

    /** Resultado del bloom (media resolucion), o null si el efecto no corrio este frame. */
    public VulkanImage bloomResult() {
        return bloomRan ? bloom.result() : null;
    }

    /**
     * Corre las cadenas de los efectos ENCENDIDOS sobre la escena. El caller DEBE haber
     * cerrado su render pass y la escena debe estar en SHADER_READ_ONLY.
     *
     * @return true si todo lo pedido corrio (los resultados quedan listos para el composite).
     */
    public boolean run(VkCommandBuffer cb, VulkanImage scene) {
        if (failed || scene == null) {
            return false;
        }
        int w = scene.width;
        int h = scene.height;
        if (w <= 0 || h <= 0) {
            return false;
        }
        ensureTargets(w, h);

        glowRan = false;
        bloomRan = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean ok = true;
            if (KawaseOptions.glow()) {
                ok = glow.run(cb, stack, scene, KawaseOptions.glowThreshold());
                glowRan = ok;
            }
            if (ok && KawaseOptions.bloom()) {
                ok = bloom.run(cb, stack, scene, KawaseOptions.bloomThreshold());
                bloomRan = ok;
            }
            if (!ok) {
                failed = true;
                LOGGER.error("[Kawase] la cadena de post-proceso fallo; kill-switch al present simple");
                return false;
            }
            logOnce(w, h);
            return true;
        }
    }

    /**
     * Pipeline del composite (lazy: sin glow/bloom encendidos NUNCA se compila el SPIR-V).
     * El caller bindea slot 0 = escena, 1 = glow, 2 = bloom y hace DrawUtil.blit(...).
     */
    public GraphicsPipeline compositePipeline() {
        return pipelineLazy(PipelineManager.PIPELINE_KAWASE_COMPOSITE,
                net.vulkanmod.rendergraph.radiance.pipeline.KawaseCompositePipeline.class);
    }

    // ------------------------------------------------------------------ recursos

    private void ensureTargets(int w, int h) {
        if (width == w && height == h) {
            return;
        }
        // ensure() libera los targets viejos por su cuenta (cambio de tamano = resize).
        glow.ensure(w, h);
        bloom.ensure(w, h);
        width = w;
        height = h;
    }

    private void logOnce(int w, int h) {
        if (logged) {
            return;
        }
        logged = true;
        LOGGER.info("[Kawase] glow={} (niveles={} umbral={} ganancia={}) bloom={} (niveles={} umbral={} ganancia={}) escena={}x{}",
                KawaseOptions.glow(), KawaseOptions.GLOW_LEVELS, KawaseOptions.glowThreshold(), KawaseOptions.glowGain(),
                KawaseOptions.bloom(), KawaseOptions.BLOOM_LEVELS, KawaseOptions.bloomThreshold(), KawaseOptions.bloomGain(),
                w, h);
    }

    private static RenderPass passFor(Framebuffer fb) {
        RenderPass.Builder builder = RenderPass.builder(fb);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        return builder.build();
    }

    private static GraphicsPipeline pipelineLazy(String name,
                                                Class<? extends PipelineDefinition> defClass) {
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
            LOGGER.error("[Kawase] no se pudo construir el pipeline {} ({})", name, t.toString());
            return null;
        }
        return pipeline;
    }

    /**
     * Un pase: transiciona las entradas y la salida FUERA del render pass, dibuja el
     * fullscreen triangle y deja la salida en SHADER_READ_ONLY.
     */
    private static boolean drawPass(VkCommandBuffer cb, MemoryStack stack, VulkanImage target,
                                    Framebuffer fb, RenderPass rp, String pipelineName,
                                    Class<? extends PipelineDefinition> defClass, VulkanImage[] inputs) {
        try (MemoryStack inner = MemoryStack.stackPush()) {
            for (VulkanImage in : inputs) {
                in.transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            target.transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        }

        // [DELTA] S4-decies-quinquies (2026-11-21) **EL PIPELINE SE CREA ANTES DE BINDEAR LAS TEXTURAS.**
        //
        // EL BUG, y es el que hacia que el bloom no hiciera NADA con cualquier umbral > 0: aqui se
        // bindeaban las entradas y DESPUES se llamaba a `pipelineLazy`, que en su PRIMER uso compila el
        // SPIR-V y registra el pipeline. Esa creacion deja el selector de texturas en otro estado, asi
        // que la PRIMERA pasada de cada cadena (la del downsample de nivel 0, que es la UNICA que lleva
        // el umbral de brillo y la que lee la ESCENA) muestreaba una textura heredada del pase anterior:
        // una imagen oscura con unos pocos puntos claros, que es exactamente lo que se veia en el atlas
        // (seis puntos en el cielo, CERO en las antorchas). Las cuatro pasadas siguientes ya usaban el
        // pipeline existente y por eso el resto de la piramide "funcionaba".
        //
        // LA PRUEBA EMPIRICA: la escena que lee el COMPOSITO (que crea su pipeline ANTES de bindear,
        // ver `DefaultMainPass.blitKawaseGlowBloom`) sale IDENTICA a la foto del brazo apagado, con las
        // llamas dentro. La misma imagen, leida por el downsample, no tenia llamas.
        // La regla: crear el pipeline primero, bindear despues. (x_x)
        GraphicsPipeline pipeline = pipelineLazy(pipelineName, defClass);
        if (pipeline == null) {
            return false;
        }
        fb.beginRenderPass(cb, rp, stack);
        Renderer.clearViewportScale();
        Renderer.resetViewport();
        Renderer.resetScissor();

        for (int i = 0; i < inputs.length; i++) {
            VTextureSelector.bindTexture(i, inputs[i]);
        }

        // DrawUtil.blit fija depthTest/depthMask OFF, blend OFF y colorMask ALL: sin eso el
        // colorMask puede quedar en 0 arrastrado de un pase previo y el draw no escribe nada.
        net.vulkanmod.vulkan.util.DrawUtil.blit(pipeline);
        Renderer.getInstance().endRenderPass(cb);

        try (MemoryStack inner = MemoryStack.stackPush()) {
            target.transitionImageLayout(inner, cb, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        return true;
    }

    /** Cadena de un efecto (down + up) con sus propios render targets. */
    private static final class Effect {
        private final int levels;
        private VulkanImage[] down;
        private VulkanImage[] up;
        private Framebuffer[] downFb;
        private Framebuffer[] upFb;
        private RenderPass[] downRp;
        private RenderPass[] upRp;
        private int width = -1;
        private int height = -1;

        Effect(int levels) {
            this.levels = Math.max(2, levels);
        }

        VulkanImage result() {
            return up != null && up.length > 0 ? up[0] : null;
        }

        void ensure(int sceneW, int sceneH) {
            if (down != null && width == sceneW && height == sceneH) {
                return;
            }
            free();
            int upCount = levels - 1;
            down = new VulkanImage[levels];
            downFb = new Framebuffer[levels];
            downRp = new RenderPass[levels];
            up = new VulkanImage[upCount];
            upFb = new Framebuffer[upCount];
            upRp = new RenderPass[upCount];

            for (int i = 0; i < levels; i++) {
                int w = Math.max(1, sceneW >> (i + 1));
                int h = Math.max(1, sceneH >> (i + 1));
                // [DELTA] S4-decies-quinquies (2026-11-21) **CON PROFUNDIDAD.**
                //
                // MEDIDO: con `hasDepthAttachment = false` la cadena NO DIBUJABA NADA y no avisaba.
                // Aislado con el instrumento `debug=down` (la muestra cruda de Sampler0 pintada desde
                // el propio shader): la pasada leia un color CONSTANTE (la luma del cielo/niebla,
                // 0,0449) => el draw salia con el pipeline ANTERIOR porque
                // `Renderer.bindGraphicsPipeline` devuelve false SIN LOG cuando `getHandle` da 0, y
                // `DrawUtil.blit` ignora ese false. La diferencia con el COMPOSITO -que si funciona-
                // es que su render pass (el del swapchain) tiene profundidad y estos no. (x_x)
                downFb[i] = Framebuffer.builder(w, h, 1, true).setFormat(TARGET_FORMAT).build();
                down[i] = downFb[i].getColorAttachment();
                downRp[i] = passFor(downFb[i]);
            }
            for (int i = 0; i < upCount; i++) {
                int w = Math.max(1, sceneW >> (i + 1));
                int h = Math.max(1, sceneH >> (i + 1));
                upFb[i] = Framebuffer.builder(w, h, 1, true).setFormat(TARGET_FORMAT).build();
                up[i] = upFb[i].getColorAttachment();
                upRp[i] = passFor(upFb[i]);
            }

            width = sceneW;
            height = sceneH;
        }

        /** Corre down (con umbral en la 1a pasada) + up aditivo. */
        boolean run(VkCommandBuffer cb, MemoryStack stack, VulkanImage scene, float threshold) {
            // DOWNSAMPLE: la primera pasada lee la escena (y aplica el umbral); las siguientes
            // leen el nivel anterior con umbral 0 (downsample puro).
            VulkanImage src = scene;
            for (int i = 0; i < levels; i++) {
                KawaseUniforms.setThreshold(i == 0 ? threshold : 0.0f);
                if (!drawPass(cb, stack, down[i], downFb[i], downRp[i],
                        PipelineManager.PIPELINE_KAWASE_DOWN,
                        net.vulkanmod.rendergraph.radiance.pipeline.KawaseDownPipeline.class,
                        new VulkanImage[]{src})) {
                    return false;
                }
                src = down[i];
            }

            // UPSAMPLE aditivo: parte del nivel MENOR y sube sumando cada nivel de la cadena.
            VulkanImage smaller = down[levels - 1];
            for (int i = levels - 2; i >= 0; i--) {
                if (!drawPass(cb, stack, up[i], upFb[i], upRp[i],
                        PipelineManager.PIPELINE_KAWASE_UP,
                        net.vulkanmod.rendergraph.radiance.pipeline.KawaseUpPipeline.class,
                        new VulkanImage[]{smaller, down[i]})) {
                    return false;
                }
                smaller = up[i];
            }
            return true;
        }

        void free() {
            if (downRp != null) {
                for (RenderPass rp : downRp) {
                    if (rp != null) rp.cleanUp();
                }
            }
            if (upRp != null) {
                for (RenderPass rp : upRp) {
                    if (rp != null) rp.cleanUp();
                }
            }
            if (downFb != null) {
                for (Framebuffer fb : downFb) {
                    if (fb != null) fb.cleanUp();
                }
            }
            if (upFb != null) {
                for (Framebuffer fb : upFb) {
                    if (fb != null) fb.cleanUp();
                }
            }
            down = null;
            up = null;
            downFb = null;
            upFb = null;
            downRp = null;
            upRp = null;
            width = -1;
            height = -1;
        }
    }
}
