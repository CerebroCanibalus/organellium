// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.util;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.vulkanmod.interfaces.ShaderMixed;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.lwjgl.opengl.GL11;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandBuffer;

public class DrawUtil {

    public static void blitToScreen() {
        fastBlit();
    }

    public static void fastBlit() {
        blit(Renderer.getInstance().getPipelineManager().getPipeline(PipelineManager.PIPELINE_FAST_BLIT));
    }

    public static void blitRenderScaleToScreen() {
        blit(Renderer.getInstance().getPipelineManager().getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    public static void blitVsrToScreen() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_VSR_UPSCALE);
        blit(pipeline != null ? pipeline : manager.getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    // [DELTA] DepthEdgeAA: present guiado por profundidad (flag
    // organellium.render.depthEdgeAA). El pipeline se construye LAZY para que con el
    // flag OFF (default) no se compile SPIR-V ni exista la variante en el camino.
    // Si la compilacion del shader falla: log one-shot + fallback al blit normal
    // (kill-switch suave, sin romper el frame).
    public static void blitDepthEdgeToScreen() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_DEPTH_EDGE_PRESENT);

        if (pipeline == null && !depthEdgeBuildFailed) {
            try {
                net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.register(
                        net.vulkanmod.rendergraph.radiance.pipeline.DepthEdgePresentPipeline.class);
                pipeline = net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.get(
                        net.vulkanmod.rendergraph.radiance.pipeline.DepthEdgePresentPipeline.class);
                manager.registerPipeline(PipelineManager.PIPELINE_DEPTH_EDGE_PRESENT, pipeline);
            } catch (Throwable t) {
                depthEdgeBuildFailed = true;
                net.vulkanmod.render.aa.DepthEdgeAA.logPipelineFailure(t);
                pipeline = null;
            }
        }

        if (pipeline != null) {
            blit(pipeline);
            return;
        }

        blit(manager.getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    private static boolean depthEdgeBuildFailed;

    // [DELTA v13] MSAA + seleccion: resolve que lee las N muestras del color multi-sampled
    // y SELECCIONA una por pixel. Lazy como el de depth_edge (con los modos MSAA off no se
    // compila SPIR-V ni existe la variante).
    public static void blitMsaaSelectToScreen() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_MSAA_SELECT);

        if (pipeline == null && !msaaSelectBuildFailed) {
            try {
                net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.register(
                        net.vulkanmod.rendergraph.radiance.pipeline.MsaaSelectPipeline.class);
                pipeline = net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.get(
                        net.vulkanmod.rendergraph.radiance.pipeline.MsaaSelectPipeline.class);
                manager.registerPipeline(PipelineManager.PIPELINE_MSAA_SELECT, pipeline);
            } catch (Throwable t) {
                msaaSelectBuildFailed = true;
                net.vulkanmod.render.aa.DepthEdgeAA.logPipelineFailure(t);
                pipeline = null;
            }
        }

        if (pipeline != null) {
            blit(pipeline);
            return;
        }

        blit(manager.getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    private static boolean msaaSelectBuildFailed;

    // [DELTA 2026-10-14] FXAA (tier BAJO): post-proceso espacial sobre el color del mundo
    // (port de HQAA = FXAA 3.11 + luma por canal dominante + spans diagonales). Lazy como los
    // otros: sin el tier activo no se compila SPIR-V ni existe la variante.
    public static void blitFxaaToScreen() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_FXAA);

        if (pipeline == null && !fxaaBuildFailed) {
            try {
                net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.register(
                        net.vulkanmod.rendergraph.radiance.pipeline.FxaaPipeline.class);
                pipeline = net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.get(
                        net.vulkanmod.rendergraph.radiance.pipeline.FxaaPipeline.class);
                manager.registerPipeline(PipelineManager.PIPELINE_FXAA, pipeline);
            } catch (Throwable t) {
                fxaaBuildFailed = true;
                net.vulkanmod.render.aa.DepthEdgeAA.logPipelineFailure(t);
                pipeline = null;
            }
        }

        if (pipeline != null) {
            blit(pipeline);
            return;
        }

        blit(manager.getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    private static boolean fxaaBuildFailed;

    // [DELTA 2026-10-14] HQAA pase 4: mezcla de vecindario de SMAA (cierra la cadena). Lee el
    // slot 0 (salida del FXAA) + el slot 1 (los pesos del pase 2). Lazy como los otros.
    public static void blitSmaaBlendToScreen() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_SMAA_BLEND);

        if (pipeline == null && !smaaBlendBuildFailed) {
            try {
                net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.register(
                        net.vulkanmod.rendergraph.radiance.pipeline.SmaaBlendPipeline.class);
                pipeline = net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.get(
                        net.vulkanmod.rendergraph.radiance.pipeline.SmaaBlendPipeline.class);
                manager.registerPipeline(PipelineManager.PIPELINE_SMAA_BLEND, pipeline);
            } catch (Throwable t) {
                smaaBlendBuildFailed = true;
                net.vulkanmod.render.aa.DepthEdgeAA.logPipelineFailure(t);
                pipeline = null;
            }
        }

        if (pipeline != null) {
            blit(pipeline);
            return;
        }

        blit(manager.getPipeline(PipelineManager.PIPELINE_RENDER_SCALE_BLIT));
    }

    private static boolean smaaBlendBuildFailed;

    // [DELTA] (2026-10-30) LA NIEBLA: el pase de pantalla completa que aplica la niebla a TODA la
    // imagen del mundo (docs/plans/niebla-gpu.md). Lazy como los demas: con el flag
    // organellium.fog.pas apagado no se compila SPIR-V ni existe la variante en el camino. Si la
    // compilacion del shader falla: log one-shot y el frame sigue SIN niebla (kill-switch suave).
    /**
     * [DELTA] (2026-10-30) Registra el pipeline de la niebla (si no esta) y devuelve si se pudo.
     *
     * <p>POR QUE ESTA SEPARADO: el grafo necesita el pipeline ANTES de {@code pipelinesReady()}
     * (el vendor lo registraba perezosamente al DIBUJAR, y el grafo no dibuja: comprueba).</p>
     */
    public static boolean ensureNieblaPipeline() {
        PipelineManager manager = Renderer.getInstance().getPipelineManager();
        GraphicsPipeline pipeline = manager.getPipeline(PipelineManager.PIPELINE_NIEBLA);

        if (pipeline == null && !nieblaBuildFailed) {
            try {
                net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.register(
                        team.visceral.organellium.render.fog.NieblaPipeline.class);
                pipeline = net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry.get(
                        team.visceral.organellium.render.fog.NieblaPipeline.class);
                manager.registerPipeline(PipelineManager.PIPELINE_NIEBLA, pipeline);
            } catch (Throwable t) {
                nieblaBuildFailed = true;
                net.vulkanmod.Initializer.LOGGER.error(
                        "[niebla] no se pudo construir el pipeline de la niebla ({}); el frame sigue sin ella",
                        t.toString());
                pipeline = null;
            }
        }
        return pipeline != null;
    }

    public static void blitNiebla() {
        ensureNieblaPipeline();
        GraphicsPipeline pipeline = Renderer.getInstance().getPipelineManager().getPipeline(PipelineManager.PIPELINE_NIEBLA);

        if (pipeline != null) {
            if (!nieblaDibujado) {
                nieblaDibujado = true;
                net.vulkanmod.Initializer.LOGGER.info(
                        "[niebla] pipeline OK y el triangulo se dibuja (nombre={})",
                        PipelineManager.PIPELINE_NIEBLA);
            }
            blit(pipeline);
        } else if (!nieblaAvisado) {
            nieblaAvisado = true;
            net.vulkanmod.Initializer.LOGGER.error(
                    "[niebla] el pipeline de la niebla es NULL: el pase NO dibuja nada");
        }
    }

    /**
     * [DELTA] (2026-10-31) EL PASE DE LA NIEBLA CON MEZCLA (docs/plans/multipass.md, Ruta B).
     *
     * <p>El shader escribe la FUENTE del blend (el aire y la densidad) y el hardware la mezcla con
     * el attachment del mundo => el pase no necesita la copia del color.</p>
     */
    public static void blitNieblaConBlend() {
        ensureNieblaPipeline();
        GraphicsPipeline pipeline = Renderer.getInstance().getPipelineManager().getPipeline(PipelineManager.PIPELINE_NIEBLA);

        if (pipeline != null) {
            blitConBlend(pipeline);
        } else if (!nieblaAvisado) {
            nieblaAvisado = true;
            net.vulkanmod.Initializer.LOGGER.error(
                    "[niebla] el pipeline de la niebla es NULL: el pase NO dibuja nada");
        }
    }

    private static boolean nieblaBuildFailed;
    private static boolean nieblaDibujado;
    private static boolean nieblaAvisado;

    public static void blit(GraphicsPipeline blitPipeline) {
        blit(blitPipeline, false);
    }

    /**
     * [DELTA] (2026-10-31) EL BLIT CON MEZCLA (docs/plans/multipass.md, Ruta B).
     *
     * <p>El pase que mezcla NO escribe el color entero: escribe la FUENTE del blend y deja que el
     * hardware la mezcle con el attachment que ya esta ahi. Asi la niebla se aplica EN SITIO sobre
     * el framebuffer del mundo sin copiarlo antes (~8,3 MB/frame a 1080p).</p>
     *
     * <p>EL ALPHA: los factores de alpha son ZERO/ONE => el alpha del DESTINO no se toca (el canal
     * alpha del mundo lo usa el historial del TAA; el camino viejo lo escribia intacto).</p>
     */
    public static void blitConBlend(GraphicsPipeline blitPipeline) {
        blit(blitPipeline, true);
    }

    private static void blit(GraphicsPipeline blitPipeline, boolean conBlend) {
        RenderSystem.disableCull();
        VRenderSystem.setPrimitiveTopologyGL(GL11.GL_TRIANGLES);

        // present quad must not touch depth, else the GUI drawn after in the same pass fails LEQUAL;
        // set before bind so the pipeline variant matches
        boolean savedDepthTest = VRenderSystem.depthTest;
        boolean savedDepthMask = VRenderSystem.depthMask;
        VRenderSystem.depthTest = false;
        VRenderSystem.depthMask = false;

        // force blend off / all channels: translucent geometry may have left blending on, which would
        // mangle the alpha channel the fog shader uses for the TAA shadow history
        boolean savedBlend = net.vulkanmod.vulkan.shader.PipelineState.blendInfo.enabled;
        var savedBlendInfo = net.vulkanmod.vulkan.shader.PipelineState.blendInfo;
        int savedColorMask = VRenderSystem.colorMask;
        if (conBlend) {
            // [DELTA] (2026-10-31) EL BLEND DE LA NIEBLA: src=SRC_ALPHA, dst=ONE_MINUS_SRC_ALPHA
            // (rgb) y ZERO/ONE (alpha: el del destino no se toca).
            net.vulkanmod.vulkan.shader.PipelineState.blendInfo = new net.vulkanmod.vulkan.shader.PipelineState.BlendInfo(
                    true,
                    org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_SRC_ALPHA,
                    org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                    org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_ZERO,
                    org.lwjgl.vulkan.VK10.VK_BLEND_FACTOR_ONE,
                    org.lwjgl.vulkan.VK10.VK_BLEND_OP_ADD);
        } else {
            net.vulkanmod.vulkan.shader.PipelineState.blendInfo.enabled = false;
        }
        VRenderSystem.colorMask = net.vulkanmod.vulkan.shader.PipelineState.ColorMask.getColorMask(true, true, true, true);

        Renderer renderer = Renderer.getInstance();
        // [DELTA] S4-decies-quinquies (2026-11-21) **EL `false` SE MIRA (y se dice).**
        // `bindGraphicsPipeline` devuelve false SIN LOG cuando la variante del pipeline no se puede
        // construir (`getHandle` da 0), y entonces el `vkCmdDraw` sale con el pipeline ANTERIOR: un
        // pase de pantalla completa que dibuja la imagen equivocada y deja un log limpio. Costo seis
        // corridas encontrarlo (la cadena del bloom pintaba el color de la niebla y el atlas parecia
        // vacio). Se LOGUEA y se sigue dibujando como antes: abortar aqui cambiaria el comportamiento
        // de pases ajenos a este diagnostico. (x_x)
        if (!renderer.bindGraphicsPipeline(blitPipeline)) {
            net.vulkanmod.Initializer.LOGGER.error(
                    "[blit] bindGraphicsPipeline devolvio false (variante no construida):"
                            + " este draw sale con el pipeline ANTERIOR");
        }
        renderer.uploadAndBindUBOs(blitPipeline);

        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();
        VK11.vkCmdDraw(commandBuffer, 3, 1, 0, 0);

        VRenderSystem.depthTest = savedDepthTest;
        VRenderSystem.depthMask = savedDepthMask;
        net.vulkanmod.vulkan.shader.PipelineState.blendInfo = savedBlendInfo;
        net.vulkanmod.vulkan.shader.PipelineState.blendInfo.enabled = savedBlend;
        VRenderSystem.colorMask = savedColorMask;
        RenderSystem.enableCull();
    }

    public static void defualtBlit() {
        Matrix4f matrix4f = new Matrix4f().setOrtho(0.0F, 1.0F, 1.0F, 0.0F, 0.0F, 1.0F);
        RenderSystem.setProjectionMatrix(matrix4f, VertexSorting.ORTHOGRAPHIC_Z);
        Matrix4fStack posestack = RenderSystem.getModelViewStack();

        posestack.pushMatrix();
        posestack.identity();

        RenderSystem.applyModelViewMatrix();

        posestack.popMatrix();

        ShaderInstance shaderInstance = Minecraft.getInstance().gameRenderer.blitShader;

        Tesselator tesselator = RenderSystem.renderThreadTesselator();
        BufferBuilder bufferBuilder = tesselator.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);

        bufferBuilder.addVertex(-1.0f, -1.0f, 0.0f).setUv(0.0F, 1.0F);
        bufferBuilder.addVertex(1.0f, -1.0f, 0.0f).setUv(1.0F, 1.0F);
        bufferBuilder.addVertex(1.0f, 1.0f, 0.0f).setUv(1.0F, 0.0F);
        bufferBuilder.addVertex(-1.0f, 1.0f, 0.0f).setUv(0.0F, 0.0F);

        var meshData = bufferBuilder.buildOrThrow();

        MeshData.DrawState parameters = meshData.drawState();

        Renderer renderer = Renderer.getInstance();

        GraphicsPipeline pipeline = ((ShaderMixed)(shaderInstance)).getPipeline();
        if (pipeline == null)
            return;

        renderer.bindGraphicsPipeline(pipeline);
        renderer.uploadAndBindUBOs(pipeline);
        Renderer.getDrawer().draw(meshData.vertexBuffer(), parameters.mode(), parameters.format(), parameters.vertexCount());
    }
}
