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
public final class Backend {
    /** Propiedad que elige camino. Se conserva el nombre historico. (o_-) */
    public static final String PROPIEDAD = "organellium.render.backend";
    public static final String VULKAN = "vulkan";
    public static final String GL = "gl";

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
