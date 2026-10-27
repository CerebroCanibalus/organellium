// [DELTA] Organellium (2026-10-15) - Module: vanilla-baseline

package team.visceral.vanillabaseline;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [BENCHMARK-AGENT] ??? FPS sampler + deterministic spectator autopilot for the A/B harness.
 *
 * <p>This is a DUPLICATE of Organellium's {@code BenchmarkAutoPilot} (decision A, 2026-08-12):
 * vanilla-baseline intentionally has ZERO Organellium code, so it carries its own minimal
 * benchmark mod. It must output the EXACT SAME CSV format as the Organellium side, so
 * {@code scripts/benchmark.bat} can cross-reference the two logs. Any format change here
 * must be mirrored there (and vice-versa).</p>
 *
 * <p>This file is NOT part of the Organellium delta and NOT part of the render pipeline ???
 * it only moves the (spectator) player and samples {@code getFps()}. The cost is identical
 * and negligible on both sides, so the A/B delta stays clean.</p>
 */
public final class VanillaBaselineBenchmark {
    private static final Logger LOGGER = LoggerFactory.getLogger("VanillaBaseline/Benchmark");

    /** Default speed in blocks/second. */
    public static final double DEFAULT_SPEED = 32.0;

    /** Fixed altitude ??? above most terrain so the render distance is exercised.
     *  NOT 200: a y=200 la c??mara est?? EN la capa de nubes (cloudHeight=192) y con pitch
     *  horizontal solo ve cielo ??? el frustum no tiene geometr??a y el benchmark mide "nada".
     *  120 queda debajo de las nubes y sobre la mayor??a del terreno. */
    public static final double DEFAULT_ALTITUDE = 120.0;

    /** Pitch base hacia el terreno (grados). En MC pitch positivo = mirar abajo.
     *  Sin esto la c??mara mira al horizonte/cielo y no renderiza geometr??a. */
    public static final double LOOK_DOWN_PITCH_DEG = 20.0;

    /** Coordenadas fijas de partida del benchmark ??? MISMAS en ambos lados del A/B.
     *  Sin esto cada lado puede medir terreno distinto si el mundo se guard?? en posiciones
     *  diferentes (spawn del jugador persistido en level.dat) ??? A/B injusto. */
    public static final double BENCH_START_X = 0.0;
    public static final double BENCH_START_Z = 0.0;

    /** Sample every N ticks (4 ticks = 5 samples/sec at 20 TPS). */
    private static final int SAMPLE_INTERVAL_TICKS = 4;

    /**
     * Warm-up: no samples during the first {@code WARMUP_MS} ms. The first run of the
     * harness generates the world while flying; those frames are not representative of
     * steady-state rendering and are excluded from the A/B comparison.
     */
    private static final long WARMUP_MS = 10_000L;

    private static final VanillaBaselineBenchmark INSTANCE = new VanillaBaselineBenchmark();

    private final AtomicInteger worldLoadGate = new AtomicInteger(0);

    private volatile boolean running;
    private volatile boolean pregenPass;
    private volatile double pregenStartX;
    private volatile double pregenStartZ;
    /** Ticks de settle inicial (6s): el benchmark espera QUIETO mientras el servidor
     *  genera el mundo a su alrededor (sim distance 32) antes de empezar a avanzar.
     *  Sin esto, los primeros segundos miden worldgen del servidor, no el renderer. */
    private volatile int settleTicksLeft;
    private volatile double dirX;
    private volatile double dirZ;
    private volatile long durationMillis;
    private volatile long startTimeNanos;
    private volatile long lastSampleTick;
    private volatile double lastX;
    private volatile double lastZ;
    private volatile int tickCount;
    // Movimiento org??nico (2026-08-12): sway lateral + bob vertical sinusoidales con
    // frecuencias/fases derivadas de la seed ??? misma trayectoria en ambos lados del A/B.
    private volatile double swayAmp;
    private volatile double swayFreq;
    private volatile double swayPhase;
    private volatile double bobAmp;
    private volatile double bobFreq;
    private volatile double bobPhase;
    private final List<Integer> fpsSamples = new ArrayList<>();
    private volatile File outputFile;
    private volatile BufferedWriter writer;

    private volatile String pendingDir;
    private volatile Double pendingDuration;

    private VanillaBaselineBenchmark() {
        // Auto-start via system property: -Dvanillabaseline.benchmark="+X,30" (dir,duration seconds)
        String prop = System.getProperty("vanillabaseline.benchmark");
        if (prop != null && !prop.isBlank()) {
            String[] parts = prop.split(",");
            if (parts.length >= 2) {
                try {
                    pendingDir = parts[0].trim();
                    pendingDuration = Double.parseDouble(parts[1].trim());
                    LOGGER.info("Vanilla benchmark auto-start armed: dir={} dur={}s", pendingDir, pendingDuration);
                } catch (NumberFormatException e) {
                    LOGGER.error("Invalid vanillabaseline.benchmark property: {}", prop, e);
                }
            }
        }
    }

    /**
     * Loads the request from the harness request file ({@code benchmark-request.txt} in the
     * game dir, written by {@code scripts/benchmark.bat}). Preferred entry point for the A/B
     * harness: the file is on disk so this NEVER depends on Gradle daemon / JVM system-property
     * propagation (which is unreliable across daemon reuse ??? see AGENTS.md Fase 1).
     * <p>Format (key=value, one per line): {@code dir=+X}, {@code dur=30}, {@code seed=1024}.
     * Returns true when a complete request was loaded.</p>
     * 
     * <p>ROBUSTNESS (2026-08-20): Always attempts to load the file, regardless of system
     * properties. The file presence is the authoritative signal ??? if it exists, we're in
     * benchmark mode. This eliminates configuration cache issues.</p>
     */
    private boolean loadRequestFile() {
        if (pendingDir != null) {
            return true;
        }
        File req = new File(Minecraft.getInstance().gameDirectory, "benchmark-request.txt");
        if (!req.isFile()) {
            LOGGER.debug("No benchmark request file found at {}", req);
            return false;
        }
        try {
            String dir = null;
            Double dur = null;
            Long seed = null;
            for (String line : Files.readAllLines(req.toPath(), StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) {
                    continue;
                }
                int eq = s.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = s.substring(0, eq).trim();
                String val = s.substring(eq + 1).trim();
                switch (key) {
                    case "dir" -> dir = val;
                    case "dur" -> {
                        try {
                            dur = Double.parseDouble(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "seed" -> {
                        try {
                            seed = Long.parseLong(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    default -> {
                    }
                }
            }
            if (dir != null && dur != null) {
                this.pendingDir = dir;
                this.pendingDuration = dur;
                if (seed != null) {
                    this.pendingSeed = seed;
                }
                LOGGER.info("Vanilla benchmark request loaded from file: {} (dir={}, dur={}s, seed={})", req, dir, dur, pendingSeed);
                return true;
            }
            LOGGER.warn("Vanilla benchmark request file {} incomplete: dir={} dur={}", req, dir, dur);
        } catch (IOException e) {
            LOGGER.error("Could not read vanilla benchmark request file {}", req, e);
        }
        return false;
    }

    public static VanillaBaselineBenchmark getInstance() {
        return INSTANCE;
    }

    // Bootstrap state: seed MUST match Organellium's side so both instances render the same terrain.
    private static final long DEFAULT_SEED = 1024L;
    private volatile boolean worldBootstrapped = false;
    private volatile Long pendingSeed;

    /**
     * [BENCHMARK-AGENT] ??? Opens (reuses) a world with the SAME fixed seed as the Organellium
     * side ({@code 1024} unless overridden via request file or {@code vanillabaseline.benchmark.seed}).
     * Both sides must render identical terrain for a fair A/B.
     * 
     * <p>ROBUSTNESS (2026-08-20): Always attempts to load the request file if present.
     * The file presence is the authoritative signal ??? eliminates configuration cache issues
     * and system property propagation problems.</p>
     */
    @SubscribeEvent
    public void onScreenInit(ScreenEvent.Init.Post event) {
        if (worldBootstrapped) {
            return;
        }
        if (!(event.getScreen() instanceof TitleScreen || event.getScreen() instanceof AccessibilityOnboardingScreen)) {
            return;
        }
        
        // ROBUSTNESS: Always try to load the request file if it exists.
        // The file presence is the authoritative signal for benchmark mode.
        if (pendingDir == null) {
            loadRequestFile();
        }
        
        if (pendingDir == null || pendingDuration == null) {
            return;
        }
        worldBootstrapped = true;

        long seed = DEFAULT_SEED;
        // Precedence: request file (harness, authoritative) > system property (manual) > default.
        if (pendingSeed != null) {
            seed = pendingSeed;
        } else {
            String seedProp = System.getProperty("vanillabaseline.benchmark.seed");
            if (seedProp != null) {
                try {
                    seed = Long.parseLong(seedProp);
                } catch (NumberFormatException e) {
                    LOGGER.warn("Invalid vanillabaseline.benchmark.seed '{}', using default {}", seedProp, DEFAULT_SEED);
                }
            }
        }

        Minecraft mc = Minecraft.getInstance();
        var messageScreen = new GenericMessageScreen(Component.literal("Opening benchmark world (seed " + seed + ")..."));
        mc.forceSetScreen(messageScreen);
        String levelName = "vanillabaseline-bench-" + seed;
        if (mc.getLevelSource().levelExists(levelName)) {
            // World already generated by a previous run ??? reuse it. No chunk-gen stutter,
            // deterministic terrain, same seed on both A/B sides (decision 2026-08-12).
            mc.createWorldOpenFlows().openWorld(levelName, () -> {
            });
            LOGGER.info("Vanilla baseline world opened (existing, reuse): name={} seed={}", levelName, seed);
        } else {
            LevelSettings settings = new LevelSettings(levelName, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(settings.levelName(), settings, new WorldOptions(seed, true, false), registry ->
                    registry.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.NORMAL).value().createWorldDimensions(), messageScreen);
            LOGGER.info("Vanilla baseline world created (fresh): name={} seed={} (NORMAL preset)", levelName, seed);
        }
    }

    public synchronized void start(String dir, double durSec) {
        if (running) {
            return;
        }
        if (durSec < 5) {
            throw new IllegalArgumentException("Benchmark duration must be >= 5 seconds, got " + durSec);
        }
        pendingDir = null;
        pendingDuration = null;

        this.dirX = switch (dir) {
            case "+X" -> 1.0;
            case "-X" -> -1.0;
            case "+Z" -> 0.0;
            case "-Z" -> 0.0;
            default -> throw new IllegalArgumentException("Direction must be +X, -X, +Z or -Z, got " + dir);
        };
        this.dirZ = dir.startsWith("+Z") ? 1.0 : dir.startsWith("-Z") ? -1.0 : 0.0;

        this.durationMillis = (long) (durSec * 1000);
        this.startTimeNanos = System.nanoTime();
        this.lastSampleTick = 0;
        this.tickCount = 0;
        this.fpsSamples.clear();
        this.running = true;

        // Enable server telemetry harness for TPS/MSPT/chunk metrics
        VanillaServerHarness.getInstance().setEnabled(true);
        VanillaServerHarness.getInstance().reset();

        // Par??metros del movimiento org??nico (2026-08-12): derivados de la seed del mundo
        // para que AMBOS lados del A/B generen la MISMA trayectoria.
        // DIMENSIONADO (fix 2): sway ??2-3 bloques y bob ??1-2 bloques con frecuencias MUY
        // bajas. La primera versi??n (sway 8-20, bob 3-10) hizo que la c??mara volara como
        // dron err??tico, se separara del jugador y los chunks no cargaran (solo nubes).
        long seed = pendingSeed != null ? pendingSeed : DEFAULT_SEED;
        java.util.Random rng = new java.util.Random(seed);
        this.swayAmp = 2.0 + rng.nextDouble() * 1.0;   // 2-3 bloques lateral (sutil)
        this.swayFreq = 0.03 + rng.nextDouble() * 0.03; // 0.03-0.06 Hz (muy lenta)
        this.swayPhase = rng.nextDouble() * Math.PI * 2.0;
        this.bobAmp = 1.0 + rng.nextDouble() * 1.0;     // 1-2 bloques vertical (sutil)
        this.bobFreq = 0.04 + rng.nextDouble() * 0.03;  // 0.04-0.07 Hz (muy lenta)
        this.bobPhase = rng.nextDouble() * Math.PI * 2.0;
        LOGGER.info("Vanilla benchmark organic motion seeded: swayAmp={:.1f} swayFreq={:.3f} bobAmp={:.1f} bobFreq={:.3f}",
                swayAmp, swayFreq, bobAmp, bobFreq);

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.connection.sendCommand("gamemode spectator");
            // Coordenadas fijas de partida (BENCH_START_X/Z) ??? NO la posici??n persistida
            // del jugador: ambos lados del A/B deben medir el MISMO tramo de terreno.
            double x = BENCH_START_X;
            double z = BENCH_START_Z;
            mc.player.setPos(new net.minecraft.world.phys.Vec3(x, DEFAULT_ALTITUDE, z));
            this.lastX = x;
            this.lastZ = z;
            this.worldLoadGate.set(0);
        }

        // PREGEN PASS (2026-08-12): volar el trayecto completo 1 vez SIN muestrear para
        // generar el terreno. El mundo persistente se explora m??s lejos en cada corrida ->
        // world-gen stutter asim??trico contamina el A/B (run 1: Org 1.19x, run 2: Org 0.80x
        // = ruido, no renderer). Con pregen: primera pasada genera, segunda mide sobre
        // terreno ya existente. Determinista.
        // SETTLE: antes del pregen, esperar 6s quietos para que el servidor genere el
        // mundo alrededor (sim distance 32). El test NO avanza hasta que el mundo est??
        // generado ??? as?? sabemos si quedan problemas de rendimiento del lado del server.
        this.settleTicksLeft = 120; // 6 segundos a 20 TPS
        this.pregenPass = true;
        this.pregenStartX = this.lastX;
        this.pregenStartZ = this.lastZ;
        LOGGER.info("Vanilla benchmark settle: waiting {} ticks (6s) for server worldgen before advancing", this.settleTicksLeft);

        File benchDir = new File(mc.gameDirectory, "benchmarks");
        if (!benchDir.exists() && !benchDir.mkdirs()) {
            LOGGER.error("Could not create benchmarks directory: {}", benchDir);
            running = false;
            return;
        }
        this.outputFile = new File(benchDir, "bench_" + System.currentTimeMillis() + ".csv");
        try {
            this.writer = Files.newBufferedWriter(this.outputFile.toPath(), StandardCharsets.UTF_8);
            this.writer.write("# organellium-benchmark v1\n");
            this.writer.write("# dir=" + dir + " dur_ms=" + this.durationMillis + " speed=" + DEFAULT_SPEED + " y=" + DEFAULT_ALTITUDE + "\n");
            this.writer.write("t_ms,fps\n");
            this.writer.flush();
        } catch (IOException e) {
            LOGGER.error("Could not open benchmark output file", e);
            running = false;
        }

        LOGGER.info("Vanilla benchmark started: dir={} dur={}ms", dir, this.durationMillis);
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("Vanilla benchmark started: " + dir + " / " + durSec + "s"), false);
        }
    }

    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        finish(false);
    }

    public boolean isRunning() {
        return running;
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();

        if (!running && pendingDir != null && pendingDuration != null) {
            if (mc.player != null && mc.level != null) {
                if (worldLoadGate.incrementAndGet() >= 40) { // ~2s after join
                    try {
                        start(pendingDir, pendingDuration);
                    } catch (IllegalArgumentException e) {
                        LOGGER.error("Auto-start failed", e);
                        pendingDir = null;
                        pendingDuration = null;
                    }
                }
            }
        }

        if (!running || mc.player == null || mc.level == null) {
            return;
        }

        tickCount++;
        long elapsed = (System.nanoTime() - startTimeNanos) / 1_000_000L;

        // Liberar el rat??n para que el benchmark NO bloquee el cursor del usuario.
        // El autopilot fija yaw/pitch ??l mismo (abajo), as?? que no necesita el mouse.
        mc.mouseHandler.releaseMouse();

        // No pausar al perder foco (minimizar / ALT+TAB): el benchmark seguir??a corriendo
        // pero sin muestrear y el run se contaminar??a. Forzado cada tick como defensa
        // extra adem??s del pauseOnLostFocus=false del options.txt del harness.
        mc.options.pauseOnLostFocus = false;

        // SETTLE (2026-08-12): esperar quieto mientras el servidor genera el mundo.
        // No avanzamos ni muestreamos hasta que settleTicksLeft llega a 0.
        if (settleTicksLeft > 0) {
            settleTicksLeft--;
            if (settleTicksLeft == 0) {
                LOGGER.info("Vanilla benchmark settle done ({}ms). Starting pregen pass...", elapsed);
            }
            return;
        }

        // MOVIMIENTO ORG??NICO (2026-08-12, fix 2): posici??n param??trica pura desde el
        // origen (pregenStartX/Z) ??? NO incremental: evita que el jugador se desv??e
        // acumulativamente y que la c??mara se "separe" del jugador. Fase inicial en 0 ???
        // sway(0)=0 y derivada(0)=0 ??? arranque limpio sin salto. Avance recto base +
        // sway/bob sutiles (2-3 bloques, frecuencias muy bajas) ??? se ve como un jugador
        // que vuela con una deriva suave, NO como un dron err??tico.
        double t = tickCount / 20.0; // segundos desde el inicio de la pasada
        double step = DEFAULT_SPEED / 20.0;
        double baseX = pregenStartX + dirX * step * tickCount;
        double baseZ = pregenStartZ + dirZ * step * tickCount;
        double sway = Math.sin(2.0 * Math.PI * swayFreq * t) * swayAmp;
        double perpX = -dirZ;
        double perpZ = dirX;
        double posX = baseX + perpX * sway;
        double posZ = baseZ + perpZ * sway;
        double bob = Math.sin(2.0 * Math.PI * bobFreq * t) * bobAmp;
        double posY = DEFAULT_ALTITUDE + bob;
        mc.player.setPos(new net.minecraft.world.phys.Vec3(posX, posY, posZ));
        double dSway = 2.0 * Math.PI * swayFreq * Math.cos(2.0 * Math.PI * swayFreq * t) * swayAmp;
        double dBob = 2.0 * Math.PI * bobFreq * Math.cos(2.0 * Math.PI * bobFreq * t) * bobAmp;
        double dirVX = dirX * step + perpX * dSway * (1.0 / 20.0);
        double dirVZ = dirZ * step + perpZ * dSway * (1.0 / 20.0);
        double dirVY = dBob * (1.0 / 20.0);
        double yaw = Math.toDegrees(Math.atan2(dirVZ, dirVX)) - 90.0;
        double pitch = Math.toDegrees(Math.atan2(dirVY, Math.sqrt(dirVX * dirVX + dirVZ * dirVZ))) + LOOK_DOWN_PITCH_DEG;
        mc.player.setYRot((float) yaw);
        mc.player.setXRot((float) pitch);
        lastX = posX;
        lastZ = posZ;

        // PREGEN PASS: vuela el trayecto sin muestrear; al terminar, reinicia al spawn
        // y arranca la medici??n real (segunda pasada sobre terreno ya generado).
        if (pregenPass) {
            if (elapsed >= durationMillis) {
                pregenPass = false;
                LOGGER.info("Vanilla benchmark pregen pass done ({}ms). Starting measurement pass...", elapsed);
                lastX = pregenStartX;
                lastZ = pregenStartZ;
                mc.player.setPos(new net.minecraft.world.phys.Vec3(lastX, DEFAULT_ALTITUDE, lastZ));
                tickCount = 0;
                startTimeNanos = System.nanoTime();
            }
            return;
        }

        // Sample FPS (skip the warm-up window: world gen / shader compile is not representative)
        if (elapsed >= WARMUP_MS && tickCount - lastSampleTick >= SAMPLE_INTERVAL_TICKS) {
            lastSampleTick = tickCount;
            int fps = mc.getFps();
            fpsSamples.add(fps);
            if (writer != null) {
                try {
                    writer.write(elapsed + "," + fps + "\n");
                    writer.flush();
                } catch (IOException e) {
                    LOGGER.error("Failed to write benchmark sample", e);
                }
            }
        }

        // IMPORTANTE: apagar running AQU?? para que finish() no se re-dispare cada tick.
        if (elapsed >= durationMillis) {
            running = false;
            LOGGER.info("Vanilla benchmark duration reached ({}ms), {} samples", elapsed, fpsSamples.size());
            finish(true);
        }
    }

    private void finish(boolean autoExit) {
        if (writer != null) {
            try {
                writer.write("# samples=" + fpsSamples.size() + "\n");
                writer.write("# total_ms=" + ((System.nanoTime() - startTimeNanos) / 1_000_000L) + "\n");
                if (!fpsSamples.isEmpty()) {
                    List<Integer> sorted = new ArrayList<>(fpsSamples);
                    Collections.sort(sorted);
                    int n = sorted.size();
                    writer.write("# min=" + sorted.get(0) + "\n");
                    writer.write("# p50=" + percentile(sorted, 0.50) + "\n");
                    writer.write("# p95=" + percentile(sorted, 0.95) + "\n");
                    writer.write("# p99=" + percentile(sorted, 0.99) + "\n");
                    double avg = fpsSamples.stream().mapToInt(Integer::intValue).average().orElse(0);
                    writer.write("# avg=" + String.format("%.1f", avg) + "\n");
                }
                writer.flush();
                writer.close();
            } catch (IOException e) {
                LOGGER.error("Failed to write benchmark summary", e);
            }
            writer = null;
        }

        LOGGER.info("Vanilla benchmark finished. Output: {}", outputFile);
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("Vanilla benchmark finished. View " + outputFile), false);
        }

        if (autoExit) {
            new Thread(() -> {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {
                }
                LOGGER.info("Benchmark complete ??? exiting for harness.");
                System.exit(0);
            }, "benchmark-exit").start();
        }
    }

    private static int percentile(List<Integer> sorted, double q) {
        int n = sorted.size();
        if (n == 1) {
            return sorted.get(0);
        }
        int idx = (int) Math.ceil(q * n) - 1;
        return sorted.get(Math.max(0, Math.min(n - 1, idx)));
    }

    public File getOutputFile() {
        return outputFile;
    }
}