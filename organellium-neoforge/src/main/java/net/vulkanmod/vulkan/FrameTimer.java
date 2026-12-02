package net.vulkanmod.vulkan;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * In-engine GPU/CPU frame timer for perf diagnostics. GPU time is measured with two Vulkan
 * timestamp queries per frame-in-flight (start/end of the command buffer). Enabled only when
 * {@link MoltenVKConfig#perfDiagEnabled()} is true.
 */
public final class FrameTimer {

    private static FrameTimer INSTANCE;

    public static FrameTimer instance() { return INSTANCE; }

    /** Create the timer (no-op unless perf diagnostics are enabled). Call once, after the device exists. */
    public static double gpuMs() {
        return INSTANCE != null ? INSTANCE.smoothGpuMs : -1.0;
    }

    public static double frameMs() {
        return INSTANCE != null ? INSTANCE.smoothWallMs : -1.0;
    }

    public static void init(int framesNum) {
        if (INSTANCE != null) return;
        try {
            INSTANCE = new FrameTimer(framesNum);
            INSTANCE.logging = MoltenVKConfig.perfDiagEnabled();
            Initializer.LOGGER.info("FrameTimer: GPU timing enabled ({} frames, timestampPeriod={} ns, logging={})",
                    framesNum, INSTANCE.timestampPeriod, INSTANCE.logging);
        } catch (Throwable t) {
            Initializer.LOGGER.warn("FrameTimer: disabled ({})", t.toString());
            INSTANCE = null;
        }
    }

    public static void destroy() {
        if (INSTANCE != null) {
            INSTANCE.cleanup();
            INSTANCE = null;
        }
    }

    private static final long REPORT_INTERVAL_NS = 2_000_000_000L;

    /**
     * [DELTA] LUMINA PERF (2026-12-01) **EL REPARTO DE LA TARJETA, CON LAS MARCAS SIEMPRE ESCRITAS.**
     *
     * <p>MEDIDO con el reloj de este motor: el campo cuesta 4,4 ms de TARJETA y CERO de procesador
     * (2,31 -&gt; 6,70 ms; la CPU baja de 3,31 a 2,77). Todo lo medido con `[campo]` era el 15 % del
     * coste. La primera version de estas marcas YA funcionaba (`luz=6,79 terreno=0,01 resto=2,46`)
     * y las dos siguientes se rompieron al hacerse condicionales: si un pase duerme no escribe su
     * marca, y una lectura que espera N marcas se cae entera. **La regla de esta version: TODAS las
     * marcas se escriben en TODOS los frames**, aunque el pase no corra (dos marcas seguidas dan un
     * tramo de ~0, que es la verdad: no hubo trabajo).</p>
     *
     * <pre>
     *   0  inicio de frame
     *   2  entrada al tick del campo (antes de hornear)
     *   3  horneado encolado
     *   4  far tier cerrado (gather + rebote)                      &lt;- 02-12
     *   5  subidas encoladas (mascara, fuentes dinamicas, sombras)   &lt;- 02-12
     *   6  pase de sombra de entidades cerrado                      &lt;- 02-12
     *   7  splat encolado (o dormido)
     *   8  difuminado encolado (o dormido)
     *   9  fin del tick del campo
     *   1  fin de frame   (va el ULTIMO en el indice, pero se escribe antes)
     * </pre>
     *
     * <p>Los tramos que se publican: horneado 3-2, lejos 4-3, subidas 5-4, sombra 6-5, splat 7-6,
     * blur 8-7, resto 9-8.</p>
     *
     * <p><b>POR QUE SE PARTIO `fuentes` (02-12):</b>`fuentes` valia 1,97-2,32 ms y era el tramo MAS
     * GORDO del campo, pero por dentro mezclaba cuatro cosas que se arreglan distinto: el far tier, las
     * subidas de CPU, el pase de sombra de las entidades y el tramite de imagenes. Con una sola cifra no
     * se puede elegir que optimizar; la pieza se partio en tres y `lejos`/`subidas`/`sombra` dicen
     * quien paga. (x_x)</p>
     */
    public static final int MARCAS = 12;
    public static final int M_ENTRADA = 2;
    public static final int M_HORNEADO = 3;
    public static final int M_LEJOS = 4;
    public static final int M_SUBIDAS = 5;
    public static final int M_SOMBRA = 6;
    public static final int M_SPLAT = 7;
    public static final int M_BLUR = 8;
    public static final int M_FIN_CAMPO = 9;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>CUANTOS TRAMOS SE PUBLICAN.</b>
     *
     * <p>Existe porque el 02-12 se anadieron dos tramos y el acumulador se quedo en cinco: el primer
     * frame en juego murio con `ArrayIndexOutOfBoundsException: Index 5 out of bounds for length 5` en
     * {@code tramo(5)}. Un numero que tiene que decir lo mismo en tres arrays y en el bucle de
     * {@code maybeReport} no puede estar escrito tres veces: ahora todos lo derivan de aqui, y la
     * puerta {@code TramosDelCampoTest} comprueba que la lista de marcas y este numero cuadran. (x_x)</p>
     */
    public static final int TRAMOS = 7;

    private final int framesNum;
    private final long queryPool;
    private final float timestampPeriod;      // ns per timestamp tick
    private final boolean[] written;          // timestamps recorded into this slot last cycle?

    private long frameStartNanos = 0;
    private long lastFrameStartNanos = 0;

    // render-thread CPU time during the span (busy vs blocked, vs wall time)
    private static final java.lang.management.ThreadMXBean THREAD_MX = java.lang.management.ManagementFactory.getThreadMXBean();
    private long threadCpuStartNanos = -1;
    private double accCpuBusyMs;

    // accumulators for the periodic report
    private double accWallMs, accCpuMs, accGpuMs;
    private double accUploadMs, accTerrainMs, accSetupMs;
    // [DELTA] LUMINA PERF (2026-12-01): los tramos de GPU del campo, acumulados por ventana.
    // [DELTA] LUMINA PERF (2026-12-02): el tamano sale de `TRAMOS` (anadir un tramo y olvidar un array
    // fue un crash en el primer frame: `Index 5 out of bounds for length 5`). (x_x)
    private final double[] accTramo = new double[TRAMOS];
    private final int[] accTramoN = new int[TRAMOS];
    private int samples;
    private long lastReportNanos = 0;
    private boolean anyGpuSample = false;
    private boolean logging = false;
    private double smoothGpuMs = -1.0;
    private double smoothWallMs = -1.0;
    private long lastGcMillis = -1; // cumulative JVM GC time, delta'd per window

    private FrameTimer(int framesNum) {
        this.framesNum = framesNum;
        this.written = new boolean[framesNum];
        this.timestampPeriod = DeviceManager.deviceProperties.limits().timestampPeriod();

        try (MemoryStack stack = stackPush()) {
            VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                    .queryType(VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(framesNum * MARCAS);
            java.nio.LongBuffer pPool = stack.mallocLong(1);
            Vulkan.checkResult(vkCreateQueryPool(DeviceManager.vkDevice, info, null, pPool),
                    "Failed to create timestamp query pool");
            this.queryPool = pPool.get(0);
        }
    }

    /** Called at frame start (after the fence signalled). Reads back this slot's previous GPU time. */
    public void onBeginFrame(int frame) {
        long now = System.nanoTime();

        double wallMs = lastFrameStartNanos == 0 ? 0 : (now - lastFrameStartNanos) / 1.0e6;
        lastFrameStartNanos = now;
        frameStartNanos = now;

        threadCpuStartNanos = THREAD_MX.isCurrentThreadCpuTimeSupported() ? THREAD_MX.getCurrentThreadCpuTime() : -1;

        double gpuMs = -1;
        if (written[frame]) {
            gpuMs = readGpuMs(frame);
            // [DELTA] LUMINA PERF (2026-12-01): los tramos del campo del MISMO frame (marcas 2..6). (o_-)
            if (ultimosTramos != null) {
                for (int i = 0; i < ultimosTramos.length; i++) {
                    if (ultimosTramos[i] >= 0) {
                        accTramo[i] += ultimosTramos[i];
                        accTramoN[i]++;
                    }
                }
            }
            // consume it so a skipped frame isn't re-read stale next cycle
            written[frame] = false;
        }

        if (wallMs > 0) {
            accWallMs += wallMs;
            smoothWallMs = smoothWallMs < 0 ? wallMs : smoothWallMs * 0.9 + wallMs * 0.1;
            if (gpuMs >= 0) {
                accGpuMs += gpuMs;
                anyGpuSample = true;
                smoothGpuMs = smoothGpuMs < 0 ? gpuMs : smoothGpuMs * 0.9 + gpuMs * 0.1;
            }
            // cpuMs is added at endFrame, paired with this wall sample
            pendingWall = true;
        }

        maybeReport(now);
    }

    private boolean pendingWall = false;

    /** Record the CPU render span for the frame that is ending, completing the current sample. */
    public void onEndFrameCpu() {
        if (!pendingWall) return;
        double cpuMs = (System.nanoTime() - frameStartNanos) / 1.0e6;
        accCpuMs += cpuMs;
        if (threadCpuStartNanos >= 0) {
            accCpuBusyMs += (THREAD_MX.getCurrentThreadCpuTime() - threadCpuStartNanos) / 1.0e6;
        }
        samples++;
        pendingWall = false;
    }

    /** Chunk upload phase time (runs in preInitFrame). */
    public void addUploadNanos(long nanos) { accUploadMs += nanos / 1.0e6; }

    /** Terrain draw-recording phase time. */
    public void addTerrainNanos(long nanos) { accTerrainMs += nanos / 1.0e6; }

    /** Visibility/culling build time (WorldRenderer.setupRenderer). */
    public void addSetupNanos(long nanos) { accSetupMs += nanos / 1.0e6; }

    /** Reset this slot's queries and write the frame-start timestamp. Must NOT be inside a render pass. */
    public void cmdBeginTimestamp(org.lwjgl.vulkan.VkCommandBuffer cmd, int frame) {
        int base = frame * MARCAS;
        vkCmdResetQueryPool(cmd, queryPool, base, MARCAS);
        vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, base);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-01): una marca intermedia. Se llama SIEMPRE, corra o no el pase
     * que delimita (ver {@link #MARCAS}): una marca que falta tumba la lectura de las ocho. (o_-)
     */
    public void cmdMarca(org.lwjgl.vulkan.VkCommandBuffer cmd, int frame, int marca) {
        if (marca < 2 || marca >= MARCAS) {
            return;
        }
        vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, frame * MARCAS + marca);
    }

    /** Write the frame-end timestamp. Safe to call inside a render pass. */
    public void cmdEndTimestamp(org.lwjgl.vulkan.VkCommandBuffer cmd, int frame) {
        vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, frame * MARCAS + 1);
        written[frame] = true;
    }

    /** Los tramos de GPU del ultimo frame cerrado, en ms: horneado, splat, blur, resto del campo. (o_-) */
    public static double[] tramosCampo() {
        return INSTANCE != null ? INSTANCE.ultimosTramos : null;
    }

    private double[] ultimosTramos;

    private double readGpuMs(int frame) {
        // [DELTA] LUMINA PERF (2026-12-01) **UNA QUERY CADA VEZ, Y EL FRAME ENTERO O NADA.**
        //
        // Dos intentos fallidos antes de este, y los dos por lo mismo: pedir las ocho marcas en UNA
        // llamada exige que las ocho esten escritas. Dos de ellas viven dentro de condicionales (el
        // horneado solo corre si hay cola; el reparto de bricks solo si el campo no duerme), asi que
        // en regimen normal FALTAN y la lectura de todas falla => `n/a` en todo.
        //
        // Y aunque se lean sueltas, promediar cada tramo por su lado MIENTE: los denominadores son
        // distintos (unos frames tienen splat y otros no) y salen sumas que no cierran (un pase de
        // 9 ms dentro de un frame de 6,5). Por eso: se leen las ocho, y si falta CUALQUIERA se
        // descarta el frame COMPLETO. Todos los tramos de una ventana salen de los mismos frames. (x_x)
        long[] t = new long[MARCAS];
        boolean[] hay = new boolean[MARCAS];
        boolean alguna = false;
        try (MemoryStack stack = stackPush()) {
            LongBuffer one = stack.mallocLong(1);
            for (int i = 0; i < MARCAS; i++) {
                int r = vkGetQueryPoolResults(DeviceManager.vkDevice, queryPool, frame * MARCAS + i, 1,
                        one, 8L, VK_QUERY_RESULT_64_BIT);
                if (r == VK_SUCCESS) {
                    t[i] = one.get(0);
                    hay[i] = true;
                    alguna = true;
                }
            }
        }
        if (!alguna) {
            return -1;
        }
        // [DELTA] LUMINA PERF (2026-12-01): el frame solo cuenta si estan TODAS las marcas que se usan
        // (0..M_FIN_CAMPO). El indice 7 del pool queda libre y NO se comprueba. (x_x)
        boolean completo = true;
        for (int i = 0; i <= M_FIN_CAMPO; i++) {
            if (!hay[i]) {
                completo = false;
                break;
            }
        }
        if (!completo) {
            ultimosTramos = null;
            long d0 = t[1] - t[0];
            return (hay[0] && hay[1] && d0 > 0) ? (d0 * (double) timestampPeriod) / 1.0e6 : -1;
        }
        double[] tramos = new double[TRAMOS];
        int[] desde = {M_HORNEADO, M_LEJOS, M_SUBIDAS, M_SOMBRA, M_SPLAT, M_BLUR, M_FIN_CAMPO};
        for (int i = 0; i < TRAMOS; i++) {
            long d = t[desde[i]] - t[desde[i] - 1];
            tramos[i] = d < 0 ? -1 : (d * (double) timestampPeriod) / 1.0e6;
        }
        ultimosTramos = tramos;
        long ticks = t[1] - t[0];
        return ticks > 0 ? (ticks * (double) timestampPeriod) / 1.0e6 : -1;
    }

    private void maybeReport(long now) {
        if (lastReportNanos == 0) { lastReportNanos = now; return; }
        if (now - lastReportNanos < REPORT_INTERVAL_NS || samples < 1) return;

        if (!this.logging) {
            net.vulkanmod.vulkan.shader.GraphicsPipeline.consumeBuilds();
            net.vulkanmod.vulkan.shader.GraphicsPipeline.consumeBuildMs();
            net.vulkanmod.vulkan.framebuffer.RenderPass.consumeCreations();
            net.vulkanmod.vulkan.pass.DefaultMainPass.consumeTargetSwitches();
            net.vulkanmod.render.vsr.Vsr.consumePasses();

            accWallMs = accCpuMs = accGpuMs = accCpuBusyMs = 0;
            accUploadMs = accTerrainMs = accSetupMs = 0;
            java.util.Arrays.fill(accTramo, 0);
            java.util.Arrays.fill(accTramoN, 0);
            samples = 0;
            anyGpuSample = false;
            lastReportNanos = now;
            return;
        }

        double wall = accWallMs / samples;
        double cpu = accCpuMs / samples;
        double gpu = anyGpuSample ? accGpuMs / samples : -1;
        double fps = wall > 0 ? 1000.0 / wall : 0;

        double cpuBusy = accCpuBusyMs / samples;

        // compare busy CPU work and GPU time, not the wall span; mostly-idle thread => pipeline/GPU wait
        double idle = Math.max(0, wall - cpuBusy);
        String bound;
        if (gpu >= 0 && gpu >= cpuBusy && gpu >= 0.60 * wall)
            bound = "GPU / command overhead (does NOT scale with resolution)";
        else if (cpuBusy >= 0.70 * wall)
            bound = "CPU compute (render thread)";
        else
            bound = String.format("pipeline/GPU wait (thread idle %.1f of %.1fms)", idle, wall);
        Initializer.LOGGER.info(String.format(
                "Perf: FPS=%.0f  frame=%.2fms  CPU-render(wall)=%.2fms  CPU-busy=%.2fms  GPU=%s  -> bound=%s",
                fps, wall, cpu, cpuBusy, gpu >= 0 ? String.format("%.2fms", gpu) : "n/a", bound));

        // render-thread breakdown: terrain vs the rest of the span, plus chunk upload
        double upload = accUploadMs / samples;
        double terrain = accTerrainMs / samples;
        double setup = accSetupMs / samples;
        double renderOther = Math.max(0, cpu - terrain - setup);

        // GC time over this window
        long gcNow = totalGcMillis();
        double gcMsPerFrame = (lastGcMillis < 0) ? 0 : (double) (gcNow - lastGcMillis) / samples;
        lastGcMillis = gcNow;

        Initializer.LOGGER.info(String.format(
                "  breakdown: upload=%.2fms  setup/cull=%.2fms  terrain=%.2fms  entities/BE/GUI=%.2fms  |  GC=%.2fms/frame",
                upload, setup, terrain, renderOther, gcMsPerFrame));

        // [DELTA] LUMINA PERF (2026-12-01) **EL REPARTO DE LA TARJETA DENTRO DEL CAMPO.** Es la linea
        // que dice DONDE se van los 4,4 ms; sin ella todo lo demas es una hipotesis. (o_-)
        // [DELTA] LUMINA PERF (2026-12-02): `fuentes` se partio en `lejos` / `subidas` / `sombra`
        // (ver `FrameTimer.MARCAS`): era el tramo mas gordo y no tenia dueno por dentro.
        Initializer.LOGGER.info(String.format(
                "  GPU del campo: horneado=%s  lejos=%s  subidas=%s  sombra=%s  splat=%s  blur=%s  resto=%s  (frame GPU %s)",
                ms(tramo(0)), ms(tramo(1)), ms(tramo(2)), ms(tramo(3)), ms(tramo(4)), ms(tramo(5)),
                ms(tramo(6)), ms(gpu)));

        int pipelineBuilds = net.vulkanmod.vulkan.shader.GraphicsPipeline.consumeBuilds();
        double pipelineBuildMs = net.vulkanmod.vulkan.shader.GraphicsPipeline.consumeBuildMs();
        int renderPassCreations = net.vulkanmod.vulkan.framebuffer.RenderPass.consumeCreations();

        Initializer.LOGGER.info(String.format(
                "  pipelines: builds=%.1f/frame  buildTime=%.2fms/frame  liveVariants=%d  renderPassCreations=%.1f/frame",
                pipelineBuilds / (double) samples, pipelineBuildMs / samples,
                net.vulkanmod.vulkan.shader.GraphicsPipeline.totalVariants(),
                renderPassCreations / (double) samples));

        int targetSwitches = net.vulkanmod.vulkan.pass.DefaultMainPass.consumeTargetSwitches();

        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            com.mojang.blaze3d.platform.Window win = mc.getWindow();
            Initializer.LOGGER.info(String.format(
                    "  renderScale: config=%d%%  %s  targetSwitches=%.1f/frame  mcFramebuffer=%dx%d  fpsLimit=%d  vsrBackend=%d  vsrPasses=%.1f/frame",
                    net.vulkanmod.config.RenderScale.clamp(Initializer.CONFIG.renderScale),
                    Renderer.getInstance().getMainPass().renderScaleStatus(),
                    targetSwitches / (double) samples,
                    win.getWidth(), win.getHeight(),
                    mc.options.framerateLimit().get(),
                    net.vulkanmod.render.vsr.Vsr.getLastBackend(),
                    net.vulkanmod.render.vsr.Vsr.consumePasses() / (double) samples));
        } catch (Throwable ignored) {}

        // post-shader settings snapshot, so windows with different settings aren't compared blind
        try {
            net.vulkanmod.config.Config cfg = Initializer.CONFIG;
            if (cfg.shadersEnabled) {
                String shadows = cfg.shadowsEnabled
                        ? String.format("on(%d,r%d)",
                                net.vulkanmod.vulkan.pass.ShadowMap.currentResolution(),
                                cfg.shadowDistance)
                        : "off";
                Initializer.LOGGER.info(String.format(
                        "  post: shader=%s shadows=%s scale=%d",
                        cfg.selectedShader, shadows, cfg.renderScale));
            }
        } catch (Throwable ignored) {}

        accWallMs = accCpuMs = accGpuMs = accCpuBusyMs = 0;
        accUploadMs = accTerrainMs = accSetupMs = 0;
        java.util.Arrays.fill(accTramo, 0);
        java.util.Arrays.fill(accTramoN, 0);
        samples = 0;
        anyGpuSample = false;
        lastReportNanos = now;
    }

    /** Un tramo de GPU acumulado (0=horneado 1=fuentes 2=splat 3=blur 4=resto). -1 = sin datos. (o_-) */
    private double tramo(int i) {
        return accTramoN[i] > 0 ? accTramo[i] / accTramoN[i] : -1;
    }

    private static String ms(double v) {
        return v >= 0 ? String.format("%.2fms", v) : "n/a";
    }

    private static long totalGcMillis() {
        long t = 0;
        for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long ct = b.getCollectionTime();
            if (ct > 0) t += ct;
        }
        return t;
    }

    private void cleanup() {
        if (queryPool != VK_NULL_HANDLE) {
            vkDestroyQueryPool(DeviceManager.vkDevice, queryPool, null);
        }
    }
}
