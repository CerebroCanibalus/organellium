// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.telemetry.ServerChunkMetrics;
import team.visceral.cytoplasm.telemetry.TickProfiler;

/**
 * Server-side harness (F7): connects Cytoplasm telemetry to the integrated server.
 *
 * <p>Measures TPS/MSPT via {@link ServerTickEvent} and per-phase worldgen cost via
 * {@link ServerChunkMetrics}. This is the measurement base of the worldgen core
 * (plan v3) — without it, every claim about worldgen speed is rumor.</p>
 *
 * <p>Logs a summary every {@link #LOG_INTERVAL_TICKS} ticks so the numbers are
 * visible in latest.log without interaction (validación en mundo real 2026-08-12).</p>
 *
 * <p>Registered on the GAME bus (NeoForge.EVENT_BUS) by {@code Organellium}.</p>
 */
public class OrganelliumServerHarness {
    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumServerHarness");
    private static final OrganelliumServerHarness INSTANCE = new OrganelliumServerHarness();

    /** Log every 100 ticks = 5s @ 20 TPS. */
    private static final int LOG_INTERVAL_TICKS = 100;

    private final TickProfiler tickProfiler = new TickProfiler();
    private final ServerChunkMetrics chunkMetrics =
            new ServerChunkMetrics(ServerChunkMetrics.vanillaChunkStatusPhases());

    private boolean enabled;
    private int ticksSinceLog;

    private OrganelliumServerHarness() {
    }

    public static OrganelliumServerHarness getInstance() {
        return INSTANCE;
    }

    /** Enables the harness. Called once on mod load; stays on for the process. */
    public void enable() {
        this.enabled = true;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public TickProfiler tickProfiler() {
        return tickProfiler;
    }

    public ServerChunkMetrics chunkMetrics() {
        return chunkMetrics;
    }

    /**
     * P6 (2026-10-05): cerrar el dump de paridad en la parada normal del server. El writer
     * solo hace flush cada 500 registros; sin este cierre, una parida sin matar el JVM
     * pierde la cola. (La ruta del harness de benchmark NO llega aca: sale con System.exit,
     * ver {@code BenchmarkAutoPilot.exitClient}.)
     */
    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (SurfaceParityDumper.ENABLED) {
            SurfaceParityDumper.getInstance().close();
        }
    }

    @SubscribeEvent
    public void onServerTickPre(ServerTickEvent.Pre event) {
        if (!enabled) {
            return;
        }
        // W3.0: self-test one-shot de los accessors (LevelChunkSection + PalettedContainer).
        // Si los accessors fallan, el constructor de AccessorSelfTest falla con AssertionError
        // y queda en el log para diagnóstico.
        runAccessorSelfTestOnce();
        // W3.10: self-test del OrganelliumFastChunkSection (port FastNoise 1.21.1).
        // Necesita MinecraftServer para el registry de biomes.
        runFastPathSelfTestOnce(event.getServer());
        // W2-SURFACE: micro-profiler de buildSurface (sampling del server thread).
        // Idempotente; no-op sin -Dorganellium.profile.surface=true.
        SurfaceProfiler.getInstance().ensureStarted(Thread.currentThread());
        // W-S4: micro-profiler de FEATURES (sampling del server thread + workers).
        // Idempotente; no-op sin -Dorganellium.profile.features=true.
        FeaturesProfiler.getInstance().ensureStarted(Thread.currentThread());
        // W2.5: timeline de estrés CPU/GPU (no-op sin -Dorganellium.profile.timeline=true).
        CpuGpuTimelineProfiler.getInstance().ensureStarted();
        tickProfiler.beginTick();
    }

    private static volatile boolean ACCESSOR_SELF_TEST_DONE = false;
    private static void runAccessorSelfTestOnce() {
        if (ACCESSOR_SELF_TEST_DONE) return;
        synchronized (OrganelliumServerHarness.class) {
            if (ACCESSOR_SELF_TEST_DONE) return;
            ACCESSOR_SELF_TEST_DONE = true;
        }
        try {
            team.visceral.organellium.impl.server.accessors.AccessorSelfTest.runOnce();
            LOGGER.info("[W3.0 AccessorSelfTest] PASS — LevelChunkSection + PalettedContainer accessors aplican correctamente.");
        } catch (Throwable t) {
            LOGGER.error("[W3.0 AccessorSelfTest] FAIL — {}", t.toString(), t);
        }
        // W3.10 self-test se llama desde onServerTickPre (necesita MinecraftServer).
    }

    private static volatile boolean FAST_PATH_SELF_TEST_DONE = false;
    private static void runFastPathSelfTestOnce(net.minecraft.server.MinecraftServer server) {
        if (FAST_PATH_SELF_TEST_DONE) return;
        synchronized (OrganelliumServerHarness.class) {
            if (FAST_PATH_SELF_TEST_DONE) return;
            FAST_PATH_SELF_TEST_DONE = true;
        }
        try {
            team.visceral.organellium.impl.server.fastnoise.OrganelliumFastNoiseSelfTest_W3_10.runOnce(server);
            LOGGER.info("[W3.10 FastNoiseSelfTest] PASS — bypass FastNoise funciona sobre MC 1.21.1.");
        } catch (Throwable t) {
            LOGGER.error("[W3.10 FastNoiseSelfTest] FAIL — {}", t.toString(), t);
        }
        // W-GPU G1: self-test del dispositivo OpenCL (kernel trivial roundtrip).
        // Nunca debe romper el arranque: cualquier fallo = Tier 2 CPU.
        try {
            var gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
            LOGGER.info("[W-GPU] {}", gpu.describe());
            if (gpu.isAvailable()) {
                gpu.runSelfTest();
                // G3c-0: el kernel overworld (366K chars) tarda MINUTOS en compilar
                // en el driver — NUNCA en el server thread. Hilo daemon dedicado.
                final net.minecraft.server.MinecraftServer srv = server;
                Thread t = new Thread(() -> {
                    try {
                        team.visceral.organellium.impl.server.gpu.OrganelliumGpuSelfTest_G3c.runOnce(srv);
                    } catch (Throwable tt) {
                        LOGGER.warn("[W-GPU G3c] async FAIL — {}", tt.toString());
                    }
                }, "organellium-gpu-g3c");
                t.setDaemon(true);
                t.start();
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU selftest] FAIL (Tier 2 activo) — {}", t.toString());
        }
    }

    // ADR 0006 paso 2d-refine: throughput (chunks FULL generados por segundo).
    private int lastTickingGenerated = -1;
    private long lastThroughputNanos = 0;

    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        if (!enabled) {
            return;
        }
        tickProfiler.endTick();

        ticksSinceLog++;
        if (ticksSinceLog >= LOG_INTERVAL_TICKS) {
            ticksSinceLog = 0;
            LOGGER.info("[Harness] {} {} | {}", WorldgenPhaseOffloader.getInstance().telemetry(),
                    CpuGpuTimelineProfiler.getInstance().summaryLine(), report());
            // ADR 0006 paso 2d-refine: throughput concurrente (chunks/seg).
            try {
                int generated = event.getServer().overworld().getChunkSource().getTickingGenerated();
                long now = System.nanoTime();
                if (lastTickingGenerated >= 0 && lastThroughputNanos > 0) {
                    double secs = (now - lastThroughputNanos) / 1e9;
                    double perSec = secs > 0 ? (generated - lastTickingGenerated) / secs : 0.0;
                    LOGGER.info("[Throughput] tickingGenerated={} delta={} chunksPerSec={}",
                            generated, generated - lastTickingGenerated,
                            String.format(java.util.Locale.ROOT, "%.1f", perSec));
                }
                lastTickingGenerated = generated;
                lastThroughputNanos = now;
            } catch (Throwable ignored) {
                // no romper el harness por la metrica
            }
            // W-Batching: telemetría del batcher general.
            if (team.visceral.organellium.impl.server.WorldgenBatcher.ENABLED) {
                LOGGER.info("[W-Batching] {}", team.visceral.organellium.impl.server.WorldgenBatcher.getInstance().telemetry());
            }
            // W2.6: emit SurfaceFastSetterMetrics junto con el resto.
            String fastSetterLine = SurfaceFastSetter.emitAndReset();
            if (!fastSetterLine.isEmpty()) {
                LOGGER.info(fastSetterLine);
            }
            // W2.7: emit SurfaceAnalysisMetrics (telemetría independiente del bypass).
            String analysisLine = SurfaceAnalysisMetrics.emitAndReset();
            if (!analysisLine.isEmpty()) {
                LOGGER.info(analysisLine);
            }
            // LazyConditionProfiler (W2.5) eliminado en Fase C — instrumentación obsoleta.
            // W3.10: telemetría FastNoise bypass — cuenta attempts/applied/fallbacks.
            LOGGER.info("[W3.10 FastNoise] {}", team.visceral.organellium.impl.server.fastnoise
                    .OrganelliumNoiseFillDispatcher.getTelemetry());
            // W2-SURFACE: ventana del micro-profiler (dump interno cada ~6 ventanas).
            SurfaceProfiler.getInstance().tickReportWindow();
            // W-S4: ventana del micro-profiler de FEATURES (dump interno cada ~6 ventanas).
            FeaturesProfiler.getInstance().tickReportWindow();
        }
    }

    /** Human-readable server health report for {@code /organellium server status}. */
    public String report() {
        return "Server harness: " + tickProfiler.report() + "\n" + chunkMetrics.phaseBreakdown();
    }
}
