// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.device;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.queue.*;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import static java.util.stream.Collectors.toSet;
import static net.vulkanmod.vulkan.queue.Queue.findQueueFamilies;
import static net.vulkanmod.vulkan.util.VUtil.asPointerBuffer;
import static org.lwjgl.system.MemoryStack.stackGet;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_API_VERSION_1_2;

public abstract class DeviceManager {
    public static List<Device> availableDevices;
    public static List<Device> suitableDevices;

    public static VkPhysicalDevice physicalDevice;
    public static VkDevice vkDevice;

    public static Device device;

    // [DELTA] (2026-10-29) REDISENO F1: lo que el device ACEPTO de Vulkan 1.2 (probe -> pedir ->
    // publicar). Un consumidor pregunta esto; nadie asume que existe. (o_o)
    private static boolean supportsTimelineSemaphores;
    private static boolean supportsCoreDrawIndirectCount;
    private static boolean supportsBufferDeviceAddress;
    private static boolean supportsDescriptorIndexing;
    // [DELTA] TAMIZ T2 (2026-12-25): extension VK_EXT_mesh_shader pedida y encendida en el device.
    // Sin ella el camino de tabla + compute + indirect sigue siendo el unico (fallback T1). (o_-)
    private static boolean supportsMeshShader;

    public static boolean supportsMeshShader() {
        return supportsMeshShader;
    }

    public static boolean supportsTimelineSemaphores() {
        return supportsTimelineSemaphores;
    }

    public static boolean supportsBufferDeviceAddress() {
        return supportsBufferDeviceAddress;
    }

    public static boolean supportsDescriptorIndexing() {
        return supportsDescriptorIndexing;
    }

    public static VkPhysicalDeviceProperties deviceProperties;
    public static VkPhysicalDeviceMemoryProperties memoryProperties;

    public static SurfaceProperties surfaceProperties;

    static GraphicsQueue graphicsQueue;
    static PresentQueue presentQueue;
    static TransferQueue transferQueue;
    static ComputeQueue computeQueue;

    public static void init(VkInstance instance) {
        try {
            DeviceManager.getSuitableDevices(instance);
            DeviceManager.pickPhysicalDevice();
            DeviceManager.createLogicalDevice();
        } catch (Exception e) {
            Initializer.LOGGER.info(getAvailableDevicesInfo());
            throw new RuntimeException(e);
        }
    }

    static List<Device> getAvailableDevices(VkInstance instance) {
        try (MemoryStack stack = stackPush()) {
            List<Device> devices = new ObjectArrayList<>();

            IntBuffer deviceCount = stack.ints(0);

            vkEnumeratePhysicalDevices(instance, deviceCount, null);

            if (deviceCount.get(0) == 0) {
                return List.of();
            }

            PointerBuffer ppPhysicalDevices = stack.mallocPointer(deviceCount.get(0));
            vkEnumeratePhysicalDevices(instance, deviceCount, ppPhysicalDevices);

            VkPhysicalDevice currentDevice;

            for (int i = 0; i < ppPhysicalDevices.capacity(); i++) {
                currentDevice = new VkPhysicalDevice(ppPhysicalDevices.get(i), instance);

                Device device = new Device(currentDevice);
                devices.add(device);
            }

            return devices;
        }
    }

    static void getSuitableDevices(VkInstance instance) {
        availableDevices = getAvailableDevices(instance);

        List<Device> devices = new ObjectArrayList<>();
        for (Device device : availableDevices) {
            if (isDeviceSuitable(device.physicalDevice)) {
                devices.add(device);
            }
        }

        suitableDevices = devices;
    }

    public static void pickPhysicalDevice() {
        try (MemoryStack stack = stackPush()) {

            int deviceIdx = Initializer.CONFIG.device;
            if (deviceIdx >= 0 && deviceIdx < suitableDevices.size())
                DeviceManager.device = suitableDevices.get(deviceIdx);
            else {
                DeviceManager.device = autoPickDevice();
                Initializer.CONFIG.device = -1;
            }

            physicalDevice = DeviceManager.device.physicalDevice;

            deviceProperties = device.properties;

            memoryProperties = VkPhysicalDeviceMemoryProperties.malloc();
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);

            surfaceProperties = querySurfaceProperties(physicalDevice, stack);

            Initializer.LOGGER.info(
                    "Selected Vulkan device: {} ({}) driver {} Vulkan {} indirectDrawSupported={} fastIndirectDraw={} drawIndirectCount={}",
                    device.deviceName,
                    device.vendorIdString,
                    device.driverVersion,
                    device.vkVersion,
                    device.isDrawIndirectSupported(),
                    supportsFastIndirectDraw(),
                    supportsDrawIndirectCount()
            );
        }
    }

    public static boolean supportsFastIndirectDraw() {
        return device != null && device.isDrawIndirectSupported() && !device.isIntel();
    }

    public static boolean supportsDrawIndirectCount() {
        return device != null && device.isDrawIndirectCountSupported();
    }

    /** F4-B: la feature de VULKAN 1.2 (no la extension) se declaro y se encendio. (o_o) */
    public static boolean supportsCoreDrawIndirectCount() {
        return supportsCoreDrawIndirectCount;
    }

    static Device autoPickDevice() {
        ArrayList<Device> integratedGPUs = new ArrayList<>();
        ArrayList<Device> otherDevices = new ArrayList<>();

        boolean flag = false;

        Device currentDevice = null;
        for (Device device : suitableDevices) {
            currentDevice = device;

            int deviceType = device.properties.deviceType();
            if (deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                flag = true;
                break;
            } else if (deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU)
                integratedGPUs.add(device);
            else
                otherDevices.add(device);
        }

        if (!flag) {
            if (!integratedGPUs.isEmpty())
                currentDevice = integratedGPUs.get(0);
            else if (!otherDevices.isEmpty())
                currentDevice = otherDevices.get(0);
            else {
                throw new IllegalStateException("Failed to find a suitable GPU");
            }
        }

        return currentDevice;
    }

    public static void createLogicalDevice() {
        try (MemoryStack stack = stackPush()) {

            net.vulkanmod.vulkan.queue.Queue.QueueFamilyIndices indices = findQueueFamilies(physicalDevice);

            int[] uniqueQueueFamilies = indices.unique();

            VkDeviceQueueCreateInfo.Buffer queueCreateInfos = VkDeviceQueueCreateInfo.calloc(uniqueQueueFamilies.length, stack);

            for (int i = 0; i < uniqueQueueFamilies.length; i++) {
                VkDeviceQueueCreateInfo queueCreateInfo = queueCreateInfos.get(i);
                queueCreateInfo.sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO);
                queueCreateInfo.queueFamilyIndex(uniqueQueueFamilies[i]);
                queueCreateInfo.pQueuePriorities(stack.floats(1.0f));
            }

            // [DELTA] U1 R3: probe de VK_EXT_sample_locations para el Gaussian AA
            // (una vez, ANTES de decidir extension/feature del device).
            net.vulkanmod.render.aa.GaussianAASampleLocations.probe(physicalDevice);

            VkPhysicalDeviceVulkan11Features deviceVulkan11Features = VkPhysicalDeviceVulkan11Features.calloc(stack);
            deviceVulkan11Features.sType$Default();
            deviceVulkan11Features.shaderDrawParameters(device.isDrawIndirectSupported());

            VkPhysicalDeviceFeatures2 deviceFeatures = VkPhysicalDeviceFeatures2.calloc(stack);
            deviceFeatures.sType$Default();
            deviceFeatures.features().samplerAnisotropy(device.availableFeatures.features().samplerAnisotropy());
            deviceFeatures.features().logicOp(device.availableFeatures.features().logicOp());

            deviceFeatures.features().multiDrawIndirect(device.isDrawIndirectSupported());
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): el compute de fluidos hace el flujo en double
            // (`Mth.atan2`/normalize); solo se pide si el device lo declara. (o_-)
            deviceFeatures.features().shaderFloat64(
                    device.availableFeatures.features().shaderFloat64());
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): Mth.atan2 usa bits de double (int64).
            deviceFeatures.features().shaderInt64(
                    device.availableFeatures.features().shaderInt64());

            if (device.availableFeatures.features().wideLines()) {
                deviceFeatures.features().wideLines(true);
                VRenderSystem.canSetLineWidth = true;
            }

            // [DELTA] TAMIZ T3 (2026-12-25): binding/residencia dispersa (arena de paginas de
            // `AreaBuffer` y atlas de LUMINA). Solo se pide lo que el device declara. (o_-)
            deviceFeatures.features().sparseBinding(
                    device.availableFeatures.features().sparseBinding());
            deviceFeatures.features().sparseResidencyBuffer(
                    device.availableFeatures.features().sparseResidencyBuffer());
            deviceFeatures.features().sparseResidencyImage2D(
                    device.availableFeatures.features().sparseResidencyImage2D());

            VkDeviceCreateInfo createInfo = VkDeviceCreateInfo.calloc(stack);
            createInfo.sType$Default();
            createInfo.sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO);
            createInfo.pQueueCreateInfos(queueCreateInfos);
            createInfo.pEnabledFeatures(deviceFeatures.features());
            createInfo.pNext(deviceVulkan11Features);

            VkPhysicalDeviceDynamicRenderingFeaturesKHR dynamicRenderingFeaturesKHR = null;
            // [DELTA] dynamic-as-base (auditado 2026-10-12): el device se crea con
            // VK_API_VERSION_1_2 (ver vkDevice mas abajo) y dynamic rendering entra por la
            // extension VK_KHR_dynamic_rendering -> el feature struct correcto es el KHR
            // (VkPhysicalDeviceDynamicRenderingFeaturesKHR); el core 1.3
            // (VkPhysicalDeviceVulkan13Features::dynamicRendering) NO aplica con API 1.2.
            // La extension se exige en REQUIRED_EXTENSION (si el device no la tiene queda
            // fuera de isDeviceSuitable) => habilitar el feature aqui es valido.
            if (Vulkan.DYNAMIC_RENDERING) {
                dynamicRenderingFeaturesKHR = VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack);
                dynamicRenderingFeaturesKHR.sType$Default();
                dynamicRenderingFeaturesKHR.dynamicRendering(true);

                deviceVulkan11Features.pNext(dynamicRenderingFeaturesKHR.address());

            }

            // [DELTA] U1 R3: VK_EXT_sample_locations (Gaussian AA) NO tiene feature
            // struct en Vulkan (verificado en spec/LWJGL) -> habilitar la extension de
            // device (mas abajo) es suficiente; el probe ya valido counts 1-spp.

            // [DELTA] (2026-10-29) REDISENO F1: las features de VULKAN 1.2 que el cuerpo nunca
            // pidio. Sin ellas no existe el pipeline que se quiere (ver docs/plans/pipeline-unificado.md):
            //   - timelineSemaphore: dependencia GPU->GPU por VALOR, no un fence por frame. Es lo que
            //     permite tener N frames de staging en vuelo sin esperar al anterior.
            //   - bufferDeviceAddress: vertices por SSBO y un solo draw para todo el terreno.
            //   - descriptorIndexing: arenas multiples sin rebind por area.
            // Se PREGUNTA antes de pedir y solo se enciende lo que el device declara: pedir una
            // feature no soportada hace fallar vkCreateDevice, y eso no se ve hasta un driver.
            VkPhysicalDeviceVulkan12Features available12 = VkPhysicalDeviceVulkan12Features.calloc(stack);
            available12.sType$Default();

            VkPhysicalDeviceFeatures2 probe12 = VkPhysicalDeviceFeatures2.calloc(stack);
            probe12.sType$Default();
            probe12.pNext(available12.address());

            org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, probe12);

            boolean hasTimeline = available12.timelineSemaphore();
            boolean hasBda = available12.bufferDeviceAddress();
            boolean hasDescriptorIndexing = available12.descriptorIndexing();
            // [DELTA] (2026-10-29) F4-B: el numero de comandos del draw lo escribe la GPU (el cull de
            // computo). Sin esta feature, vkCmdDrawIndexedIndirectCount no es legal aunque la
            // extension KHR este presente: se PREGUNTA y solo se pide lo que el device declara, igual
            // que las otras tres. (o_o)
            boolean hasDrawIndirectCount = available12.drawIndirectCount();

            VkPhysicalDeviceVulkan12Features deviceVulkan12Features = null;

            if (hasTimeline || hasBda || hasDescriptorIndexing || hasDrawIndirectCount) {
                deviceVulkan12Features = VkPhysicalDeviceVulkan12Features.calloc(stack);
                deviceVulkan12Features.sType$Default();
                deviceVulkan12Features.timelineSemaphore(hasTimeline);
                deviceVulkan12Features.bufferDeviceAddress(hasBda);
                deviceVulkan12Features.descriptorIndexing(hasDescriptorIndexing);
                deviceVulkan12Features.drawIndirectCount(hasDrawIndirectCount);

                if (hasDescriptorIndexing) {
                    // Las que hacen falta de verdad para un array de descriptores variable.
                    deviceVulkan12Features.runtimeDescriptorArray(available12.runtimeDescriptorArray());
                    deviceVulkan12Features.descriptorBindingPartiallyBound(available12.descriptorBindingPartiallyBound());
                    deviceVulkan12Features.descriptorBindingVariableDescriptorCount(
                            available12.descriptorBindingVariableDescriptorCount());
                    deviceVulkan12Features.shaderSampledImageArrayNonUniformIndexing(
                            available12.shaderSampledImageArrayNonUniformIndexing());
                }

                if (dynamicRenderingFeaturesKHR != null) {
                    dynamicRenderingFeaturesKHR.pNext(deviceVulkan12Features.address());
                } else {
                    deviceVulkan11Features.pNext(deviceVulkan12Features.address());
                }
            }

            supportsTimelineSemaphores = hasTimeline;
            supportsBufferDeviceAddress = hasBda;
            supportsDescriptorIndexing = hasDescriptorIndexing;
            supportsCoreDrawIndirectCount = hasDrawIndirectCount;

            // [DELTA] TAMIZ T2 (2026-12-25): probe de VK_EXT_mesh_shader (probe -> pedir -> publicar).
            // El flag `organellium.mesher.tamiz.mesh` nace OFF; sin el ni se pide la extension y el
            // camino sigue por tabla + compute + indirect. Si el device no declara task/mesh o los
            // minimos de la spec, se cae al camino T1 sin romper nada. (o_-)
            boolean meshFlag = team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.mesher.tamiz.mesh", false);
            boolean meshExt = false;
            java.util.Set<String> extensionesPresentes = new java.util.HashSet<>();
            VkExtensionProperties.Buffer meshAvail = getAvailableExtension(stack, physicalDevice);
            for (int i = 0; i < meshAvail.capacity(); i++) {
                extensionesPresentes.add(meshAvail.get(i).extensionNameString());
            }
            meshExt = extensionesPresentes.contains(
                    org.lwjgl.vulkan.EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
            boolean meshTask = false;
            boolean meshSh = false;
            int meshMaxV = 0;
            int meshMaxP = 0;
            if (meshExt) {
                org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT availMesh =
                        org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT.calloc(stack);
                availMesh.sType$Default();
                VkPhysicalDeviceFeatures2 probeMesh = VkPhysicalDeviceFeatures2.calloc(stack);
                probeMesh.sType$Default();
                probeMesh.pNext(availMesh.address());
                org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, probeMesh);
                meshTask = availMesh.taskShader();
                meshSh = availMesh.meshShader();
                org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT meshProps =
                        org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT.calloc(stack);
                meshProps.sType$Default();
                org.lwjgl.vulkan.VkPhysicalDeviceProperties2 props2 =
                        org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack);
                props2.sType$Default();
                props2.pNext(meshProps.address());
                org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2(physicalDevice, props2);
                meshMaxV = meshProps.maxMeshOutputVertices();
                meshMaxP = meshProps.maxMeshOutputPrimitives();
            }
            String meshMotivo = team.visceral.organellium.render.tamiz.MeshShaderGate.motivoRechazo(
                    meshFlag, meshExt, meshTask, meshSh, meshMaxV, meshMaxP);
            boolean meshActivo = meshMotivo == null;
            org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT deviceMeshFeatures = null;
            if (meshActivo) {
                deviceMeshFeatures = org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT.calloc(stack);
                deviceMeshFeatures.sType$Default();
                deviceMeshFeatures.taskShader(meshTask);
                deviceMeshFeatures.meshShader(meshSh);
            }
            supportsMeshShader = meshActivo;
            if (deviceMeshFeatures != null) {
                if (deviceVulkan12Features != null) {
                    deviceVulkan12Features.pNext(deviceMeshFeatures.address());
                } else if (dynamicRenderingFeaturesKHR != null) {
                    dynamicRenderingFeaturesKHR.pNext(deviceMeshFeatures.address());
                } else {
                    deviceVulkan11Features.pNext(deviceMeshFeatures.address());
                }
            }

            // via the loader (validation mode) the portability driver requires VK_KHR_portability_subset
            java.util.Set<String> deviceExtensions = new java.util.HashSet<>(Vulkan.REQUIRED_EXTENSION);
            if (net.vulkanmod.vulkan.MoltenVKConfig.validationEnabled()) {
                deviceExtensions.add(org.lwjgl.vulkan.KHRPortabilitySubset.VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME);
            }
            if (device.isDrawIndirectCountSupported()) {
                deviceExtensions.add(KHRDrawIndirectCount.VK_KHR_DRAW_INDIRECT_COUNT_EXTENSION_NAME);
            }
            // [DELTA] TAMIZ T2 (2026-12-25): solo con flag + probe completo se pide la extension. (o_-)
            if (meshActivo) {
                deviceExtensions.add(org.lwjgl.vulkan.EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
            }
            // [DELTA] U1 R3: extension del Gaussian AA (solo si el probe dio soporte).
            if (net.vulkanmod.render.aa.GaussianAASampleLocations.deviceSupported()) {
                deviceExtensions.add(org.lwjgl.vulkan.EXTSampleLocations.VK_EXT_SAMPLE_LOCATIONS_EXTENSION_NAME);
            }
            createInfo.ppEnabledExtensionNames(asPointerBuffer(deviceExtensions));

            createInfo.ppEnabledLayerNames(Vulkan.ENABLE_VALIDATION_LAYERS ? asPointerBuffer(Vulkan.VALIDATION_LAYERS) : null);

            PointerBuffer pDevice = stack.pointers(VK_NULL_HANDLE);

            int res = vkCreateDevice(physicalDevice, createInfo, null, pDevice);
            Vulkan.checkResult(res, "Failed to create logical device");

            vkDevice = new VkDevice(pDevice.get(0), physicalDevice, createInfo, VK_API_VERSION_1_2);

            // [DELTA] (2026-10-29) REDISENO F1: se publica lo que el device acepto. Va en el log SIEMPRE,
            // porque una feature pedida y no disponible cambia el camino del motor en silencio. (o_o)
            net.vulkanmod.Initializer.LOGGER.info(
                    "[vk12] timeline={} bda={} descriptorIndexing={} drawIndirectCount={} meshShader={} (probe previo, solo se pide lo soportado)",
                    supportsTimelineSemaphores, supportsBufferDeviceAddress, supportsDescriptorIndexing,
                    supportsCoreDrawIndirectCount, supportsMeshShader);
            // [DELTA] TAMIZ T2 (2026-12-25): sonda del probe de mesh shader (L9: se publica siempre,
            // aunque el flag este apagado). (o_-)
            net.vulkanmod.Initializer.LOGGER.info(
                    "[tamiz] mesh flag={} ext={} task={} mesh={} maxOutV={} maxOutP={} activo={} motivo={}",
                    meshFlag, meshExt, meshTask, meshSh, meshMaxV, meshMaxP, meshActivo, meshMotivo);

            graphicsQueue = new GraphicsQueue(stack, indices.graphicsFamily);
            transferQueue = new TransferQueue(stack, indices.transferFamily);
            presentQueue = new PresentQueue(stack, indices.presentFamily);
            computeQueue = new ComputeQueue(stack, indices.computeFamily);
        }
    }

    private static PointerBuffer getRequiredExtensions() {
        return net.vulkanmod.vulkan.VkSurfaceUtil.getRequiredInstanceExtensions(stackGet(), Vulkan.ENABLE_VALIDATION_LAYERS);
    }

    private static boolean isDeviceSuitable(VkPhysicalDevice device) {
        try (MemoryStack stack = stackPush()) {
            Queue.QueueFamilyIndices indices = findQueueFamilies(device);

            VkExtensionProperties.Buffer availableExtensions = getAvailableExtension(stack, device);
            boolean extensionsSupported = availableExtensions.stream()
                    .map(VkExtensionProperties::extensionNameString)
                    .collect(toSet())
                    .containsAll(Vulkan.REQUIRED_EXTENSION);

            boolean swapChainAdequate = false;

            if (extensionsSupported) {
                SurfaceProperties surfaceProperties = querySurfaceProperties(device, stack);
                swapChainAdequate = surfaceProperties.formats.hasRemaining() && surfaceProperties.presentModes.hasRemaining();
            }

            VkPhysicalDeviceFeatures supportedFeatures = VkPhysicalDeviceFeatures.malloc(stack);
            vkGetPhysicalDeviceFeatures(device, supportedFeatures);
            boolean anisotropicFilterSupported = supportedFeatures.samplerAnisotropy();

            return indices.isSuitable() && extensionsSupported && swapChainAdequate;
        }
    }

    private static VkExtensionProperties.Buffer getAvailableExtension(MemoryStack stack, VkPhysicalDevice device) {
        IntBuffer extensionCount = stack.ints(0);
        vkEnumerateDeviceExtensionProperties(device, (String) null, extensionCount, null);

        VkExtensionProperties.Buffer availableExtensions = VkExtensionProperties.malloc(extensionCount.get(0), stack);
        vkEnumerateDeviceExtensionProperties(device, (String) null, extensionCount, availableExtensions);

        return availableExtensions;
    }

    public static int findDepthFormat(boolean use24BitsDepthFormat) {
        int[] formats = use24BitsDepthFormat ? new int[]
                {VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT}
                : new int[]{VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT};

        return findSupportedFormat(
                VK_IMAGE_TILING_OPTIMAL,
                VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT,
                formats);
    }

    private static int findSupportedFormat(int tiling, int features, int... formatCandidates) {
        try (MemoryStack stack = stackPush()) {

            VkFormatProperties props = VkFormatProperties.calloc(stack);

            for (int format : formatCandidates) {

                vkGetPhysicalDeviceFormatProperties(physicalDevice, format, props);

                if (tiling == VK_IMAGE_TILING_LINEAR && (props.linearTilingFeatures() & features) == features) {
                    return format;
                } else if (tiling == VK_IMAGE_TILING_OPTIMAL && (props.optimalTilingFeatures() & features) == features) {
                    return format;
                }

            }
        }

        throw new RuntimeException("Failed to find supported format");
    }

    public static String getAvailableDevicesInfo() {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("\n");

        if (availableDevices == null) {
            stringBuilder.append("\tDevice Manager not initialized");
            return stringBuilder.toString();
        }

        if (availableDevices.isEmpty()) {
            stringBuilder.append("\tNo available device found");
        }

        for (Device device : availableDevices) {
            stringBuilder.append("\tDevice: %s\n".formatted(device.deviceName));

            stringBuilder.append("\t\tVulkan Version: %s\n".formatted(device.vkVersion));

            stringBuilder.append("\t\t");
            var unsupportedExtensions = device.getUnsupportedExtensions(Vulkan.REQUIRED_EXTENSION);
            if (unsupportedExtensions.isEmpty()) {
                stringBuilder.append("All required extensions are supported\n");
            } else {
                stringBuilder.append("Unsupported extension: %s\n".formatted(unsupportedExtensions));
            }
        }

        return stringBuilder.toString();
    }

    public static void destroy() {
        graphicsQueue.cleanUp();
        transferQueue.cleanUp();
        computeQueue.cleanUp();

        vkDestroyDevice(vkDevice, null);
    }

    public static GraphicsQueue getGraphicsQueue() {
        return graphicsQueue;
    }

    public static PresentQueue getPresentQueue() {
        return presentQueue;
    }

    public static TransferQueue getTransferQueue() {
        return transferQueue;
    }

    public static ComputeQueue getComputeQueue() {
        return computeQueue;
    }

    public static SurfaceProperties querySurfaceProperties(VkPhysicalDevice device, MemoryStack stack) {

        long surface = Vulkan.getSurface();
        SurfaceProperties details = new SurfaceProperties();

        details.capabilities = VkSurfaceCapabilitiesKHR.malloc(stack);
        vkGetPhysicalDeviceSurfaceCapabilitiesKHR(device, surface, details.capabilities);

        IntBuffer count = stack.ints(0);

        vkGetPhysicalDeviceSurfaceFormatsKHR(device, surface, count, null);

        if (count.get(0) != 0) {
            details.formats = VkSurfaceFormatKHR.malloc(count.get(0), stack);
            vkGetPhysicalDeviceSurfaceFormatsKHR(device, surface, count, details.formats);
        }

        vkGetPhysicalDeviceSurfacePresentModesKHR(device, surface, count, null);

        if (count.get(0) != 0) {
            details.presentModes = stack.mallocInt(count.get(0));
            vkGetPhysicalDeviceSurfacePresentModesKHR(device, surface, count, details.presentModes);
        }

        return details;
    }

    public static class SurfaceProperties {
        public VkSurfaceCapabilitiesKHR capabilities;
        public VkSurfaceFormatKHR.Buffer formats;
        public IntBuffer presentModes;
    }

}
