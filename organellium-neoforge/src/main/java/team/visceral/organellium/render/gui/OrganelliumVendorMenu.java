// [DELTA] Organellium (2026-10-22) - Module: neoforge
// EL MENU DE OPCIONES ES NUESTRO (rebranding + rediseno, 2026-10-22; auditoria 2026-11-15).
//
// EL PROBLEMA (reportado por el General): en Opciones -> Video el vendor dibujaba DOS entradas, la
// suya ("Volcanic", con Video/Shaders/Graphics/Optimizations/Other) y la nuestra ("Organellium", solo
// con LUMINA). La pantalla quedaba PARTIDA en dos marcas. Y encima el orden era el del vendor: un
// cajon "Optimizations" que no dice nada (todo el mod va de optimizar) y LUMINA encerrada en su propia
// pestana, cuando la iluminacion es como se ve el mundo.
//
// LA VIA (dos piezas, ninguna toca la pantalla del vendor):
//   1) El registry del vendor es un Set publico y mutable (ModSettingsRegistry.getModEntries()):
//      sacamos SU entrada y dejamos UNA sola con nuestro nombre y nuestro icono.
//   2) Sus opciones las devuelve EN BLOQUES (OptionBlock[]), y cada bloque es un tema. Este fichero
//      los REAGRUPA por lo que el jugador busca ("pantalla", "graficos", "rendimiento"...), asi que el
//      orden y los titulos son nuestros sin reescribir una sola opcion.
//
// LA REGLA DEL REDISENO (del General): "de la forma que seria OBVIO para el jugador que debe estar
// ahi, no importa si tenemos menus grandes". Por eso:
//   - Graficos = TODO lo que cambia como se ve (incluida la iluminacion LUMINA y la niebla).
//   - Rendimiento = TODO lo que cambia como corre pero no se ve (culling, subida de chunks, colas).
//   - Pantalla = ventana, monitor, escala de la interfaz y el reescalado (VSR) / antialiasing.
//   - Interfaz = los elementos que se pintan encima del mundo.
//   - Shaders y Avanzado (dispositivo Vulkan) al final.
//
// [DELTA] (2026-11-15) AUDITORIA PARA EL PRIMER PLAYTEST PUBLICO. Lo que cambio y POR QUE:
//   1. Este es el UNICO menu del mod. Con `render.backend` por defecto `vulkan` (ya lo era en el
//      `.kts`; ahora tambien en el codigo) la pantalla estilo Sodium
//      (`OrganelliumVideoOptionsScreen`/`OrganelliumGameOptionPages`) se BORRO: mantener dos menus
//      con perillas distintas era garantizar que el jugador viera uno u otro segun el flag.
//   2. "Otro" desaparece como cajon. La cola de frames, las animaciones de textura y el selector de
//      dispositivo tienen su propio bloque con titulo (y su pagina): antes habia que sacarlos por
//      INDICE de un array sin nombre.
//   3. La resolucion interna y el enfoque del VSR ya no aparecen/desaparecen al ciclar el preset:
//      son filas FIJAS en gris salvo "Personalizado" (ver `Options.getOtherOpts`). Asi el
//      reescalado puede vivir en Pantalla sin que reconstruir la pagina tire los cambios pendientes.
//   4. `disableHiDPI` SOLO se dibuja en macOS: su unica lectura en todo el arbol esta detras de
//      `Platform.isMacOS()` (`VkSurfaceUtil`, `WindowMixin`), asi que en Windows/Linux era un
//      interruptor que no hacia NADA. Un toggle que miente es peor que uno que no esta.
//   5. El LOD sale del menu (y de la clave del archivo): subsistema descartado para el playtest. El
//      subsistema sigue en el codigo, apagado y sin interruptor de jugador.
//   6. Worldgen deja de ser una lista de 13 filas sin estructura: Motor / Hilos / Biomas (LENIN) /
//      Oceanos (LENIN) / Experimental, cada uno con su cabecera.
//   7. Lo experimental se MARCA en el texto ("(experimental)"), no se esconde: el jugador que lo
//      enciende sabe que lo esta encendiendo.
//
// ATRIBUCION (LGPL-3.0, no negociable): el motor de Vulkan es un fork de Volcanic/VulkanMod. La
// atribucion visible vive en el tooltip de la pagina "Avanzado" y en el README; la MARCA de la UI es
// Organellium.
package team.visceral.organellium.render.gui;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.Platform;
import net.vulkanmod.config.gui.ModSettingsEntry;
import net.vulkanmod.config.gui.ModSettingsRegistry;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.gui.VOptionScreen;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.OptionPage;
import net.vulkanmod.config.option.Options;
import team.visceral.organellium.Organellium;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class OrganelliumVendorMenu {

    /** El icono del mod (el logo detallado, el mismo que usa la pantalla de carga). (^-^) */
    private static final ResourceLocation ICON = ResourceLocation.fromNamespaceAndPath(
            Organellium.MODID, "textures/organellium/gui/logo.png");

    /** La marca que el vendor puso a su propia entrada; se retira de la lista. (o_O) */
    private static final String VENDOR_ENTRY_NAME = "Volcanic";

    private static boolean installed;

    private OrganelliumVendorMenu() {
    }

    /**
     * Instala la entrada UNICA. Idempotente y a prueba de balas: si algo del vendor cambia de forma,
     * el arranque NO se rompe (sin menu se juega igual; con el menu partido tambien, pero se nota).
     * (o_O)
     */
    public static void register() {
        if (installed) {
            return;
        }

        try {
            install();
            installed = true;
        } catch (Throwable t) {
            Organellium.logger().warn("[Menu] no pude unificar el menu de opciones: " + t);
        }
    }

    private static void install() {
        final ModSettingsRegistry registry = ModSettingsRegistry.INSTANCE;

        // 1) Fuera la entrada del vendor: su marca y su onApply (que escribe SU config). Nosotros
        // escribimos la suya Y las nuestras en el mismo Apply. (^-^)
        registry.getModEntries().removeIf(entry -> VENDOR_ENTRY_NAME.equals(entry.modName.getString()));

        // 2) UNA entrada: sus paginas (motor Vulkan) + las nuestras (LUMINA, Niebla, Worldgen), ya
        // reorganizadas por tema.
        registry.addModEntry(new ModSettingsEntry(
                Component.literal(Organellium.MODNAME),
                () -> ICON,
                OrganelliumVendorMenu::pages,
                OrganelliumVendorMenu::apply));

        Organellium.logger().info("[Menu] opciones unificadas bajo '" + Organellium.MODNAME + "'");
    }

    /**
     * [DELTA] (2026-11-15) LA PANTALLA DE OPCIONES DE LA ENTRADA DEL MOD (Mods -&gt; Config).
     *
     * <p>Es la MISMA del boton de Video: una sola pantalla para todo el mod (el jugador no tiene que
     * aprender dos). Sin backend Vulkan no hay {@code Initializer.CONFIG} (el motor no arranco), y
     * construir la pantalla del vendor sin el reventaria al pintar la primera perilla: en ese caso se
     * devuelve un aviso que dice como arreglarlo, en vez de un crash o una pantalla vacia. (o_O)</p>
     */
    public static Screen configScreen(Screen parent) {
        // OJO: NO se puede preguntar por `Initializer.CONFIG == null`. Leer ese campo CARGA la clase
        // `Initializer`, y su bloque estatico llama a `Platform.init()` (GLFW) y escribe el config del
        // motor: en el camino legacy eso seria inicializar GLFW a mitad de partida. La pregunta
        // correcta es la MISMA que usa el arranque para decidir si el motor existe:
        // `organellium.render.backend` (default vulkan). (o_O)
        if (!"vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "vulkan"))) {
            return new PantallaSinBackend(parent);
        }

        return new VOptionScreen(Component.translatable("organellium.options.screen.title"), parent);
    }

    /**
     * Las paginas que la pantalla dibuja, POR TEMA (ver la cabecera). Cada {@code Option} aparece
     * EXACTAMENTE una vez: el vendor construye las opciones en cada llamada y las repartimos por
     * referencia, no las reconstruimos (si se reconstruyeran, los cambios se perderian al aplicar).
     * (o_O)
     */
    private static List<OptionPage> pages() {
        try {
            return themedPages();
        } catch (Throwable t) {
            // Si el vendor cambia la forma de sus bloques, esto cae AQUI en vez de dejar al jugador
            // sin menu: se devuelven sus paginas tal cual y las nuestras detras. (o_O)
            Organellium.logger().warn("[Menu] no pude organizar las paginas por tema (uso las del motor): " + t);
            // En este camino la pagina de shaders es la del VENDOR, con su nombre.
            Options.shaderPageName = tr("vulkanmod.options.pages.shaders");

            final List<OptionPage> fallback = new ArrayList<>(Options.getOptionPages());
            fallback.add(page("organellium.options.pages.worldgen", concatAll(
                    WorldgenVendorOptions.engineBlocks(), ModulosVendorOptions.brujulaBloques())));
            // LUMINA y la niebla juntas (las dos son "como se ve el mundo"), y el rendimiento aparte:
            // es el mismo reparto que el camino normal, solo que sin poder fundirlo con sus bloques.
            fallback.add(page("organellium.options.pages.lumina", concatAll(
                    VanillaVendorOptions.visionBlocks(), ModulosVendorOptions.granoBloques(),
                    LuminaVendorOptions.luminaBlocks(), LuminaVendorOptions.nieblaBlocks())));
            fallback.add(page("organellium.options.pages.performance", concatAll(
                    ModulosVendorOptions.vitrinaBloques(), ModulosVendorOptions.calmaBloques(),
                    ModulosVendorOptions.ligeroBloques(), ModulosVendorOptions.ritmoBloques(),
                    ModulosVendorOptions.pulsoBloques(), ModulosVendorOptions.mateBloques(),
                    LuminaVendorOptions.performanceBlocks())));
            return fallback;
        }
    }

    private static List<OptionPage> themedPages() {
        // Los bloques del vendor, tal como los construye (el orden de dentro es su contrato).
        // OJO: cada `get...Opts()` construye objetos NUEVOS (el de shaders y el de "otros" son los
        // unicos con cache) => se llama UNA vez por familia y se reparte por referencia.
        final OptionBlock[] video = Options.getVideoOpts();
        final OptionBlock[] graphics = Options.getGraphicsOpts();
        final OptionBlock[] performance = Options.getOptimizationOpts();
        final OptionBlock[] other = Options.getOtherOpts();
        final OptionBlock[] shaders = Options.getShaderOpts();

        final Option<?>[] window = video[0].options();   // modo de ventana, resolucion, refresco, limite FPS, vsync, HiDPI
        final Option<?>[] hud = video[1].options();      // escala de la interfaz, brillo
        final Option<?>[] overlay = video[2].options();  // view bobbing, indicador de ataque, indicador de autoguardado
        final Option<?>[] world = graphics[0].options(); // distancia de render, de simulacion, prioridad de chunks
        final Option<?>[] look = graphics[1].options();  // modo grafico, particulas, nubes, oclusion ambiental, mezcla de biomas
        final Option<?>[] detail = graphics[2].options();// sombras de entidades, distancia de entidades, mipmaps
        final Option<?>[] preset = performance[0].options();
        final Option<?>[] engine = performance[1].options(); // oclusion, capa opaca unica, indirect draw, subida adaptativa, fade in, culling de particulas

        // --- PANTALLA (el monitor y la ventana) ------------------------------------------------
        // [DELTA] (2026-11-15) `disableHiDPI` solo en macOS: es donde su lectura existe de verdad
        // (`VkSurfaceUtil` y `WindowMixin` la miran detras de `Platform.isMacOS()`). En el resto de
        // sistemas era un interruptor que no cambiaba NADA. (x_x)
        final Option<?>[] ventana = Platform.isMacOS() ? window : slice(window, 0, 5);

        // [DELTA] VANILLA EN EL MENU (2026-12-19): guiScale (tamano de HUD) sale de Pantalla y pasa
        // a Interfaz, junto al chat; alli vive lo que se pinta encima del mundo. (o_-)
        final OptionPage display = new OptionPage(tr("organellium.options.pages.display"), new OptionBlock[] {
                block("organellium.options.blocks.window", ventana),
                new OptionBlock(graphics[3].title(), graphics[3].options()), // Antialiasing (titulo del vendor)
                new OptionBlock(other[0].title(), other[0].options())        // Escalado de resolucion (VSR)
        });

        // --- GRAFICOS (como se ve el mundo) ----------------------------------------------------
        // [DELTA] (2026-10-30) Y LA NIEBLA, por el mismo motivo que LUMINA: es como se ve el
        // mundo (docs/plans/niebla-gpu.md). [DELTA 2026-12-19] Aqui viven tambien la vision/FOV
        // de vanilla y el GRANO (dither): los dos son como se ve la imagen. (o_-)
        final OptionPage graphs = new OptionPage(tr("organellium.options.pages.graphics"), concatAll(
                new OptionBlock[] {
                        // [DELTA] MERMA (2026-12-23) OPCIONES: la distancia de degradado va ARRIBA de
                        // la de vision; la de vision es la renderDistance de vanilla extendida a 128
                        // (por encima de 32 enciende MERMA) y debajo queda la de simulacion. (o_-)
                        block(MermaVendorOptions.CLAVE_BLOQUE, new Option<?>[] {
                                MermaVendorOptions.degradadoOpcion(),
                                MermaVendorOptions.visionOpcion(),
                                world[1]
                        }),
                        block("organellium.options.blocks.quality", look),
                        block("organellium.options.blocks.detail", detail),
                        block("organellium.options.blocks.brightness", slice(hud, 1, 1))
                },
                VanillaVendorOptions.visionBlocks(),
                ModulosVendorOptions.granoBloques(),
                // LUMINA vive AQUI: la iluminacion es como se ve el mundo. (^-^)
                LuminaVendorOptions.luminaBlocks(),
                LuminaVendorOptions.nieblaBlocks()));

        // --- RENDIMIENTO (como corre, sin cambiar la imagen) -----------------------------------
        // [DELTA] MODULOS EN EL MENU (2026-12-19): aqui entran VITRINA, CALMA, LIGERO, RITMO,
        // PUNTUAL y MATE (corren sin cambiar la imagen). (o_-)
        final OptionPage perf = new OptionPage(tr("organellium.options.pages.performance"), concatAll(
                new OptionBlock[] {
                        block("organellium.options.blocks.preset", preset),
                        block("organellium.options.blocks.renderer", slice(engine, 0, 3)),
                        block("organellium.options.blocks.chunks",
                                new Option<?>[] { engine[3], engine[4], world[2] }),
                        block("organellium.options.blocks.effects",
                                new Option<?>[] { engine[5] }),
                        new OptionBlock(other[1].title(), other[1].options()),  // cola de frames
                        new OptionBlock(other[2].title(), other[2].options())   // animaciones de textura
                },
                ModulosVendorOptions.vitrinaBloques(),
                ModulosVendorOptions.calmaBloques(),
                ModulosVendorOptions.ligeroBloques(),
                ModulosVendorOptions.ritmoBloques(),
                ModulosVendorOptions.pulsoBloques(),
                ModulosVendorOptions.mateBloques(),
                LuminaVendorOptions.performanceBlocks()));

        // --- INTERFAZ (lo que se pinta encima del mundo) ---------------------------------------
        // [DELTA] VANILLA EN EL MENU (2026-12-19): HUD (guiScale) + chat + overlay. (o_-)
        final OptionPage ui = page("organellium.options.pages.interface", concatAll(
                VanillaVendorOptions.hudBlocks(hud[0]),
                VanillaVendorOptions.chatBlocks(),
                VanillaVendorOptions.chatExtraBlocks(),
                new OptionBlock[] { block("organellium.options.blocks.overlay", overlay) }));

        // --- SHADERS (su navegacion propia: un solo bloque) ------------------------------------
        final OptionPage shaderPage = page("organellium.options.pages.shaders", shaders);
        // El refresco de la navegacion busca la pagina POR NOMBRE: le damos el que acabamos de usar.
        Options.shaderPageName = shaderPage.name;

        // --- GENERACION DEL MUNDO (motor propio + /locate de BRUJULA) --------------------------
        final OptionPage worldgenPage = page("organellium.options.pages.worldgen", concatAll(
                WorldgenVendorOptions.engineBlocks(), ModulosVendorOptions.brujulaBloques()));

        // --- AVANZADO (el dispositivo Vulkan: quien dibuja) ------------------------------------
        final OptionPage advanced = page("organellium.options.pages.advanced", new OptionBlock[] {
                new OptionBlock(other[3].title(), other[3].options())
        });

        return List.of(display, graphs, perf, worldgenPage, ui, shaderPage, advanced);
    }

    /**
     * "Apply": se persiste TODO lo que la pantalla puede haber cambiado. El orden no importa (cada
     * archivo es suyo), pero los dos tienen que estar o el jugador pierde la mitad de su cambio.
     * (o_O)
     */
    private static void apply() {
        // 0) [DELTA] VANILLA EN EL MENU (2026-12-19): las opciones de VANILLA (FOV, HUD, chat...)
        // viven en Minecraft.options y esta pantalla no es una OptionsSubScreen: sin este save se
        // aplicaban en memoria y se perdian al reiniciar. Va ANTES de las nuestras (cada archivo
        // es suyo; aqui se persiste el options.txt). (o_-)
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            // [DELTA] MERMA (2026-12-23) HOTFIX: con la vista >32 forzada, renderDistance vale
            // 124 en memoria; el codec de vanilla solo admite [2:33] y `Options.save` registraba
            // ERROR ("Value 124 outside of range") y tiraba la clave. Se guarda con 32 valido y
            // se restaura el valor efectivo en memoria. (o_-)
            net.minecraft.client.OptionInstance<Integer> rd = mc.options.renderDistance();
            int pedido = rd.get();
            boolean fuera = pedido > 32;
            if (fuera) {
                rd.value = 32;
            }
            mc.options.save();
            if (fuera) {
                rd.value = pedido;
            }
        } catch (Throwable t) {
            Organellium.logger().warn("[Menu] no pude guardar options.txt: " + t);
        }

        // 1) La config del motor Vulkan (la que el vendor escribia desde su propia entrada).
        if (Initializer.CONFIG != null) {
            Initializer.CONFIG.write();
        }

        // 2) Las perillas nuestras de LUMINA (organellium-light.properties).
        LuminaVendorOptions.persistSettings();

        // 3) Las del MOTOR de generacion (organellium-engine.properties). Se escriben SIEMPRE,
        // aunque el jugador no las haya tocado: persist() vuelca el POJO completo y es lo que el
        // motor lee al arrancar. (o_o)
        WorldgenVendorOptions.persistSettings();

        // 4) Las perillas nuestras del resto (organellium-options.json: analizador de translucidos,
        // culling de hojas, niebla...).
        try {
            OrganelliumOptions.writeToDisk(Organellium.options());
        } catch (IOException e) {
            Organellium.logger().warn("[Menu] no pude guardar " + Organellium.MODID + "-options.json: " + e);
        }
    }

    // --- Utilidades de ensamblado ---------------------------------------------------------------

    private static OptionPage page(String titleKey, OptionBlock[] blocks) {
        return new OptionPage(tr(titleKey), blocks);
    }

    private static OptionBlock block(String titleKey, Option<?>[] options) {
        return new OptionBlock(tr(titleKey), options);
    }

    private static String tr(String key) {
        return Component.translatable(key).getString();
    }

    /**
     * Un trozo de un bloque del vendor. Falla RUIDOSAMENTE si el indice no cuadra: preferimos el menu
     * del motor (el catch de {@code pages()}) a un menu con opciones de menos. (o_O)
     */
    private static Option<?>[] slice(Option<?>[] src, int from, int count) {
        if (from < 0 || count < 0 || from + count > src.length) {
            throw new IllegalStateException(
                    "bloque del vendor con forma inesperada: " + from + "+" + count + " de " + src.length);
        }
        return Arrays.copyOfRange(src, from, from + count);
    }

    private static OptionBlock[] concat(OptionBlock[] first, OptionBlock[] second) {
        final OptionBlock[] all = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, all, first.length, second.length);
        return all;
    }

    /** Concatena N grupos de bloques en orden (sin anidar concat 2 a 2). (o_-) */
    private static OptionBlock[] concatAll(OptionBlock[]... groups) {
        int total = 0;
        for (OptionBlock[] g : groups) {
            total += g.length;
        }
        final OptionBlock[] all = new OptionBlock[total];
        int pos = 0;
        for (OptionBlock[] g : groups) {
            System.arraycopy(g, 0, all, pos, g.length);
            pos += g.length;
        }
        return all;
    }
}