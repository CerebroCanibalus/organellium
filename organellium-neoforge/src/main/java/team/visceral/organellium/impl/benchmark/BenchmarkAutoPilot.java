package team.visceral.organellium.impl.benchmark;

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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * FPS sampling + deterministic spectator autopilot for the A/B benchmark harness.
 *
 * <p>Design (Fase 1, acordado 2026-08-12): the benchmark moves the player in a straight line
 * at constant speed in SPECTATOR mode (no collision with caves/mountains), at a fixed altitude,
 * for a fixed duration. Output is a parseable CSV in {@code <gameDir>/benchmarks/}, NOT
 * screenshots — the harness reads percentile FPS (p50/p95/p99) from the log.</p>
 *
 * <p>Movement must be deterministic across runs (same seed, same start, same direction, same
 * speed) so Organellium vs vanilla-baseline can be compared fairly. Static scenes are useless:
 * with no motion the chunk pipeline never works and the difference is not measurable.</p>
 *
 * <p>Two entry points:
 * <ul>
 *   <li>{@code /organellium bench start --dir +X --dur 30} (manual)</li>
 *   <li>{@code benchmark-request.txt} file in the game dir — written by
 *       {@code scripts/benchmark.bat} (harness). Format (key=value, one per line):
 *       {@code dir=+X}, {@code dur=30}, {@code seed=1024}. DETERMINISTIC: the file
 *       is on disk, so there is NO dependence on Gradle daemon/JVM system-property
 *       propagation (which is unreliable across daemon reuse).</li>
 *   <li>{@code -Dorganellium.benchmark="+X,30"} system property — manual/dev fallback.</li>
 * </ul>
 * </p>
 */
// [DELTA] — Módulo Benchmark: autopilot espectador + sampler FPS para el harness A/B.
// Salida = CSV parseable (no screenshots). El autopilot es la pieza que hace el movimiento
// predecible posible: spectator + altura fija + velocidad constante + dirección fija.
public final class BenchmarkAutoPilot {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Benchmark");

    /** Default speed in blocks/second. Fast enough to cross chunks continuously. */
    public static final double DEFAULT_SPEED = 32.0;

    /** Fixed altitude — above most terrain so the render distance is exercised.
     *  NOT 200: a y=200 la cámara está EN la capa de nubes (cloudHeight=192) y con pitch
     *  horizontal solo ve cielo → el frustum no tiene geometría y el benchmark mide "nada".
     *  120 queda debajo de las nubes y sobre la mayoría del terreno. */
    public static final double DEFAULT_ALTITUDE = 120.0;

    /** Pitch base hacia el terreno (grados). En MC pitch positivo = mirar abajo.
     *  Sin esto la cámara mira al horizonte/cielo y no renderiza geometría. */
    public static final double LOOK_DOWN_PITCH_DEG = 20.0;

    /** Coordenadas fijas de partida del benchmark — MISMAS en ambos lados del A/B.
     *  Sin esto cada lado puede medir terreno distinto si el mundo se guardó en posiciones
     *  diferentes (spawn del jugador persistido en level.dat) → A/B injusto. */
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

    private static final BenchmarkAutoPilot INSTANCE = new BenchmarkAutoPilot();

    private final AtomicInteger worldLoadGate = new AtomicInteger(0);

    private volatile boolean running;
    private volatile boolean pregenPass;
    private volatile double pregenStartX;
    private volatile double pregenStartZ;
    /** Ticks de settle inicial (6s): el benchmark espera QUIETO mientras el servidor
     *  genera el mundo a su alrededor (sim distance 32) antes de empezar a avanzar.
     *  Sin esto, los primeros segundos miden worldgen del servidor, no el renderer. */
    private volatile int settleTicksLeft;
    private volatile double speed;
    private volatile double altitude;
    private volatile double dirX;
    private volatile double dirZ;
    private volatile long durationMillis;
    private volatile long startTimeNanos;
    private volatile long lastSampleTick;
    private volatile double lastX;
    private volatile double lastZ;
    private volatile int tickCount;
    // Movimiento orgánico (2026-08-12): sway lateral + bob vertical sinusoidales con
    // frecuencias/fases derivadas de la seed → misma trayectoria en ambos lados del A/B,
    // pero con aspecto de jugador (no línea recta brusca con cámara clavada).
    private volatile double swayAmp;
    private volatile double swayFreq;
    private volatile double swayPhase;
    private volatile double bobAmp;
    private volatile double bobFreq;
    private volatile double bobPhase;
    private final List<Integer> fpsSamples = new ArrayList<>();
    private volatile File outputFile;
    private volatile BufferedWriter writer;

    public static BenchmarkAutoPilot getInstance() {
        return INSTANCE;
    }

    private BenchmarkAutoPilot() {
        // Auto-start via system property: -Dorganellium.benchmark="+X,30" (dir,duration seconds)
        String prop = System.getProperty("organellium.benchmark");
        if (prop != null && !prop.isBlank()) {
            String[] parts = prop.split(",");
            if (parts.length >= 2) {
                try {
                    String dir = parts[0].trim();
                    double dur = Double.parseDouble(parts[1].trim());
                    // Hold the config until the world is loaded, then start.
                    this.pendingDir = dir;
                    this.pendingDuration = dur;
                    LOGGER.info("Benchmark auto-start armed: dir={} dur={}s", dir, dur);
                } catch (NumberFormatException e) {
                    LOGGER.error("Invalid organellium.benchmark property: {}", prop, e);
                }
            }
        }
    }

    /**
     * Loads the request from the harness request file ({@code benchmark-request.txt} in the
     * game dir, written by {@code scripts/benchmark.bat}). Preferred entry point for the A/B
     * harness: the file is on disk so this NEVER depends on Gradle daemon / JVM system-property
     * propagation (which is unreliable across daemon reuse — see AGENTS.md Fase 1).
     * <p>Format (key=value, one per line): {@code dir=+X}, {@code dur=30}, {@code seed=1024}.
     * Returns true when a complete request was loaded.</p>
     * 
     * <p>ROBUSTNESS (2026-08-20): Always attempts to load the file, regardless of system
     * properties. The file presence is the authoritative signal — if it exists, we're in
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
            boolean regen = false;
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
                    // W2.5 (decisión General 2026-08-22): regen=true borra el mundo
                    // bench antes de abrirlo → mide worldgen fresco pre-entrada.
                    case "regen" -> regen = val.equalsIgnoreCase("true");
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
                this.pendingRegen = regen;
                LOGGER.info("Benchmark request loaded from file: {} (dir={}, dur={}s, seed={}, regen={})", req, dir, dur, pendingSeed, regen);
                // [DELTA] Consumir el archivo tras leerlo. Sin esto, el request
                // queda huérfano en run/ y CONTAMINA la siguiente sesión que
                // comparta el directorio (gametests/manual): el autopiloto abre
                // el mundo del bench en medio del join → "client never linked
                // singleplayerServer" / pantalla negra (bug 2026-08-22).
                try {
                    java.nio.file.Files.deleteIfExists(req.toPath());
                    LOGGER.info("Benchmark request file consumed (deleted): {}", req);
                } catch (IOException e) {
                    LOGGER.warn("Could not delete consumed benchmark request file {}", req, e);
                }
                return true;
            }
            LOGGER.warn("Benchmark request file {} incomplete: dir={} dur={}", req, dir, dur);
        } catch (IOException e) {
            LOGGER.error("Could not read benchmark request file {}", req, e);
        }
        return false;
    }

    // Pending config for system-property auto-start
    private volatile String pendingDir;
    private volatile Double pendingDuration;
    private volatile Long pendingSeed;
    /** W2.5: regen=true → borra el mundo bench antes de abrir (worldgen fresco). */
    private volatile boolean pendingRegen;

    // Bootstrap state: seed for the auto-created world (same on both sides of the A/B)
    private static final long DEFAULT_SEED = 1024L;
    private volatile boolean worldBootstrapped = false;

    /**
     * Bootstraps a world with a fixed seed so both instances of the A/B harness render the
     * exact same terrain. Fired once from the title screen when auto-start is armed.
     * 
     * <p>ROBUSTNESS (2026-08-20): Always attempts to load the request file if present.
     * The file presence is the authoritative signal — eliminates configuration cache issues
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
            String seedProp = System.getProperty("organellium.benchmark.seed");
            if (seedProp != null) {
                try {
                    seed = Long.parseLong(seedProp);
                } catch (NumberFormatException e) {
                    LOGGER.warn("Invalid organellium.benchmark.seed '{}', using default {}", seedProp, DEFAULT_SEED);
                }
            }
        }

        Minecraft mc = Minecraft.getInstance();
        var messageScreen = new GenericMessageScreen(Component.literal("Opening benchmark world (seed " + seed + ")..."));
        mc.forceSetScreen(messageScreen);
        String levelName = "organellium-bench-" + seed;
        // W2.5: regen (request file o -Dorganellium.benchmark.regen=true) borra el
        // mundo persistido → la entrada es worldgen fresco (pre-entrada real).
        boolean regen = pendingRegen || Boolean.getBoolean("organellium.benchmark.regen");
        if (regen && mc.getLevelSource().levelExists(levelName)) {
            try (var access = mc.getLevelSource().createAccess(levelName)) {
                access.deleteLevel();
                LOGGER.info("Benchmark world DELETED for regen: name={} (worldgen fresco pre-entrada)", levelName);
            } catch (Exception e) {
                LOGGER.warn("Benchmark regen: no pude borrar {} ({}), se reutiliza", levelName, e.toString());
            }
        }
        if (mc.getLevelSource().levelExists(levelName)) {
            // World already generated by a previous run → reuse it. No chunk-gen stutter,
            // deterministic terrain, same seed on both A/B sides (decision 2026-08-12).
            mc.createWorldOpenFlows().openWorld(levelName, () -> {
            });
            LOGGER.info("Benchmark world opened (existing, reuse): name={} seed={}", levelName, seed);
        } else {
            LevelSettings settings = new LevelSettings(levelName, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(settings.levelName(), settings, new WorldOptions(seed, true, false), registry ->
                    registry.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.NORMAL).value().createWorldDimensions(), messageScreen);
            LOGGER.info("Benchmark world created (fresh): name={} seed={} (NORMAL preset)", levelName, seed);
        }
    }

    /**
     * Starts the autopilot benchmark. If already running, this is a no-op.
     *
     * @param dir    direction of travel: "+X", "-X", "+Z" or "-Z"
     * @param durSec duration in seconds
     */
    public synchronized void start(String dir, double durSec) {
        if (running) {
            return;
        }
        if (durSec < 5) {
            throw new IllegalArgumentException("Benchmark duration must be >= 5 seconds, got " + durSec);
        }
        // Reset pending so system-property does not re-trigger
        this.pendingDir = null;
        this.pendingDuration = null;

        this.dirX = switch (dir) {
            case "+X" -> 1.0;
            case "-X" -> -1.0;
            case "+Z" -> 0.0;
            case "-Z" -> 0.0;
            default -> throw new IllegalArgumentException("Direction must be +X, -X, +Z or -Z, got " + dir);
        };
        this.dirZ = dir.startsWith("+Z") ? 1.0 : dir.startsWith("-Z") ? -1.0 : 0.0;

        this.speed = DEFAULT_SPEED;
        this.altitude = DEFAULT_ALTITUDE;
        this.durationMillis = (long) (durSec * 1000);
        this.startTimeNanos = System.nanoTime();
        this.lastSampleTick = 0;
        this.tickCount = 0;
        this.fpsSamples.clear();
        this.running = true;

        // Parámetros del movimiento orgánico (2026-08-12): derivados de la seed del mundo
        // para que AMBOS lados del A/B generen la MISMA trayectoria.
        // DIMENSIONADO (fix 2): sway ±2-3 bloques y bob ±1-2 bloques con frecuencias MUY
        // bajas. La primera versión (sway 8-20, bob 3-10) hizo que la cámara volara como
        // dron errático, se separara del jugador y los chunks no cargaran (solo nubes).
        long seed = pendingSeed != null ? pendingSeed : DEFAULT_SEED;
        java.util.Random rng = new java.util.Random(seed);
        this.swayAmp = 2.0 + rng.nextDouble() * 1.0;   // 2-3 bloques lateral (sutil)
        this.swayFreq = 0.03 + rng.nextDouble() * 0.03; // 0.03-0.06 Hz (muy lenta)
        this.swayPhase = rng.nextDouble() * Math.PI * 2.0;
        this.bobAmp = 1.0 + rng.nextDouble() * 1.0;     // 1-2 bloques vertical (sutil)
        this.bobFreq = 0.04 + rng.nextDouble() * 0.03;  // 0.04-0.07 Hz (muy lenta)
        this.bobPhase = rng.nextDouble() * Math.PI * 2.0;
        LOGGER.info("Benchmark organic motion seeded: swayAmp={:.1f} swayFreq={:.3f} bobAmp={:.1f} bobFreq={:.3f}",
                swayAmp, swayFreq, bobAmp, bobFreq);

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            // Spectator mode: no collision, atraviesa bloques (diseño acordado).
            mc.player.connection.sendCommand("gamemode spectator");
            // Coordenadas fijas de partida (BENCH_START_X/Z) — NO la posición persistida
            // del jugador: ambos lados del A/B deben medir el MISMO tramo de terreno.
            double x = BENCH_START_X;
            double z = BENCH_START_Z;
            var pos = new net.minecraft.world.phys.Vec3(x, altitude, z);
            mc.player.setPos(pos);
            this.lastX = x;
            this.lastZ = z;
            this.worldLoadGate.set(0);
        }

        // PREGEN PASS (2026-08-12): volar el trayecto completo 1 vez SIN muestrear para
        // generar el terreno. El run 1 de cada lado reveló que el mundo persistente se
        // explora más lejos en cada corrida -> world-gen stutter asimétrico contamina el
        // A/B (run 1: Org 1.19x, run 2: Org 0.80x = ruido, no renderer). Con pregen:
        // primera pasada genera, segunda mide sobre terreno ya existente. Determinista.
        // SETTLE: antes del pregen, esperar 6s quietos para que el servidor genere el
        // mundo alrededor (sim distance 32). El test NO avanza hasta que el mundo está
        // generado — así sabemos si quedan problemas de rendimiento del lado del server.
        this.settleTicksLeft = 120; // 6 segundos a 20 TPS
        this.pregenPass = true;
        this.pregenStartX = this.lastX;
        this.pregenStartZ = this.lastZ;
        LOGGER.info("Benchmark settle: waiting {} ticks (6s) for server worldgen before advancing", this.settleTicksLeft);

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
            this.writer.write("# dir=" + dir + " dur_ms=" + this.durationMillis + " speed=" + speed + " y=" + altitude + "\n");
            this.writer.write("t_ms,fps\n");
            this.writer.flush();
        } catch (IOException e) {
            LOGGER.error("Could not open benchmark output file", e);
            running = false;
        }

        LOGGER.info("Benchmark started: dir={} dur={}ms speed={} y={}", dir, this.durationMillis, speed, altitude);
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("Benchmark started: " + dir + " / " + durSec + "s"), false);
        }
    }

    /**
     * Stops the autopilot and writes the summary row + percentiles to the CSV.
     */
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

    /**
     * Client tick hook. Advances the player along the fixed direction and samples FPS.
     * Registered via {@link ClientTickEvent.Post}.
     */
    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();

        // Auto-start once the world is ready (system-property mode)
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

        // Liberar el ratón para que el benchmark NO bloquee el cursor del usuario.
        // El autopilot fija yaw/pitch él mismo (abajo), así que no necesita el mouse.
        mc.mouseHandler.releaseMouse();

        // No pausar al perder foco (minimizar / ALT+TAB): el benchmark seguiría corriendo
        // pero sin muestrear y el run se contaminaría. Forzado cada tick como defensa
        // extra además del pauseOnLostFocus=false del options.txt del harness.
        mc.options.pauseOnLostFocus = false;

        // SETTLE (2026-08-12): esperar quieto mientras el servidor genera el mundo.
        // No avanzamos ni muestreamos hasta que settleTicksLeft llega a 0.
        if (settleTicksLeft > 0) {
            settleTicksLeft--;
            if (settleTicksLeft == 0) {
                LOGGER.info("Benchmark settle done ({}ms). Starting pregen pass...", elapsed);
            }
            return;
        }

        // MOVIMIENTO ORGÁNICO (2026-08-12, fix 2): posición paramétrica pura desde el
        // origen (pregenStartX/Z) — NO incremental: evita que el jugador se desvíe
        // acumulativamente y que la cámara se "separe" del jugador. Fase inicial en 0 →
        // sway(0)=0 y derivada(0)=0 → arranque limpio sin salto. Avance recto base +
        // sway/bob sutiles (2-3 bloques, frecuencias muy bajas) → se ve como un jugador
        // que vuela con una deriva suave, NO como un dron errático.
        double t = tickCount / 20.0; // segundos desde el inicio de la pasada
        double step = speed / 20.0;
        // Avance base desde el ORIGEN (no desde la última posición)
        double baseX = pregenStartX + dirX * step * tickCount;
        double baseZ = pregenStartZ + dirZ * step * tickCount;
        // Sway lateral perpendicular a la dirección de vuelo (fase 0 → arranque limpio)
        double sway = Math.sin(2.0 * Math.PI * swayFreq * t) * swayAmp;
        double perpX = -dirZ;
        double perpZ = dirX;
        double posX = baseX + perpX * sway;
        double posZ = baseZ + perpZ * sway;
        // Bob vertical (fase 0 → arranque limpio)
        double bob = Math.sin(2.0 * Math.PI * bobFreq * t) * bobAmp;
        double posY = altitude + bob;
        mc.player.setPos(new net.minecraft.world.phys.Vec3(posX, posY, posZ));
        // Dirección instantánea (derivada del sway para el yaw → cámara sigue el arco suave)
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
        // y arranca la medición real (segunda pasada sobre terreno ya generado).
        if (pregenPass) {
            if (elapsed >= durationMillis) {
                pregenPass = false;
                LOGGER.info("Benchmark pregen pass done ({}ms). Starting measurement pass...", elapsed);
                // Reiniciar al punto de partida y reiniciar el reloj de medición.
                lastX = pregenStartX;
                lastZ = pregenStartZ;
                mc.player.setPos(new net.minecraft.world.phys.Vec3(lastX, altitude, lastZ));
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

        // Duration reached → stop and exit the client for unattended harness runs.
        // IMPORTANTE: apagar running AQUÍ para que finish() no se re-dispare cada tick.
        if (elapsed >= durationMillis) {
            running = false;
            LOGGER.info("Benchmark duration reached ({}ms), gathering {} samples...", elapsed, fpsSamples.size());
            finish(true);
        }
    }

    private void finish(boolean autoExit) {
        // Write summary + percentiles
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

        LOGGER.info("Benchmark finished. Output: {}", outputFile);
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("Benchmark finished. View " + outputFile), false);
        }

        if (autoExit) {
            // Unattended harness: exit the client cleanly so benchmark.bat can proceed.
            new Thread(() -> {
                try {
                    Thread.sleep(3000); // let the last frame flush / log
                } catch (InterruptedException ignored) {
                }
                LOGGER.info("Benchmark complete — exiting for harness.");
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