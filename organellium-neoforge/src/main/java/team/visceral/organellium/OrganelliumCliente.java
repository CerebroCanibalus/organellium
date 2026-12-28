// [DELTA] (2026-10-31) - Module: neoforge
//
// TODA LA PARTE SOLO-CLIENTE DEL MOD, EN UNA CLASE QUE FML CARGA SOLO EN EL CLIENTE.
//
// POR QUE EXISTE ESTA CLASE (y por que no es un `if` dentro de la clase del mod): con el mod
// cargado en los DOS LADOS (hace falta: la red del LOD se declara en el bus de MODS, que en un
// servidor dedicado solo existe si el mod esta cargado), la clase del mod se carga tambien en el
// servidor, y el RuntimeDistCleaner de FML ABORTA si al verificar una clase encuentra una
// referencia a `net.minecraft.client.*` (que en el servidor no existe).
//
// MEDIDO 31-10 (servidor dedicado DE VERDAD, `runServer`):
//   "java.lang.BootstrapMethodError: Attempted to load class net/minecraft/client/gui/screens/Screen
//    for invalid dist DEDICATED_SERVER"
// Es un BootstrapMethodError, o sea que lo carga la LAMBDA (el invokedynamic del config screen), y
// eso pasa dentro del VERIFICADOR de la clase: mientras la clase del mod mencione esta clase, el
// verificador la carga, y al verificar la lambda carga `Screen`.
//
// POR QUE NO BASTA CON UNA CLASE APARTE: al mover el codigo del cliente a `OrganelliumCliente`, el
// verificador de la clase del mod RESUELVE la referencia a `OrganelliumCliente` y la carga => el
// mismo crash. MEDIDO 31-10.
//
// LA FORMA QUE FUNCIONA: la clase del mod NO la menciona NADA, y FML la carga solo en el cliente
// por la anotacion `@EventBusSubscriber(value = Dist.CLIENT, ...)` (FML escanea esas clases al
// construir el mod y solo las registra en el cliente). Asi el servidor nunca la carga. (o_O)
package team.visceral.organellium;

import team.visceral.organellium.common.util.Backend;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.EventBusSubscriber.Bus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.common.FlawlessFrames;
import team.visceral.organellium.common.data.fingerprint.FingerprintMeasure;
import team.visceral.organellium.common.data.fingerprint.HashedFingerprint;
import team.visceral.organellium.compat.OrganelliumCompat;
import team.visceral.organellium.glue.BenchmarkAutoPilot;
import team.visceral.organellium.render.bridge.cauce.metrics.CauceClientCommands;
import team.visceral.organellium.glue.OrganelliumClientCommands;
import team.visceral.organellium.render.bridge.cauce.CauceConfig;
import team.visceral.organellium.render.bridge.cauce.CauceOrchestrator;
import team.visceral.organellium.render.gui.OrganelliumOptions;
import team.visceral.organellium.render.gui.OrganelliumVendorMenu;
import team.visceral.organellium.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.render.profiling.LightDebugOverlay;
import team.visceral.organellium.render.profiling.RenderProfileClientCommands;

/**
 * La parte del mod que solo tiene sentido en el cliente. Ver la cabecera.
 */
@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.MOD, modid = Organellium.MODID)
public final class OrganelliumCliente {

    private static final Logger LOGGER = LoggerFactory.getLogger(Organellium.MODNAME);

    private OrganelliumCliente() {
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **EL COLOR DEL GLINT SE RELEE AL RECARGAR RECURSOS.**
     *
     * <p>La luz del encantamiento saca su color de la textura {@code enchanted_glint_*.png} del pack
     * activo (ver {@code GlintLight}). Ese color se cachea porque leer el PNG cada frame seria
     * absurdo; aqui se tira la cache en CADA recarga de recursos, asi que aplicar otro resourcepack
     * (o un F3+T) hace que la luz cambie de color sin reiniciar el juego. (^o^)</p>
     */
    @SubscribeEvent
    public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) rm -> {
            team.visceral.organellium.render.lighting.GlintLight.invalidar();
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): los modelos pueden cambiar al recargar
            // recursos (F3+T); el catalogo de cubos se rehace en la proxima extraccion. (o_-)
            team.visceral.organellium.render.tamiz.CatalogoCubos.invalidar();
        });
    }

    /**
     * [DELTA] (2026-10-31) TODO EL ARRANQUE DEL CLIENTE: la pantalla de configuracion, el
     * bootstrap del renderer Vulkan, el menu unificado, el registro de los tests y la huella.
     *
     * <p>Se llama desde el constructor del mod DENTRO de `if (dist == CLIENT)`, asi que en el
     * servidor no se ejecuta ni una linea (igual que antes de que el mod fuera comun). Lo que no
     * se puede es DEJAR el codigo aqui dentro: mientras estuvo en la clase del mod, el servidor
     * reventaba al construirlo (ver la cabecera). (x_x)</p>
     */
    @SubscribeEvent
    public static void onModSetup(final FMLClientSetupEvent event) {
        IEventBus modEventBus = OrganelliumContexto.bus();
        ModContainer modContainer = OrganelliumContexto.contenedor();

        modContainer.registerExtensionPoint(IConfigScreenFactory.class,
                (mc, screen) -> OrganelliumVendorMenu.configScreen(screen));

        // FASE 1 M2 (2026-10-12): con backend=vulkan, bootstrap manual del renderer Volcanic.
        // Su @Mod("vulkanmod") se elimino al vendorizar (net/vulkanmod/Initializer [DELTA]):
        // aca se le pasa NUESTRO bus/container para que registre sus listeners (CIT/fusion
        // model loaders, compat bootstrap, settings screen). Con gl = no se carga ni se toca.
        if (Backend.esVulkan()) {
            LOGGER.info("[VulkanBackend] backend=vulkan -> bootstrap net.vulkanmod.Initializer");
            // [DELTA] LUMINA PERF (2026-12-02): LA CAJA AL COMPILADOR, ANTES DE QUE NAZCA EL RENDERER.
            // El include GLSL ya no lleva el numero escrito: lo recibe como `#define` (ver
            // `ShaderDefines` y `VoxelOccupancyBuffer.definesDeCaja`). Tiene que ir ANTES del
            // `new Initializer(...)` porque ese constructor es el que acaba compilando shaders; si se
            // pusiera despues, el terreno se compilaria con el valor de reserva y habria DOS verdades.
            net.vulkanmod.vulkan.shader.SPIRVUtils.setOrgDefines(
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.definesDeCaja()); // (^_^)
            // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): variante de SHADERS del formato de 16 B;
            // tiene que fijarse ANTES de `new Initializer` (compila los pipelines). (o_-)
            net.vulkanmod.vulkan.shader.SPIRVUtils.setTerrain16(
                    net.vulkanmod.render.vertex.CustomVertexFormat.terrain16Activo());
            // [DELTA] LUMINA PERF (2026-12-02): la caja efectiva, en el log. Sin esta linea no hay forma
            // de saber si la clave del archivo llego (el sintoma de que NO llega es silencioso: el
            // default, y el campo con otra caja que la que el jugador cree).
            LOGGER.info("[caja] campo {}x{}x{} = {} secciones (clave `{}`={} vista={} chunks; se lee al arrancar)",
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.BOX_X,
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.BOX_Y,
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.BOX_Z,
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.SLOTS,
                    team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.CLAVE_CAJA,
                    team.visceral.organellium.glue.config.OrganelliumFlags.getInt(
                            team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.CLAVE_CAJA, 20),
                    net.minecraft.client.Minecraft.getInstance().options.renderDistance().get());
            new net.vulkanmod.Initializer(modEventBus, modContainer);

            // [DELTA] MEMORIA (2026-12-10): el medidor de RAM engancha la VRAM del vendor y los
            // sumideros de LUMINA. Va DESPUES del Initializer porque antes no hay device que leer. (o_-)
            team.visceral.organellium.render.MemoriaGpu.registrar();

            // [DELTA] MEMORIA (2026-12-14): S0 del plan `atlas-disperso.md` - que puede el device
            // con imagenes dispersas. Solo informa. (o_-)
            team.visceral.organellium.render.lighting.AtlasDisperso.informar();

            // [DELTA] LUMINA (2026-10-21) + MENU UNIFICADO (2026-10-22): con Vulkan, Opciones -> Video
            // abre la pantalla del VENDOR (net.vulkanmod.config.gui.VOptionScreen), no la nuestra (el
            // mixin nuestro esta bajo el prefijo "gui/", que el MixinPlugin descarta con el backend
            // Vulkan). El vendor tiene un registro publico de entradas de mod => instalamos ahi UNA
            // sola entrada con NUESTRO nombre que devuelve sus paginas + las nuestras (LUMINA,
            // Rendimiento). Sin esto las perillas nuestras no aparecian en ningun sitio (el General:
            // "las configuraciones no se ven") y la pantalla quedaba partida entre dos marcas. (^-^)
            team.visceral.organellium.render.gui.OrganelliumVendorMenu.register();
        }

        if ("true".equals(System.getProperty("organellium.enableGameTest"))) {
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

        // [DELTA] (2026-10-31) EL RESTO DEL SETUP DE CLIENTE (la pantalla, el autopilot y el
        // overlay de luz). Antes vivian en `onClientSetup` (FMLClientSetupEvent) y en el
        // constructor del mod; ahora todo el cliente esta aqui, en una clase que el servidor
        // nunca carga. El ORDEN importa: el bootstrap del vendor va ANTES que el autopilot (el
        // autopilot usa el renderer). (o_O)
        FlawlessFrames.onClientInitialization();
        new LightDebugOverlay();
        // Benchmark autopilot + FPS sampler (harness A/B). Ticker lives on the GAME bus.
        NeoForge.EVENT_BUS.register(BenchmarkAutoPilot.getInstance());
    }

    /** [DELTA] (2026-10-31) El pipeline de render (indirect draw). (o_-) */
    private static void initializeRenderPipeline() {
        LOGGER.info("Indirect draw property: {} (isAvailable={})",
                System.getProperty("organellium.render.indirect_draw"), IndirectDrawConfig.isAvailable());

        if (!IndirectDrawConfig.isAvailable()) {
            return;
        }

        var compatibility = OrganelliumCompat.manager();
        if (!compatibility.isModuleCompatible("indirect_draw")) {
            IndirectDrawConfig.setFallbackReason(IndirectDrawConfig.IndirectDrawFallbackReason.DRIVER_ERROR);
            Organellium.logger().warn(
                    "Indirect draw disabled due to incompatible mods. Run /organellium compat for details.");
        }
    }

    /** [DELTA] (2026-10-31) La huella en disco (la mide el cliente; el servidor no la toca). (o_-) */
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
            OrganelliumOptions cfg = Organellium.options();
            cfg.notifications.hasSeenDonationPrompt = false;
            cfg.notifications.hasClearedDonationButton = false;

            try {
                OrganelliumOptions.writeToDisk(cfg);
            } catch (IOException e) {
                LOGGER.error("Failed to update config file", e);
            }
        }
    }
}
