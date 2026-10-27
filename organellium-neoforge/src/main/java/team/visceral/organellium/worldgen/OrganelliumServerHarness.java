// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen;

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
 * (plan v3) Ã¢â‚¬â€ without it, every claim about worldgen speed is rumor.</p>
 *
 * <p>Logs a summary every {@link #LOG_INTERVAL_TICKS} ticks so the numbers are
 * visible in latest.log without interaction (validaciÃƒÂ³n en mundo real 2026-08-12).</p>
 *
 * <p>Registered on the GAME bus (NeoForge.EVENT_BUS) by {@code Organellium}.</p>
 */
public class OrganelliumServerHarness {
    private static final Logger LOGGER = LoggerFactory.getLogger("OrganelliumServerHarness");
    private static final OrganelliumServerHarness INSTANCE = new OrganelliumServerHarness();

    /** Log every 100 ticks = 5s @ 20 TPS. */
    private static final int LOG_INTERVAL_TICKS = 100;

    /** [DELTA] I5: cuenta las ventanas para loguear el gate una vez por minuto. */
    private static final java.util.concurrent.atomic.AtomicInteger VENTANA_GATE =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] I5: la BASE del gate de la valvula (la corrida SIN valvula). Se fija con
     * {@code -Dorganellium.valvula.base=p50,p95,tasa} (los tres numeros del A/B) o queda
     * {@code null} =&gt; los gates de comparacion salen NO JUZGABLE (nunca un verde inventado).
     */
    private static final team.visceral.organellium.worldgen.corazon.ValvulaGate.Muestra
            BASE_VALVULA = baseValvulaDeFlag();

    private static team.visceral.organellium.worldgen.corazon.ValvulaGate.Muestra
            baseValvulaDeFlag() {
        String txt = System.getProperty("organellium.valvula.base");
        if (txt == null || txt.isBlank()) {
            return null;
        }
        try {
            String[] p = txt.trim().split(",");
            if (p.length < 3) {
                LOGGER.warn("[Valvula] organellium.valvula.base='{}' invalido (p50,p95,tasa)", txt);
                return null;
            }
            return new team.visceral.organellium.worldgen.corazon.ValvulaGate.Muestra(0L, 0L,
                    Double.parseDouble(p[0].trim()), Double.parseDouble(p[1].trim()),
                    Double.parseDouble(p[2].trim()),
                    p.length > 3 ? Double.parseDouble(p[3].trim()) : 0.0,
                    0L, 0L, 0L);
        } catch (RuntimeException e) {
            LOGGER.warn("[Valvula] organellium.valvula.base='{}' no se pudo leer: {}", txt,
                    e.toString());
            return null;
        }
    }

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
        // W3.10: self-test del OrganelliumFastChunkSection (port FastNoise 1.21.1).
        // Necesita MinecraftServer para el registry de biomes.
        runFastPathSelfTestOnce(event.getServer());
        // W2-SURFACE: micro-profiler de buildSurface (sampling del server thread).
        // Idempotente; no-op sin -Dorganellium.profile.surface=true.
        SurfaceProfiler.getInstance().ensureStarted(Thread.currentThread());
        // W-S4: micro-profiler de FEATURES (sampling del server thread + workers).
        // Idempotente; no-op sin -Dorganellium.profile.features=true.
        FeaturesProfiler.getInstance().ensureStarted(Thread.currentThread());
        // W2.5: timeline de estrÃƒÂ©s CPU/GPU (no-op sin -Dorganellium.profile.timeline=true).
        CpuGpuTimelineProfiler.getInstance().ensureStarted();
        tickProfiler.beginTick();
    }

    private static volatile boolean FAST_PATH_SELF_TEST_DONE = false;
    private static void runFastPathSelfTestOnce(net.minecraft.server.MinecraftServer server) {
        if (FAST_PATH_SELF_TEST_DONE) return;
        synchronized (OrganelliumServerHarness.class) {
            if (FAST_PATH_SELF_TEST_DONE) return;
            FAST_PATH_SELF_TEST_DONE = true;
        }
        try {
            team.visceral.organellium.worldgen.fastnoise.OrganelliumFastNoiseSelfTest_W3_10.runOnce(server);
            LOGGER.info("[W3.10 FastNoiseSelfTest] PASS Ã¢â‚¬â€ bypass FastNoise funciona sobre MC 1.21.1.");
        } catch (Throwable t) {
            LOGGER.error("[W3.10 FastNoiseSelfTest] FAIL Ã¢â‚¬â€ {}", t.toString(), t);
        }
        // W-GPU G1: self-test del dispositivo OpenCL (kernel trivial roundtrip).
        // Nunca debe romper el arranque: cualquier fallo = Tier 2 CPU.
        try {
            var gpu = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();
            LOGGER.info("[W-GPU] {}", gpu.describe());
            if (gpu.isAvailable()) {
                // [DELTA] (2026-10-26) EL SELF-TEST NO CORRE EN EL SERVER THREAD.
                // MEDIDO (jstack, `calienta`): el cliente clavado al 100 % de spawn con
                //   "Server thread" RUNNABLE -> CL10.nclBuildProgram -> runSelfTest
                // El self-test compila un kernel y, con el driver ocupado compilando el arbol
                // (build en frio, minutos), el driver SERIALIZA y el tick del servidor no termina
                // => mundo colgado. Es la explicacion del historico "setInitialSpawn SIN EXPLICAR".
                // Mismo criterio que el G3c de abajo: hilo daemon dedicado. (o_O)
                Thread st = new Thread(() -> {
                    try {
                        gpu.runSelfTest();
                    } catch (Throwable tt) {
                        LOGGER.warn("[W-GPU] self-test async FAIL \u2014 {}", tt.toString());
                    }
                }, "organellium-gpu-selftest");
                st.setDaemon(true);
                st.start();
                // G3c-0: el kernel overworld (366K chars) tarda MINUTOS en compilar
                // en el driver Ã¢â‚¬â€ NUNCA en el server thread. Hilo daemon dedicado.
                final net.minecraft.server.MinecraftServer srv = server;
                Thread t = new Thread(() -> {
                    try {
                        team.visceral.organellium.worldgen.gpu.OrganelliumGpuSelfTest_G3c.runOnce(srv);
                    } catch (Throwable tt) {
                        LOGGER.warn("[W-GPU G3c] async FAIL Ã¢â‚¬â€ {}", tt.toString());
                    }
                }, "organellium-gpu-g3c");
                t.setDaemon(true);
                t.start();
                // [DELTA] (2026-10-21) EL GATE DEL CORAL (correctitud, NO rendimiento): el arbol
                // real en modo slots + el ESQUELETO de la GPU contra el de la CPU (las esquinas
                // del campo) + la medula.
                // EN SU PROPIO HILO: el G3c tarda MINUTAS en el driver (el kernel del arbol real
                // son 470K chars) y el gate no puede esperar a ese (medido: con el gate detras
                // del G3c, el gate no llego a correr).
                Thread tc = new Thread(() -> {
                    try {
                        team.visceral.organellium.worldgen.gpu.OrganelliumGpuSelfTest_Coral.runOnce(srv);
                    } catch (Throwable tt) {
                        LOGGER.warn("[W-GPU coral] async FAIL Ã¢â‚¬â€ {}", tt.toString());
                    }
                }, "organellium-gpu-coral");
                tc.setDaemon(true);
                tc.start();
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU selftest] FAIL (Tier 2 activo) Ã¢â‚¬â€ {}", t.toString());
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
            // W-Batching: telemetrÃƒÂ­a del batcher general.
            if (team.visceral.organellium.worldgen.WorldgenBatcher.ENABLED) {
                LOGGER.info("[W-Batching] {}", team.visceral.organellium.worldgen.WorldgenBatcher.getInstance().telemetry());
            }
            // W2.6: emit SurfaceFastSetterMetrics junto con el resto.
            String fastSetterLine = SurfaceFastSetter.emitAndReset();
            if (!fastSetterLine.isEmpty()) {
                LOGGER.info(fastSetterLine);
            }
            // W2.7: emit SurfaceAnalysisMetrics (telemetrÃƒÂ­a independiente del bypass).
            String analysisLine = SurfaceAnalysisMetrics.emitAndReset();
            if (!analysisLine.isEmpty()) {
                LOGGER.info(analysisLine);
            }
            // LazyConditionProfiler (W2.5) eliminado en Fase C Ã¢â‚¬â€ instrumentaciÃƒÂ³n obsoleta.
            // W3.10: telemetrÃƒÂ­a FastNoise bypass Ã¢â‚¬â€ cuenta attempts/applied/fallbacks.
            LOGGER.info("[W3.10 FastNoise] {}", team.visceral.organellium.worldgen.fastnoise
                    .OrganelliumNoiseFillDispatcher.getTelemetry());
            // [DELTA] 2026-10-20: LATENCIA REAL DEL SERVIDOR (request -> FULL) + watchdog de
            // atasco. El `received->ready` que se cita en los docs es de CAUCE (el cliente);
            // esta es la unica linea que mide la espera del SERVIDOR, con la Ley de Little.
            LOGGER.info("{} | {} | {}", ServerChunkPipeline.getInstance().report(),
                    ServerStallWatchdog.getInstance().report(),
                    ServerChunkWaitState.getInstance().report());
            // [DELTA] I5 (2026-10-21): EL GATE COMPLETO DE LA VALVULA (`fail` y p95, no solo el
            // p50). Sin base (una corrida sola no tiene contra) los gates de comparacion salen
            // NO JUZGABLE y el veredicto es INCOMPLETO: el A/B tiene que pasar SU base.
            // Va cada 12 ventanas (1 minuto) para no inundar el log.
            try {
                if (VENTANA_GATE.incrementAndGet() % 1 == 0) {
                    var muestra = team.visceral.organellium.worldgen.corazon.ValvulaGate.Muestra
                            .ahora();
                    for (String linea : team.visceral.organellium.worldgen.corazon.ValvulaGate
                            .lineas(team.visceral.organellium.worldgen.corazon.ValvulaGate
                                    .evaluar(muestra, BASE_VALVULA))) {
                        LOGGER.info(linea);
                    }
                    // [DELTA] EL ENGANCHE EN UNA LINEA: sin `chunks>0` el coral no esta
                    // sirviendo (y el A/B no estaria midiendo el coral).
                    LOGGER.info("[W-GPU coral] {}",
                            team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche
                                    .resumen(event.getServer().overworld()));
                }
            } catch (Throwable t) {
                LOGGER.warn("[Valvula] el gate no se pudo evaluar: {}", t.toString());
            }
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
