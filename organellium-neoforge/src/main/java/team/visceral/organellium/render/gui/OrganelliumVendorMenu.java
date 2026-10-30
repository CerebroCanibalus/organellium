// [DELTA] Organellium (2026-10-22) - Module: neoforge
// EL MENU DE OPCIONES ES NUESTRO (rebranding + rediseno, 2026-10-22).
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
//   - Graficos = TODO lo que cambia como se ve (incluida la iluminacion LUMINA).
//   - Rendimiento = TODO lo que cambia como corre pero no se ve (culling, subida de chunks, colas).
//   - Pantalla = ventana, monitor, escala de la interfaz y el reescalado (VSR) / antialiasing.
//   - Interfaz = los elementos que se pintan encima del mundo.
//   - Shaders y Avanzado (dispositivo Vulkan) al final.
//
// ATRIBUCION (LGPL-3.0, no negociable): el motor de Vulkan es un fork de Volcanic/VulkanMod. La
// atribucion visible vive en el tooltip de la pagina "Other" y en el README; la MARCA de la UI es
// Organellium.
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.gui.ModSettingsEntry;
import net.vulkanmod.config.gui.ModSettingsRegistry;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.OptionPage;
import net.vulkanmod.config.option.Options;
import team.visceral.organellium.Organellium;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class OrganelliumVendorMenu {

    /** El icono del mod (el logo detallado, el mismo que usa la pantalla de opciones propia). (^-^) */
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

        // 2) UNA entrada: sus paginas (motor Vulkan) + las nuestras (LUMINA, Rendimiento), ya
        // reorganizadas por tema.
        registry.addModEntry(new ModSettingsEntry(
                Component.literal(Organellium.MODNAME),
                () -> ICON,
                OrganelliumVendorMenu::pages,
                OrganelliumVendorMenu::apply));

        Organellium.logger().info("[Menu] opciones unificadas bajo '" + Organellium.MODNAME + "'");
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
            // Si el vendor cambia el orden de sus bloques, esto cae AQUI en vez de dejar al jugador
            // sin menu: se devuelven sus paginas tal cual y las nuestras detras. (o_O)
            Organellium.logger().warn("[Menu] no pude organizar las paginas por tema (uso las del motor): " + t);
            final List<OptionPage> fallback = new ArrayList<>(Options.getOptionPages());
            fallback.add(page("organellium.options.pages.lumina", LuminaVendorOptions.luminaBlocks()));
            fallback.add(page("organellium.options.pages.performance", LuminaVendorOptions.performanceBlocks()));
            // [DELTA] (2026-10-29) y WORLDGEN tambien en el camino de emergencia: si el vendor cambia
            // la forma de sus bloques, el jugador no se queda sin las perillas del motor. (o_o)
            fallback.add(page("organellium.options.pages.worldgen", WorldgenVendorOptions.engineBlocks()));
            return fallback;
        }
    }

    private static List<OptionPage> themedPages() {
        // Los bloques del vendor, tal como los construye (el orden de dentro es su contrato).
        final OptionBlock[] video = Options.getVideoOpts();
        final OptionBlock[] graphics = Options.getGraphicsOpts();
        final OptionBlock[] performance = Options.getOptimizationOpts();
        final OptionBlock[] other = Options.getOtherOpts();
        final OptionBlock[] shaders = Options.getShaderOpts();

        // Las opciones, por nombre y no por posicion a ciegas: si el indice no cuadra, `slice` revienta
        // y el catch de `pages()` devuelve el menu del motor. (o_O)
        final Option<?>[] window = video[0].options();   // modo de ventana, resolucion, refresco, limite FPS, vsync, HiDPI
        final Option<?>[] hud = video[1].options();      // escala de la interfaz, brillo
        final Option<?>[] overlay = video[2].options();  // view bobbing, indicador de ataque, indicador de autoguardado
        final Option<?>[] world = graphics[0].options(); // distancia de render, de simulacion, prioridad de chunks
        final Option<?>[] look = graphics[1].options();  // modo grafico, particulas, nubes, oclusion ambiental, mezcla de biomas
        final Option<?>[] detail = graphics[2].options();// sombras de entidades, distancia de entidades, mipmaps
        final Option<?>[] preset = performance[0].options();
        final Option<?>[] engine = performance[1].options(); // culling, capa opaca unica, indirect draw, subida adaptativa, fade in, culling de particulas

        // --- PANTALLA (el monitor y la ventana) ------------------------------------------------
        final OptionPage display = new OptionPage(tr("organellium.options.pages.display"), new OptionBlock[] {
                block("organellium.options.blocks.window", window),
                block("organellium.options.blocks.interface", slice(hud, 0, 1)),
                new OptionBlock(other[0].title(), other[0].options()),   // VSR (titulo del vendor)
                new OptionBlock(graphics[3].title(), graphics[3].options()) // Antialiasing (titulo del vendor)
        });

        // --- GRAFICOS (como se ve el mundo) ----------------------------------------------------
        // [DELTA] (2026-10-30) Y LA NIEBLA, por el mismo motivo que LUMINA: es como se ve el
        // mundo (docs/plans/niebla-gpu.md). `concat` solo toma DOS bloques => se anida.
        final OptionPage graphs = new OptionPage(tr("organellium.options.pages.graphics"), concat(
                concat(
                        new OptionBlock[] {
                                block("organellium.options.blocks.distance", slice(world, 0, 2)),
                                block("organellium.options.blocks.quality", look),
                                block("organellium.options.blocks.brightness", slice(hud, 1, 1)),
                                block("organellium.options.blocks.detail", detail)
                        },
                        // LUMINA vive AQUI: la iluminacion es como se ve el mundo. (^-^)
                        LuminaVendorOptions.luminaBlocks()),
                LuminaVendorOptions.nieblaBlocks()));

        // --- RENDIMIENTO (como corre, sin cambiar la imagen) -----------------------------------
        final OptionPage perf = new OptionPage(tr("organellium.options.pages.performance"), concat(
                new OptionBlock[] {
                        block("organellium.options.blocks.preset", preset),
                        block("organellium.options.blocks.renderer", slice(engine, 0, 3)),
                        block("organellium.options.blocks.chunks",
                                new Option<?>[] { engine[3], engine[4], world[2] }),
                        block("organellium.options.blocks.effects",
                                new Option<?>[] { engine[5], other[1].options()[1] }),
                        block("organellium.options.blocks.frames",
                                new Option<?>[] { other[1].options()[0] })
                },
                LuminaVendorOptions.performanceBlocks()));

        // --- INTERFAZ (lo que se pinta encima del mundo) ---------------------------------------
        final OptionPage ui = page("organellium.options.pages.interface", new OptionBlock[] {
                block("organellium.options.blocks.overlay", overlay)
        });

        // --- SHADERS (su navegacion propia: un solo bloque) ------------------------------------
        final OptionPage shaderPage = page("organellium.options.pages.shaders", shaders);

        // [DELTA] (2026-10-29) WORLDGEN vuelve al menu: se perdio en la unificacion de U1 porque
        // vivia en el modelo de opciones del CEREBRO. Ver WorldgenVendorOptions. (^-^)
        final OptionPage worldgenPage = page("organellium.options.pages.worldgen",
                WorldgenVendorOptions.engineBlocks());

        // --- AVANZADO (el dispositivo Vulkan: quien dibuja) ------------------------------------
        final OptionPage advanced = page("organellium.options.pages.advanced", new OptionBlock[] {
                block("organellium.options.blocks.device", slice(other[1].options(), 2, 1))
        });

        return List.of(display, graphs, perf, worldgenPage, ui, shaderPage, advanced);
    }

    /**
     * "Apply": se persiste TODO lo que la pantalla puede haber cambiado. El orden no importa (cada
     * archivo es suyo), pero los dos tienen que estar o el jugador pierde la mitad de su cambio.
     * (o_O)
     */
    private static void apply() {
        // 1) La config del motor Vulkan (la que el vendor escribia desde su propia entrada).
        if (Initializer.CONFIG != null) {
            Initializer.CONFIG.write();
        }

        // 2) Las perillas nuestras de LUMINA (organellium-light.properties).
        LuminaVendorOptions.persistSettings();

        // [DELTA] (2026-10-29) Las del MOTOR de generacion (organellium-engine.properties). Se
        // escriben SIEMPRE, aunque el jugador no las haya tocado: persist() vuelca el POJO completo y
        // es lo que el motor lee al arrancar. (o_o)
        WorldgenVendorOptions.persistSettings();

        // 3) Las perillas nuestras del resto (organellium-options.json: analizador de translucidos...).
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
}
