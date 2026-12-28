// [DELTA] Organellium (2026-12-16) - Probe temprano del backend Vulkan.
//
// POR QUE EXISTE: el default del backend es Vulkan, y `VRenderSystem.initRenderer` llama a
// `Vulkan.initVulkan` durante el arranque del cliente. Si el dispositivo del jugador no tiene
// las extensiones que el motor exige (en particular VK_KHR_dynamic_rendering, que es la
// BASE desde 2026-10-12), `DeviceManager` termina en "Failed to find a suitable GPU" y el
// juego crashea al inicializar. Este probe corre ANTES de que Mixin decida si aplica el
// camino Vulkan, y permite apagar el rendering dinamico (kill-switch ya soportado) o caer
// al camino GL sin tocar codigo del jugador. (o_O)
package team.visceral.organellium.compat.compatibility.environment.probe;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_API_VERSION_1_2;

public final class VulkanSupportProbe {

    public static final class Result {
        /** Si el probe pudo enumerar dispositivos sin excepcion. Si es false, NO se toca el default. */
        public final boolean known;
        /** Si hay al menos un dispositivo con cola grafica + VK_KHR_swapchain. */
        public final boolean usable;
        /** Si algun dispositivo usable tambien tiene VK_KHR_dynamic_rendering. */
        public final boolean dynamicRendering;

        public Result(boolean known, boolean usable, boolean dynamicRendering) {
            this.known = known;
            this.usable = usable;
            this.dynamicRendering = dynamicRendering;
        }
    }

    private VulkanSupportProbe() {
    }

    public static Result probe() {
        VkInstance instance = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack);
            appInfo.sType(VK_STRUCTURE_TYPE_APPLICATION_INFO);
            appInfo.pApplicationName(stack.UTF8("OrganelliumProbe"));
            appInfo.applicationVersion(VK_MAKE_VERSION(1, 0, 0));
            appInfo.pEngineName(stack.UTF8("OrganelliumProbe"));
            appInfo.engineVersion(VK_MAKE_VERSION(1, 0, 0));
            appInfo.apiVersion(VK_API_VERSION_1_2);

            VkInstanceCreateInfo createInfo = VkInstanceCreateInfo.calloc(stack);
            createInfo.sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO);
            createInfo.pApplicationInfo(appInfo);

            PointerBuffer pInstance = stack.mallocPointer(1);
            int res = vkCreateInstance(createInfo, null, pInstance);
            if (res != VK_SUCCESS) {
                return new Result(true, false, false);
            }
            instance = new VkInstance(pInstance.get(0), createInfo);

            IntBuffer deviceCount = stack.ints(0);
            vkEnumeratePhysicalDevices(instance, deviceCount, null);
            if (deviceCount.get(0) == 0) {
                return new Result(true, false, false);
            }

            PointerBuffer ppDevices = stack.mallocPointer(deviceCount.get(0));
            vkEnumeratePhysicalDevices(instance, deviceCount, ppDevices);

            boolean anyBase = false;
            boolean anyDynamic = false;

            for (int i = 0; i < ppDevices.capacity(); i++) {
                VkPhysicalDevice physicalDevice = new VkPhysicalDevice(ppDevices.get(i), instance);

                // Cola grafica.
                IntBuffer qCount = stack.ints(0);
                vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qCount, null);
                VkQueueFamilyProperties.Buffer qProps = VkQueueFamilyProperties.malloc(qCount.get(0), stack);
                vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qCount, qProps);

                boolean hasGraphics = false;
                for (int q = 0; q < qProps.capacity(); q++) {
                    if ((qProps.get(q).queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
                        hasGraphics = true;
                        break;
                    }
                }
                if (!hasGraphics) {
                    continue;
                }

                // Extensiones del dispositivo.
                IntBuffer eCount = stack.ints(0);
                vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, eCount, null);
                VkExtensionProperties.Buffer exts = VkExtensionProperties.malloc(eCount.get(0), stack);
                vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, eCount, exts);

                Set<String> names = new HashSet<>();
                for (int e = 0; e < exts.capacity(); e++) {
                    names.add(exts.get(e).extensionNameString());
                }

                if (!names.contains(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME)) {
                    continue;
                }

                anyBase = true;
                if (names.contains(KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME)) {
                    anyDynamic = true;
                }
            }

            return new Result(true, anyBase, anyDynamic);
        } catch (Throwable t) {
            // Probe fallido por entorno (sin libreria nativa, etc.): no se toca el default.
            return new Result(false, false, false);
        } finally {
            if (instance != null) {
                try {
                    vkDestroyInstance(instance, null);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
