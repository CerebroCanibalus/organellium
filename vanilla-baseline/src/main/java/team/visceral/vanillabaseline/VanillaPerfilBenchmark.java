// [DELTA] 2026-12-20 - Baseline SODIUM: harness de escena `mode=perfil` (A/B contra Organellium).
//
// POR QUE EXISTE: el benchmark viejo de vanilla-baseline vuela en linea recta y muestrea FPS; el
// banco actual de Organellium (modo `perfil`) monta una escena por comandos, orbita la camara a
// radio 16 y publica `[perfil]` cada 3 s con p50/p95/p99 de FRAME. Para comparar renderers hay que
// medir LO MISMO en los dos lados. Esta clase replica el modo `perfil` con el MISMO formato de
// request, la MISMA orbita y el MISMO histograma de frame (0.25 ms por bin, 4096 bins). (o_O)
//
// ASCII puro. (o_-)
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
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;

public final class VanillaPerfilBenchmark {

    private static final Logger LOGGER = LoggerFactory.getLogger("VanillaBaseline/Perfil");
    private static final VanillaPerfilBenchmark INSTANCE = new VanillaPerfilBenchmark();

    private static final double PERFIL_RADIO = 16.0;
    private static final double PERFIL_GIRO = 0.5;
    private static final int TIRON_MS = 25;
    private static final int BINS = 4096;
    private static final float MS_POR_BIN = 0.25f;
    private static final long CADA_NS = 3_000_000_000L;

    private static final int[] HIST = new int[BINS];
    private static long inicioAnterior;
    private static long ventana;
    private static long frames;
    private static long rebasados;
    private static long tirones;
    private static float peorMs;
    private static boolean midiendo;

    // request (mode=perfil)
    private volatile String pendingCam;
    private volatile String pendingGamemode = "spectator";
    private volatile String[] pendingCmds = new String[0];
    private volatile long pendingDaytime = 6000L;
    private volatile long pendingSeed = 1024L;
    private volatile int pendingView = 8;
    private volatile int pendingWait = 120;
    private volatile int pendingSettle = 80;
    private volatile int pendingSec = 30;

    private boolean loaded;
    private boolean worldBootstrapped;
    private int worldGate;
    private int state = -1;
    private int waitTicks;
    private int stateTick;
    private int cmdIndex;
    private int orbitTick;
    private double cx, cy, cz;
    private boolean centroListo;
    private boolean exiting;

    private VanillaPerfilBenchmark() {
    }

    public static VanillaPerfilBenchmark getInstance() {
        return INSTANCE;
    }

    private boolean loadRequestFile() {
        Minecraft mc = Minecraft.getInstance();
        File req = new File(mc.gameDirectory, "benchmark-request.txt");
        if (!req.isFile()) {
            return false;
        }
        try {
            String mode = null;
            Long seed = null;
            Integer view = null;
            String cam = null;
            String gamemode = null;
            String cmds = null;
            Long daytime = null;
            Integer wait = null;
            Integer settle = null;
            Integer sec = null;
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
                    case "mode" -> mode = val;
                    case "seed" -> seed = safeLong(val);
                    case "view" -> view = safeInt(val);
                    case "cam" -> cam = val;
                    case "gamemode" -> gamemode = val;
                    case "cmds" -> cmds = val;
                    case "daytime" -> daytime = safeLong(val);
                    case "wait" -> wait = safeInt(val);
                    case "settle" -> settle = safeInt(val);
                    case "sec" -> sec = safeInt(val);
                    default -> {
                    }
                }
            }
            if (mode == null || !"perfil".equalsIgnoreCase(mode)) {
                return false; // no es nuestro modo: que lo lea el harness viejo. (o_-)
            }
            if (seed != null) {
                pendingSeed = seed;
            }
            if (view != null) {
                pendingView = Math.max(2, Math.min(32, view));
            }
            if (cam != null && !cam.isBlank()) {
                pendingCam = cam;
            }
            if (gamemode != null && !gamemode.isBlank()) {
                pendingGamemode = gamemode;
            }
            if (cmds != null) {
                pendingCmds = cmds.split(";");
            }
            if (daytime != null) {
                pendingDaytime = ((daytime % 24000L) + 24000L) % 24000L;
            }
            if (wait != null) {
                pendingWait = Math.max(20, Math.min(1200, wait));
            }
            if (settle != null) {
                pendingSettle = Math.max(0, Math.min(1200, settle));
            }
            if (sec != null) {
                pendingSec = Math.max(10, Math.min(600, sec));
            }
            loaded = true;
            Files.deleteIfExists(req.toPath());
            LOGGER.info("[perfil] Sodium request loaded: sec={} wait={} cmds={} settle={} view={} cam={} "
                            + "daytime={} seed={}",
                    pendingSec, pendingWait, pendingCmds.length, pendingSettle, pendingView, pendingCam,
                    pendingDaytime, pendingSeed);
            return true;
        } catch (IOException e) {
            LOGGER.error("Could not read benchmark request file {}", req, e);
            return false;
        }
    }

    private static Integer safeInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long safeLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @SubscribeEvent
    public void onScreenInit(ScreenEvent.Init.Post event) {
        if (worldBootstrapped) {
            return;
        }
        if (!(event.getScreen() instanceof TitleScreen || event.getScreen() instanceof AccessibilityOnboardingScreen)) {
            return;
        }
        if (!loaded && !loadRequestFile()) {
            return;
        }
        worldBootstrapped = true;
        Minecraft mc = Minecraft.getInstance();
        var messageScreen = new GenericMessageScreen(Component.literal("Opening bench world (seed " + pendingSeed + ")..."));
        mc.forceSetScreen(messageScreen);
        String levelName = "vanillabaseline-bench-" + pendingSeed;
        if (mc.getLevelSource().levelExists(levelName)) {
            mc.createWorldOpenFlows().openWorld(levelName, () -> {
            });
            LOGGER.info("Sodium baseline world opened (existing): name={} seed={}", levelName, pendingSeed);
        } else {
            LevelSettings settings = new LevelSettings(levelName, GameType.CREATIVE, false, Difficulty.PEACEFUL,
                    true, new GameRules(), WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(settings.levelName(), settings,
                    new WorldOptions(pendingSeed, true, false), registry ->
                            registry.registryOrThrow(Registries.WORLD_PRESET)
                                    .getHolderOrThrow(WorldPresets.NORMAL).value().createWorldDimensions(),
                    messageScreen);
            LOGGER.info("Sodium baseline world created (fresh): name={} seed={}", levelName, pendingSeed);
        }
    }

    /**
     * [DELTA] BANCO (2026-12-21): la misma orbita que el barrido, usada durante wait/settle cuando
     * no hay escena. Con la camara quieta el renderer no pide mallas y los chunks se construyen
     * DENTRO del barrido (medido en v24: 223 -> 314 fps en 10 s); orbitando, el barrido de 10 s ya
     * mide regimen. (o_-)
     */
    private void orbitar(Minecraft mc, int tick) {
        double ang = Math.toRadians(tick * PERFIL_GIRO);
        double x = cx + PERFIL_RADIO * Math.cos(ang);
        double z = cz + PERFIL_RADIO * Math.sin(ang);
        double y = cy + 2.0 * Math.sin(ang * 0.5);
        mc.player.setPos(x, y, z);
        mc.player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
        float yaw = (float) Math.toDegrees(Math.atan2(-(cx - x), cz - z));
        float pitch = (float) (-10.0 + 8.0 * Math.sin(ang * 0.7));
        mc.player.setYRot(yaw);
        mc.player.setXRot(pitch);
        mc.player.yRotO = yaw;
        mc.player.xRotO = pitch;
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        if (!worldBootstrapped || exiting) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (state == -1) {
            if (worldGate++ < 40) {
                return;
            }
            state = 0;
        }
        mc.mouseHandler.releaseMouse();
        mc.options.pauseOnLostFocus = false;
        mc.getSoundManager().stop();

        switch (state) {
            case 0 -> {
                if (mc.options.renderDistance().get() != pendingView) {
                    mc.options.renderDistance().set(pendingView);
                }
                mc.options.setCameraType(net.minecraft.client.CameraType.FIRST_PERSON);
                mc.options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
                mc.player.connection.sendCommand("time set " + pendingDaytime);
                if (pendingGamemode != null && !pendingGamemode.isBlank()) {
                    mc.player.connection.sendCommand("gamemode " + pendingGamemode);
                }
                if (pendingCam != null && !pendingCam.isBlank()) {
                    mc.player.connection.sendCommand("tp @s " + pendingCam);
                }
                LOGGER.info("[perfil] armado (Sodium): hora={} cam={} wait={} cmds={} settle={} sec={} view={}",
                        pendingDaytime, pendingCam, pendingWait, pendingCmds.length, pendingSettle,
                        pendingSec, pendingView);
                this.centroListo = false;
                stateTick = 0;
                orbitTick = 0;
                state = 1;
            }
            case 1 -> {
                boolean sinEscena = pendingCmds.length == 0 && mc.player != null;
                if (sinEscena) {
                    // Centro = posicion del jugador DESPUES del tp (misma cuenta que el barrido viejo).
                    if (!centroListo) {
                        stateTick++;
                        if (stateTick >= 4) {
                            cx = mc.player.getX();
                            cy = mc.player.getY();
                            cz = mc.player.getZ();
                            orbitTick = 0;
                            centroListo = true;
                        }
                    } else {
                        orbitar(mc, orbitTick++);
                        stateTick++;
                    }
                    if (centroListo && stateTick >= pendingWait) {
                        stateTick = 0;
                        cmdIndex = 0;
                        state = 2;
                    }
                } else if (++stateTick >= pendingWait) {
                    stateTick = 0;
                    cmdIndex = 0;
                    state = 2;
                }
            }
            case 2 -> {
                if (waitTicks > 0) {
                    waitTicks--;
                } else if (cmdIndex < pendingCmds.length) {
                    String cmd = pendingCmds[cmdIndex].trim();
                    if (cmd.regionMatches(true, 0, "wait ", 0, 5)) {
                        Integer n = safeInt(cmd.substring(5));
                        waitTicks = n == null ? 0 : Math.max(0, n);
                    } else if (!cmd.isEmpty() && mc.player.connection != null) {
                        mc.player.connection.sendCommand(cmd);
                    }
                    cmdIndex++;
                } else {
                    LOGGER.info("[perfil] escena aplicada (Sodium): {} comandos", pendingCmds.length);
                    stateTick = 0;
                    state = 3;
                }
            }
            case 3 -> {
                boolean sinEscena = pendingCmds.length == 0 && centroListo && mc.player != null;
                if (sinEscena) {
                    orbitar(mc, orbitTick++);
                }
                if (++stateTick >= pendingSettle) {
                    stateTick = 0;
                    if (!centroListo) {
                        cx = mc.player.getX();
                        cy = mc.player.getY();
                        cz = mc.player.getZ();
                    }
                    orbitTick = 0;
                    resetHistogram();
                    midiendo = true;
                    LOGGER.info("[perfil] Sodium estado: chunks={} pos=({},{},{})", 
                            mc.level.getChunkSource().getLoadedChunksCount(),
                            String.format(Locale.ROOT, "%.1f", mc.player.getX()),
                            String.format(Locale.ROOT, "%.1f", mc.player.getY()),
                            String.format(Locale.ROOT, "%.1f", mc.player.getZ()));
                    LOGGER.info(String.format(Locale.ROOT,
                            "[perfil] ==== BARRIDO INICIO ==== centro=(%.1f,%.1f,%.1f) radio=%.1f sec=%d "
                                    + "(Sodium, sonda reiniciada)",
                            cx, cy, cz, PERFIL_RADIO, pendingSec));
                    state = 4;
                }
            }
            case 4 -> {
                int total = pendingSec * 20;
                orbitar(mc, orbitTick);
                if (++orbitTick >= total) {
                    midiendo = false;
                    LOGGER.info("[perfil] ==== BARRIDO FIN ==== (Sodium) ticks={}", orbitTick);
                    orbitTick = 0;
                    state = 5;
                }
            }
            default -> {
                exiting = true;
                try {
                    net.minecraft.client.Screenshot.grab(mc.gameDirectory, "sodium-perfil.png",
                            mc.getMainRenderTarget(), c -> {
                            });
                } catch (Throwable t) {
                    LOGGER.warn("No se pudo pedir la captura de verificacion: {}", t.toString());
                }
                LOGGER.info("Sodium perfil complete - exiting for harness.");
                new Thread(() -> {
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException ignored) {
                    }
                    Runtime.getRuntime().halt(0);
                }, "sodium-bench-exit").start();
            }
        }
    }

    /** Histograma de frame identico a `Perfil` de Organellium (dt entre inicios de frame). (o_-) */
    @SubscribeEvent
    public void onRenderFrame(RenderFrameEvent.Pre event) {
        if (!midiendo) {
            return;
        }
        long ahora = System.nanoTime();
        if (inicioAnterior == 0L) {
            ventana = ahora;
            inicioAnterior = ahora;
            return;
        }
        long dt = ahora - inicioAnterior;
        if (dt > 1_000_000_000L) {
            resetHistogram();
            inicioAnterior = ahora;
            return;
        }
        float ms = dt / 1_000_000.0f;
        int bin = (int) (ms / MS_POR_BIN);
        if (bin < 0) {
            bin = 0;
        }
        if (bin >= BINS) {
            rebasados++;
        } else {
            HIST[bin]++;
        }
        if (ms > peorMs) {
            peorMs = ms;
        }
        if (dt >= TIRON_MS * 1_000_000L) {
            tirones++;
        }
        frames++;
        if (ahora - ventana >= CADA_NS) {
            publish(ahora);
        }
        inicioAnterior = ahora;
    }

    private static void resetHistogram() {
        inicioAnterior = 0L;
        ventana = 0L;
        frames = 0;
        rebasados = 0;
        tirones = 0;
        peorMs = 0f;
        Arrays.fill(HIST, 0);
    }

    private static void publish(long ahora) {
        if (frames <= 0) {
            ventana = ahora;
            return;
        }
        float seg = (ahora - ventana) / 1_000_000_000.0f;
        float p50 = percentile(0.50f);
        float p95 = percentile(0.95f);
        float p99 = percentile(0.99f);
        LOGGER.info(String.format(Locale.ROOT,
                "[perfil] %.1fs frames=%d fps=%.0f | p50=%.2f p95=%.2f p99=%.2f max=%.2f ms | tirones=%d (>%d ms)",
                seg, frames, frames / Math.max(seg, 0.001f), p50, p95, p99, peorMs, tirones, TIRON_MS));
        ventana = ahora;
        frames = 0;
        rebasados = 0;
        tirones = 0;
        peorMs = 0f;
        Arrays.fill(HIST, 0);
    }

    private static float percentile(float fraction) {
        long total = frames + rebasados;
        if (total <= 0) {
            return 0f;
        }
        long target = (long) Math.ceil(total * fraction);
        long acc = 0;
        for (int i = 0; i < HIST.length; i++) {
            acc += HIST[i];
            if (acc >= target) {
                return (i + 0.5f) * MS_POR_BIN;
            }
        }
        return (HIST.length + 0.5f) * MS_POR_BIN;
    }
}
