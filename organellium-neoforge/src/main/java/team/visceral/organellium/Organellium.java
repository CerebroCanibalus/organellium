// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;
import team.visceral.organellium.api.OrganelliumConstants;
import team.visceral.organellium.common.data.fingerprint.FingerprintMeasure;
import team.visceral.organellium.common.data.fingerprint.HashedFingerprint;
import team.visceral.organellium.render.gui.OrganelliumOptions;
import team.visceral.organellium.render.gui.OrganelliumVideoOptionsScreen;
import team.visceral.organellium.render.ShaderModBridge;
import team.visceral.organellium.render.bridge.cauce.CauceOrchestrator;
import team.visceral.organellium.render.bridge.cauce.CauceConfig;
import team.visceral.organellium.render.bridge.cauce.metrics.CauceClientCommands;
import team.visceral.organellium.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.compat.OrganelliumCompat;
import team.visceral.organellium.render.profiling.RenderProfileClientCommands;
import team.visceral.organellium.common.FlawlessFrames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;

import java.io.IOException;

/**
 * [DELTA] (2026-10-31) EL MOD AHORA SE CARGA EN LOS DOS LADOS.
 *
 * <p>Antes era `dist = Dist.CLIENT`, o sea que en un servidor DEDICADO no se cargaba. Eso estaba
 * bien mientras el mod era solo de render, pero el LOD sobre el almacen de voxels necesita RED, y
 * la red de NeoForge se declara en el bus de MODS: sin mod no hay bus, y sin bus no hay payloads.
 * Ademas el `@EventBusSubscriber` (el paseador, el sincronizador) solo se escanea cuando el mod
 * se construye. (o_O)</p>
 *
 * <p>LO QUE NO CAMBIA: el cliente. Lo que es del cliente (el render, las opciones, el Vulkan, el
 * harness) queda bajo el guard de la dist, y la CONFIG se carga por primera vez cuando se pide (en
 * un servidor dedicado no se pide nunca, y `net.minecraft.client.GraphicsStatus` no existe ahi:
 * cargarlo seria un `NoClassDefFoundError`). (o_-)</p>
 */
@Mod(value = Organellium.MODID)
public class Organellium {
    public static final String MODID = OrganelliumConstants.MODID;
    public static final String MODNAME = OrganelliumConstants.MODNAME;

    private static final Logger LOGGER = LoggerFactory.getLogger(MODNAME);

    /**
     * [DELTA] (2026-10-31) LA CONFIG, CARGADA POR PRIMERA VEZ.
     *
     * <p>Antes era un `static` inicializado al cargar la clase. En un servidor dedicado eso
     * cargaba `OrganelliumOptions`, que importa `net.minecraft.client.GraphicsStatus`: una clase
     * que no existe en el servidor. Ahora se carga cuando se pide, y en el servidor no se pide.
     * (x_x)</p>
     */
    private static volatile OrganelliumOptions config;

    private static String MOD_VERSION;

    public Organellium(IEventBus modEventBus) {
        // [DELTA] (2026-10-28) STACK CANONICO (ley L18): PRIMERA linea del constructor, antes de
        // que ninguna clase evalue `static final boolean X = getBoolean(...)` (landmine 18: hay
        // que escribir el valor VIGENTE). Una bandera (-Dorganellium.stack=gpu|cpu) enciende
        // todas las capas probadas; lo que el usuario pase explicito se respeta.
        team.visceral.organellium.worldgen.StackCanonico.aplicar(); // (^o^)

        var modContainer = ModList.get().getModContainerById(MODID).orElseThrow();
        MOD_VERSION = modContainer.getModInfo().getVersion().toString();

        // [DELTA] (2026-10-31) LOS PAYLOADS DEL LOD (el puente con el servidor dedicado). Se
        // declaran en el bus de MODS, que es el unico sitio donde NeoForge 21.1 los registra. El
        // `playToClient` se registra SOLO en el cliente (ver `SincronizadorLod.registrar`). (o_-)
        modEventBus.addListener(team.visceral.organellium.worldgen.sync.SincronizadorLod::registrar);

        // [DELTA] (2026-10-31) TODO LO QUE SIGUE HASTA EL CIERRE DEL GUARD ES DEL CLIENTE. En un
        // servidor dedicado no se ejecuta ni una linea: es exactamente lo que pasaba antes (el mod
        // no se cargaba). Lo que el servidor necesita (el paseador y el sincronizador) va por
        // `@EventBusSubscriber`, que FML escanea al construir el mod, en los dos lados. (o_-)
        if (FMLEnvironment.dist == Dist.CLIENT) {
            modContainer.registerExtensionPoint(IConfigScreenFactory.class, (mc, screen) -> new OrganelliumVideoOptionsScreen(screen, OrganelliumVideoOptionsScreen.makePages()));

            // FASE 1 M2 (2026-10-12): con backend=vulkan, bootstrap manual del renderer Volcanic.
            // Su @Mod("vulkanmod") se elimino al vendorizar (net/vulkanmod/Initializer [DELTA]):
            // aca se le pasa NUESTRO bus/container para que registre sus listeners (CIT/fusion
            // model loaders, compat bootstrap, settings screen). Con gl = no se carga ni se toca.
            if ("vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "gl"))) {
                LOGGER.info("[VulkanBackend] backend=vulkan -> bootstrap net.vulkanmod.Initializer");
                new net.vulkanmod.Initializer(modEventBus, modContainer);

                // [DELTA] LUMINA (2026-10-21) + MENU UNIFICADO (2026-10-22): con Vulkan, Opciones -> Video
                // abre la pantalla del VENDOR (net.vulkanmod.config.gui.VOptionScreen), no la nuestra (el
                // mixin nuestro esta bajo el prefijo "gui/", que el MixinPlugin descarta con el backend
                // Vulkan). El vendor tiene un registro publico de entradas de mod => instalamos ahi UNA
                // sola entrada con NUESTRO nombre que devuelve sus paginas + las nuestras (LUMINA,
                // Rendimiento). Sin esto las perillas nuestras no aparecian en ningun sitio (el General:
                // "las configuraciones no se ven") y la pantalla quedaba partida entre dos marcas. (^-^)
                team.visceral.organellium.render.gui.OrganelliumVendorMenu.register();
            }

            if("true".equals(System.getProperty("organellium.enableGameTest"))) {
                try {
                    modEventBus.register(Class.forName("team.visceral.organellium.gametest.content.TestRegistry"));
                } catch (ClassNotFoundException e) {
                    throw new RuntimeException(e);
                }
            }

            try {
                updateFingerprint();
            } catch (Throwable t) {
                LOGGER.error("Failed to update fingerprint", t);
            }

            if (CauceConfig.enabled()) {
                CauceOrchestrator.initialize();
            }

            initializeRenderPipeline();
        }

        // Server harness (F7): TPS/mSPT + per-phase worldgen telemetry.
        // Registered on the GAME bus so ServerTickEvent.Pre/Post fire on the integrated server.
        NeoForge.EVENT_BUS.register(team.visceral.organellium.worldgen.OrganelliumServerHarness.getInstance());
        team.visceral.organellium.worldgen.OrganelliumServerHarness.getInstance().enable();

        // Pregen driver (FASE D, 2026-09-19): genera una vista de chunks mayor al cap
        // vanilla de 32 (hasta 128) via FORCED tickets. Es el benchmark de THROUGHPUT
        // que reemplaza los modos flight/teleport del autopilot.
        NeoForge.EVENT_BUS.register(team.visceral.organellium.worldgen.OrganelliumPregenDriver.getInstance());
        // [DELTA] (2026-10-29) MOTOR DE LOD (L1.5): anillos de celdas desde el campo. Apagado por
        // defecto (`organellium.lod.enabled`): sin dibujo (L2) producir seria trabajo tirado. (o_-)
        NeoForge.EVENT_BUS.register(team.visceral.organellium.worldgen.gpu.LodMotor.getInstance());

        // W4.1 (2026-10-08): loop sintetico de ediciones de luz (medicion de gameplay).
        // Solo lee dos volatiles por tick hasta que el modo=lightstress lo arma.
        NeoForge.EVENT_BUS.register(team.visceral.organellium.worldgen.light.LightStress.INSTANCE);

        // Lenin F0 (2026-10-16): harness `live` - generacion NORMAL (demanda de jugador real),
        // runs CORTAS. NO usa el driver de pregen: ese agrega N tickets a nivel 33
        // (FULL_CHUNK_LEVEL) y APLANA el gradiente de niveles, que es justo la variable que el
        // orden usa (lo encontro el smoke de F1.6). Muestrea MSPT por tick + chunks cargados +
        // histograma de niveles en el hilo server. Diseno: docs/architecture/lenin-harness.md.
        // F1b.11 (2026-10-18): corredor de pre-generacion por delante del jugador. Es FEATURE
        // (flag `organellium.live.corridor`, default OFF) => corre en el game bus para todos los
        // niveles y jugadores. Registrado ANTES del harness live para conservar el orden
        // corredor -> caminata que la medicion asumia.
        NeoForge.EVENT_BUS.register(team.visceral.organellium.glue.LiveCorridor.INSTANCE);

        NeoForge.EVENT_BUS.register(team.visceral.organellium.glue.LiveBenchmark.INSTANCE);

        // [DELTA] (2026-10-31) EL BANCO DE DANO DEL MUNDO: el instrumento que dice si el motor es
        // "bueno". Se registra A MANO en el bus de juego (como los de arriba) porque con
        // `@EventBusSubscriber` no recibe ni un tick: MEDIDO 31-10, sin esta linea el banco no
        // publica nada y "pasa" sin haber mirado el mundo. Apagado por defecto (`organellium.dano`). (x_x)
        NeoForge.EVENT_BUS.register(team.visceral.organellium.worldgen.dano.DanoMundo.INSTANCE);

        // Engine bridge (F8): observa el worldgen vanilla y alimenta el ChunkScheduler
        // del Engine. Fase 1 (observación) = cero riesgo, habilitado por defecto.
        // Fase 2 (workers paralelos): el pool queda listo para desviar fases
        // worker-safe (engine.parallelPhases) fuera del server thread.
        var engineBridge = team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance();
        engineBridge.enable();
        engineBridge.startWorkers();

        modEventBus.addListener(this::onClientSetup);

        NeoForge.EVENT_BUS.addListener(this::registerClientCommands);
    }

    public void onClientSetup(final FMLClientSetupEvent event) {
        FlawlessFrames.onClientInitialization();
        new team.visceral.organellium.render.profiling.LightDebugOverlay();
        // Benchmark autopilot + FPS sampler (harness A/B). Ticker lives on the GAME bus.
        NeoForge.EVENT_BUS.register(team.visceral.organellium.glue.BenchmarkAutoPilot.getInstance());
    }

    private static void initializeRenderPipeline() {
        LOGGER.info("Indirect draw property: {} (isAvailable={})", System.getProperty("organellium.render.indirect_draw"), IndirectDrawConfig.isAvailable());

        if (!IndirectDrawConfig.isAvailable()) {
            return;
        }

        var compatibility = team.visceral.organellium.compat.OrganelliumCompat.manager();
        if (!compatibility.isModuleCompatible("indirect_draw")) {
            IndirectDrawConfig.setFallbackReason(IndirectDrawConfig.IndirectDrawFallbackReason.DRIVER_ERROR);
            Organellium.logger().warn("Indirect draw disabled due to incompatible mods. Run /organellium compat for details.");
        }
    }

    private void registerClientCommands(final RegisterClientCommandsEvent event) {
        // New unified dispatcher (preferred)
        team.visceral.organellium.glue.OrganelliumClientCommands.register(event.getDispatcher());

        // Legacy dispatchers — deprecated but kept for muscle-memory
        CauceClientCommands.register(event.getDispatcher());
        RenderProfileClientCommands.register(event.getDispatcher());
    }

    /**
     * [DELTA] (2026-10-31) LA CONFIG, POR PRIMERA VEZ.
     *
     * <p>Antes era un `static` inicializado al cargar la clase, y `options()` solo lo devolvia. En
     * un servidor dedicado eso cargaba `OrganelliumOptions` (que importa
     * `net.minecraft.client.GraphicsStatus`, que ahi no existe). Ahora se carga al pedirla y, en el
     * servidor, no se pide nunca. (o_-)</p>
     */
    public static OrganelliumOptions options() {
        OrganelliumOptions c = config;
        if (c == null) {
            synchronized (Organellium.class) {
                if (config == null) {
                    config = loadConfig();
                }
                c = config;
            }
        }

        return c;
    }

    public static Logger logger() {
        if (LOGGER == null) {
            throw new IllegalStateException("Logger not yet available");
        }

        return LOGGER;
    }

    private static OrganelliumOptions loadConfig() {
        try {
            return OrganelliumOptions.load();
        } catch (Exception e) {
            LOGGER.error("Failed to load configuration file", e);
            LOGGER.error("Using default configuration file in read-only mode");

            var config = new OrganelliumOptions();
            config.setReadOnly();

            return config;
        }
    }

    public static void restoreDefaultOptions() {
        config = OrganelliumOptions.defaults();

        try {
            OrganelliumOptions.writeToDisk(config);
        } catch (IOException e) {
            throw new RuntimeException("Failed to write config file", e);
        }
    }

    public static String getVersion() {
        if (MOD_VERSION == null) {
            throw new NullPointerException("Mod version hasn't been populated yet");
        }

        return MOD_VERSION;
    }

    private static void updateFingerprint() {
        var current = FingerprintMeasure.create();

        if (current == null) {
            return;
        }

        HashedFingerprint saved = null;

        try {
            saved = HashedFingerprint.loadFromDisk();
        } catch (Throwable t) {
            LOGGER.error("Failed to load existing fingerprint",  t);
        }

        if (saved == null || !current.looselyMatches(saved)) {
            HashedFingerprint.writeToDisk(current.hashed());

            // [DELTA] (2026-10-31) LA CONFIG SE PIDE, NO SE USA EL CAMPO: la carga es perezosa (ver
            // `options()`), asi que en un servidor dedicado, donde esta funcion no se llama, la
            // clase de cliente `OrganelliumOptions` no llega a cargarse nunca. (o_-)
            OrganelliumOptions cfg = options();
            cfg.notifications.hasSeenDonationPrompt = false;
            cfg.notifications.hasClearedDonationButton = false;

            try {
                OrganelliumOptions.writeToDisk(cfg);
            } catch (IOException e) {
                LOGGER.error("Failed to update config file", e);
            }
        }
    }

    public static boolean canUseVanillaVertices() {
        return !Organellium.options().performance.useCompactVertexFormat && !ShaderModBridge.areShadersEnabled();
    }

    public static boolean canApplyTranslucencySorting() {
        return Organellium.options().performance.useTranslucentFaceSorting && !ShaderModBridge.isNvidiumEnabled();
    }
}
