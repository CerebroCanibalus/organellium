// [DELTA] TAMIZ T2 MESH (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static net.vulkanmod.vulkan.device.DeviceManager.vkDevice;
import static org.lwjgl.vulkan.EXTMeshShader.*;
import static org.lwjgl.vulkan.KHRDynamicRendering.VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * [DELTA] TAMIZ T2 MESH (2026-12-25): CREACION REAL DEL `VkPipeline` TASK+MESH+FRAGMENT.
 *
 * <p>Se deja PREPARADA y gateada por {@link DeviceManager#supportsMeshShader()}: en la GTX 1060
 * local el probe da {@code ext=false motivo=sin_extension} y todo sigue por el camino T1 (tabla +
 * cull compute + indirect). En hardware con {@code VK_EXT_mesh_shader}, {@link #preparar} crea
 * layout de descriptores (3 SSBO: tabla, visibles, vertices), layout de pipeline (push 112 B),
 * modulos SPIR-V (task/mesh/fragment) y el pipeline grafico con rendering dinamico; {@link #bind}
 * actualiza el descriptor set y {@link #dibujarIndirectCount} graba
 * {@code vkCmdDrawMeshTasksIndirectCountEXT}.</p>
 *
 * <p>PENDIENTE DE HARDWARE: la ejecucion real (incluidos los workgroups por seccion y la
 * integracion con el pass de terreno) solo puede validarse en un device con la extension; aqui
 * los shaders se compilan en {@link TamizMeshShadersTest} y esta clase compila con LWJGL.</p>
 */
public final class TamizMeshPipeline {

    private static final int PUSH_BYTES = 112;
    private static final int MAX_FRAMES = 8;

    private static final long TASK_MODULE_EXT = VK_SHADER_STAGE_TASK_BIT_EXT;
    private static final long MESH_MODULE_EXT = VK_SHADER_STAGE_MESH_BIT_EXT;

    private static boolean intentado;
    private static long pipeline = VK_NULL_HANDLE;
    private static long pipelineLayout = VK_NULL_HANDLE;
    private static long descriptorLayout = VK_NULL_HANDLE;
    private static long descriptorPool = VK_NULL_HANDLE;
    private static long taskModule = VK_NULL_HANDLE;
    private static long meshModule = VK_NULL_HANDLE;
    private static long fragModule = VK_NULL_HANDLE;
    private static final long[] descriptorSets = new long[MAX_FRAMES];
    private static boolean loggedSinHardware;

    private TamizMeshPipeline() {
    }

    /** true si el device acepto `VK_EXT_mesh_shader` (probe de DeviceManager). (o_-) */
    public static boolean disponible() {
        return DeviceManager.supportsMeshShader();
    }

    /** true si el pipeline esta creado y listo para `bind`/`dibujarIndirectCount`. (o_-) */
    public static boolean listo() {
        return pipeline != VK_NULL_HANDLE;
    }

    /**
     * Crea el pipeline TASK+MESH+FRAGMENT si el device soporta la extension. Formatos de
     * rendering dinamico del pase de terreno (color, profundidad, stencil opcional). Devuelve
     * false si no hay hardware, si ya fallo o si la creacion devuelve error. (o_-)
     */
    public static synchronized boolean preparar(int colorFormat, int depthFormat, int stencilFormat) {
        if (pipeline != VK_NULL_HANDLE) {
            return true;
        }

        if (!disponible()) {
            if (!loggedSinHardware) {
                loggedSinHardware = true;
                Initializer.LOGGER.info(
                        "[tamiz] mesh pipeline NO creado: el device no soporta VK_EXT_mesh_shader (sigue T1)");
            }
            return false;
        }

        if (intentado) {
            return false;
        }

        intentado = true;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            SPIRVUtils.SPIRV taskSpirv = SPIRVUtils.compileShaderAbsoluteFile(
                    "/assets/vulkanmod/shaders/basic/tamiz_mesh/terrain_mesh.task",
                    SPIRVUtils.ShaderKind.TASK_SHADER);
            SPIRVUtils.SPIRV meshSpirv = SPIRVUtils.compileShaderAbsoluteFile(
                    "/assets/vulkanmod/shaders/basic/tamiz_mesh/terrain_mesh.mesh",
                    SPIRVUtils.ShaderKind.MESH_SHADER);
            SPIRVUtils.SPIRV fragSpirv = SPIRVUtils.compileShaderAbsoluteFile(
                    "/assets/vulkanmod/shaders/basic/tamiz_mesh/terrain_mesh.fsh",
                    SPIRVUtils.ShaderKind.FRAGMENT_SHADER);

            taskModule = Pipeline.createShaderModule(taskSpirv.bytecode());
            meshModule = Pipeline.createShaderModule(meshSpirv.bytecode());
            fragModule = Pipeline.createShaderModule(fragSpirv.bytecode());
            taskSpirv.free();
            meshSpirv.free();
            fragSpirv.free();

            descriptorLayout = crearDescriptorLayout(stack);
            pipelineLayout = crearPipelineLayout(stack);
            pipeline = crearPipeline(stack, colorFormat, depthFormat, stencilFormat);
            descriptorPool = crearPool(stack);

            if (pipeline != VK_NULL_HANDLE) {
                Initializer.LOGGER.info(
                        "[tamiz] mesh pipeline TASK+MESH+FRAGMENT listo (SSBO tabla/visibles/vertices, push={}B)",
                        PUSH_BYTES);
                return true;
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[tamiz] fallo la creacion del pipeline task/mesh", t);
        }

        return false; // (o_-)
    }

    private static long crearDescriptorLayout(MemoryStack stack) {
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
        bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                .stageFlags((int) TASK_MODULE_EXT);
        bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                .stageFlags((int) TASK_MODULE_EXT);
        bindings.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                .stageFlags((int) MESH_MODULE_EXT);

        VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack);
        info.sType$Default();
        info.pBindings(bindings);

        LongBuffer out = stack.mallocLong(1);
        int res = vkCreateDescriptorSetLayout(vkDevice, info, null, out);

        if (res != VK_SUCCESS) {
            throw new RuntimeException("vkCreateDescriptorSetLayout=" + res);
        }

        return out.get(0);
    }

    private static long crearPipelineLayout(MemoryStack stack) {
        VkPushConstantRange.Buffer range = VkPushConstantRange.calloc(1, stack);
        range.get(0).stageFlags((int) (TASK_MODULE_EXT | MESH_MODULE_EXT)).offset(0).size(PUSH_BYTES);

        VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack);
        info.sType$Default();
        info.pSetLayouts(stack.longs(descriptorLayout));
        info.pPushConstantRanges(range);

        LongBuffer out = stack.mallocLong(1);
        int res = vkCreatePipelineLayout(vkDevice, info, null, out);

        if (res != VK_SUCCESS) {
            throw new RuntimeException("vkCreatePipelineLayout=" + res);
        }

        return out.get(0);
    }

    private static long crearPool(MemoryStack stack) {
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(1, stack);
        sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(3 * MAX_FRAMES);

        VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack);
        info.sType$Default();
        info.maxSets(MAX_FRAMES);
        info.pPoolSizes(sizes);

        LongBuffer out = stack.mallocLong(1);
        int res = vkCreateDescriptorPool(vkDevice, info, null, out);

        if (res != VK_SUCCESS) {
            throw new RuntimeException("vkCreateDescriptorPool=" + res);
        }

        return out.get(0);
    }

    private static long crearPipeline(MemoryStack stack, int colorFormat, int depthFormat,
                                       int stencilFormat) {
        ByteBuffer entryPoint = stack.UTF8("main");

        VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(3, stack);
        stages.get(0).sType$Default().stage((int) TASK_MODULE_EXT).module(taskModule).pName(entryPoint);
        stages.get(1).sType$Default().stage((int) MESH_MODULE_EXT).module(meshModule).pName(entryPoint);
        stages.get(2).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragModule).pName(entryPoint);

        VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack);
        vertexInput.sType$Default();

        VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack);
        inputAssembly.sType$Default();
        inputAssembly.topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
        inputAssembly.primitiveRestartEnable(false);

        VkPipelineViewportStateCreateInfo viewport = VkPipelineViewportStateCreateInfo.calloc(stack);
        viewport.sType$Default();
        viewport.viewportCount(1);
        viewport.scissorCount(1);

        VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack);
        raster.sType$Default();
        raster.polygonMode(VK_POLYGON_MODE_FILL);
        raster.cullMode(VK_CULL_MODE_BACK_BIT);
        raster.frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE);
        raster.lineWidth(1.0f);

        VkPipelineMultisampleStateCreateInfo multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack);
        multisample.sType$Default();
        multisample.rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);

        VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack);
        depthStencil.sType$Default();
        depthStencil.depthTestEnable(true);
        depthStencil.depthWriteEnable(true);
        depthStencil.depthCompareOp(VK_COMPARE_OP_LESS_OR_EQUAL);

        VkPipelineColorBlendAttachmentState.Buffer blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack);
        blendAtt.get(0).blendEnable(false)
                .colorWriteMask(VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT
                        | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT);

        VkPipelineColorBlendStateCreateInfo blend = VkPipelineColorBlendStateCreateInfo.calloc(stack);
        blend.sType$Default();
        blend.pAttachments(blendAtt);

        VkPipelineDynamicStateCreateInfo dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack);
        dynamic.sType$Default();
        dynamic.pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));

        VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack);
        rendering.sType(VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO_KHR);
        rendering.pColorAttachmentFormats(stack.ints(colorFormat));
        rendering.depthAttachmentFormat(depthFormat);
        rendering.stencilAttachmentFormat(stencilFormat);

        VkGraphicsPipelineCreateInfo.Buffer info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
        info.get(0).sType$Default();
        info.get(0).pStages(stages);
        info.get(0).pVertexInputState(vertexInput);
        info.get(0).pInputAssemblyState(inputAssembly);
        info.get(0).pViewportState(viewport);
        info.get(0).pRasterizationState(raster);
        info.get(0).pMultisampleState(multisample);
        info.get(0).pDepthStencilState(depthStencil);
        info.get(0).pColorBlendState(blend);
        info.get(0).pDynamicState(dynamic);
        info.get(0).layout(pipelineLayout);
        info.get(0).basePipelineIndex(-1);
        info.get(0).pNext(rendering.address());

        LongBuffer out = stack.mallocLong(1);
        int res = vkCreateGraphicsPipelines(vkDevice, VK_NULL_HANDLE, info, null, out);

        if (res != VK_SUCCESS) {
            Initializer.LOGGER.error("[tamiz] vkCreateGraphicsPipelines(task+mesh+frag)=" + res);
            return VK_NULL_HANDLE;
        }

        return out.get(0); // (o_-)
    }

    /**
     * Ata el descriptor set del frame con los 3 SSBO (tabla, visibles, vertices) y hace bind del
     * pipeline. El llamante ya debe tener abierto el pase destino y el viewport/scissor. (o_-)
     */
    public static void bind(VkCommandBuffer cb, int frame, long tableBuffer, long visBuffer,
                            long vertexBuffer) {
        if (pipeline == VK_NULL_HANDLE) {
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            int slot = Math.floorMod(frame, MAX_FRAMES);
            long set = descriptorSets[slot];

            if (set == VK_NULL_HANDLE) {
                VkDescriptorSetAllocateInfo alloc = VkDescriptorSetAllocateInfo.calloc(stack);
                alloc.sType$Default();
                alloc.descriptorPool(descriptorPool);
                alloc.pSetLayouts(stack.longs(descriptorLayout));
                LongBuffer out = stack.mallocLong(1);

                if (vkAllocateDescriptorSets(vkDevice, alloc, out) != VK_SUCCESS) {
                    return;
                }

                set = out.get(0);
                descriptorSets[slot] = set;
            }

            long[] buffers = {tableBuffer, visBuffer, vertexBuffer};
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);

            for (int i = 0; i < 3; i++) {
                VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
                info.get(0).buffer(buffers[i]).offset(0).range(VK_WHOLE_SIZE);
                writes.get(i).sType$Default();
                writes.get(i).dstSet(set);
                writes.get(i).dstBinding(i);
                writes.get(i).descriptorCount(1);
                writes.get(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                writes.get(i).pBufferInfo(info);
            }

            vkUpdateDescriptorSets(vkDevice, writes, null);
            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
                    stack.longs(set), null);
        }
    }

    /**
     * [DELTA] TAMIZ T2 MESH (2026-12-25): graba `vkCmdDrawMeshTasksIndirectCountEXT` con el
     * comando de 12 B (`groupCountX, groupCountY, groupCountZ`). (o_-)
     */
    public static void dibujarIndirectCount(VkCommandBuffer cb, long indirectBuffer, long indirectOffset,
                                            long countBuffer, long countOffset, int maxDraws, int stride) {
        if (pipeline == VK_NULL_HANDLE) {
            return;
        }

        vkCmdDrawMeshTasksIndirectCountEXT(cb, indirectBuffer, indirectOffset, countBuffer,
                countOffset, maxDraws, stride);
    }
}
