// [DELTA] Organellium (2026-12-03) - Module: neoforge
package team.visceral.organellium.common.util;

/**
 * [DELTA] 2026-12-03 (CRASH DEL PLAYTEST) **UN SOLO DEFAULT PARA EL BACKEND.**
 *
 * <p>El jar se probaba SIEMPRE desde el arnes, que arranca con
 * {@code -Dorganellium.render.backend=vulkan}. El jugador que solo mete el jar en {@code mods/}
 * no pasa ese flag, y el codigo tenia el default escrito a mano OCHO veces: seis decidiendo
 * {@code "gl"} (OrganelliumCliente, los dos MixinPlugin, las dos AA, Niebla) y dos decidiendo
 * {@code "vulkan"} (OrganelliumBloom, VulkanDynLightFeed). Resultado medido en el .minecraft del
 * General (03-12 16:35): el cliente corria en el camino GL... con el feed de luz de Vulkan
 * ENCENDIDO, y a los pocos frames
 * {@code NullPointerException: Renderer.INSTANCE is null} en {@code getCommandBuffer}. (x_x)</p>
 *
 * <p>La decision de producto (AGENTS, 2026-11-15) es que el DEFAULT ES VULKAN: el motor es el
 * renderer del mod y sin el, LUMINA (compute) no existe. Aqui queda una sola fuente de verdad y
 * {@code -Dorganellium.render.backend=gl} sigue sirviendo para el camino Embeddium. (o_o)</p>
 */
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.compat.compatibility.environment.probe.VulkanSupportProbe;

public final class Backend {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Backend");

    /** Propiedad que elige camino. Se conserva el nombre historico. (o_-) */
    public static final String PROPIEDAD = "organellium.render.backend";
    public static final String VULKAN = "vulkan";
    public static final String GL = "gl";

    private static final Object LOCK = new Object();
    private static volatile boolean resuelto = false;

    static {
        asegurar();
    }

    /**
     * Decide el backend por defecto ANTES de que Mixin aplique el camino Vulkan.
     *
     * <p>Si el jugador paso el flag a mano, se respeta sin tocar. Si no, se sondea el dispositivo:
     * sin Vulkan usable se cae al camino GL; con Vulkan pero sin rendering dinamico, se apaga solo
     * esa perilla (el motor sigue vivo por el render pass clasico). (^o^)</p>
     */
    public static void asegurar() {
        if (resuelto) {
            return;
        }
        synchronized (LOCK) {
            if (resuelto) {
                return;
            }
            resuelto = true;
            if (System.getProperty(PROPIEDAD) != null) {
                return;
            }
            try {
                VulkanSupportProbe.Result r = VulkanSupportProbe.probe();
                if (!r.known) {
                    return;
                }
                if (!r.usable) {
                    System.setProperty(PROPIEDAD, GL);
                    LOGGER.warn("[Backend] Vulkan no usable en este equipo -> backend=gl (camino legacy).");
                } else if (!r.dynamicRendering) {
                    System.setProperty("organellium.render.dynamicRendering", "false");
                    LOGGER.info("[Backend] Vulkan usable pero sin VK_KHR_dynamic_rendering -> rendering dinamico apagado (render pass clasico).");
                }
            } catch (Throwable t) {
                LOGGER.warn("[Backend] probe Vulkan fallo ({}); se mantiene el default vulkan.", t.toString());
            }
        }
    }

    private Backend() {
    }

    /** ¿Corre el motor Vulkan? Default VULKAN; solo la palabra exacta "gl" lo apaga. (^o^) */
    public static boolean esVulkan() {
        return !GL.equalsIgnoreCase(System.getProperty(PROPIEDAD, VULKAN));
    }

    /** Valor crudo de la propiedad, para las lineas de log que lo publican. (⌒‿⌒) */
    public static String actual() {
        return System.getProperty(PROPIEDAD, VULKAN);
    }
}
