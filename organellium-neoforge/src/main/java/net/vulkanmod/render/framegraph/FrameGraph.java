// [DELTA] (2026-10-30) - Module: neoforge
//
// EL RECURSO PRESTADO Y ESCRIBIBLE (`bindExternal`): el motor le presta al grafo su framebuffer
// (la imagen para leerla, el framebuffer donde se dibuja, su render pass y el ajuste del viewport)
// y el grafo dibuja AHI, en sitio, sin crear ni destruir nada.
//
// POR QUE: la niebla se aplica sobre el framebuffer del mundo y la mano se dibuja DESPUES ahi =>
// si la niebla escribiera en un target del grafo, la mano se quedaria fuera de la cadena => al
// presentar, el mundo vendria sin niebla (docs/plans/frame-graph.md, B.0).
//
// LO QUE AUN NO HACE (el escalon 3 de docs/plans/multipass.md): el grafo sigue sin saber ABRIR NI
// CERRAR render passes. `execute` abre el del recurso prestado SIN cerrar el que hubiera abierto
// el motor => un render pass anidado (VUID-vkCmdBeginRenderPass-01161 con las capas de validacion
// encendidas). INFERIDO del codigo, sin medir.
package net.vulkanmod.render.framegraph;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.framegraph.targets.Viewpoint;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.pipeline.PipelineDefinition;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.DrawUtil;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

public final class FrameGraph {
    public static final String SWAPCHAIN = "swapchain";

    public interface ResourceResolver {
        VulkanImage resolve(String name);
    }

    static final class Resource {
        final String name;
        final int vkFormat;
        float scale;
        final float clear;
        final boolean pingpong;

        final Framebuffer[] framebuffers = new Framebuffer[2];
        final RenderPass[] renderPasses = new RenderPass[2];

        /**
         * [DELTA] (2026-10-30) EL RECURSO PRESTADO (el "externo"): el motor lo presta con
         * {@link #bindExternal} y el grafo NO lo crea (ni lo destruye). Se puede LEER (su imagen) y,
         * si trae framebuffer, se puede ESCRIBIR en el.
         *
         * <p>POR QUE LO HACE FALTA: el grafo es una CADENA de targets (pase -> target -> pase). La
         * niebla se aplica EN SITIO (sobre el framebuffer del mundo, antes de la mano): si
         * escribiera en un target del grafo, la mano (que se dibuja despues, en el framebuffer del
         * mundo) se quedaria FUERA de la cadena => al presentar, el mundo vendria sin niebla.</p>
         */
        final boolean external;
        VulkanImage externalImage;
        Framebuffer externalFramebuffer;
        RenderPass externalRenderPass;
        /**
         * [DELTA] (2026-10-30) El AJUSTE DEL VIEWPORT del recurso prestado (null = el del grafo).
         *
         * <p>El framebuffer escalado del motor (el "render scale") necesita su escala en el
         * viewport: el grafo hace `clearViewportScale()` (que es lo que quieren sus pases), asi que
         * el motor tiene que poder poner la suya.</p>
         */
        Runnable externalViewport;

        int index;
        int w = -1, h = -1;
        int firstWrite = -1, lastRead = -1;

        Resource(String name, int vkFormat, float scale, float clear, boolean pingpong, boolean external) {
            this.name = name;
            this.vkFormat = vkFormat;
            this.scale = scale;
            this.clear = clear;
            this.pingpong = pingpong;
            this.external = external;
        }

        int buffers() {
            return this.pingpong ? 2 : 1;
        }
    }

    public static final class Node {
        public final Class<? extends PipelineDefinition> pipeline;
        public final Phase phase;
        public final Class<? extends PassExecutor> executor;
        public final Map<Integer, String> inputs;
        public final String output;
        /** [DELTA] (2026-10-31) El pase DIBUJA MEZCLANDO (el blend es parte del estado del pipeline). */
        public final boolean blend;
        PassExecutor executorInstance;

        Node(Class<? extends PipelineDefinition> pipeline, Phase phase, Class<? extends PassExecutor> executor,
             Map<Integer, String> inputs, String output, boolean blend) {
            this.pipeline = pipeline;
            this.phase = phase;
            this.executor = executor;
            this.inputs = inputs;
            this.output = output;
            this.blend = blend;
        }

        public boolean isExecutor() {
            return this.executor != PassExecutor.class;
        }
    }

    public record ResourceInfo(String name, int vkFormat, float scale, float clear, boolean pingpong,
                                int width, int height, int firstWritePass, int lastReadPass, boolean allocated) {
    }

    private final String id;
    private final Map<String, Resource> targets = new LinkedHashMap<>();
    private final List<Node> passes;

    private FrameGraph(String id, Map<String, Resource> targets, List<Node> passes) {
        this.id = id;
        this.targets.putAll(targets);
        this.passes = passes;
    }

    private void compile() {
        for (int i = 0; i < this.passes.size(); i++) {
            Node pass = this.passes.get(i);
            Resource out = this.targets.get(pass.output);

            if (out != null && out.firstWrite < 0)
                out.firstWrite = i;

            for (String in : pass.inputs.values()) {
                String base = in.endsWith("_history") ? in.substring(0, in.length() - "_history".length()) : in;
                Resource r = this.targets.get(base);

                if (r != null)
                    r.lastRead = i;
            }
        }
        for (Resource r : this.targets.values()) {
            if (r.firstWrite < 0)
                Initializer.LOGGER.warn("Frame graph '{}': target '{}' is never written", this.id, r.name);
        }
    }

    public boolean pipelinesReady() {
        for (Node pass : this.passes)
            if (!pass.isExecutor() && PipelineRegistry.getOrNull(pass.pipeline) == null)
                return false;

        return true;
    }

    public void resize(VkCommandBuffer commandBuffer, MemoryStack stack, int mainWidth, int mainHeight) {
        if (mainWidth <= 0 || mainHeight <= 0) {
            return;
        }
        for (Resource target : this.targets.values()) {
            // [DELTA] (2026-10-30) Un recurso PRESTADO no lo crea el grafo (es del motor): no se
            // dimensiona ni se inicializa aqui.
            if (target.external) {
                continue;
            }
            int w = Math.max(1, (int) (mainWidth * target.scale));
            int h = Math.max(1, (int) (mainHeight * target.scale));

            if (target.framebuffers[0] != null && target.w == w && target.h == h)
                continue;

            dispose(target);
            for (int i = 0; i < target.buffers(); i++) {
                VulkanImage image = VulkanImage.builder(w, h)
                        .setFormat(target.vkFormat)
                        .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                        .setLinearFiltering(true)
                        .setClamp(true)
                        .createVulkanImage();

                target.framebuffers[i] = Framebuffer.builder(image, null).build();

                RenderPass.Builder builder = RenderPass.builder(target.framebuffers[i]);
                builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_STORE);

                target.renderPasses[i] = builder.build();
                image.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

                VkClearColorValue clearColor = VkClearColorValue.calloc(stack);
                clearColor.float32(0, target.clear);

                VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.calloc(1, stack);
                range.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);

                vkCmdClearColorImage(commandBuffer, image.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clearColor, range);
                image.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            target.index = 0;
            target.w = w;
            target.h = h;
        }
    }

    public void setTargetScale(String name, float scale) {
        Resource target = this.targets.get(name);
        if (target != null) {
            target.scale = scale;
        }
    }

    public boolean targetsReady() {
        for (Resource target : this.targets.values()) {
            // [DELTA] (2026-10-30) Un recurso prestado esta listo si el motor lo presto (con su
            // framebuffer, si se escribe en el).
            if (target.external) {
                continue;
            }
            if (target.framebuffers[0] == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * [DELTA] (2026-10-30) PRESTA un recurso al grafo: uno del motor (el framebuffer del mundo, la
     * copia de la profundidad...). El grafo no lo crea ni lo destruye; solo lo usa (y, si trae
     * framebuffer, escribe en el).
     *
     * <p>Se llama ANTES de {@link #resize}: el grafo no crea los recursos prestados.</p>
     *
     * @param name       el nombre del recurso (el del {@code @Output} del pase)
     * @param image      la imagen (para LEERla)
     * @param writable   el framebuffer donde se escribe (null = solo lectura)
     * @param renderPass el render pass de ese framebuffer (el que usa el motor)
     * @return true si el grafo conoce ese recurso
     */
    public boolean bindExternal(String name, VulkanImage image, Framebuffer writable, RenderPass renderPass) {
        return bindExternal(name, image, writable, renderPass, null);
    }

    /** [DELTA] (2026-10-30) Como {@link #bindExternal}, pero con el ajuste del viewport del motor. */
    public boolean bindExternal(String name, VulkanImage image, Framebuffer writable, RenderPass renderPass,
                                Runnable viewport) {
        Resource target = this.targets.get(name);
        if (target == null || !target.external || image == null) {
            return false;
        }
        target.externalImage = image;
        target.externalFramebuffer = writable;
        target.externalRenderPass = renderPass;
        target.externalViewport = viewport;
        return true;
    }

    public boolean execute(Phase phase, VkCommandBuffer commandBuffer, MemoryStack stack, ResourceResolver resolver, Runnable presentBegin) {
        List<Resource> swapped = new ArrayList<>();
        boolean presented = false;

        for (Node pass : this.passes) {
            if (pass.phase != phase) {
                continue;
            }

            if (pass.isExecutor()) {
                runExecutor(pass, commandBuffer, stack);
                continue;
            }

            GraphicsPipeline pipeline = PipelineRegistry.getOrNull(pass.pipeline);

            if (pipeline == null) {
                return false;
            }

            if (SWAPCHAIN.equals(pass.output)) {
                presentBegin.run();
                bindInputs(pass, resolver);
                blit(pass, pipeline);
                presented = true;
                continue;
            }

            Resource out = this.targets.get(pass.output);
            if (out == null) {
                return false;
            }
            // [DELTA] (2026-10-30) EL RECURSO PRESTADO: el motor presto su framebuffer y su render
            // pass => el pase dibuja AHI (en sitio). El motor es el dueno del layout de su imagen, asi
            // que el grafo NO lo transiciona (lo transiciona quien lo dibuja).
            boolean externo = out.external && out.externalFramebuffer != null && out.externalRenderPass != null;
            Framebuffer fb;
            RenderPass rp;
            if (externo) {
                fb = out.externalFramebuffer;
                rp = out.externalRenderPass;
            } else {
                if (out.framebuffers[0] == null) {
                    return false;
                }
                fb = out.framebuffers[out.index];
                rp = out.renderPasses[out.index];
                fb.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            }
            Renderer.clearViewportScale();
            fb.beginRenderPass(commandBuffer, rp, stack);
            // [DELTA] (2026-10-30) EL VIEWPORT DEL RECURSO PRESTADO, y en su ORDEN: DESPUES de abrir
            // el render pass (que lo pone a su tamano). El camino imperativo del motor hace lo mismo
            // (`beginRenderPass` y luego `setViewportScale`): si la escala se pone antes, el render
            // pass la pisa y el framebuffer ESCALADO sale con el viewport equivocado (los bordes de
            // la imagen cambiaban: MEDIDO 30-10, 869 pixeles con delta hasta 101 entre el camino por
            // el grafo y el imperativo). Los recursos DEL GRAFO no se tocan (su orden es el del
            // vendor).
            if (externo && out.externalViewport != null) {
                out.externalViewport.run();
            }
            bindInputs(pass, resolver);
            blit(pass, pipeline);
            Renderer.getInstance().endRenderPass(commandBuffer);
            if (!externo) {
                fb.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            if (out.pingpong)
                swapped.add(out);
        }

        for (Resource r : swapped)
            r.index ^= 1;
        return presented;
    }

    /**
     * [DELTA] (2026-10-31) EL BLIT DEL PASE (con o sin blend).
     *
     * <p>El blend NO es dynamic state en Vulkan core: es parte del pipeline. Por eso el pase lo
     * DECLARA ({@code @Pass(blend = true)}) y el grafo lo aplica alrededor del draw (igual que
     * hace con el viewport). Ver docs/plans/multipass.md, Ruta B.</p>
     */
    private static void blit(Node pass, GraphicsPipeline pipeline) {
        if (pass.blend) {
            DrawUtil.blitConBlend(pipeline);
        } else {
            DrawUtil.blit(pipeline);
        }
    }

    private void runExecutor(Node pass, VkCommandBuffer commandBuffer, MemoryStack stack) {
        if (pass.executorInstance == null) {
            try {
                pass.executorInstance = pass.executor.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot instantiate pass executor " + pass.executor.getName(), e);
            }
        }
        pass.executorInstance.execute(commandBuffer, stack);
    }

    private void bindInputs(Node pass, ResourceResolver resolver) {
        for (Map.Entry<Integer, String> in : pass.inputs.entrySet()) {
            VulkanImage img = resolveInput(in.getValue(), resolver);
            if (img != null) {
                VTextureSelector.bindTexture(in.getKey(), img);
            }
        }
    }

    private VulkanImage resolveInput(String name, ResourceResolver resolver) {
        boolean history = name.endsWith("_history");

        String base = history ? name.substring(0, name.length() - "_history".length()) : name;
        Resource target = this.targets.get(base);

        // [DELTA] (2026-10-30) Un recurso PRESTADO se resuelve a su imagen (la del motor).
        if (target != null && target.external && target.externalImage != null) {
            return target.externalImage;
        }

        if (target != null && target.framebuffers[0] != null) {
            int idx = history && target.pingpong ? target.index ^ 1 : target.index;
            return target.framebuffers[idx].getColorAttachment();
        }

        return resolver.resolve(name);
    }

    public void dispose() {
        for (Resource target : this.targets.values()) {
            dispose(target);
        }
    }

    private static void dispose(Resource target) {
        for (int i = 0; i < 2; i++) {
            if (target.renderPasses[i] != null) {
                target.renderPasses[i].cleanUp();
                target.renderPasses[i] = null;
            }
            if (target.framebuffers[i] != null) {
                target.framebuffers[i].cleanUp();
                target.framebuffers[i] = null;
            }
        }

        target.w = -1;
        target.h = -1;
    }

    public static Builder builder(String id) {
        return new Builder(id);
    }

    public Node getRoot() {
        return this.passes.getFirst();
    }

    public String getId() {
        return this.id;
    }

    /** All passes in execution order, just for the overlay */
    public List<Node> getPasses() {
        return List.copyOf(this.passes);
    }

    /** Snapshot of resources, for the overlay */
    public List<ResourceInfo> getResourceInfos() {
        List<ResourceInfo> infos = new ArrayList<>(this.targets.size());

        for (Resource r : this.targets.values()) {
            infos.add(new ResourceInfo(r.name, r.vkFormat, r.scale, r.clear, r.pingpong,
                    r.w, r.h, r.firstWrite, r.lastRead, r.framebuffers[0] != null));
        }

        return infos;
    }

    public static FrameGraph fromPasses(String id, Class<?>... passClasses) {
        Builder builder = new Builder(id);
        List<PassSpec> specs = new ArrayList<>();

        for (Class<?> passClass : passClasses) {
            Pass            pass    = passClass.getAnnotation(Pass.class);
            GeometryStage   stage   = passClass.getAnnotation(GeometryStage.class);
            // TODO: finish implementation of Geometry Stage
            if (pass == null && stage == null)
                throw new IllegalStateException(passClass.getName() + " has no @Pass or @GeometryStage annotation");

            boolean executorPass = pass.executor() != PassExecutor.class;

            Map<Integer, String> inputs = new LinkedHashMap<>();
            List<String> outputs = new ArrayList<>();

            int slot = 0;

            for (Field field : passClass.getDeclaredFields()) {
                Input in = field.getAnnotation(Input.class);
                if (in != null) {
                    // [DELTA] (2026-10-30) El slot puede ser EXPLICITO (`@Input(slot = 6)`): el slot
                    // de una textura es del PIPELINE (el nombre del sampler), no del orden de los
                    // campos del pase. Sin el, el grafo no puede expresar un pase que use el slot 6.
                    int s = in.slot() >= 0 ? in.slot() : slot;
                    inputs.put(s, in.value());
                    slot = Math.max(slot, s + 1);
                    continue;
                }

                Output out = field.getAnnotation(Output.class);

                if (out != null) {
                    outputs.add(out.value());
                    // [DELTA] (2026-10-30) `external`: el recurso es del motor (el grafo no lo crea).
                    if (!SWAPCHAIN.equals(out.value()) && !executorPass)
                        builder.target(out.value(), out.format().vk, out.scale(), out.clear(), out.pingpong(),
                                out.external());
                }
            }

            if (outputs.isEmpty())
                throw new IllegalStateException(passClass.getName() + " has no @Output field");

            specs.add(new PassSpec(pass.pipeline(), pass.phase(), pass.executor(), inputs, outputs,
                    blendDe(passClass, pass.blend())));
        }

        for (PassSpec spec : topoSort(id, specs)) {
            PassBuilder passBuilder = builder.pass(spec.pipeline()).phase(spec.phase()).executor(spec.executor());

            for (Map.Entry<Integer, String> input : spec.inputs().entrySet())
                passBuilder.in(input.getKey(), input.getValue());

            passBuilder.blend(spec.blend());
            passBuilder.out(spec.outputs().getFirst());
        }

        return builder.build();
    }

    private record PassSpec(
            Class<? extends PipelineDefinition> pipeline,
            Phase phase,
            Class<? extends PassExecutor> executor,
            Map<Integer, String> inputs,
            List<String> outputs,
            /** [DELTA] (2026-10-31) El pase dibuja MEZCLANDO (ver {@link Node#blend}). */
            boolean blend) {}

    /**
     * [DELTA] (2026-10-31) ¿MEZCLA este pase? (la convencion del `blendActivo()` estatico)
     *
     * <p>El blend es ESTADO DEL PIPELINE (no hay dynamic state para el en Vulkan core), asi que el
     * grafo tiene que aplicarlo en el draw. Pero la DECISION puede depender de un flag de
     * arranque (la niebla: `organellium.fog.blend`), asi que no puede ser un valor constante de la
     * anotacion.</p>
     *
     * <p>LA CONVENCION: si la clase del pase declara un metodo estatico publico
     * {@code boolean blendActivo()}, ESE manda (se pregunta al construir el grafo, que se
     * construye una vez). Si no, manda la anotacion ({@code @Pass(blend = ...)}).</p>
     */
    private static boolean blendDe(Class<?> passClass, boolean porAnotacion) {
        try {
            java.lang.reflect.Method m = passClass.getMethod("blendActivo");
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == boolean.class) {
                return (Boolean) m.invoke(null);
            }
        } catch (NoSuchMethodException ignored) {
            // el pase no tiene la convencion: manda la anotacion.
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot ask blendActivo() of " + passClass.getName(), e);
        }
        return porAnotacion;
    }

    private record GeometryPassSpec(
            Phase phase,
            Viewpoint vp,
            Bucket[] buckets,
            Map<Integer, String> inputs,
            List<String> outputs
    ) {

    }

    private static List<PassSpec> topoSort(String id, List<PassSpec> specs) {
        Map<String, PassSpec> producer = new HashMap<>();

        for (PassSpec spec : specs) {
            for (String out : spec.outputs()) {
                producer.put(out, spec);
            }
        }

        Map<PassSpec, Set<PassSpec>> dependencies = new LinkedHashMap<>();
        Map<PassSpec, Integer> indegree = new LinkedHashMap<>();

        for (PassSpec spec : specs) {
            dependencies.put(spec, new LinkedHashSet<>());
            indegree.put(spec, 0);
        }

        for (PassSpec spec : specs) {
            for (String input : spec.inputs().values()) {
                if (input.endsWith("_history"))
                    continue;

                PassSpec upstream = producer.get(input);
                if (upstream != null && upstream != spec && dependencies.get(spec).add(upstream))
                    indegree.merge(spec, 1, Integer::sum);
            }
        }

        Deque<PassSpec> ready = new ArrayDeque<>();

        for (PassSpec spec : specs) {
            if (indegree.get(spec) == 0) {
                ready.add(spec);
            }
        }

        List<PassSpec> ordered = new ArrayList<>();

        while (!ready.isEmpty()) {
            PassSpec spec = ready.poll();
            ordered.add(spec);
            for (PassSpec other : specs) {
                if (dependencies.get(other).remove(spec) && indegree.merge(other, -1, Integer::sum) == 0) {
                    ready.add(other);
                }
            }
        }

        if (ordered.size() != specs.size())
            throw new IllegalStateException("Frame graph '" + id + "' has a cyclic pass dependency");

        return ordered;
    }

    public static final class Builder {
        private final String id;
        private final Map<String, Resource> targets = new LinkedHashMap<>();
        private final List<Node> passes = new ArrayList<>();

        private Builder(String id) {
            this.id = id;
        }

        public Builder target(String name, int vkFormat, float scale, float clear, boolean pingpong) {
            return target(name, vkFormat, scale, clear, pingpong, false);
        }

        /** [DELTA] (2026-10-30) Un target PRESTADO por el motor (el grafo no lo crea). */
        public Builder target(String name, int vkFormat, float scale, float clear, boolean pingpong,
                              boolean external) {
            this.targets.put(name, new Resource(name, vkFormat, scale, clear, pingpong, external));
            return this;
        }

        public PassBuilder pass(Class<? extends PipelineDefinition> pipeline) {
            return new PassBuilder(this, pipeline);
        }

        public FrameGraph build() {
            FrameGraph graph = new FrameGraph(this.id, this.targets, this.passes);
            graph.compile();
            return graph;
        }
    }

    public static final class PassBuilder {
        private final Builder parent;
        private final Class<? extends PipelineDefinition> pipeline;
        private Phase phase = Phase.POST_PROCESS;
        private Class<? extends PassExecutor> executor = PassExecutor.class;
        private final Map<Integer, String> inputs = new LinkedHashMap<>();
        /** [DELTA] (2026-10-31) El pase dibuja MEZCLANDO. */
        private boolean blend;

        private PassBuilder(Builder parent, Class<? extends PipelineDefinition> pipeline) {
            this.parent = parent;
            this.pipeline = pipeline;
        }

        public PassBuilder phase(Phase phase) {
            this.phase = phase;
            return this;
        }

        public PassBuilder executor(Class<? extends PassExecutor> executor) {
            this.executor = executor;
            return this;
        }

        /** [DELTA] (2026-10-31) El pase dibuja MEZCLANDO (el blend es estado del pipeline). */
        public PassBuilder blend(boolean blend) {
            this.blend = blend;
            return this;
        }

        public PassBuilder in(int binding, String resource) {
            this.inputs.put(binding, resource);
            return this;
        }

        public Builder out(String output) {
            this.parent.passes.add(new Node(this.pipeline, this.phase, this.executor, this.inputs, output, this.blend));
            return this.parent;
        }
    }
}
