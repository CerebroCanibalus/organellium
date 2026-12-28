// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.glue;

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
import team.visceral.organellium.worldgen.light.LightStress;
import team.visceral.organellium.worldgen.OrganelliumPregenDriver;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic world bootstrap + pregen orchestration for the A/B harness.
 *
 * <p>HISTORY (2026-09-19): the old flight/teleport autopilot modes were REMOVED.
 * They measured a moving player (latency + FPS), which the A/B harness could not
 * distinguish from noise for worldgen changes below ~10%. The single remaining
 * test is <b>pregen</b>: load a chunk view larger than the vanilla 32-chunk cap
 * (up to {@link OrganelliumPregenDriver#MAX_RADIUS}) and measure raw throughput
 * (chunks/second) with no player motion.</p>
 *
 * <p>Entry point: {@code benchmark-request.txt} in the game dir, written by
 * {@code scripts/organellium_ab.py}. Format (key=value, one per line):</p>
 * <pre>
 *   mode=pregen
 *   radius=128
 *   view=8      (opcional: render distance del cliente; default 8)
 *   seed=1024
 *   regen=true
 * </pre>
 *
 * <p>The file is consumed on read (deleted) so it can never contaminate a later
 * session (lesson W2.5). The client boots the world with a fixed seed, arms the
 * server-side {@link OrganelliumPregenDriver}, and exits the JVM once the driver
 * reports DONE.</p>
 */
// El autopilot ya NO mueve al jugador: abre el mundo deterministico, dispara el
// pregen server-side y sale. Un solo test, una sola metrica: throughput.
public final class BenchmarkAutoPilot {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Benchmark");

    private static final BenchmarkAutoPilot INSTANCE = new BenchmarkAutoPilot();

    /** Seed used when the request file does not carry one (same on both A/B sides). */
    private static final long DEFAULT_SEED = 1024L;

    /** Ticks to wait after join before arming the driver (~2s at 20 TPS). */
    private static final int WORLD_LOAD_GATE_TICKS = 40;

    /**
     * Hard in-game timeout. Safety net only: the harness also kills the JVM.
     * Conservative rate assumption of 10 chunks/s keeps this generous.
     */
    private static final long MIN_TIMEOUT_SEC = 900L;

    private final AtomicInteger worldLoadGate = new AtomicInteger(0);

    /** [DELTA] MEMORIA (2026-12-10) Las opciones de banco ya aplicadas (una vez por sesion). (o_-) */
    private boolean opcionesDeBanco;

    /**
     * [DELTA] MEMORIA (2026-12-10) <b>NINGUN TEST SE BLOQUEA AL MINIMIZAR NI SUENA.</b>
     *
     * <p><b>POR QUE</b>: una corrida lanzada a mano (sin `opciones_juego.ps1`) hereda el
     * `options.txt` del jugador: `pauseOnLostFocus=true` (minimizar PAUSA y el test deja de medir)
     * y el volumen a 1.0 (musica). Pedido del General: si es un test, no se pausa y no suena, lo
     * lance quien lo lance. Se cambia SOLO en memoria: el archivo del jugador no se toca. (o_-)</p>
     *
     * <p>Cubre TODOS los modos del arnés porque se aplica UNA vez al armar el harness. (x_x)</p>
     */
    private static void forzarOpcionesDeBanco(Minecraft mc) {
        mc.options.pauseOnLostFocus = false;
        for (net.minecraft.sounds.SoundSource fuente : net.minecraft.sounds.SoundSource.values()) {
            mc.options.getSoundSourceOptionInstance(fuente).set(0.0);
        }
        mc.getSoundManager().stop();
        LOGGER.info("[banco] opciones forzadas: pauseOnLostFocus=false y volumen de todas las "
                + "fuentes=0 (en memoria; no se guarda en options.txt)");
    }

    // ---- request state ----
    private volatile String pendingMode;      // "pregen" | "lightstress" (2026-10-08)
    private volatile Integer pendingRadius;
    private volatile Long pendingSeed;
    private volatile boolean pendingRegen;
    /** W4.1 lightstress: duracion del loop de ediciones en segundos (request sec=). */
    private volatile int pendingSec = 60;
    /** W4.1 lightstress: ediciones por tick (request edits=). */
    private volatile int pendingEdits = 6;
    /**
     * Lenin F0 (2026-10-16): harness `live` - cuantas ticks muestrear. RUN CORTA a proposito
     * (default 400 = ~20 s a 20 TPS): la varianza vive en la COLA (p95/p99), no en el promedio.
     * Ver {@code docs/architecture/lenin-harness.md}.
     */
    private volatile int pendingTicks = 400;

    // [DELTA] 2026-10-19: modo `screenshot` - captura COMPARABLE para el trabajo visual.
    // La hora y la camara se fijan con comandos vanilla ANTES de disparar (misma seed + misma hora +
    // misma camara => las capturas de dos configs distintas se pueden comparar de verdad).
    private volatile java.io.File pendingShotDir;
    private volatile String pendingShotName = "shot";
    private volatile long pendingDaytime = 6000L;
    private volatile String pendingCam;
    private volatile int pendingWait = 120;
    private volatile int pendingShots = 3;
    private volatile int pendingShotStep = 20;
    /**
     * [DELTA] (2026-10-30) EL MODO DE JUEGO del jugador, aplicado ANTES del `tp`.
     *
     * <p>Por el General: "con el jugador en Modo espectador desde el inicio". Antes el
     * `gamemode spectator` iba en `cmds`, que se mandan en el estado 2 (DESPUES del `tp` y de la
     * espera) => el jugador estaba en supervivencia mientras caia desde 90 bloques de altura, y
     * el mensaje "Set own game mode to Spectator Mode" salia en la foto (o sea, tarde).</p>
     */
    private volatile String pendingGamemode;
    /**
     * [DELTA] 2026-10-19: LA ESCENA DEL TEST -- comandos vanilla (uno por tick) antes de disparar.
     *
     * <p><b>Por que hizo falta</b>: el modo `screenshot` solo sabia fijar hora y camara. Un test de
     * LUZ necesita un MUNDO CONOCIDO (una sala sellada, bloques emisores de colores distintos, una
     * pared para ver la sombra) y construirla a mano en cada corrida es imposible cuando el que mira
     * no esta. Los comandos llegan por el request (`cmds=a;b;c`, separados por `;`) y se mandan UNO
     * POR TICK: `fill` de un volumen grande en el mismo tick que un `setblock` deja el orden al azar
     * del pipeline de comandos, y entonces la escena no es determinista. (o_O)</p>
     */
    private volatile String[] pendingCmds = new String[0];
    /**
     * [DELTA] 2026-10-19: ticks que faltan del marcador `wait N` de la escena (el autopiloto NO
     * manda ese comando: solo espera). Ver el `case 2` de la maquina de estados.
     */
    private int waitTicks;
    /**
     * Ticks de ASENTAMIENTO despues de la escena. No es ceremonia: la recoleccion de emisores es
     * AMORTIZADA (4 slots por frame de 256 => ~64 frames para dar una vuelta) y una foto antes de eso
     * sale con la luz a medio hornear. El valor por defecto (80) cubre una vuelta completa a 60 fps.
     */
    private volatile int pendingSettle = 80;
    /**
     * [DELTA] 2026-10-19: SECUENCIA DE CAMARAS (una por foto). Con `cam` solo habia UNA camara fija
     * => no se podia (a) fotografiar el mundo desde varios angulos en la MISMA corrida ni (b) medir
     * la FLUCTUACION (la misma camara dos veces, separadas en el tiempo: si la luz fluctua, las dos
     * PNG no son iguales). La camara de la foto i es la i de la lista; si sobran fotos, se repite la
     * ultima. Formato del request: `camseq=x y z yaw pitch;x y z yaw pitch;...`
     */
    private volatile String[] pendingCamSeq = new String[0];
    /**
     * [DELTA] LUMINA 2.0 (2026-11-19, T14) **LA CAMARA QUE SE MANDO, PARA VERIFICARLA Y REPETIRLA.**
     *
     * <p>MEDIDO dos veces el 19-11 (la escena `lejos` a ganancia 32 y la `borde` a 16): la foto salio
     * del SPAWN con el HUD de tutorial y la escena aplicada (el log decia "32 comandos"), o sea que el
     * `tp` y los `fill` se habian perdido. El estado 0 arma en cuanto existe `mc.player`, que puede
     * ser ANTES de que el servidor tenga al jugador; con `cam=` (sin `camseq`) la camara solo se manda
     * en ese estado, asi que se pierde y nada lo nota: la corrida parece buena y la foto no vale.</p>
     *
     * <p>Ahora la camara se guarda, se RE-MANDA al empezar el paso de la foto (cuando el mundo ya
     * esta) y se VERIFICA antes del disparo. Si no coincide, el log lleva
     * {@code [Shot] FALLO: la camara no se aplico} y los verificadores del banco declaran la corrida
     * invalida en vez de medir un mundo que no es. (x_x)</p>
     */
    private volatile String camMandada;
    /** Reintentos de la camara antes de declarar la corrida invalida. */
    private int camReintentos;

    /**
     * [DELTA] 2026-11-22 <b>REINTENTOS EN EL DISPARO, NO SOLO AL EMPEZAR EL PASO.</b>
     *
     * <p>Medido hoy: de 4 corridas de la escena {@code sala} a HEAD, 1 tomo la foto con el jugador a
     * 3,75 bloques del {@code tp} (la tolerancia es 3). El aviso existia, la foto se tomaba igual y la
     * puerta tumbaba la corrida: el banco entregaba un PNG de OTRO sitio. Un instrumento que a veces
     * miente no se arregla bajando la tolerancia (una foto a 3,75 bloques es otra foto): se re-manda
     * el {@code tp}, se espera un poco mas y, si insiste, se dice y se dispara. (o_-)</p>
     */
    private int camReintentosDisparo;

    /** Cuantos re-mandos del `tp` se permiten antes del disparo (cada uno espera {@link #CAM_ESPERA_REINTENTO}). */
    private static final int CAM_REINTENTOS_DISPARO = 2;

    /** Ticks que se alarga la espera en cada re-mando (25 ticks = 1,25 s a 20 tps). */
    private static final int CAM_ESPERA_REINTENTO = 25;

    /** True si el jugador esta donde la camara pidio (3 bloques de margen). (o_-) */
    private boolean camaraAplicada() {
        Minecraft juego = Minecraft.getInstance();
        if (camMandada == null || juego.player == null) {
            return true;
        }
        String[] p = camMandada.trim().split(" ");
        if (p.length < 3) {
            return true;                         // formato raro: no se bloquea la captura por esto
        }
        try {
            double dx = juego.player.getX() - Double.parseDouble(p[0]);
            double dy = juego.player.getY() - Double.parseDouble(p[1]);
            double dz = juego.player.getZ() - Double.parseDouble(p[2]);
            return dx * dx + dy * dy + dz * dz < 9.0;
        } catch (NumberFormatException e) {
            return true;
        }
    }
    private int shotState;
    private int shotTick;
    private int shotIndex;

    // ---- [DELTA] (2026-11-14) modo `perfil`: SESION LARGA E ILUMINADA para el medidor `[perfil]` ----
    //
    // POR QUE UN MODO NUEVO Y NO `screenshot` CON MUCHAS FOTOS: cada captura fuerza una
    // sincronizacion con la GPU (`vkQueueWaitIdle`), y el medidor mide justo el intervalo del frame =>
    // una foto por segundo metería un pico artificial en `max` y arrastraria el `p99`. El barrido no
    // captura: solo mueve la camara y deja correr la sonda.
    //
    // POR QUE SE MUEVE Y NO SOLO GIRA: el composito DUERME cuando nada cambia (`SLEEP_ENABLED` mira
    // `originMoved`), asi que una camara que solo rota deja el campo dormido y la sesion mediria
    // 0,02 ms de luz: el experimento perfecto para no concluir nada. Trasladar la camara mueve la caja
    // => hornea, sube emisores y despierta el splat. (o_O)
    /** Segundos de barrido MEDIDO (request `sec=`). */
    private volatile int perfilSec = 120;
    /** Ticks que lleva el barrido. */
    private int perfilTick;
    /** Estado de la maquina del modo `perfil` (0 armar, 1 esperar, 2 escena, 3 asentar, 4 barrido). */
    private int perfilState;
    /** Centro de la orbita: la camara del `cam` (donde se construyo la escena). */
    private double perfilCx;
    private double perfilCy;
    private double perfilCz;
    /** [DELTA] BANCO (2026-12-21): centro parseado del `cam` absoluto + contadores de la espera
     *  adaptativa (orbe mientras carga hasta que el mesher esta ocioso). (o_-) */
    private boolean perfilCentroListo;
    private int perfilCarga;
    private int perfilIdle;
    private static final int PERFIL_CARGA_MIN = 40;
    private static final int PERFIL_CARGA_MAX = 3600;
    private static final int PERFIL_IDLE_TICKS = 20;
    /** Radio de la orbita en bloques: 16 cabe en el area pregenerada del banco (+-30). */
    private static final double PERFIL_RADIO = 16.0;
    /**
     * Grados por tick: 0,5 => una vuelta cada 720 ticks (36 s) => ~2,8 bloques/s en el borde. Paso de
     * jugador andando; ni teletransportes (que fuerzan sync) ni camara quieta (que duerme el campo).
     */
    private static final double PERFIL_GIRO = 0.5;
    // [DELTA] 2026-10-19: 1 = primera persona (default), 3 = tercera persona atras. La tercera es
    // OBLIGATORIA para que el sombreado de MODELO (L1) sea visible en la foto: en primera persona el
    // jugador no se ve.
    private volatile int pendingPerson = 1;
    /** Lenin F0: cada cuantas ticks la caminata avanza un chunk (controla la tasa de demanda). */
    private volatile int pendingStep = 10;
    /** Lenin F0: contador de ticks de la caminata (hilo cliente). */
    private int liveWalkTick;
    /**
     * Lenin F0 (2026-10-18): margen de la guarda de flujo, medido contra la vista del server.
     * El jugador solo avanza si el chunk {@code playerX + 1 + LIVE_LOOKAHEAD_CHUNKS} ya esta
     * cargado EN EL CLIENTE. Con 2 NO muerde: el chunk +2 esta dentro de la vista del server
     * (radio 8) y siempre esta cargado => el cliente se teletransporta 1 chunk/tick, el server
     * no puede seguirlo y COLAPSA (`Can't keep up! 41 ticks behind` a los 3s; medido a step=1 y
     * step=2 -> TIMEOUT de 200s). Con el margen en el BORDE de la vista (6) el cliente no puede
     * ir mas alla de lo que el server ya genero => la velocidad de la caminata = la velocidad
     * real de generacion.
     */
    private static final int LIVE_LOOKAHEAD_CHUNKS = 6;
    /**
     * La caminata la conduce el SERVER (LiveBenchmark) cuando esto es true: mover al jugador
     * CLIENTE no puede autolimitarse (la vista de tracking del server sigue al jugador, asi que
     * el cliente siempre tiene el chunk de mas adelante). Ver LiveBenchmark.serverWalk().
     */
    private static final boolean LIVE_SERVER_WALK =
            !"false".equals(System.getProperty("organellium.live.serverwalk", "true"));
    /** Ticks en los que la caminata quedo ESPERANDO al mundo (el mundo es el limite). */
    private volatile int liveWalkBlockedTicks;
    /** Lenin F0: ultimo chunk X al que se movio al jugador (para no repetir el mismo paso). */
    private int liveLastChunkX = Integer.MIN_VALUE;
    /**
     * Render distance del cliente durante el pregen. NO es cosmetico:
     * IntegratedServer fija la view distance del server = max(2, options.renderDistance)
     * y ChunkMap hace clamp(player.requestedViewDistance, 2, serverViewDistance), asi que
     * este valor decide cuantos chunks del pregen se le MANDAN al cliente. Con 32 el
     * cliente recibe el area entera y sus hilos de mesh se comen el CPU del worldgen
     * (mismo JVM). Con 2 se ve una isla de ~5 chunks. Default 8: el terreno llena la
     * pantalla (la niebla tapa el borde) y el cliente solo procesa ~289 chunks.
     */
    private volatile int pendingView = DEFAULT_VIEW;
    /** Vista por defecto del pregen (ver {@link #pendingView}). */
    public static final int DEFAULT_VIEW = 8;
    /** FPS objetivo durante el pregen (el render thread es CPU del mismo JVM). */
    private static final int PREGEN_FPS = 30;

    /**
     * [DELTA] (2026-10-18) F1b.1: el costo del CLIENTE (render + mesh) como VARIABLE DE A/B.
     *
     * <p>Por que: la contencion esta CUANTIFICADA (parallelism x3,17 cuesta trabajo/chunk x1,72)
     * pero su CAUSA no estaba identificada. El microbench F0.1
     * (`scripts/perf/FillPrimitiveScaling.java`) descarto la jerarquia de memoria al footprint
     * real del chunk (escala 7,99x a 6 hilos) => el sospechoso vivo es SOBRESUSCRIPCION de CPU:
     * el pregen corre cliente (render + mesh) + server integrado + motor de luz + el pool de
     * worldgen en el MISMO JVM sobre 6 nucleos fisicos.</p>
     *
     * <p>Estos dos flags hacen del costo del cliente una variable del A/B INTERCALADO:
     * {@code -Dorganellium.bench.view=N} (render distance del cliente: decide cuantos chunks
     * meshea y dibuja) y {@code -Dorganellium.bench.fps=N} (limite de frames del render thread).
     * PISAN a proposito el valor del request y la constante: son instrumentos de MEDICION, no
     * features de producto (mismo criterio que {@code chunkjam}).</p>
     */
    private static final int FORCE_VIEW = Integer.getInteger("organellium.bench.view", -1);
    private static final int FORCE_FPS = Integer.getInteger("organellium.bench.fps", -1);

    /** Vista EFECTIVA del cliente (override de instrumento &gt; request). */
    private int effectiveView() {
        return FORCE_VIEW > 0 ? Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, FORCE_VIEW)) : pendingView;
    }

    /** FPS EFECTIVO del cliente (override de instrumento &gt; constante). */
    private int effectiveFps() {
        return FORCE_FPS >= 0 ? FORCE_FPS : PREGEN_FPS;
    }

    private boolean worldBootstrapped;
    /** [DELTA] 2026-10-19: traza one-shot de "el autopilot esta inerte" (no spamear por pantalla). */
    private boolean inertLogged;

    /**
     * [DELTA] 2026-10-19: el halt por "sin request" es OPT-IN. Ver {@code onScreenInit}.
     * El harness lo pasa; una corrida de JUEGO NORMAL no (y el juego no se cierra).
     */
    private static final boolean EXPECT_BENCHMARK =
            Boolean.getBoolean("organellium.benchmark.expected");

    // [FIX 2026-10-18] REQUEST AUSENTE = ERROR, NO ESPERA INFINITA.
    // SINTOMA (medido): una corrida se quedo en la pantalla de titulo para siempre. El log no tenia
    // NI UNA mencion del request (ni "request loaded" ni "consumed") y el jstack mostraba al Render
    // thread en `limitDisplayFPS` con el servidor integrado SIN ARRANCAR: `onScreenInit` no armaba
    // nada porque `pendingMode` seguia null.
    // CAUSA: `benchmark-request.txt` es UN archivo compartido y el harness lo lee en la pantalla de
    // titulo. Cualquier otra instancia del cliente que quede viva (un kill que no reapeo bien) se
    // sienta en el titulo y se COME el request del run siguiente, que entonces no arma nunca.
    // El runner ya sabe leer esta situacion ("una corrida SIN DONE no es un dato: es un fallo de
    // arranque"), pero no la alcanzaba porque el cliente no moria: se quedaba esperando.
    // => Un request ausente es un ERROR DE CONFIGURACION: se grita y se sale con codigo != 0.
    // Se da una ventana de gracia (no un contador puro) por si el archivo tarda en aparecer: si
    // armamos al instante en el caso normal, la gracia no cuesta nada (^o^)
    private static final long ARM_GRACE_NS = 30_000_000_000L;
    private static final int ARM_MIN_ATTEMPTS = 3;
    private int armAttempts;
    private long armDeadlineNs;
    private volatile boolean started;
    private volatile boolean exiting;
    private volatile boolean viewDriftWarned;
    /** true si el cliente se pauso (ESC) durante el run: la corrida queda invalida. */
    private volatile boolean pauseDetected;
    // [DELTA] BANCO (2026-12-21): tamano de ventana esperado del run y aviso de drift. (o_-)
    private int ventanaW = -1;
    private int ventanaH = -1;
    private volatile boolean ventanaDriftWarned;
    private volatile long startNanos;
    private volatile long timeoutSec = MIN_TIMEOUT_SEC;

    public static BenchmarkAutoPilot getInstance() {
        return INSTANCE;
    }

    private BenchmarkAutoPilot() {
    }

    public boolean isStarted() {
        return started;
    }

    /**
     * Ticks en los que la caminata quedo esperando al mundo (guarda de flujo del modo live).
     * Es la senal directa de que la GENERACION es el limite del movimiento.
     */
    public int liveWalkBlockedTicks() {
        return liveWalkBlockedTicks;
    }

    /**
     * Loads the harness request file. The file presence is the authoritative signal
     * for benchmark mode (no dependence on Gradle daemon / system-property propagation).
     */
    private boolean loadRequestFile() {
        // [DELTA] (2026-10-29) PRUEBAS MANUALES: con `-Dorganellium.benchmark.expected=false` (lo pasa
        // `scripts/run-client-normal.bat`) el harness no LEE el request y el cliente no se cierra solo
        // mientras se mira un cambio a mano. La bandera ya gobernaba el halt por "sin request"; aqui
        // gobierna ademas la lectura, que es lo que hacia que una sesion manual se auto-cerrase.
        //
        // POR QUE UNA BANDERA Y NO UN CORTE FIJO: el banco de paisaje y los gates SI necesitan el
        // harness; con el corte incondicional se quedan sin escena y el sintoma que se ve es "no hubo
        // captura", no "el harness esta apagado". (o_o)
        //
        // [DELTA] (2026-10-29, noche) SOLO SE APAGA CON UN `false` EXPLICITO, NO POR AUSENCIA.
        // MEDIDO: una corrida del banco (master-test, modo `lod`) se quedo ATASCADA EN EL MENU. El
        // log decia "Benchmark autopilot INERTE: no hay benchmark-request.txt", y el request ESTABA
        // escrito en `run/`: lo que faltaba era la PROPIEDAD. La cache de configuracion de Gradle la
        // habia perdido (`ORG_GRADLE_PROJECT_organellium_benchmark_expected was removed`), asi que
        // `Boolean.getBoolean` daba false y este metodo salia antes de mirar el fichero. Con
        // `!EXPECT_BENCHMARK` la ausencia de la propiedad se comportaba como "harness apagado", que
        // es lo contrario de lo que dice el contrato de arriba: la presencia del fichero es la senal
        // autoritativa. Ahora la ausencia de propiedad NO apaga nada; solo un `false` explicito lo
        // hace, que es lo unico que necesita una sesion manual. (x_x)
        if ("false".equals(System.getProperty("organellium.benchmark.expected"))) {
            return false;
        }

        if (pendingMode != null) {
            return true;
        }
        // [DELTA] (2026-10-29) EL REQUEST SE BUSCA EN VARIAS RUTAS. Medido: el cliente arranca con
        // `--gameDir .` y su CWD cambia segun la tarea (runClient vs gametest vs IDE), asi que
        // asumir `gameDirectory` deja el autopilot INERTE con el fichero donde uno juraria que esta
        // (dos intentos, dos rutas, "no hay" en ambas). En vez de adivinar el CWD, se prueban los
        // candidatos en orden y se usa el primero que exista.
        File req = null;

        for (File candidate : new File[] {
                new File(Minecraft.getInstance().gameDirectory, "benchmark-request.txt"),
                new File("benchmark-request.txt"),
                new File(new File(System.getProperty("user.dir", ".")), "benchmark-request.txt"),
                new File(new File(Minecraft.getInstance().gameDirectory, "run"), "benchmark-request.txt")}) {

            if (candidate.isFile()) {
                req = candidate;
                LOGGER.info("Benchmark request encontrado en {}", candidate.getAbsolutePath());
                break;
            }
        }

        if (req == null) {
            req = new File(Minecraft.getInstance().gameDirectory, "benchmark-request.txt");
        }
        if (!req.isFile()) {
            LOGGER.debug("No benchmark request file found at {}", req);
            return false;
        }
        try {
            String mode = null;
            Integer radius = null;
            Integer view = null;
            Long seed = null;
            Integer sec = null;
            Integer edits = null;
            Integer ticks = null;
            Integer step = null;
            boolean regen = false;
            // [DELTA] 2026-10-19: claves del modo `screenshot`.
            String outdir = null;
            String shot = null;
            Long daytime = null;
            String cam = null;
            Integer wait = null;
            Integer shots = null;
            Integer shotstep = null;
            Integer person = null;
            Integer settle = null;
            String[] cmds = null;
            String[] camseq = null;
            // [DELTA] (2026-10-30) El modo de juego del jugador (se aplica antes del `tp`).
            String gamemode = null;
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
                    case "radius" -> {
                        try {
                            radius = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "view" -> {
                        try {
                            view = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "seed" -> {
                        try {
                            seed = Long.parseLong(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "sec" -> {
                        try {
                            sec = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "edits" -> {
                        try {
                            edits = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "ticks" -> {
                        try {
                            ticks = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "step" -> {
                        try {
                            step = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "regen" -> regen = val.equalsIgnoreCase("true");
                    // [DELTA] 2026-10-19: modo `screenshot`.
                    case "outdir" -> outdir = val;
                    case "shot" -> shot = val;
                    case "cam" -> cam = val;
                    case "daytime" -> {
                        try {
                            daytime = Long.parseLong(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "wait" -> {
                        try {
                            wait = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "shots" -> {
                        try {
                            shots = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "shotstep" -> {
                        try {
                            shotstep = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    case "person" -> {
                        try {
                            person = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    // [DELTA] 2026-10-19: la escena del test (ver pendingCmds).
                    case "cmds" -> {
                        if (!val.isBlank()) {
                            cmds = val.split(";");
                        }
                    }
                    // [DELTA] 2026-10-19: SECUENCIA DE CAMARAS (una por foto). El pedido del General:
                    // "toma fotos de distintos angulos en un mismo test para ver que se mantengan y no
                    // haya fluctuacion". Con `cam` solo se podia fijar UNA camara => todas las fotos
                    // eran del mismo punto y no se podia (a) mirar el mundo desde varios angulos ni
                    // (b) medir la FLUCTUACION (la misma camara dos veces, separadas en el tiempo).
                    // Formato: `camseq=x1 y1 z1 yaw pitch;x2 y2 z2 yaw pitch;...` (la camara de la foto i
                    // es la i de la lista; si sobran fotos, se repite la ultima).
                    case "camseq" -> {
                        if (!val.isBlank()) {
                            camseq = val.split(";");
                        }
                    }
                    // [DELTA] (2026-10-30) El modo de juego (spectator/creative/...) se aplica
                    // en el estado 0, ANTES del `tp` => el jugador nunca cae desde lo alto.
                    case "gamemode" -> {
                        if (!val.isBlank()) {
                            gamemode = val.trim();
                        }
                    }
                    case "settle" -> {
                        try {
                            settle = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    default -> {
                    }
                }
            }
            // W4.1 (2026-10-08): modo lightstress - bootstrap del mundo + loop de
            // ediciones de luz (medicion de gameplay, ver worldgen/light/LightStress).
            if ("lightstress".equalsIgnoreCase(mode)) {
                this.pendingMode = "lightstress";
                this.pendingSeed = seed;
                this.pendingRegen = regen;
                this.pendingSec = sec != null ? Math.max(5, Math.min(600, sec)) : 60;
                this.pendingEdits = edits != null ? Math.max(1, Math.min(64, edits)) : 6;
                if (view != null) {
                    this.pendingView = Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, view));
                }
                this.timeoutSec = this.pendingSec + 180L;
                LOGGER.info("Benchmark lightstress request loaded: sec={} edits={} view={} seed={} timeout={}s",
                        this.pendingSec, this.pendingEdits, this.pendingView, seed, this.timeoutSec);
                consumeRequestFile(req);
                return true;
            }
            // Lenin F0 (2026-10-16): modo `live` - generacion NORMAL (demanda de jugador real),
            // runs CORTAS. NO usa el driver de pregen (que aplana el gradiente de niveles).
            // Diseno: docs/architecture/lenin-harness.md.
            if ("live".equalsIgnoreCase(mode)) {
                this.pendingMode = "live";
                this.pendingSeed = seed;
                this.pendingRegen = regen;
                this.pendingTicks = ticks != null ? Math.max(40, Math.min(6000, ticks)) : 400;
                this.pendingStep = step != null ? Math.max(1, Math.min(200, step)) : 10;
                if (view != null) {
                    this.pendingView = Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, view));
                }
                this.timeoutSec = this.pendingTicks / 20L + 180L;
                LOGGER.info("Benchmark live request loaded: ticks={} step={} view={} seed={} timeout={}s",
                        this.pendingTicks, this.pendingStep, this.pendingView, seed, this.timeoutSec);
                consumeRequestFile(req);
                return true;
            }
            // [DELTA] 2026-10-19: modo `screenshot` - captura COMPARABLE para el trabajo visual.
            // Fija HORA y CAMARA con comandos vanilla (el mundo del harness tiene allowCommands=true)
            // => misma seed + misma hora + misma camara: dos configs distintas se pueden comparar.
            if ("screenshot".equalsIgnoreCase(mode)) {
                this.pendingMode = "screenshot";
                this.pendingSeed = seed;
                this.pendingRegen = regen;
                if (outdir != null && !outdir.isBlank()) {
                    this.pendingShotDir = new java.io.File(outdir);
                }
                if (shot != null && !shot.isBlank()) {
                    this.pendingShotName = shot;
                }
                if (daytime != null) {
                    this.pendingDaytime = ((daytime % 24000L) + 24000L) % 24000L;
                }
                if (cam != null && !cam.isBlank()) {
                    this.pendingCam = cam;
                }
                if (gamemode != null && !gamemode.isBlank()) {
                    this.pendingGamemode = gamemode;
                }
                // [DELTA] 2026-10-19: la secuencia de camaras (una por foto). Si viene, MANDA sobre
                // `cam`: la foto i se toma desde la camara i de la lista.
                this.pendingCamSeq = camseq != null ? camseq : new String[0];
                this.pendingWait = wait != null ? Math.max(20, Math.min(3600, wait)) : 120;
                this.pendingShots = shots != null ? Math.max(1, Math.min(24, shots)) : 3;
                this.pendingShotStep = shotstep != null ? Math.max(1, Math.min(600, shotstep)) : 20;
                this.pendingPerson = person != null ? (person == 3 ? 3 : 1) : 1;
                // [DELTA] 2026-10-19: la escena + su asentamiento (ver pendingCmds / pendingSettle).
                if (cmds != null) {
                    this.pendingCmds = cmds;
                }
                this.pendingSettle = settle != null ? Math.max(0, Math.min(3600, settle)) : 80;
                // Vista por defecto MAS GRANDE que en el pregen: aca la vista no es un confounder de
                // tasa, es lo que se VE en la foto. 12 chunks dan paisaje sin matar el mesh.
                this.pendingView = view != null ? Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, view)) : 12;
                this.timeoutSec = (this.pendingWait + this.pendingCmds.length + this.pendingSettle
                        + (long) this.pendingShots * this.pendingShotStep) / 20L + 180L;
                LOGGER.info("Benchmark screenshot request loaded: name={} dir={} daytime={} cam={} "
                                + "wait={} cmds={} settle={} shots={} step={} view={} seed={} timeout={}s",
                        this.pendingShotName, this.pendingShotDir, this.pendingDaytime, this.pendingCam,
                        this.pendingWait, this.pendingCmds.length, this.pendingSettle,
                        this.pendingShots, this.pendingShotStep, this.pendingView,
                        seed, this.timeoutSec);
                consumeRequestFile(req);
                return true;
            }
            // [DELTA] (2026-11-14) modo `perfil` - sesion LARGA e ILUMINADA para el medidor `[perfil]`.
            //
            // POR QUE EXISTE: la primera corrida del medidor duro 48,8 s y midio la CARGA DEL MUNDO
            // (24-83 fps, `resto` = 80-92 %). Eso no dice como va el juego: lo dice una escena con
            // luces, la camara moviendose y minutos de sesion. La escena la construye el request
            // (`cmds=`) y el barrido lo hace este modo.
            if ("perfil".equalsIgnoreCase(mode)) {
                this.pendingMode = "perfil";
                this.pendingSeed = seed;
                this.pendingRegen = regen;
                if (cam != null && !cam.isBlank()) {
                    this.pendingCam = cam;
                }
                if (gamemode != null && !gamemode.isBlank()) {
                    this.pendingGamemode = gamemode;
                }
                if (cmds != null) {
                    this.pendingCmds = cmds;
                }
                if (daytime != null) {
                    this.pendingDaytime = ((daytime % 24000L) + 24000L) % 24000L;
                }
                this.pendingWait = wait != null ? Math.max(20, Math.min(3600, wait)) : 120;
                this.pendingSettle = settle != null ? Math.max(0, Math.min(3600, settle)) : 80;
                this.perfilSec = sec != null ? Math.max(10, Math.min(600, sec)) : 120;
                // Vista de JUEGO, no de foto: 8 chunks es lo que se juega en esta maquina y lo que el
                // mundo del banco ya tiene pregenerado.
                this.pendingView = view != null ? Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, view)) : 8;
                this.timeoutSec = (this.pendingWait + this.pendingCmds.length + this.pendingSettle
                        + (long) this.perfilSec * 20L) / 20L + 180L;
                LOGGER.info("Benchmark perfil request loaded: sec={} wait={} cmds={} settle={} view={} "
                                + "seed={} timeout={}s (sin capturas: una foto fuerza sync de GPU)",
                        this.perfilSec, this.pendingWait, this.pendingCmds.length, this.pendingSettle,
                        this.pendingView, seed, this.timeoutSec);
                consumeRequestFile(req);
                return true;
            }
            if ("pregen".equalsIgnoreCase(mode) && radius != null) {
                this.pendingMode = "pregen";
                this.pendingRadius = radius;
                this.pendingSeed = seed;
                this.pendingRegen = regen;
                if (view != null) {
                    this.pendingView = Math.max(2, Math.min(team.visceral.organellium.render.DistanciaVista.MAX, view));
                }
                this.timeoutSec = computeTimeout(radius);
                LOGGER.info("Benchmark pregen request loaded: radius={} view={} seed={} regen={} timeout={}s",
                        radius, this.pendingView, seed, regen, this.timeoutSec);
                consumeRequestFile(req);
                return true;
            }
            LOGGER.warn("Benchmark request file {} unsupported (mode={}); supported: mode=pregen, "
                    + "mode=lightstress, mode=live, mode=screenshot, mode=perfil "
                    + "(flight/teleport removed 2026-09-19)",
                    req, mode);
        } catch (IOException e) {
            LOGGER.error("Could not read benchmark request file {}", req, e);
        }
        return false;
    }

    /**
     * Consume-on-delete: borra el request file tras leerlo (leccion W2.5: un request
     * huerfano en run/ contamina la siguiente sesion que comparta directorio).
     */
    private void consumeRequestFile(File req) {
        try {
            Files.deleteIfExists(req.toPath());
            LOGGER.info("Benchmark request file consumed (deleted): {}", req);
        } catch (IOException e) {
            LOGGER.warn("Could not delete consumed benchmark request file {}", req, e);
        }
    }

    /** Timeout generoso: asume >= 10 chunks/s. Solo red de seguridad. */
    private static long computeTimeout(int radius) {
        long side = 2L * radius + 1L;
        long total = side * side;
        return Math.max(MIN_TIMEOUT_SEC, total / 10L + 300L);
    }

    /**
     * Bootstraps a world with a fixed seed so both sides of the A/B generate the
     * exact same terrain. Fired from the title screen once the request is armed.
     */
    @SubscribeEvent
    public void onScreenInit(ScreenEvent.Init.Post event) {
        if (worldBootstrapped) {
            return;
        }
        if (!(event.getScreen() instanceof TitleScreen || event.getScreen() instanceof AccessibilityOnboardingScreen)) {
            return;
        }
        // [DELTA] P7 (2026-10-20): EL MUNDO QUE SE ABRE AL ARRANCAR (-Dorg.world=<nombre>) lo abre
        // ahora `LightTestRunner` (la misma clase que monta la escena de la prueba de luz): aqui
        // solo se lee el request del arnés. (Dos caminos para abrir el mundo se pisaban.)
        if (pendingMode == null) {
            loadRequestFile();
        }
        if (pendingMode == null) {
            // [FIX 2026-10-18] Sin request NO se espera infinito: se grita y se sale.
            // Antes: `return;` a secas => el cliente se quedaba en el titulo para siempre, el run
            // consumia el timeout entero y el log no decia NADA (la peor combinacion: silencio).
            armAttempts++;
            if (armAttempts == 1) {
                armDeadlineNs = System.nanoTime() + ARM_GRACE_NS;
            }
            // [DELTA] 2026-10-19: EL HALT ES OPT-IN (`-Dorganellium.benchmark.expected=true`).
            //
            // MEDIDO, y es un bug de PRODUCTO: el halt incondicional mataba el juego a los ~30 s de
            // pantalla de titulo cuando NO habia request. O sea: **abrir el mod para jugar normal
            // cerraba el juego solo**, con un ERROR que hablaba de "otra instancia del cliente" (un
            // diagnostico de harness) en la cara de un jugador. El halt existia para que el harness
            // fallara RAPIDO en vez de esperar el timeout: eso es utilidad del INSTRUMENTO, asi que
            // ahora la pide el instrumento (lo pasa `scripts/light_shot.ps1` y los scripts de A/B).
            if (EXPECT_BENCHMARK && armAttempts >= ARM_MIN_ATTEMPTS && System.nanoTime() >= armDeadlineNs) {
                LOGGER.error("BENCHMARK SIN REQUEST: no hay benchmark-request.txt en {} tras {} intentos "
                                + "de pantalla de titulo. NO se espera mas (antes esto colgaba para siempre). "
                                + "Causa tipica: OTRA instancia del cliente estaba viva y consumio el archivo "
                                + "(un kill que no reapeo bien). Revisar procesos del juego antes de re-lanzar.",
                        Minecraft.getInstance().gameDirectory, armAttempts);
                Runtime.getRuntime().halt(2);
            }
            if (!inertLogged) {
                inertLogged = true;
                LOGGER.info("Benchmark autopilot INERTE: no hay benchmark-request.txt en {} => corrida de "
                                + "JUEGO NORMAL (el juego NO se cierra; el autopilot no toca nada). "
                                + "Para un run de harness: crear el request o pasar -Dorganellium.benchmark.expected=true.",
                        Minecraft.getInstance().gameDirectory);
            }
            return;
        }
        worldBootstrapped = true;

        long seed = DEFAULT_SEED;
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
        // regen=true borra el mundo persistido -> worldgen fresco pre-entrada.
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
            mc.createWorldOpenFlows().openWorld(levelName, () -> {
            });
            LOGGER.info("Benchmark world opened (existing, reuse): name={} seed={}", levelName, seed);
        } else {
            LevelSettings settings = new LevelSettings(levelName, GameType.CREATIVE, false, Difficulty.PEACEFUL, true,
                    new GameRules(), WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(settings.levelName(), settings,
                    new WorldOptions(seed, true, false), registry ->
                            registry.registryOrThrow(Registries.WORLD_PRESET)
                                    .getHolderOrThrow(WorldPresets.NORMAL).value().createWorldDimensions(),
                    messageScreen);
            LOGGER.info("Benchmark world created (fresh): name={} seed={} (NORMAL preset)", levelName, seed);
        }
    }

    /** Client tick: arm the driver once the world is ready, then poll until DONE. */
    /**
     * [DELTA] 2026-10-19: modo {@code screenshot}. Maquina de estados de 4 pasos:
     * <ol>
     *   <li><b>armar</b>: fija la hora ({@code time set}) y la camara ({@code tp @s x y z yaw pitch})
     *       con comandos vanilla - el mundo del harness tiene {@code allowCommands=true} -, y sube la
     *       vista del cliente (en este modo la vista no es confounder de tasa: es lo que se VE).</li>
     *   <li><b>esperar</b>: {@code wait} ticks. No es ceremonia: el mesh de los chunks se sube por
     *       frames y una foto antes de eso sale con agujeros.</li>
     *   <li><b>disparar</b>: {@code shots} capturas, una cada {@code shotstep} ticks.</li>
     *   <li><b>salir</b>: corta el cliente como los otros modos del harness.</li>
     * </ol>
     *
     * <p><b>Camara por defecto</b>: si no se pasa {@code cam}, se usa la posicion del jugador
     * elevada sobre la SUPERFICIE real del terreno (heightmap WORLD_SURFACE) mirando con un poco de
     * picado. Como la seed es fija, el spawn es el mismo en las dos configs => la camara tambien.</p>
     */
    private void runScreenshotMode(Minecraft mc) {
        if (exiting) {
            return;
        }
        if ((System.nanoTime() - startNanos) / 1_000_000_000L > timeoutSec) {
            exiting = true;
            LOGGER.warn("Benchmark screenshot TIMEOUT after {}s - exiting anyway.", timeoutSec);
            exitClient();
            return;
        }
        switch (shotState) {
            case 0 -> {
                if (pendingShotDir != null) {
                    ScreenshotCapture.setParentDir(pendingShotDir);
                }
                team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
                if (mc.player != null && mc.player.connection != null && mc.level != null) {
                    // Persona: la tercera es lo que hace VISIBLE el sombreado de modelo (L1).
                    // [DELTA] (2026-10-30) NUBES FUERA EN LAS CAPTURAS DE DIAGNOSTICO. Pedido del
                    // General y con razon: la capa de nubes (y=192) son losas blancas que se
                    // confunden con geometria y han costado tres diagnosticos equivocados ("eso
                    // blanco es el LOD"). Va por propiedad y NO por defecto, para no mover las
                    // capturas historicas. (x_x)
                    if (Boolean.getBoolean("organellium.shot.sinNubes")) {
                        mc.options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
                    }
                    mc.options.setCameraType(pendingPerson == 3
                            ? net.minecraft.client.CameraType.THIRD_PERSON_BACK
                            : net.minecraft.client.CameraType.FIRST_PERSON);
                    mc.player.connection.sendCommand("time set " + pendingDaytime);
                    // [DELTA] (2026-10-30) EL MODO DE JUEGO ANTES DEL `tp`: en espectador el
                    // jugador no cae desde los 90 bloques de altura y la camara queda quieta para
                    // la foto. (El pedido del General: "desde el inicio".)
                    if (pendingGamemode != null && !pendingGamemode.isBlank()) {
                        mc.player.connection.sendCommand("gamemode " + pendingGamemode);
                    }
                    String cam = pendingCam;
                    // [DELTA] MERMA (2026-12-22): con `camseq` la camara inicial es la primera
                    // de la secuencia, no la default del spawn; si no, el auto-cam pisa la foto. (o_-)
                    if (pendingCamSeq.length > 0 && (cam == null || cam.isBlank())) {
                        cam = pendingCamSeq[0].trim();
                    }
                    if (cam == null || cam.isBlank()) {
                        // Superficie REAL en la columna del spawn + 30: medido en la primera captura
                        // que +8 dejaba la camara DENTRO del bosque (no se veia ni el terreno ni el
                        // cielo). +30 queda por encima del dosel => paisaje legible.
                        // [DELTA] (2026-10-29) ALTURA y PITCH por -D: para comprobar el LOD hay que
                        // mirar el HORIZONTE (pitch ~0) y desde alto, no el dosel de al lado. El
                        // default sigue siendo el de siempre (30/25) para no mover las capturas
                        // historicas. (o_-)
                        int bx = mc.player.getBlockX();
                        int bz = mc.player.getBlockZ();
                        int sy = mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, bx, bz);
                        int altura = Integer.getInteger("organellium.shot.altura", 30);
                        int pitch = Integer.getInteger("organellium.shot.pitch", 25);
                        cam = String.format(java.util.Locale.ROOT, "%d %d %d 45 %d", bx, sy + altura, bz, pitch);
                    }
                    camMandada = cam;             // T14: se guarda para verificarla y repetirla
                    mc.player.connection.sendCommand("tp @s " + cam);
                    // [DELTA] 2026-10-19: item en la MANO por propiedad de test. Es lo unico que hace
                    // VISIBLE la luz dinamica (L4) en una captura: sin fuente en la mano no hay termino.
                    // Va por -D y no por request para no ensuciar el formato del harness.
                    String hand = System.getProperty("organellium.shot.hand", "");
                    if (!hand.isBlank()) {
                        mc.player.connection.sendCommand(
                                "item replace entity @s weapon.mainhand with " + hand);
                    }
                    // [DELTA] 2026-10-19: el comando de test (`organellium.shot.particles`, que
                    // ejecuta CUALQUIER comando: setblock, summon, particle, fill...) se manda UNA
                    // sola vez, en el estado 2 (ver abajo), justo antes del disparo. Se saco el envio
                    // de aca porque ocurria ANTES de la espera larga (120 ticks): las particulas
                    // morian mucho antes de la foto, y con el separador `_` el comando salia roto.
                    LOGGER.info("[Shot] armado: hora={} cam={} wait={} shots={} step={} dir={}",
                            pendingDaytime, cam, pendingWait, pendingShots, pendingShotStep,
                            ScreenshotCapture.parentDir().getAbsolutePath());
                } else {
                    LOGGER.warn("[Shot] sin jugador/nivel todavia: se espera un tick mas");
                    return;
                }
                shotTick = 0;
                shotIndex = 0;
                shotState = 1;
            }
            case 1 -> {
                if (++shotTick >= pendingWait) {
                    shotTick = 0;
                    shotState = 2;
                }
            }
            // [DELTA] 2026-10-19: LA ESCENA -- un comando vanilla por tick, en orden.
            case 2 -> {
                // [DELTA] 2026-10-19 (tarde): EL MARCADOR `wait N` (N ticks SIN mandar nada).
                // POR QUE HACE FALTA: la escena necesita que el mundo EXISTA antes de construirla.
                // Con un comando por tick, el `tp` y el `fill` van pegados (1 tick = 50 ms) => el
                // servidor todavia no ha cargado el chunk => `No blocks were filled` => la ESCENA NO
                // SE CONSTRUYE => la foto mide el mundo por defecto (y el worldgen que sigue
                // generando durante las fotos => una fluctuacion que NO es de la luz). Con `wait 40`
                // (2 s) entre el `tp` y los `fill`, el chunk ya esta cargado.
                if (waitTicks > 0) {
                    waitTicks--;
                } else if (shotTick < pendingCmds.length) {
                    String cmd = pendingCmds[shotTick].trim();
                    if (cmd.regionMatches(true, 0, "wait ", 0, 5)) {
                        // El marcador NO se manda: solo consume ticks.
                        try {
                            waitTicks = Math.max(0, Integer.parseInt(cmd.substring(5).trim()));
                        } catch (NumberFormatException ignored) {
                            waitTicks = 0;
                        }
                        shotTick++;
                    } else {
                        if (!cmd.isEmpty() && mc.player != null && mc.player.connection != null) {
                            mc.player.connection.sendCommand(cmd);
                        }
                        shotTick++;
                    }
                } else {
                    LOGGER.info("[Shot] escena aplicada: {} comandos", pendingCmds.length);
                    shotTick = 0;
                    shotState = 3;
                }
            }
            // [DELTA] 2026-10-19: ASENTAMIENTO -- la recoleccion de emisores es amortizada.
            case 3 -> {
                if (++shotTick >= pendingSettle) {
                    shotTick = 0;
                    camReintentosDisparo = 0;      // [DELTA] 2026-11-22: cada foto tiene sus reintentos (o_-)
                    shotState = 4;
                }
            }
            case 4 -> {
                // [DELTA] 2026-10-19: la CAMARA DE ESTA FOTO. Con `camseq` la camara se cambia en
                // CADA foto (una por foto de la lista) => el test puede (a) mirar el mundo desde
                // varios angulos en la MISMA corrida y (b) repetir la misma camara dos veces para
                // medir la FLUCTUACION (si la luz fluctua, las dos PNG no coinciden).
                // El `tp` se manda al PRINCIPIO del paso y la foto se toma al FINAL => la camara tiene
                // `pendingShotStep` ticks para asentarse (si no, la foto sale con la camara en
                // movimiento => el diff mide el movimiento, no la luz).
                // [DELTA] T14: para `cam=` (sin `camseq`) la camara se RE-MANDA aqui, con el mundo ya
                // cargado y `pendingShotStep` ticks para asentarse. Era el unico sitio donde podia
                // perderse sin que nadie lo notara.
                if (shotTick == 0 && pendingCamSeq.length == 0 && camMandada != null
                        && mc.player != null && mc.player.connection != null) {
                    if (!camaraAplicada() && camReintentos < 2) {
                        camReintentos++;
                        // [DELTA] 2026-11-22: la posicion y el MODO, no solo el aviso. Sin el modo,
                        // "el tp no se aplico" y "el jugador se movio despues" son la misma foto
                        // (landmine 131: el valor efectivo tiene que salir en el log). (o_-)
                        LOGGER.warn("[Shot] la camara no estaba aplicada al empezar el paso"
                                        + " (jugador en {} {} {}, modo {}, enSuelo={}); reintento {}",
                                mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                                mc.gameMode.getPlayerMode(), mc.player.onGround(), camReintentos);
                    }
                    mc.player.connection.sendCommand("time set " + pendingDaytime);
                    mc.player.connection.sendCommand("tp @s " + camMandada);
                }
                if (shotTick == 0 && pendingCamSeq.length > 0 && mc.player != null
                        && mc.player.connection != null) {
                    int ci = Math.min(shotIndex, pendingCamSeq.length - 1);
                    String c = pendingCamSeq[ci].trim();
                    if (!c.isEmpty()) {
                        // [DELTA] MERMA (2026-12-22): validar y reintentar la camara DE ESTA foto. (o_-)
                        camMandada = c;
                        // [DELTA] 2026-10-19: se RE-FIJA LA HORA en cada foto. Sin esto, el sol se mueve
                        // entre las fotos => la sombra del sol se desplaza => el diff entre dos fotos de
                        // la MISMA camara mide el movimiento del sol, no la fluctuacion de la luz.
                        mc.player.connection.sendCommand("time set " + pendingDaytime);
                        mc.player.connection.sendCommand("tp @s " + c);
                        LOGGER.info("[Shot] camara {} -> {}", shotIndex, c);
                    }
                }
                // [DELTA] 2026-10-19: las particulas se mandan UNA SOLA VEZ por foto, al empezar el
                // estado. Antes las mandaba cada tick: con count alto eso es un FLOOD de particulas y
                // el General lo sintio como lag (medido en vivo). Una sola vez alcanza: quedan vivas
                // durante la espera corta que sigue antes del disparo.
                if (shotTick == 0) {
                    String particles = System.getProperty("organellium.shot.particles", "").replace('+', ' ');
                    if (!particles.isBlank() && mc.player != null && mc.player.connection != null) {
                        mc.player.connection.sendCommand(particles);
                    }
                }
                if (++shotTick >= pendingShotStep) {
                    // [DELTA] 2026-11-22 (ver `camReintentosDisparo`): UNA FOTO CON LA CAMARA EN OTRO
                    // SITIO NO ES UNA MEDIDA. Antes se avisaba y se disparaba igual; como la puerta
                    // tumba la corrida, el resultado era un banco que a veces no entrega nada y un
                    // PNG que nadie debe mirar. Ahora se re-manda el `tp` y se alarga la espera.
                    if (!camaraAplicada() && camMandada != null && mc.player != null
                            && mc.player.connection != null
                            && camReintentosDisparo < CAM_REINTENTOS_DISPARO) {
                        camReintentosDisparo++;
                        LOGGER.warn("[Shot] la camara no esta aplicada AL DISPARAR (pedida {}, jugador en"
                                        + " {} {} {}, modo {}, enSuelo={}); se re-manda el tp y se esperan"
                                        + " {} ticks (intento {}/{})",
                                camMandada, mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                                mc.gameMode.getPlayerMode(), mc.player.onGround(),
                                CAM_ESPERA_REINTENTO, camReintentosDisparo, CAM_REINTENTOS_DISPARO);
                        mc.player.connection.sendCommand("time set " + pendingDaytime);
                        mc.player.connection.sendCommand("tp @s " + camMandada);
                        // Se queda a CAM_ESPERA_REINTENTO ticks del disparo (el ++ de arriba ya conto
                        // este tick, asi que se recoloca en vez de volver a 0). (o_-)
                        shotTick = Math.max(0, pendingShotStep - CAM_ESPERA_REINTENTO);
                        return;
                    }
                    shotTick = 0;
                    // [DELTA] (2026-10-29) NINGUNA PANTALLA EN LA FOTO. Medido: una captura salio con
                    // el menu de Opciones encima (el cliente arrastraba la pantalla de una sesion
                    // manual) y el PNG no servia para juzgar nada. Se cierra en el ULTIMO tick antes
                    // del disparo: cerrarla antes deja tiempo a que cualquier cosa la vuelva a abrir.
                    if (mc.screen != null) {
                        mc.setScreen(null);
                    }
                    // [DELTA] T14: ULTIMA verificacion antes del disparo. Una foto con la camara en otro
                    // sitio no es una medida: se dice en el log y los verificadores la tumban.
                    if (!camaraAplicada()) {
                        LOGGER.error("[Shot] FALLO: la camara no se aplico (pedida {}, jugador en {} {} {})"
                                        + " => la foto NO vale",
                                camMandada, mc.player == null ? "?" : mc.player.getX(),
                                mc.player == null ? "?" : mc.player.getY(),
                                mc.player == null ? "?" : mc.player.getZ());
                    }
                    String name = pendingShots > 1 ? pendingShotName + "-" + shotIndex : pendingShotName;
                    ScreenshotCapture.grab(name);
                    if (++shotIndex >= pendingShots) {
                        shotState = 5;
                    }
                }
            }
            default -> {
                exiting = true;
                LOGGER.info("Benchmark screenshot complete - exiting for harness.");
                exitClient();
            }
        }
    }

    /**
     * [DELTA] (2026-11-14) modo {@code perfil}: la sesion que SI concluye.
     *
     * <p><b>QUE HACE</b>: arma la camara (hora, modo de juego, vista), construye la ESCENA con los
     * comandos del request (luces de colores, lava, antorchas, pared blanca y mobs), deja asentar, y
     * despues barre la camara en una orbita de {@link #PERFIL_RADIO} bloques durante
     * {@code sec} segundos midiendo con la sonda {@code [perfil]}. Al terminar, sale.</p>
     *
     * <p><b>POR QUE ORBITA Y NO ROTA</b>: el composito duerme cuando nada cambia ({@code originMoved}),
     * asi que una camara que solo gira deja el campo dormido y la sesion mediria 0,02 ms de luz. Mover
     * la camara mueve la caja: hornea, sube emisores y despierta splat y blur.</p>
     *
     * <p><b>POR QUE NO CAPTURA</b>: cada captura fuerza una sincronizacion con la GPU y el medidor mide
     * justo el intervalo del frame => una foto seria un pico artificial en {@code max}.</p>
     *
     * <p><b>POR QUE REINICIA LA SONDA</b> ({@link team.visceral.organellium.render.sonda.Perfil#reiniciar()}):
     * sin eso la sesion mide tambien la carga del mundo (479 ms medidos con {@code campo=151}) y el p50
     * de 3 minutos queda contaminado por los primeros 20 segundos.</p>
     */
    /**
     * [DELTA] BANCO (2026-12-21): mueve la camara en la MISMA orbita que el barrido. Se usa durante
     * la carga/asentamiento: con la camara quieta el grafo no se actualiza y los chunks se construyen
     * DENTRO del barrido (medido: vis/f 131 -> 1716 en vista 20), asi que un barrido de 10 s mediria
     * sobre todo la carga. (o_-)
     */
    private void orbitarPerfil(Minecraft mc, int tick) {
        double ang = Math.toRadians(tick * PERFIL_GIRO);
        double x = perfilCx + PERFIL_RADIO * Math.cos(ang);
        double z = perfilCz + PERFIL_RADIO * Math.sin(ang);
        double y = perfilCy + 2.0 * Math.sin(ang * 0.5);
        mc.player.setPos(x, y, z);
        mc.player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
        float yaw = (float) Math.toDegrees(Math.atan2(-(perfilCx - x), perfilCz - z));
        float pitch = (float) (-10.0 + 8.0 * Math.sin(ang * 0.7));
        mc.player.setYRot(yaw);
        mc.player.setXRot(pitch);
        mc.player.yRotO = yaw;
        mc.player.xRotO = pitch;
    }

    /** true si el mesher no tiene trabajo pendiente y el grafo no espera actualizacion. (o_-) */
    private static boolean bancoOcioso() {
        net.vulkanmod.render.chunk.WorldRenderer wr =
                net.vulkanmod.render.chunk.WorldRenderer.getInstance();
        if (wr == null) {
            return false;
        }
        net.vulkanmod.render.chunk.build.TaskDispatcher td = wr.getTaskDispatcher();
        return td != null && td.isIdle() && !wr.graphNeedsUpdate();
    }

    // [DELTA] BANCO (2026-12-21): LA VENTANA ES UN CONFOUNDER COMO LA VISTA. (o_-)
    // MEDIDO el 21-12: la corrida `z-v24-esq2` salio 147 fps contra 224 del brazo gemelo porque
    // alguien MAXIMIZO la ventana a mitad del barrido (`mcFramebuffer=2560x1377` en las lineas de
    // `FrameTimer`; `preCampo/post/resto` x3.4 y `opaco` igual => no era nuestro codigo). Aqui se
    // toma el tamano al armar y, si cambia, se grita y se re-fuerza; `sodium_ab.ps1` marca la
    // corrida en la Nota de la tabla. (x_x)
    private void guardarVentana(Minecraft mc) {
        if (ventanaW < 0 && mc.getWindow() != null) {
            ventanaW = mc.getWindow().getWidth();
            ventanaH = mc.getWindow().getHeight();
        }
    }

    private void vigilarVentana(Minecraft mc) {
        if (ventanaW < 0 || mc.getWindow() == null) {
            return;
        }
        int w = mc.getWindow().getWidth();
        int h = mc.getWindow().getHeight();
        if (w == ventanaW && h == ventanaH) {
            return;
        }
        if (!ventanaDriftWarned) {
            ventanaDriftWarned = true;
            LOGGER.warn("[bench] VENTANA CAMBIADA a {}x{} (esperado {}x{}): se re-fuerza. "
                            + "ESTA CORRIDA PUEDE ESTAR CONTAMINADA - no tocar la ventana durante el A/B.",
                    w, h, ventanaW, ventanaH);
        }
        mc.getWindow().setWindowed(ventanaW, ventanaH);
    }

    private void runPerfilMode(Minecraft mc) {
        if (exiting) {
            return;
        }
        guardarVentana(mc);
        vigilarVentana(mc);
        if ((System.nanoTime() - startNanos) / 1_000_000_000L > timeoutSec) {
            exiting = true;
            LOGGER.warn("Benchmark perfil TIMEOUT after {}s - exiting anyway.", timeoutSec);
            exitClient();
            return;
        }
        switch (perfilState) {
            case 0 -> {
                team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
                // Una sesion larga sin foco se PAUSA al perder el foco y entonces no mide nada: en este
                // modo la ventana puede quedarse atras mientras el que mira hace otra cosa. (o_-)
                mc.options.pauseOnLostFocus = false;
                if (mc.player == null || mc.player.connection == null || mc.level == null) {
                    return;
                }
                mc.options.setCameraType(net.minecraft.client.CameraType.FIRST_PERSON);
                // Sin nubes: son losas blancas a y=192 que se comen la escena (y tres diagnosticos
                // equivocados, ver el modo `screenshot`).
                mc.options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
                mc.player.connection.sendCommand("time set " + pendingDaytime);
                if (pendingGamemode != null && !pendingGamemode.isBlank()) {
                    mc.player.connection.sendCommand("gamemode " + pendingGamemode);
                }
                String cam = pendingCam;
                if (cam == null || cam.isBlank()) {
                    // Superficie real + 8: se ve el suelo y las luces que el request construye debajo.
                    int bx = mc.player.getBlockX();
                    int bz = mc.player.getBlockZ();
                    int sy = mc.level.getHeight(
                            net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, bx, bz);
                    cam = String.format(java.util.Locale.ROOT, "%d %d %d 0 -10", bx, sy + 8, bz);
                } else if (cam.indexOf('~') >= 0) {
                    // [DELTA] (2026-11-14) EL `~` DEL REQUEST SE ANCLA AL SPAWN DEL MUNDO.
                    //
                    // POR QUE: el mundo del banco se REUTILIZA entre brazos del A/B, y la sesion
                    // anterior deja al jugador al final de la orbita (16 bloques fuera). Con un `tp`
                    // relativo a secas, el segundo brazo construia la arena 16 bloques mas alla, sobre
                    // otro terreno: dos escenas distintas comparadas como si fueran la misma. Medido en
                    // el primer par de corridas (landmine: un A/B con escenas distintas no es un A/B).
                    var sp = mc.level.getSharedSpawnPos();
                    mc.player.connection.sendCommand("tp @s " + sp.getX() + " " + sp.getY() + " " + sp.getZ() + " 0 0");
                }
                mc.player.connection.sendCommand("tp @s " + cam);
                // [DELTA] BANCO (2026-12-21): centro de la orbita del `cam` absoluto (para poder
                // orbitar ya durante la carga). Si es relativo (`~`) se queda el camino de siempre. (o_-)
                this.perfilCentroListo = false;
                String[] camPartes = cam.trim().split("\\s+");
                if (camPartes.length >= 3 && cam.indexOf('~') < 0) {
                    try {
                        this.perfilCx = Double.parseDouble(camPartes[0]);
                        this.perfilCy = Double.parseDouble(camPartes[1]);
                        this.perfilCz = Double.parseDouble(camPartes[2]);
                        this.perfilCentroListo = true;
                    } catch (NumberFormatException ignored) {
                    }
                }
                this.perfilCarga = 0;
                this.perfilIdle = 0;
                // Fuente en la MANO: sin ella `dynSources` es 0 y el splat solo corre cuando cambia la
                // firma => la pieza medida seria la mitad del trabajo real.
                String hand = System.getProperty("organellium.shot.hand", "");
                if (!hand.isBlank()) {
                    mc.player.connection.sendCommand(
                            "item replace entity @s weapon.mainhand with " + hand);
                }
                LOGGER.info("[perfil] armado: hora={} cam={} wait={} cmds={} settle={} sec={} view={}",
                        pendingDaytime, cam, pendingWait, pendingCmds.length, pendingSettle,
                        perfilSec, effectiveView());
                shotTick = 0;
                perfilState = 1;
            }
            case 1 -> {
                // [DELTA] BANCO (2026-12-21): con `cmds` vacio la espera es CARGA: se orbita hasta
                // que el mesher esta ocioso (minimo `wait` ticks, tope 60 s). El barrido de 10 s que
                // viene despues ya mide regimen. Con escena (`cmds`) se respeta la espera fija. (o_-)
                boolean sinEscena = this.pendingCmds.length == 0 && this.perfilCentroListo && mc.player != null;
                if (sinEscena) {
                    this.orbitarPerfil(mc, this.perfilCarga);
                    this.perfilCarga++;
                    this.perfilIdle = bancoOcioso() ? this.perfilIdle + 1 : 0;
                    boolean minimo = this.perfilCarga >= this.pendingWait;
                    boolean listo = this.perfilCarga >= PERFIL_CARGA_MIN && this.perfilIdle >= PERFIL_IDLE_TICKS;
                    if ((minimo && listo) || this.perfilCarga >= PERFIL_CARGA_MAX) {
                        LOGGER.info("[perfil] carga lista: ticks={} ociosos={} waitMin={}",
                                this.perfilCarga, this.perfilIdle, this.pendingWait);
                        shotTick = 0;
                        perfilState = 2;
                    }
                } else if (++shotTick >= pendingWait) {
                    shotTick = 0;
                    perfilState = 2;
                }
            }
            // La ESCENA: un comando por tick (`wait N` = N ticks sin mandar nada). Mismo motivo que en
            // el modo captura: un `fill` y un `setblock` en el mismo tick dejan el orden al azar.
            case 2 -> {
                if (waitTicks > 0) {
                    waitTicks--;
                } else if (shotTick < pendingCmds.length) {
                    String cmd = pendingCmds[shotTick].trim();
                    if (cmd.regionMatches(true, 0, "wait ", 0, 5)) {
                        try {
                            waitTicks = Math.max(0, Integer.parseInt(cmd.substring(5).trim()));
                        } catch (NumberFormatException ignored) {
                            waitTicks = 0;
                        }
                    } else if (!cmd.isEmpty() && mc.player != null && mc.player.connection != null) {
                        mc.player.connection.sendCommand(cmd);
                    }
                    shotTick++;
                } else {
                    LOGGER.info("[perfil] escena aplicada: {} comandos", pendingCmds.length);
                    shotTick = 0;
                    perfilState = 3;
                }
            }
            // ASENTAMIENTO: la recoleccion de emisores es AMORTIZADA (4 slots/frame de 256) y el rebote
            // del far tier tarda `BOUNCE_SETTLE` frames en asentarse. Medir antes es medir el arranque.
            case 3 -> {
                // [DELTA] BANCO (2026-12-21): el asentamiento de una sesion sin escena sigue
                // orbitando (misma fase que la carga): el campo y el mesher ya estan calientes al
                // empezar el barrido. Con escena se queda quieto para que asiente lo construido. (o_-)
                boolean sinEscena = this.pendingCmds.length == 0 && this.perfilCentroListo && mc.player != null;
                if (sinEscena) {
                    this.orbitarPerfil(mc, this.perfilCarga);
                    this.perfilCarga++;
                    this.perfilIdle = bancoOcioso() ? this.perfilIdle + 1 : 0;
                }
                if (++shotTick >= pendingSettle) {
                    shotTick = 0;
                    if (!this.perfilCentroListo) {
                        perfilCx = mc.player != null ? mc.player.getX() : 0.0;
                        perfilCy = mc.player != null ? mc.player.getY() : 100.0;
                        perfilCz = mc.player != null ? mc.player.getZ() : 0.0;
                    }
                    perfilTick = 0;
                    perfilCarga = 0;
                    perfilIdle = 0;
                    // [DELTA] (2026-11-14) LA VENTANA EMPIEZA AQUI: la sonda se reinicia cuando el
                    // mundo ya esta cargado y la escena asentada, asi que la linea `[perfil]` habla del
                    // barrido y de nada mas.
                    team.visceral.organellium.render.sonda.Perfil.reiniciar();
                    LOGGER.info("[perfil] ==== BARRIDO INICIO ==== centro=({},{},{}) radio={} sec={} "
                                    + "(sonda reiniciada: la linea ya NO incluye la carga del mundo)",
                            String.format(java.util.Locale.ROOT, "%.1f", perfilCx),
                            String.format(java.util.Locale.ROOT, "%.1f", perfilCy),
                            String.format(java.util.Locale.ROOT, "%.1f", perfilCz),
                            PERFIL_RADIO, perfilSec);
                    perfilState = 4;
                }
            }
            case 4 -> {
                if (mc.player == null) {
                    return;
                }
                int total = perfilSec * 20;
                // La misma orbita que la carga/asentamiento (un solo sitio para mover la camara). (o_-)
                this.orbitarPerfil(mc, perfilTick);
                if (++perfilTick >= total) {
                    LOGGER.info("[perfil] ==== BARRIDO FIN ==== ticks={} publicaciones={}",
                            perfilTick, team.visceral.organellium.render.sonda.Perfil.publicaciones());
                    perfilTick = 0;
                    perfilState = 5;
                }
            }
            default -> {
                exiting = true;
                LOGGER.info("Benchmark perfil complete - exiting for harness.");
                exitClient();
            }
        }
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        if (pendingMode == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();

        // El MC hace mouse grab al entrar al mundo del bench: el cursor queda
        // atrapado ~1s por corrida (queja del General 2026-10-07). Patron ya
        // probado en VanillaBaselineBenchmark (CHANGELOG 2026-08-12):
        // releaseMouse() durante corridas -> el jugador conserva su cursor.
        mc.mouseHandler.releaseMouse();

        // [DELTA] MEMORIA (2026-12-10): SI ES UN TEST, NO SE PAUSA NI SUENA, lo lance quien lo lance. (o_-)
        if (!opcionesDeBanco) {
            opcionesDeBanco = true;
            forzarOpcionesDeBanco(mc);
        }

        if (!started) {
            if (mc.player != null && mc.level != null) {
                if (worldLoadGate.incrementAndGet() >= WORLD_LOAD_GATE_TICKS) {
                    started = true;
                    if ("lightstress".equals(pendingMode)) {
                        armLightStress(mc);
                    } else if ("live".equals(pendingMode)) {
                        armLive(mc);
                    } else if ("screenshot".equals(pendingMode)) {
                        // [DELTA] 2026-10-19: el modo captura NO arma pregen. Sin esta rama caia en el
                        // `else` => armaba un pregen de radio 128 (187 s) que se comia la corrida y
                        // las capturas salian tarde (o nunca). La camara la fija el propio modo.
                        // startNanos se fija ACA: el chequeo de timeout corre ANTES del switch del
                        // modo, y con el campo en 0 disparaba "TIMEOUT" en el primer tick (medido).
                        startNanos = System.nanoTime();
                        LOGGER.info("Benchmark screenshot armed: no pregen, camara fija por comando.");
                    } else if ("perfil".equals(pendingMode)) {
                        // [DELTA] (2026-11-14) igual que `screenshot` (sin pregen: la escena la
                        // construye el request), pero SIN capturas.
                        startNanos = System.nanoTime();
                        LOGGER.info("Benchmark perfil armed: escena por comandos + barrido de {}s, sin capturas.",
                                perfilSec);
                    } else {
                        armPregen(mc);
                    }
                }
            }
            return;
        }

        // W4.1: modo lightstress - espera a que LightStress termine (o timeout).
        // Sin las guardas de pregen (vista/fps/pausa): el test corto no las necesita
        // y el MSPT lo reporta el propio LightStress.
        if ("lightstress".equals(pendingMode)) {
            if (LightStress.INSTANCE.isDone()) {
                if (!exiting) {
                    exiting = true;
                    LOGGER.info("Benchmark lightstress complete - exiting for harness.");
                    exitClient();
                }
            } else if (!exiting && (System.nanoTime() - startNanos) / 1_000_000_000L > timeoutSec) {
                exiting = true;
                LOGGER.warn("Benchmark lightstress TIMEOUT after {}s (loop still armed) - exiting anyway.",
                        timeoutSec);
                exitClient();
            }
            return;
        }

        // [DELTA] 2026-10-19: modo `screenshot` - captura comparable (hora + camara fijas).
        if ("screenshot".equals(pendingMode)) {
            runScreenshotMode(mc);
            return;
        }

        // [DELTA] (2026-11-14) modo `perfil` - sesion larga e iluminada para el medidor.
        if ("perfil".equals(pendingMode)) {
            runPerfilMode(mc);
            return;
        }

        // Lenin F0 (2026-10-16): modo `live` - caminata a paso de chunk + muestreo server-side.
        // La DEMANDA la produce el jugador REAL moviendose: vanilla corre su propio
        // PlayerTicketTracker (nivel = 31 - simulationDistance, +1 por chunk de distancia) y
        // la propagacion (runDistanceUpdates) construye el gradiente. NO se sintetizan tickets.
        // Diseno: docs/architecture/lenin-harness.md.
        if ("live".equals(pendingMode)) {
            if (LiveBenchmark.INSTANCE.isDone()) {
                if (!exiting) {
                    exiting = true;
                    LOGGER.info("Benchmark live complete - exiting for harness.");
                    exitClient();
                }
                return;
            }
            if (!exiting && (System.nanoTime() - startNanos) / 1_000_000_000L > timeoutSec) {
                exiting = true;
                LOGGER.warn("Benchmark live TIMEOUT after {}s (muestras incompletas) - exiting anyway.",
                        timeoutSec);
                exitClient();
                return;
            }
            // Guard de confounders (mismo criterio que el pregen): la vista del cliente decide
            // cuantos chunks le manda el server, y su mesh compite por CPU en el mismo JVM.
            team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
            if (mc.options.framerateLimit().get() != effectiveFps()) {
                mc.options.framerateLimit().set(effectiveFps());
            }
            if (mc.isPaused() && !pauseDetected) {
                pauseDetected = true;
                LOGGER.warn("Benchmark live: PAUSA detectada (cliente pausado) a mitad del run. "
                        + "ESTA CORRIDA QUEDA INVALIDA - no pausar durante el A/B.");
            }
            // La caminata: un chunk en +X cada `pendingStep` ticks.
            // Paso de UN chunk a proposito: LocalPlayer.tick() solo manda la posicion si
            // level().hasChunkAt() es true -> el destino tiene que estar dentro de la vista.
            //
            // GUARDA DE FLUJO (2026-10-18, MEDIDO): avanzar SOLO si el chunk con LOOKAHEAD de
            // margen ya esta cargado en el cliente. Sin esto, a paso chico el cliente se
            // teletransporta a terreno NO cargado, el server no puede seguirlo y el run
            // COLAPSA: medido `--step 2` -> TIMEOUT de 200s sin completar 400 ticks (TPS
            // derrumbado, MSPT por las nubes). Con la guarda la velocidad de la caminata =
            // la velocidad REAL de generacion => el harness mide la tasa MAXIMA SOSTENIDA en
            // movimiento, no una demanda artificial que el sistema no puede servir.
            liveWalkTick++;
            if (!LIVE_SERVER_WALK && liveWalkTick >= pendingStep && mc.player != null && mc.level != null) {
                liveWalkTick = 0;
                int targetX = mc.player.chunkPosition().x + 1;
                int lookaheadX = targetX + LIVE_LOOKAHEAD_CHUNKS;
                boolean destinoListo = mc.level.hasChunkAt(new net.minecraft.core.BlockPos(
                        lookaheadX * 16 + 8, mc.player.getBlockY(), mc.player.getBlockZ()));
                if (targetX != liveLastChunkX && destinoListo) {
                    liveLastChunkX = targetX;
                    mc.player.setPos(targetX * 16.0 + 8.0, mc.player.getY(), mc.player.getZ());
                    LOGGER.debug("Benchmark live: paso a chunkX={}", targetX);
                } else {
                    // La caminata queda ESPERANDO al mundo. Es la senal de que la generacion
                    // es el limite (y cuanto: liveWalkBlockedTicks / ticks totales).
                    liveWalkBlockedTicks++;
                }
            }
            return;
        }

        if (OrganelliumPregenDriver.getInstance().isDone()) {
            if (!exiting) {
                exiting = true;
                LOGGER.info("Benchmark pregen complete - exiting for harness. {}",
                        OrganelliumPregenDriver.getInstance().report());
                // [DELTA] (2026-10-17): la sonda de atascos ChunkJamProbe solo se imprimia en el
                // modo `live` (LiveBenchmark.finish); aca se imprime tambien al terminar el pregen.
                //
                // OJO HILO (verificado leyendo el codigo, no supuesto): este metodo corre en el
                // hilo CLIENTE (ClientTickEvent.Post). ChunkJamProbe.report() lee el bloqueo del
                // hilo que LLAMA (STATE es un ThreadLocal) -> invocarlo desde aca devolveria el
                // estado del CLIENTE (Minecraft tambien es un BlockableEventLoop y pasa por el
                // mismo mixin -> vacio/contaminado), NO el del server. El panel de mailboxes si
                // es compartido (ConcurrentHashMap) y saldria bien, pero la parte de bloqueo no.
                // Por eso el reporte se captura DESDE EL HILO SERVER via server.execute: el server
                // sigue tiqueando (exitClient espera >=3s antes del System.exit), asi que la tarea
                // corre a tiempo. report() devuelve null con la sonda apagada -> solo se loguea si
                // no es null. No se toca el modo `live` (ya funciona).
                var server = mc.getSingleplayerServer();
                if (server != null) {
                    server.execute(() -> {
                        String panel = ChunkJamProbe.report();
                        if (panel != null) {
                            LOGGER.info("{}", panel);
                        }
                    });
                }
                exitClient();
            }
            return;
        }

        // GUARD de medicon: la vista del cliente es un CONFOUNDER (decide cuantos chunks
        // del pregen le manda el servidor al cliente, y su mesh compite por CPU con el
        // worldgen en el mismo JVM). Si alguien la cambia a mitad del run el numero deja
        // de ser comparable, asi que la re-forzamos cada tick.
        if (mc.options.renderDistance().get() != effectiveView()) {
            if (!viewDriftWarned) {
                viewDriftWarned = true;
                LOGGER.warn("Benchmark pregen: render distance cambiada a {} a mitad del run "
                                + "(esperado {}). Se re-fuerza; si no, la medicion queda contaminada.",
                        mc.options.renderDistance().get(), effectiveView());
            }
            team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
        }
        guardarVentana(mc);
        vigilarVentana(mc);
        if (mc.options.framerateLimit().get() != effectiveFps()) {
            mc.options.framerateLimit().set(effectiveFps());
        }
        // La pausa (ESC a mitad del run) detiene el servidor integrado: progreso
        // congelado con phaseWork normal (obs. ronda 3 B r2 -> 25.0 ch/s artificiales,
        // tickingGenerated delta=0). Se marca para que el A/B la descarte.
        if (mc.isPaused() && !pauseDetected) {
            pauseDetected = true;
            LOGGER.warn("Benchmark pregen: PAUSA detectada (cliente pausado) a mitad del run. "
                    + "ESTA CORRIDA QUEDA INVALIDA - no pausar durante el A/B "
                    + "(grep 'PAUSA detectada' al leer los logs).");
        }

        long elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000L;
        if (elapsedSec > timeoutSec) {
            if (!exiting) {
                exiting = true;
                LOGGER.warn("Benchmark pregen TIMEOUT after {}s (driver still active) - exiting anyway. {}",
                        elapsedSec, OrganelliumPregenDriver.getInstance().report());
                exitClient();
            }
        }
    }

    /**
     * W4.1: arma el loop de ediciones de luz ( {@link LightStress} ) en el hilo del
     * servidor integrado. Mismo perfil de carga que pregen (view/fps fijos) para que
     * el MSPT del stress sea comparable entre corridas.
     */
    private void armLightStress(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server == null) {
            LOGGER.error("Benchmark lightstress requires an integrated server; aborting.");
            return;
        }
        team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
        mc.options.simulationDistance().set(5);
        mc.options.framerateLimit().set(effectiveFps());
        this.startNanos = System.nanoTime();
        int sec = pendingSec;
        int edits = pendingEdits;
        server.execute(() -> LightStress.INSTANCE.start(server.overworld(), sec, edits));
        LOGGER.info("Benchmark lightstress armed: sec={} edits/tick={} view={} fps={} (server-side light test)",
                sec, edits, effectiveView(), effectiveFps());
        if (mc.player != null) {
            mc.player.displayClientMessage(
                    Component.literal("LightStress armed: " + sec + "s x " + edits + " edits/tick"), false);
        }
    }

    /**
     * Lenin F0 (2026-10-16): arma el harness `live` (generacion NORMAL, runs cortas).
     *
     * <p>A diferencia de {@link #armPregen}, NO usa el driver de pregen: ese agrega N tickets a
     * nivel 33 ({@code ChunkLevel.FULL_CHUNK_LEVEL}) y aplana el gradiente de niveles. Aca la
     * demanda la produce la caminata del jugador (ver {@code onClientTick}), asi que vanilla corre
     * su propio {@code PlayerTicketTracker} + ticking tracker + propagacion -> fidelidad maxima.
     *
     * <p>El muestreo (MSPT por tick, chunks cargados, histograma de niveles) lo hace
     * {@link LiveBenchmark} en el hilo server.
     */
    private void armLive(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server == null) {
            LOGGER.error("Benchmark live requires an integrated server; aborting.");
            return;
        }
        // Mismos guards que el pregen: la vista del cliente decide cuantos chunks le manda el
        // server y su mesh compite por CPU en el mismo JVM (ver javadoc de pendingView).
        team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
        mc.options.simulationDistance().set(5);
        mc.options.framerateLimit().set(effectiveFps());
        // Posicion inicial fija en el ORIGEN: ambos lados del A/B arrancan del mismo punto.
        // Spectator: sin dano ni colision; el ticket de jugador se crea igual.
        if (mc.player != null) {
            mc.player.connection.sendCommand("gamemode spectator");
            mc.player.setPos(new net.minecraft.world.phys.Vec3(0.0, 120.0, 0.0));
        }
        this.liveWalkTick = 0;
        this.liveWalkBlockedTicks = 0;
        this.liveLastChunkX = Integer.MIN_VALUE;
        this.startNanos = System.nanoTime();
        int ticks = pendingTicks;
        server.execute(() -> LiveBenchmark.INSTANCE.start(server.overworld(), ticks));
        LOGGER.info("Benchmark live armed: ticks={} step={} view={} sim=5 fps={} (generacion NORMAL, no pregen)",
                ticks, pendingStep, effectiveView(), effectiveFps());
        if (mc.player != null) {
            mc.player.displayClientMessage(
                    Component.literal("LiveBench armed: " + ticks + " ticks, paso cada " + pendingStep),
                    false);
        }
    }

    /** Arms the server-side pregen driver on the integrated server thread. */
    private void armPregen(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server == null) {
            LOGGER.error("Benchmark pregen requires an integrated server; aborting.");
            return;
        }
        int radius = pendingRadius != null ? pendingRadius : OrganelliumPregenDriver.MAX_RADIUS;
        // El pregen es un benchmark SERVER-SIDE: lo que importa es cuanto tarda el
        // servidor en generar el area, no lo que renderiza el cliente. Pero el cliente
        // vive en el MISMO JVM, asi que su carga resta. IntegratedServer fija la view
        // distance del server = max(2, options.renderDistance) y ChunkMap hace
        // clamp(player.requestedViewDistance, 2, serverViewDistance): con render 32 el
        // servidor MANDA los 4225 chunks al cliente, sus hilos de mesh saturan los 6
        // cores fisicos y el worldgen se queda sin CPU (observado: la prueba se cuelga).
        // Default 8 = terreno hasta el horizonte con niebla (aspecto normal) y solo
        // ~289 chunks en el cliente. Override con `view=N` en el request.
        team.visceral.organellium.render.DistanciaVista.forzar(mc, effectiveView());
        mc.options.simulationDistance().set(5);
        mc.options.framerateLimit().set(effectiveFps());
        LOGGER.info("Benchmark pregen: client view={} sim=5 fps={} (server-side throughput test)",
                effectiveView(), effectiveFps());
        // Posicion fija en el ORIGEN (centro del pregen): ambos lados del A/B
        // reciben el MISMO set de chunks y el cliente no introduce varianza.
        if (mc.player != null) {
            mc.player.connection.sendCommand("gamemode spectator");
            mc.player.setPos(new net.minecraft.world.phys.Vec3(0.0, 120.0, 0.0));
        }
        this.startNanos = System.nanoTime();
        server.execute(() -> {
            // F0.6 (2026-10-17): la sonda arranca ACA -- en el HILO SERVER (el lambda corre en el:
            // ChunkJamProbe.reset() toca el state ThreadLocal del hilo que llama) y ANTES de armar
            // el driver. Mismo motivo que en LiveBenchmark.start(): `pared` se fijaba en el primer
            // managedBlock, que es la CARGA DEL MUNDO -> los "nucleos ocupados" del pregen salian
            // subestimados (0.66 era un PISO, no el valor limpio).
            // Va aca (glue) y NO en OrganelliumPregenDriver.start(): worldgen NO importa glue en
            // ningun lado y agregarle esa llamada creaba un CICLO que rompe la frontera medida
            // (worldgen->glue = 0). El path `/organellium pregen` queda sin este reset, declarado:
            // su panel nunca se imprime (solo el autopilot llama ChunkJamProbe.report()).
            ChunkJamProbe.reset();
            // FASE W v2 (2026-10-17): el FRENTE BARATO (EMPTY -> SS -> SR -> BIOMES -> NOISE) por
            // delante, que son los productos que ORACULO midio como los mas ESPERADOS. Default OFF
            // (-Dorganellium.front.enabled=true). Ver docs/plans/fase-w-ss-plano.md s10.
            // MUTUAMENTE EXCLUYENTE con el pase de SS de v1: v2 ya incluye SS y NO se suman dos
            // demandas (leccion de v1: 1015 chunks extra contra 289 = p99 +9.4% en vez de ganar).
            if (team.visceral.organellium.worldgen.CheapFrontPass.enabled()) {
                team.visceral.organellium.worldgen.CheapFrontPass.run(server.overworld(), radius);
            } else if (team.visceral.organellium.worldgen.FastStructureStartsPass.enabled()) {
                team.visceral.organellium.worldgen.FastStructureStartsPass.run(server.overworld(), radius + 8);
            }
            // [DELTA] (2026-10-28) PASE PLANO DE STARTS POR AREA, ANTES de la ola.
            // `docs/plans/estructuras-gpu.md` §9.3: lanzado desde SR, el sombreado se paga dentro de
            // la fase (19,847 ms/chunk, 55,8 % del trabajo). Aqui se paga UNA vez, fuera del camino
            // critico, y la ola encuentra el indice completo. (^o^)

            if (Boolean.getBoolean("organellium.estructuras.producto.plano")) {
                var plano = team.visceral.organellium.worldgen.estructuras.StartsProducto
                        .prefetch(server.overworld(), 0, 0, radius + 8);
                team.visceral.organellium.worldgen.estructuras.StartsProducto.esperar(plano, 180_000L);
            }
            var driver = OrganelliumPregenDriver.getInstance();
            if (!driver.start(server.overworld(), radius)) {
                LOGGER.error("Benchmark pregen driver refused to start (already active).");
            }
        });
        LOGGER.info("Benchmark pregen armed: radius={} timeout={}s", radius, timeoutSec);
        if (mc.player != null) {
            mc.player.displayClientMessage(
                    Component.literal("Benchmark pregen armed: radius " + radius + " chunks"), false);
        }
    }

    /** Unattended harness: exit the client cleanly so the script can proceed. */
    private void exitClient() {
        new Thread(() -> {
            try {
                Thread.sleep(3000); // let the last log lines flush
            } catch (InterruptedException ignored) {
            }
            // L1 (muro de luz): drenaje post-DONE antes del exit. El strand de
            // tareas/refs y las entradas de toDrop se liberan cuando la ventana de
            // tickets drena (transiciones de nivel); salir a la primera aborta ese
            // drenaje y el storm de swapSectionMap revienta el heap (medido: OOM
            // 5s tras DONE en radio 64). Espera hasta drenar (o 120s de tope).
            //
            // FIX 2026-10-18 (cuelgue reportado por el General: el cliente quedaba en "server no
            // longer available" y habia que matarlo a mano). Esto es un parche del PREGEN: en
            // `live`/`lightstress` el driver esta INACTIVO, `drainPending()` no baja del umbral y
            // el bucle se comia los 120 SEGUNDOS ENTEROS en cada corrida. Ahora solo corre donde
            // corresponde (el parche de radio 64 sigue intacto).
            if ("pregen".equals(pendingMode)) {
                long drainStart = System.currentTimeMillis();
                long pend = team.visceral.organellium.worldgen.OrganelliumPregenDriver
                        .getInstance().drainPending();
                while (pend > 8 && System.currentTimeMillis() - drainStart < 120_000L) {
                    LOGGER.info("[Pregen] DRAIN pend={} elapsed={}s", pend,
                            (System.currentTimeMillis() - drainStart) / 1000L);
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                    pend = team.visceral.organellium.worldgen.OrganelliumPregenDriver
                            .getInstance().drainPending();
                }
                LOGGER.info("[Pregen] DRAIN fin pend={} en {}s", pend,
                        (System.currentTimeMillis() - drainStart) / 1000L);
            } else {
                LOGGER.info("DRAIN omitido: modo={} (el parche de drenaje es del pregen)", pendingMode);
            }
            // LUX-0: paridad de luz post-drain (settle del hilo de luz incluido;
            // solo actua con -Dorganellium.light.parity=<label>).
            team.visceral.organellium.worldgen.OrganelliumPregenDriver
                    .getInstance().dumpLightParity();
            // P6 (2026-10-05): cerrar el dump de paridad ANTES del exit. System.exit NO
            // dispara ServerStoppingEvent, y el writer solo hace flush cada 500 registros:
            // sin este cierre, cada corrida pierde una cola distinta y compare-parity ve
            // conjuntos de chunks distintos entre A y B.
            if (team.visceral.organellium.worldgen.SurfaceParityDumper.ENABLED) {
                team.visceral.organellium.worldgen.SurfaceParityDumper.getInstance().close();
            }
            LOGGER.info("Benchmark complete - exiting for harness.");
            // [DELTA] MERMA (2026-12-23) item 1024: PARAR LOS HILOS DE MERMA ANTES de cerrar OpenCL.
            // Medido a vista 256: `merma-gen` estaba dentro de una DFCL (clEnqueueReadBuffer) cuando
            // se cerro el contexto => EXCEPTION_ACCESS_VIOLATION en la salida. (o_-)
            try {
                team.visceral.organellium.render.merma.MermaGestor.detenerParaSalida();
            } catch (Throwable t) {
                LOGGER.warn("detener MERMA en la salida fallo: {}", t.toString());
            }
            // [DELTA] (2026-10-26) CERRAR LA GPU ANTES DEL HALT. `halt` acaba en `ExitProcess`, que
            // corre los DllMain(PROCESS_DETACH): con el contexto OpenCL vivo el detach del driver
            // mata el proceso con STATUS_STACK_BUFFER_OVERRUN (0xC0000409) DESPUES de este log, y
            // el harness tira una corrida con datos validos (medido en `reloj1`).
            try {
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.cerrarParaSalida();
            } catch (Throwable t) {
                LOGGER.warn("cierre de GPU en la salida fallo: {}", t.toString());
            }
            // FIX 2026-10-18 (cuelgue reportado por el General; diagnosticado con thread dump):
            // `System.exit(0)` dispara los SHUTDOWN HOOKS, y uno de ellos (limpieza de GLFW/LWJGL
            // o de logging) espera al RENDER THREAD -- que a esa altura esta atrapado renderizando
            // la pantalla de desconexion. El jstack lo muestra textual:
            //
            //   "Render thread" RUNNABLE
            //     at org.lwjgl.opengl.GL20C.glUseProgram(Native Method)
            //     at ...EffectInstance.clear -> PostPass.process -> PostChain.process
            //     at ...GameRenderer.processBlurEffect -> Screen.renderBlurredBackground
            //     at ...Minecraft.disconnect(Minecraft.java:2177)
            //
            // => deadlock de salida: el JVM nunca termina y el cliente se queda en "server closed"
            // hasta que se lo mata a mano.
            //
            // `Runtime.halt` NO corre hooks: termina inmediatamente. Es seguro aca porque los dumps
            // que necesitan flush (paridad de superficie y de luz) se cierran EXPLICITAMENTE arriba.
            Runtime.getRuntime().halt(0);
        }, "benchmark-exit").start();
    }
}
