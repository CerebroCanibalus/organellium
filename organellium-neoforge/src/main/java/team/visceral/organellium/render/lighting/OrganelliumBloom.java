// [DELTA] S4-decies-septies (2026-11-22) - Module: neoforge
package team.visceral.organellium.render.lighting;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.opengl.GL11;
import org.lwjgl.vulkan.VK11;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import static org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_ONE;
import static org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_ZERO;
import static org.lwjgl.vulkan.VK10.VK_BLEND_OP_ADD;

/**
 * [DELTA] S4-decies-septies (2026-11-22) <b>EL BLOOM DE LUMINA: pase ADITIVO propio.</b>
 *
 * <p><b>POR QUE UN PASE PROPIO Y NO EL DEL VENDOR.</b> El efecto que pide el General es "bloom muy
 * suave EN LAS LUCES", y la diferencia no es cosmetica: un blur de la IMAGEN (la cadena
 * Dual-Kawase del vendor) difumina tambien las TEXTURAS y necesita un umbral para separar "fuente"
 * de "superficie muy iluminada" (el aviso de {@code docs/plans/light-quality.md} 2.5). La luz de
 * LUMINA ya sabe donde esta la fuente y de que color es. Ademas esa cadena, medida el 21-11, NO
 * DIBUJA: sus pases intermedios leen una textura constante (landmine 202).</p>
 *
 * <p><b>POR QUE AQUI, EN AFTER_LEVEL.</b> Los tres caminos para escribir la imagen final estan
 * cerrados por motivos distintos: {@code imageStore} exige STORAGE en el color attachment (el
 * vendor no lo pone), copiar la escena exige TRANSFER_SRC (tampoco), y tocar
 * {@code Framebuffer}/{@code SwapChain}/{@code RenderPass} hoy es editar ficheros con trabajo sin
 * commitear de otro agente. Lo que SI queda es lo que hace la niebla: un {@code PipelineDefinition}
 * propio dibujado dentro del pase que ya esta abierto. {@code AFTER_LEVEL} es el ultimo evento
 * dentro de {@code renderLevel}, o sea que la escena esta completa y el pase del mundo sigue
 * abierto ({@code DefaultMainPass} lo cierra en el present, no aqui). (^o^)</p>
 *
 * <p><b>FASE ACTUAL: LA SONDA.</b> El shader pinta un gradiente rojo aditivo. No es el efecto: es
 * la prueba de que el draw LLEGA. Se juzga con UNA foto (si sale tenida, la puerta esta abierta);
 * sin ella, montar la piramide seria construir sobre arena. (x_x)</p>
 */
@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class OrganelliumBloom {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** Kill-switch. Sin flag NO se compila SPIR-V ni se dibuja nada: el frame queda identico. */
    public static final String FLAG = "organellium.bloom";

    /** Backend efectivo (mismo lector que el resto de la casa: el `-D` manda, luego el archivo). */
    private static final boolean VULKAN =
            "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "vulkan"));

    /**
     * EL VALOR EFECTIVO, LEIDO UNA VEZ.
     *
     * <p>{@code EngineAutoConfig.readUserValue} lee el fichero del jugador ENTERO en cada llamada y
     * esto se consulta por frame: un {@code readAllLines} por frame no se negocia. (o_-)</p>
     */
    public static final boolean ON = VULKAN && OrganelliumFlags.getBoolean(FLAG, false);

    private static final String NOMBRE_PIPELINE = "organellium_bloom_add";

    private static GraphicsPipeline pipeline;
    private static boolean falloConstruccion;
    private static boolean avisadoBind;
    private static boolean avisadoDraw;
    private static boolean avisadoExcepcion;

    private OrganelliumBloom() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!ON || event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;                       // menu o carga: no hay escena que tenido. (o_o)
        }
        dibujar();
    }

    /** Lazy: sin el flag encendido NUNCA se compila el SPIR-V (mismo contrato que la niebla). */
    private static GraphicsPipeline pipelineLazy() {
        if (pipeline != null || falloConstruccion) {
            return pipeline;
        }
        try {
            PipelineManager manager = Renderer.getInstance().getPipelineManager();
            GraphicsPipeline p = manager.getPipeline(NOMBRE_PIPELINE);
            if (p == null) {
                PipelineRegistry.register(BloomAddPipeline.class);
                p = PipelineRegistry.get(BloomAddPipeline.class);
                manager.registerPipeline(NOMBRE_PIPELINE, p);
            }
            pipeline = p;
            if (p != null) {
                LOGGER.info("[bloom] pipeline aditivo listo (nombre={}): la sonda dibuja un gradiente",
                        NOMBRE_PIPELINE);
            }
        } catch (Throwable t) {
            falloConstruccion = true;
            LOGGER.error("[bloom] no se pudo construir el pipeline aditivo: {}", t.toString());
        }
        return pipeline;
    }

    /**
     * El draw. Es el MISMO cuerpo que {@code net.vulkanmod.vulkan.util.DrawUtil.blit} (que es
     * privado y del vendor), con UNA diferencia: el blend es <b>ONE/ONE en rgb</b> (suma) en vez de
     * SRC_ALPHA/ONE_MINUS_SRC_ALPHA (mezcla). La mezcla apaga el destino, y una luz que se suma no
     * lo apaga: se suma. El alfa del destino NO se toca (ZERO/ONE), igual que la niebla, porque el
     * alfa del mundo lo usa el historial del TAA. (^_^)
     *
     * <p>Se copia en vez de anadir un metodo al {@code DrawUtil} del vendor por la landmine 47:
     * ese fichero es del track RENDER y puede estar en edicion ahora mismo. (o_-)</p>
     */
    private static void dibujar() {
        GraphicsPipeline p = pipelineLazy();
        if (p == null) {
            return;
        }

        boolean savedDepthTest = VRenderSystem.depthTest;
        boolean savedDepthMask = VRenderSystem.depthMask;
        boolean savedBlend = PipelineState.blendInfo.enabled;
        PipelineState.BlendInfo savedBlendInfo = PipelineState.blendInfo;
        int savedColorMask = VRenderSystem.colorMask;

        try {
            RenderSystem.disableCull();
            VRenderSystem.setPrimitiveTopologyGL(GL11.GL_TRIANGLES);
            VRenderSystem.depthTest = false;
            VRenderSystem.depthMask = false;
            PipelineState.blendInfo = new PipelineState.BlendInfo(true,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE,
                    VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE,
                    VK_BLEND_OP_ADD);
            VRenderSystem.colorMask = PipelineState.ColorMask.getColorMask(true, true, true, true);

            Renderer renderer = Renderer.getInstance();
            if (!renderer.bindGraphicsPipeline(p)) {
                if (!avisadoBind) {
                    avisadoBind = true;
                    LOGGER.error("[bloom] bindGraphicsPipeline=false: el pase del mundo NO esta"
                            + " abierto en AFTER_LEVEL (o la variante no se construyo)");
                }
                return;
            }

            // La cobertura entera: el ultimo draw del terreno pudo dejar viewport/scissor de una
            // seccion, y con eso el triangulo se recortaria (y pareceria "no dibuja"). (o_O)
            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();

            renderer.uploadAndBindUBOs(p);
            VK11.vkCmdDraw(Renderer.getCommandBuffer(), 3, 1, 0, 0);

            if (!avisadoDraw) {
                avisadoDraw = true;
                LOGGER.info("[bloom] SONDA emitida: gradiente aditivo sobre la escena (AFTER_LEVEL)");
            }
        } catch (Throwable t) {
            if (!avisadoExcepcion) {
                avisadoExcepcion = true;
                LOGGER.error("[bloom] excepcion en el pase aditivo: {}", t.toString());
            }
        } finally {
            VRenderSystem.depthTest = savedDepthTest;
            VRenderSystem.depthMask = savedDepthMask;
            PipelineState.blendInfo = savedBlendInfo;
            PipelineState.blendInfo.enabled = savedBlend;
            VRenderSystem.colorMask = savedColorMask;
            RenderSystem.enableCull();
        }
    }
}
