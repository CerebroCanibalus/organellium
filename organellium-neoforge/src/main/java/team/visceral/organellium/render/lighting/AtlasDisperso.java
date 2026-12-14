// [DELTA] S0 del plan `atlas-disperso.md`: CONSULTAR e INFORMAR los soportes de residencia
// dispersa del device. No cambia nada: es la puerta de "¿se puede?" antes de tocar el atlas. (o_-)
package team.visceral.organellium.render.lighting;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSparseProperties;

public final class AtlasDisperso {

    /**
     * El interruptor del atlas disperso (S1+). Hoy solo se informa: no hay codigo detras.
     * Si el driver tropieza, OFF por defecto deja el atlas de siempre. (μ_μ)
     */
    public static final String CLAVE = "organellium.light.atlas.disperso";

    private AtlasDisperso() {
    }

    /**
     * Publica en el log lo que el device puede hacer con imagenes dispersas.
     *
     * <p>Se llama al arrancar, cuando el device ya existe. Si no hay device (tests), no dice nada
     * y no rompe. (o_-)</p>
     */
    public static void informar() {
        VkPhysicalDevice pd = DeviceManager.physicalDevice;
        if (pd == null) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK11.vkGetPhysicalDeviceProperties(pd, props);
            // Los dos soportes que nos importan son features CORE (no hace falta Features2). (o_-)
            VkPhysicalDeviceFeatures f = VkPhysicalDeviceFeatures.calloc(stack);
            VK11.vkGetPhysicalDeviceFeatures(pd, f);
            VkPhysicalDeviceSparseProperties sp = props.sparseProperties();
            boolean soporta = f.sparseBinding() && f.sparseResidencyImage2D();
            Initializer.LOGGER.info("[atlas] S0 disperso: sparseBinding={} sparseResidencyImage2D={}"
                            + " bloque2D={} estricta={} mipAlineado={} direcciones={} MB => {}",
                    f.sparseBinding(), f.sparseResidencyImage2D(),
                    sp.residencyStandard2DBlockShape(), sp.residencyNonResidentStrict(),
                    sp.residencyAlignedMipSize(),
                    props.limits().sparseAddressSpaceSize() / (1024.0 * 1024.0),
                    soporta ? "SOPORTADO (el atlas puede ser disperso)"
                            : "NO soportado: se queda el atlas de hoy");
        }
    }
}
