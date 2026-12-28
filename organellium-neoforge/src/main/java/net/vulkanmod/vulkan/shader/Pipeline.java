// [DELTA] Organellium (2026-10-19): `createDescriptorSetLayout` indexa por POSICION (contador) y no
// por numero de binding (con un sampler en el binding 5 y un buffer de 5 => IndexOutOfBounds al
// arrancar). El marcador faltaba en la CABECERA (estaba solo en el cuerpo) => invisible para
// gen_modules.py hasta que el gate paso a comparacion EXACTA (2026-10-22). (x_x)
package net.vulkanmod.vulkan.shader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.util.GsonHelper;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.pipeline.RenderPipeline;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.memory.UniformBuffer;
import net.vulkanmod.vulkan.shader.SPIRVUtils.SPIRV;
import net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.shader.layout.AlignedStruct;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.apache.commons.lang3.Validate;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.*;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.compileShader;
import static net.vulkanmod.vulkan.shader.SPIRVUtils.compileShaderAbsoluteFile;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public abstract class Pipeline implements RenderPipeline {

    private static final VkDevice DEVICE = Vulkan.getVkDevice();
    private static final Path CACHE_PATH = Path.of("config", "vulkanmod_pipeline_cache.bin");
    protected static final long PIPELINE_CACHE = createPipelineCache();
    public static final List<Pipeline> PIPELINES = new LinkedList<>();

    private static long createPipelineCache() {
        try (MemoryStack stack = stackPush()) {
            VkPipelineCacheCreateInfo cacheCreateInfo = VkPipelineCacheCreateInfo.calloc(stack);
            cacheCreateInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);

            ByteBuffer initialData = null;
            if (Files.exists(CACHE_PATH)) {
                try {
                    byte[] bytes = Files.readAllBytes(CACHE_PATH);
                    if (bytes.length > 0) {
                        initialData = MemoryUtil.memAlloc(bytes.length);
                        initialData.put(bytes);
                        initialData.flip();

                        cacheCreateInfo.pInitialData(initialData);
                    }
                } catch (Exception e) {
                    System.err.println("[VulkanMod] Failed to load pipeline cache: " + e.getMessage());
                }
            }

            LongBuffer pPipelineCache = stack.mallocLong(1);
            int result = vkCreatePipelineCache(DEVICE, cacheCreateInfo, null, pPipelineCache);

            if (initialData != null) {
                MemoryUtil.memFree(initialData);
            }

            if (result != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline cache. Result: " + result);
            }

            return pPipelineCache.get(0);
        }
    }

    public static void destroyPipelineCache() {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pDataSize = stack.mallocPointer(1);
            int result = vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pDataSize, null);

            if (result == VK_SUCCESS && pDataSize.get(0) > 0) {
                long dataSize = pDataSize.get(0);
                ByteBuffer dataBuffer = MemoryUtil.memAlloc((int) dataSize);

                result = vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pDataSize, dataBuffer);
                if (result == VK_SUCCESS) {
                    byte[] bytes = new byte[(int) dataSize];
                    dataBuffer.get(bytes);

                    try {
                        if (!Files.exists(CACHE_PATH.getParent())) {
                            Files.createDirectories(CACHE_PATH.getParent());
                        }
                        Files.write(CACHE_PATH, bytes);
                    } catch (Exception e) {
                        System.err.println("[VulkanMod] Failed to write pipeline cache: " + e.getMessage());
                    }
                }
                MemoryUtil.memFree(dataBuffer);
            }
        } catch (Exception e) {
            System.err.println("[VulkanMod] Error destroying pipeline cache: " + e.getMessage());
        }

        vkDestroyPipelineCache(DEVICE, PIPELINE_CACHE, null);
    }

    public static void recreateDescriptorSets(int frames) {
        PIPELINES.forEach(pipeline -> {
            pipeline.destroyDescriptorSets();
            pipeline.createDescriptorSets(frames);
        });
    }

    public final String name;

    protected long descriptorSetLayout;
    protected long pipelineLayout;

    protected DescriptorSets[] descriptorSets;
    protected List<UBO> buffers;
    protected ManualUBO manualUBO;
    protected List<ImageDescriptor> imageDescriptors;

    /**
     * [DELTA] (2026-10-29) STORAGE BUFFERS (SSBO) del pipeline.
     *
     * <p>Antes de esto el motor solo sabia de UBOs y samplers, y un `layout(std430, ...)` en un
     * shader GRAPHICS no tenia descriptor: el pool declaraba `UNIFORM_BUFFER_DYNAMIC` a pelo para
     * todo lo que hubiera en `buffers`, asi que un `VK_DESCRIPTOR_TYPE_STORAGE_BUFFER` no cabia y
     * `vkAllocateDescriptorSets` habria fallado. El shader SI compilaba (GlslConverter deja pasar
     * la linea por su `default`); lo que faltaba era el descriptor.</p>
     *
     * <p>La fuente del buffer va como SUPPLIER en el propio descriptor: asi `DescriptorSets` no
     * necesita estado global para saber que bindear, y quien crea el pipeline decide. (o_-)</p>
     */
    protected List<StorageDescriptor> storageDescriptors = java.util.Collections.emptyList();

    /**
     * [DELTA] (2026-10-29) Un SSBO declarado por el pipeline.
     *
     * @param binding binding del `layout(std430, binding = N)` en el shader
     * @param stages  stage flags de Vulkan (p.ej. `VK_SHADER_STAGE_VERTEX_BIT`)
     * @param source  de donde sale el buffer al escribir el descriptor (explicito, sin globales)
     */
    public record StorageDescriptor(int binding, int stages,
                                    java.util.function.Supplier<net.vulkanmod.vulkan.memory.StorageBuffer> source) {
    }
    protected PushConstants pushConstants;

    public List<UBO> getBuffers() {
        return buffers;
    }

    /**
     * [DELTA] (2026-10-29) Declara los SSBO de este pipeline.
     *
     * <p>Se llama DESPUES de crear el pipeline y ANTES del primer bind: los `DescriptorSets` se
     * construyen de forma perezosa en el primer bind, asi que declararlos aqui es a tiempo. (o_-)</p>
     */
    public void setStorageDescriptors(List<StorageDescriptor> descriptors) {
        this.storageDescriptors = descriptors == null
                ? java.util.Collections.emptyList()
                : descriptors;
    }

    public Pipeline(String name) {
        this.name = name;
    }

    protected void createDescriptorSetLayout() {
        try (MemoryStack stack = stackPush()) {
            // [DELTA] (2026-10-19): el buffer se dimensionaba por CANTIDAD
            // (`buffers.size() + imageDescriptors.size()`) y despues se INDEXABA POR NUMERO DE BINDING
            // (`bindings.get(ubo.getBinding())`). Eso funciona SOLO mientras los bindings son contiguos
            // desde 0 -- el terreno tenia 0,1 (UBOs) + 2,3 (samplers) y entraba justo. Al agregar un
            // sampler en el binding 5 (la grilla de ocupacion de L2), `bindings.get(5)` sobre un buffer
            // de 5 => IndexOutOfBoundsException AL ARRANCAR. Medido con crash report:
            //   at Pipeline.createDescriptorSetLayout(Pipeline.java:167)
            //   at RadiancePipeline.createBasicPipelines(RadiancePipeline.java:39)
            //
            // FIX: se indexa por POSICION (un contador), que es lo que ya hace el camino de ESCRITURA
            // (`descriptorWrites.get(i)` con i corriendo) => los dos lados vuelven a coincidir. Y NO se
            // dimensiona por maxBinding+1: un hueco quedaria con descriptorType 0, que es
            // VK_DESCRIPTOR_TYPE_SAMPLER, o sea el binding 0 DUPLICADO => layout invalido.
            int bindingCount = this.buffers.size() + this.imageDescriptors.size()
                    + this.storageDescriptors.size();

            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);

            int index = 0;
            for (UBO ubo : this.buffers) {
                VkDescriptorSetLayoutBinding uboLayoutBinding = bindings.get(index++);

                uboLayoutBinding.binding(ubo.getBinding());
                uboLayoutBinding.descriptorCount(1);
                uboLayoutBinding.descriptorType(ubo.getType());
                uboLayoutBinding.pImmutableSamplers(null);
                uboLayoutBinding.stageFlags(ubo.getStages());
            }

            for (ImageDescriptor imageDescriptor : this.imageDescriptors) {
                VkDescriptorSetLayoutBinding samplerLayoutBinding = bindings.get(index++);

                samplerLayoutBinding.binding(imageDescriptor.getBinding());
                samplerLayoutBinding.descriptorCount(1);
                samplerLayoutBinding.descriptorType(imageDescriptor.getType());
                samplerLayoutBinding.pImmutableSamplers(null);
                samplerLayoutBinding.stageFlags(imageDescriptor.getStages());
            }

            // [DELTA] (2026-10-29) SSBO: el tipo va literal porque no hay reflexion que lo diga
            // (el parser no conoce `buffer`), y el stage lo declara quien crea el pipeline. (o_-)
            for (StorageDescriptor storage : this.storageDescriptors) {
                VkDescriptorSetLayoutBinding storageLayoutBinding = bindings.get(index++);

                storageLayoutBinding.binding(storage.binding());
                storageLayoutBinding.descriptorCount(1);
                storageLayoutBinding.descriptorType(org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                storageLayoutBinding.pImmutableSamplers(null);
                storageLayoutBinding.stageFlags(storage.stages());
            }

            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack);
            layoutInfo.sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO);
            layoutInfo.pBindings(bindings);

            LongBuffer pDescriptorSetLayout = stack.mallocLong(1);

            if (vkCreateDescriptorSetLayout(DeviceManager.vkDevice, layoutInfo, null, pDescriptorSetLayout) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create descriptor set layout");
            }

            this.descriptorSetLayout = pDescriptorSetLayout.get(0);
        }
    }

    protected void createPipelineLayout() {
        try (MemoryStack stack = stackPush()) {

            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack);
            pipelineLayoutInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO);
            pipelineLayoutInfo.pSetLayouts(stack.longs(this.descriptorSetLayout));

            if (this.pushConstants != null) {
                VkPushConstantRange.Buffer pushConstantRange = VkPushConstantRange.calloc(1, stack);
                pushConstantRange.size(this.pushConstants.getSize());
                pushConstantRange.offset(0);
                pushConstantRange.stageFlags(VK_SHADER_STAGE_VERTEX_BIT);

                pipelineLayoutInfo.pPushConstantRanges(pushConstantRange);
            }

            LongBuffer pPipelineLayout = stack.longs(VK_NULL_HANDLE);

            if (vkCreatePipelineLayout(DEVICE, pipelineLayoutInfo, null, pPipelineLayout) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline layout");
            }

            pipelineLayout = pPipelineLayout.get(0);
        }
    }

    protected void createDescriptorSets(int frames) {
        descriptorSets = new DescriptorSets[frames];
        for (int i = 0; i < frames; ++i) {
            descriptorSets[i] = new DescriptorSets(this);
        }
    }

    public void scheduleCleanUp() {
        MemoryManager.getInstance().addFrameOp(this::cleanUp);
    }

    public abstract void cleanUp();

    void destroyDescriptorSets() {
        for (DescriptorSets descriptorSets : this.descriptorSets) {
            descriptorSets.cleanUp();
        }

        this.descriptorSets = null;
    }

    public ManualUBO getManualUBO() {
        return this.manualUBO;
    }

    public void resetDescriptorPool(int i) {
        if (this.descriptorSets != null)
            this.descriptorSets[i].resetIdx();

    }

    public PushConstants getPushConstants() {
        return this.pushConstants;
    }

    public long getLayout() {
        return pipelineLayout;
    }

    public List<ImageDescriptor> getImageDescriptors() {
        return imageDescriptors;
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame) {
        UniformBuffer uniformBuffer = Renderer.getDrawer().getUniformBuffer();
        this.descriptorSets[frame].bindSets(commandBuffer, uniformBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame) {
        this.descriptorSets[frame].bindSets(commandBuffer, uniformBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS);
    }

    // [DELTA] TAMIZ T2 MESH (2026-12-25): publico para que el pipeline task/mesh cree sus modulos. (o_-)
    public static long createShaderModule(ByteBuffer spirvCode) {

        try (MemoryStack stack = stackPush()) {

            VkShaderModuleCreateInfo createInfo = VkShaderModuleCreateInfo.calloc(stack);

            createInfo.sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO);
            createInfo.pCode(spirvCode);

            LongBuffer pShaderModule = stack.mallocLong(1);

            if (vkCreateShaderModule(DEVICE, createInfo, null, pShaderModule) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create shader module");
            }

            return pShaderModule.get(0);
        }
    }

    protected static class DescriptorSets {
        private final Pipeline pipeline;
        private int poolSize = 10;
        private long descriptorPool;
        private LongBuffer sets;
        private long currentSet;
        private int currentIdx = -1;

        private final long[] boundUBs;
        private final ImageDescriptor.State[] boundTextures;
        private final IntBuffer dynamicOffsets;
        private boolean loggedNullView = false;
        private boolean loggedNullSet = false;
        private boolean loggedNullUBO = false;
        private boolean loggedNullStorage = false;

        DescriptorSets(Pipeline pipeline) {
            this.pipeline = pipeline;
            this.boundTextures = new ImageDescriptor.State[pipeline.imageDescriptors.size()];
            this.dynamicOffsets = MemoryUtil.memAllocInt(pipeline.buffers.size());
            this.boundUBs = new long[pipeline.buffers.size()];

            Arrays.setAll(boundTextures, i -> new ImageDescriptor.State(0, 0));

            try (MemoryStack stack = stackPush()) {
                this.createDescriptorPool(stack);
                this.createDescriptorSets(stack);
            }
        }

        protected void bindSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int bindPoint) {
            try (MemoryStack stack = stackPush()) {

                this.updateUniforms(uniformBuffer);
                this.updateDescriptorSet(stack, uniformBuffer);

                if (currentSet == 0L) {
                    if (!loggedNullSet) {
                        loggedNullSet = true;
                        Initializer.LOGGER.warn("Null descriptor set for pipeline {}", pipeline.name);
                    }
                    return;
                }

                vkCmdBindDescriptorSets(commandBuffer, bindPoint, pipeline.pipelineLayout,
                        0, stack.longs(currentSet), dynamicOffsets);
            }
        }

        private void updateUniforms(UniformBuffer globalUB) {
            int i = 0;
            for (UBO ubo : pipeline.buffers) {
                boolean useOwnUB = ubo.getUniformBuffer() != null;
                UniformBuffer ub = useOwnUB ? ubo.getUniformBuffer() : globalUB;

                int currentOffset = (int) ub.getUsedBytes();
                this.dynamicOffsets.put(i, currentOffset);

                int alignedSize = UniformBuffer.getAlignedSize(ubo.getSize());
                ub.checkCapacity(alignedSize);

                if (!useOwnUB) {
                    ubo.update(ub.getPointer());
                    ub.updateOffset(alignedSize);
                }

                ++i;
            }
        }

        private boolean needsUpdate(UniformBuffer uniformBuffer) {
            if (currentIdx == -1)
                return true;

            for (int j = 0; j < pipeline.imageDescriptors.size(); ++j) {
                ImageDescriptor imageDescriptor = pipeline.imageDescriptors.get(j);
                VulkanImage image = imageDescriptor.getImage();
                long view = image != null ? imageDescriptor.getImageView(image) : 0L;

                if (view == 0L) {
                    image = VTextureSelector.getWhiteTexture();
                    view = image.getImageView();
                }

                long sampler = image.getSampler();

                if (imageDescriptor.isReadOnlyLayout)
                    image.readOnlyLayout();

                if (!this.boundTextures[j].isCurrentState(view, sampler)) {
                    return true;
                }
            }

            for (int j = 0; j < pipeline.buffers.size(); ++j) {
                UBO ubo = pipeline.buffers.get(j);
                UniformBuffer uniformBufferI = ubo.getUniformBuffer();

                if (uniformBufferI == null)
                    uniformBufferI = uniformBuffer;

                if (this.boundUBs[j] != uniformBufferI.getId()) {
                    return true;
                }
            }

            return false;
        }

        private void checkPoolSize(MemoryStack stack) {
            if (this.currentIdx >= this.poolSize) {
                this.poolSize *= 2;

                this.createDescriptorPool(stack);
                this.createDescriptorSets(stack);
                this.currentIdx = 0;

            }
        }

        private void updateDescriptorSet(MemoryStack stack, UniformBuffer uniformBuffer) {

            if (!needsUpdate(uniformBuffer))
                return;

            this.currentIdx++;

            checkPoolSize(stack);

            this.currentSet = this.sets.get(this.currentIdx);

            VkWriteDescriptorSet.Buffer descriptorWrites = VkWriteDescriptorSet.calloc(
                    pipeline.buffers.size() + pipeline.imageDescriptors.size()
                            + pipeline.storageDescriptors.size(), stack);
            VkDescriptorBufferInfo.Buffer[] bufferInfos = new VkDescriptorBufferInfo.Buffer[pipeline.buffers.size()];

            int i = 0;
            for (UBO ubo : pipeline.buffers) {
                UniformBuffer ub = ubo.getUniformBuffer();
                if (ub == null)
                    ub = uniformBuffer;
                boundUBs[i] = ub.getId();

                if (boundUBs[i] == 0L && !loggedNullUBO) {
                    loggedNullUBO = true;
                    Initializer.LOGGER.warn("Null UBO buffer for pipeline {} binding {}", pipeline.name, ubo.getBinding());
                }

                bufferInfos[i] = VkDescriptorBufferInfo.calloc(1, stack);
                bufferInfos[i].buffer(boundUBs[i]);
                bufferInfos[i].range(ubo.getSize());

                VkWriteDescriptorSet uboDescriptorWrite = descriptorWrites.get(i);

                uboDescriptorWrite.sType$Default();
                uboDescriptorWrite.dstBinding(ubo.getBinding());
                uboDescriptorWrite.dstArrayElement(0);
                uboDescriptorWrite.descriptorType(ubo.getType());
                uboDescriptorWrite.descriptorCount(1);
                uboDescriptorWrite.pBufferInfo(bufferInfos[i]);
                uboDescriptorWrite.dstSet(currentSet);

                ++i;
            }

            VkDescriptorImageInfo.Buffer[] imageInfo = new VkDescriptorImageInfo.Buffer[pipeline.imageDescriptors.size()];

            for (int j = 0; j < pipeline.imageDescriptors.size(); ++j) {
                ImageDescriptor imageDescriptor = pipeline.imageDescriptors.get(j);
                VulkanImage image = imageDescriptor.getImage();
                long view = image != null ? imageDescriptor.getImageView(image) : 0L;

                if (view == 0L) {
                    if (!this.loggedNullView) {
                        this.loggedNullView = true;
                        Initializer.LOGGER.warn("Null image view in pipeline {} imageIdx {}; substituting white texture", pipeline.name, imageDescriptor.imageIdx);
                    }
                    image = VTextureSelector.getWhiteTexture();
                    view = image.getImageView();
                }

                long sampler = image.getSampler();
                int layout = imageDescriptor.getLayout();

                if (imageDescriptor.isReadOnlyLayout)
                    image.readOnlyLayout();

                imageInfo[j] = VkDescriptorImageInfo.calloc(1, stack);
                imageInfo[j].imageLayout(layout);
                imageInfo[j].imageView(view);

                if (imageDescriptor.useSampler)
                    imageInfo[j].sampler(sampler);

                VkWriteDescriptorSet samplerDescriptorWrite = descriptorWrites.get(i);

                samplerDescriptorWrite.sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                samplerDescriptorWrite.dstBinding(imageDescriptor.getBinding());
                samplerDescriptorWrite.dstArrayElement(0);
                samplerDescriptorWrite.descriptorType(imageDescriptor.getType());
                samplerDescriptorWrite.descriptorCount(1);
                samplerDescriptorWrite.pImageInfo(imageInfo[j]);
                samplerDescriptorWrite.dstSet(currentSet);

                this.boundTextures[j].set(view, sampler);
                ++i;
            }

            // [DELTA] (2026-10-29) SSBO: se escribe con el buffer que diga su supplier. Sin offset
            // dinamico (eso es solo de los UBO) y con el rango entero del buffer. Si el supplier no
            // devuelve nada, se salta el write y se avisa UNA vez: un descriptor sin escribir
            // revienta en el draw con un error de validacion que no dice de donde viene. (x_x)
            for (StorageDescriptor storage : pipeline.storageDescriptors) {
                StorageBuffer storageBuffer = storage.source().get();

                if (storageBuffer == null) {
                    if (!this.loggedNullStorage) {
                        this.loggedNullStorage = true;
                        Initializer.LOGGER.warn("Null storage buffer for pipeline {} binding {}",
                                pipeline.name, storage.binding());
                    }
                    continue;
                }

                VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
                info.buffer(storageBuffer.getId());
                info.offset(0);
                info.range(storageBuffer.getBufferSize());

                VkWriteDescriptorSet storageWrite = descriptorWrites.get(i);

                storageWrite.sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                storageWrite.dstBinding(storage.binding());
                storageWrite.dstArrayElement(0);
                storageWrite.descriptorType(org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                storageWrite.descriptorCount(1);
                storageWrite.pBufferInfo(info);
                storageWrite.dstSet(currentSet);

                ++i;
            }

            vkUpdateDescriptorSets(DEVICE, descriptorWrites, null);
        }

        private void createDescriptorSets(MemoryStack stack) {
            LongBuffer layout = stack.mallocLong(this.poolSize);

            for (int i = 0; i < this.poolSize; ++i) {
                layout.put(i, pipeline.descriptorSetLayout);
            }

            VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack);

            allocInfo.sType$Default();
            allocInfo.descriptorPool(descriptorPool);
            allocInfo.pSetLayouts(layout);

            this.sets = MemoryUtil.memAllocLong(this.poolSize);

            int result = vkAllocateDescriptorSets(DEVICE, allocInfo, this.sets);
            if (result != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate descriptor sets. Result:" + result);
            }
        }

        private void createDescriptorPool(MemoryStack stack) {
            int size = pipeline.buffers.size() + pipeline.imageDescriptors.size()
                    + pipeline.storageDescriptors.size();

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(size, stack);

            int i;

            for (i = 0; i < pipeline.buffers.size(); ++i) {
                VkDescriptorPoolSize uniformBufferPoolSize = poolSizes.get(i);

                // [DELTA] (2026-10-29) EL TIPO REAL, no un hardcode. El layout ya usaba
                // `ubo.getType()` y el pool decia `UNIFORM_BUFFER_DYNAMIC` a pelo: si algun dia un
                // buffer no era dinamico, pool y layout decian cosas distintas y el allocate
                // fallaba con un error que no apunta aqui. Para todos los pipelines actuales
                // (todos UBO dinamicos) esto es un NO-OP. (x_x)
                uniformBufferPoolSize.type(pipeline.buffers.get(i).getType());
                uniformBufferPoolSize.descriptorCount(this.poolSize);
            }

            for (; i < pipeline.buffers.size() + pipeline.imageDescriptors.size(); ++i) {
                VkDescriptorPoolSize textureSamplerPoolSize = poolSizes.get(i);
                textureSamplerPoolSize.type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
                textureSamplerPoolSize.descriptorCount(this.poolSize);
            }

            // [DELTA] (2026-10-29) SSBO en el pool: sin esta entrada, cualquier pipeline con
            // storage buffer reventaba en vkAllocateDescriptorSets. (o_-)
            for (; i < size; ++i) {
                VkDescriptorPoolSize storagePoolSize = poolSizes.get(i);
                storagePoolSize.type(org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                storagePoolSize.descriptorCount(this.poolSize);
            }

            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack);

            poolInfo.sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO);
            poolInfo.pPoolSizes(poolSizes);
            poolInfo.maxSets(this.poolSize);

            LongBuffer pDescriptorPool = stack.mallocLong(1);

            if (vkCreateDescriptorPool(DEVICE, poolInfo, null, pDescriptorPool) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create descriptor pool");
            }

            if (this.descriptorPool != VK_NULL_HANDLE) {
                final long oldDescriptorPool = this.descriptorPool;
                MemoryManager.getInstance().addFrameOp(() -> {
                    vkDestroyDescriptorPool(DEVICE, oldDescriptorPool, null);
                });
            }

            this.descriptorPool = pDescriptorPool.get(0);
        }

        public void resetIdx() {
            this.currentIdx = -1;
        }

        private void cleanUp() {
            vkResetDescriptorPool(DEVICE, descriptorPool, 0);
            vkDestroyDescriptorPool(DEVICE, descriptorPool, null);

            MemoryUtil.memFree(this.dynamicOffsets);
        }

    }

    public static class Builder {

        public static GraphicsPipeline createGraphicsPipeline(VertexFormat format, String path) {
            Pipeline.Builder pipelineBuilder = new Pipeline.Builder(format, path);

            pipelineBuilder.parseBindingsJSON();
            pipelineBuilder.compileShaders();
            return pipelineBuilder.createGraphicsPipeline();
        }

        final VertexFormat vertexFormat;
        final String shaderPath;
        List<UBO> UBOs;
        ManualUBO manualUBO;
        PushConstants pushConstants;
        List<ImageDescriptor> imageDescriptors;
        int nextBinding;

        SPIRV vertShaderSPIRV;
        SPIRV fragShaderSPIRV;

        RenderPass renderPass;

        public Builder(VertexFormat vertexFormat, String path) {
            this.vertexFormat = vertexFormat;
            this.shaderPath = path;
        }

        public Builder(VertexFormat vertexFormat) {
            this(vertexFormat, null);
        }

        public GraphicsPipeline createGraphicsPipeline() {
            Validate.isTrue(this.imageDescriptors != null && this.UBOs != null
                            && this.vertShaderSPIRV != null && this.fragShaderSPIRV != null,
                    "Cannot create Pipeline: resources missing");

            if (this.manualUBO != null)
                this.UBOs.add(this.manualUBO);

            return new GraphicsPipeline(this);
        }

        public void setUniforms(List<UBO> UBOs, List<ImageDescriptor> imageDescriptors) {
            this.UBOs = UBOs;
            this.imageDescriptors = imageDescriptors;
        }

        public void setPushConstants(PushConstants pushConstants) {
            this.pushConstants = pushConstants;
        }

        public void setSPIRVs(SPIRV vertShaderSPIRV, SPIRV fragShaderSPIRV) {
            this.vertShaderSPIRV = vertShaderSPIRV;
            this.fragShaderSPIRV = fragShaderSPIRV;
        }

        public void compileShaders() {
            String resourcePath = "/assets/vulkanmod/shaders/";

            this.vertShaderSPIRV = compileShaderAbsoluteFile(String.format("%s%s.vsh", resourcePath, this.shaderPath), ShaderKind.VERTEX_SHADER);
            this.fragShaderSPIRV = compileShaderAbsoluteFile(String.format("%s%s.fsh", resourcePath, this.shaderPath), ShaderKind.FRAGMENT_SHADER);
        }

        public void compileShaders(String name, String vsh, String fsh) {
            this.vertShaderSPIRV = compileShader(String.format("%s.vsh", name), vsh, ShaderKind.VERTEX_SHADER);
            this.fragShaderSPIRV = compileShader(String.format("%s.fsh", name), fsh, ShaderKind.FRAGMENT_SHADER);
        }

        @Deprecated
        public void parseBindingsJSON() {
            Validate.notNull(this.shaderPath, "Cannot parse bindings: shaderPath is null");

            String resourcePath = String.format("/assets/vulkanmod/shaders/%s.json", this.shaderPath);
            InputStream stream = openResource(resourcePath);

            if (stream == null)
                throw new NullPointerException(String.format("Failed to load: %s", resourcePath));

            parseBindings(GsonHelper.parse(new InputStreamReader(stream, StandardCharsets.UTF_8)));
        }

        // parse UBO/sampler/push-constant bindings from an already-loaded json (used for external disk-loaded packs)
        @Deprecated
        public void parseBindings(JsonObject jsonObject) {
            this.UBOs = new ArrayList<>();
            this.imageDescriptors = new ArrayList<>();

            JsonArray jsonUbos = GsonHelper.getAsJsonArray(jsonObject, "UBOs", null);
            JsonArray jsonManualUbos = GsonHelper.getAsJsonArray(jsonObject, "ManualUBOs", null);
            JsonArray jsonSamplers = GsonHelper.getAsJsonArray(jsonObject, "samplers", null);
            JsonArray jsonPushConstants = GsonHelper.getAsJsonArray(jsonObject, "PushConstants", null);

            if (jsonUbos != null) {
                for (JsonElement jsonelement : jsonUbos) {
                    this.parseUboNode(jsonelement);
                }
            }

            if (jsonManualUbos != null) {
                this.parseManualUboNode(jsonManualUbos.get(0));
            }

            if (jsonSamplers != null) {
                for (JsonElement jsonelement : jsonSamplers) {
                    this.parseSamplerNode(jsonelement);
                }
            }

            if (jsonPushConstants != null) {
                this.parsePushConstantNode(jsonPushConstants);
            }
        }

        private static InputStream openResource(String resourcePath) {
            String classLoaderPath = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
            ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
            if (contextClassLoader != null) {
                InputStream stream = contextClassLoader.getResourceAsStream(classLoaderPath);
                if (stream != null) {
                    return stream;
                }
            }
            return Pipeline.class.getResourceAsStream(resourcePath);
        }

        @Deprecated
        private void parseUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "UBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int type = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            JsonArray fields = GsonHelper.getAsJsonArray(jsonobject, "fields");

            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement2 : fields) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement2, "uniform");

                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int j = GsonHelper.getAsInt(jsonobject2, "count");

                builder.addUniformInfo(type2, name, j);

            }
            UBO ubo = builder.buildUBO(binding, type);

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.UBOs.add(ubo);
        }

        @Deprecated
        private void parseManualUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "ManualUBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int stage = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            int size = GsonHelper.getAsInt(jsonobject, "size");

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.manualUBO = new ManualUBO(binding, stage, size);
        }

        @Deprecated
        private void parseSamplerNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "Sampler");
            String name = GsonHelper.getAsString(jsonobject, "name");

            int imageIdx = VTextureSelector.getTextureIdx(name);
            this.imageDescriptors.add(new ImageDescriptor(this.nextBinding, "sampler2D", name, imageIdx));
            this.nextBinding++;
        }

        @Deprecated
        private void parsePushConstantNode(JsonArray jsonArray) {
            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement : jsonArray) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement, "PC");

                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int j = GsonHelper.getAsInt(jsonobject2, "count");

                builder.addUniformInfo(type2, name, j);
            }

            this.pushConstants = builder.buildPushConstant();
        }

        public static int getStageFromString(String s) {
            return switch (s) {
                case "vertex" -> VK_SHADER_STAGE_VERTEX_BIT;
                case "fragment" -> VK_SHADER_STAGE_FRAGMENT_BIT;
                case "all" -> VK_SHADER_STAGE_ALL_GRAPHICS;
                case "compute" -> VK_SHADER_STAGE_COMPUTE_BIT;

                default -> throw new RuntimeException("cannot identify type..");
            };
        }
    }
}
