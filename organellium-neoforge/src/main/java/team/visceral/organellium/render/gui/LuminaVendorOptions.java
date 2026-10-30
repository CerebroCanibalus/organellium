// [DELTA]
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.ModSettingsRegistry;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.SwitchOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.LuminaConfig;
import team.visceral.organellium.glue.config.LuminaQuality;
import team.visceral.organellium.glue.config.LuminaSettings;

/**
 * [DELTA] LUMINA (2026-10-21): LAS PERILLAS DE LUMINA EN LA PANTALLA QUE SE ABRE DE VERDAD.
 *
 * <p><b>POR QUE EXISTE ESTE FICHERO (el bug que|reporto el General: "las configuraciones no se
 * ven")</b>: con el backend canonico <b>Vulkan</b>, {@code Opciones -> Video} abre la pantalla del
 * <b>VENDOR</b> ({@code net.vulkanmod.config.gui.VOptionScreen}), NO la nuestra
 * ({@code OrganelliumVideoOptionsScreen}). El motivo: nuestro mixin
 * ({@code render/mixin/gui/hooks/OptionsScreenMixin}) vive bajo el prefijo {@code "gui/"}, que el
 * {@code MixinPlugin} descarta cuando el backend es Vulkan (es un mixin del camino GL), mientras que
 * el del vendor ({@code net/vulkanmod/mixin/screen/OptionsScreenM}) si aplica. Resultado: la pagina
 * LUMINA (y las demas nuestras) NO aparecian en Opciones -> Video, solo en
 * {@code Mods -> Organellium -> Config}.</p>
 *
 * <p><b>LA VIA</b>: el vendor tiene un registro publico de entradas de mod
 * ({@link ModSettingsRegistry#addModEntry}) que es lo que dibuja el icono y los botones de pagina
 * en la columna izquierda de su pantalla. Desde 2026-10-22 la entrada la instala
 * {@link OrganelliumVendorMenu} (UNA sola, con nuestro nombre) y esta clase solo APORTA sus bloques
 * ({@link #luminaBlocks()}, que van dentro de Graficos, y {@link #performanceBlocks()}).
 * </p>
 *
 * <p><b>EL ESTADO</b>: el MISMO {@link LuminaSettings} (el POJO del archivo
 * {@code config/organellium-light.properties}). El getter de cada opcion lee el valor EFECTIVO del
 * motor ({@link LuminaConfig}, que ya aplica -D > archivo > default) y el setter escribe en el
 * POJO; el "Apply" de la pantalla lo persiste en el archivo. Los cambios se aplican al
 * <b>reiniciar</b> (los flags del motor se leen en {@code static final}).</p>
 */
public final class LuminaVendorOptions {

    /** El estado vivo (se recarga del archivo cada vez que se abre la pantalla). */
    private static LuminaSettings settings = LuminaSettings.load();

    private LuminaVendorOptions() {
    }

    /**
     * Persiste las perillas de LUMINA en {@code organellium-light.properties}. Lo llama el "Apply" de
     * la entrada unificada del menu ({@link OrganelliumVendorMenu}). (^-^)
     */
    public static void persistSettings() {
        settings.persist();
        Organellium.logger().info(
                "[LUMINA] cambios guardados en organellium-light.properties (se aplican al reiniciar)");
    }

    /**
     * [DELTA] 2026-10-22: LUMINA ya NO es una pagina aparte. El General lo dijo claro: "LUMINA deberia
     * estar en graficos". Y tiene razon por la via obvia: la iluminacion es COMO SE VE EL MUNDO, no un
     * cajon tecnico; el jugador que quiere tocar la luz abre Graficos, igual que abre Graficos para las
     * nubes. Asi que esto devuelve BLOQUES y los coloca {@link OrganelliumVendorMenu} en esa pagina.
     * (^-^)
     */
    public static OptionBlock[] luminaBlocks() {
        settings = LuminaSettings.load();          // recarga del archivo (el jugador pudo editarlo a mano)
        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.pages.lumina").getString(),
                        new net.vulkanmod.config.option.Option<?>[] {
                                engineOption(),
                                resolutionOption(),
                                entityShadowsOption(),
                                blockShadowsOption()
                        })
        };
    }

    /**
     * El bloque del ANALIZADOR de translucidos, para la pagina de RENDIMIENTO (es una perilla de
     * jugador con default ON: medido, DYNAMIC cae de 100% a 20,7% de las secciones). (^-^)
     */
    public static OptionBlock[] performanceBlocks() {
        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.translucency").getString(),
                        new net.vulkanmod.config.option.Option<?>[] { translucentQuadAnalyzerOption(), leavesCullingOption() })
        };
    }

    /**
     * El ANALIZADOR NONE/STATIC/DYNAMIC del backend Vulkan. Medido: DYNAMIC cae de 100% a 20,7% de
     * las secciones => ~79% deja de gastar uno de los 15 slots de re-sort por frame. El getter lee el
     * valor EFECTIVO del json del jugador; el system property lo pisa solo en desarrollo. (^-^)
     */
    private static net.vulkanmod.config.option.Option<Boolean> translucentQuadAnalyzerOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.translucent_quad_analyzer.name"),
                v -> Organellium.options().performance.useTranslucentQuadAnalyzer = v,
                () -> Organellium.options().performance.useTranslucentQuadAnalyzer)
                .setTooltip(Component.translatable("organellium.options.translucent_quad_analyzer.tooltip"));
    }

    /**
     * [DELTA] (2026-10-29) Culling interno de hojas en modo FANCY (opt-in). En FAST siempre es
     * agresivo. (^-^)
     */
    private static net.vulkanmod.config.option.Option<Boolean> leavesCullingOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.leaves_culling.name"),
                v -> Organellium.options().quality.leavesCulling = v,
                () -> Organellium.options().quality.leavesCulling)
                .setTooltip(Component.translatable("organellium.options.leaves_culling.tooltip"));
    }

    /**
     * [DELTA] (2026-10-30) LAS PERILLAS DE LA NIEBLA (docs/plans/niebla-gpu.md).
     *
     * <p>Viven en su propia clase ({@code team.visceral.organellium.render.fog.NieblaOpciones}) y no
     * aqui: esta clase tiene un {@code static} que LEE el archivo del jugador al cargarse, asi que
     * sus perillas no se pueden construir en un test (NPE) => un fallo del menu seria invisible
     * hasta que alguien abriera la pantalla de opciones en un cliente.</p>
     */
    public static OptionBlock[] nieblaBlocks() {
        return team.visceral.organellium.render.fog.NieblaOpciones.bloques();
    }

    private static net.vulkanmod.config.option.Option<Boolean> engineOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.engine.name"),
                v -> settings.engine = v,
                LuminaConfig::engineEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.engine.tooltip"));
    }

    private static net.vulkanmod.config.option.Option<Integer> resolutionOption() {
        CyclingOption<Integer> option = new CyclingOption<>(
                Component.translatable("organellium.options.lumina.resolution.name"),
                new Integer[] { 1, 2, 4 },
                v -> settings.resolution = v,
                LuminaConfig::lightResolution);
        // Sin translator, `getDisplayedValue` (el texto del boton) revientaria con NPE.
        option.setTranslator(v -> Component.translatable(
                LuminaQuality.ofLattice(v).getLocalizedName().getString()));
        option.setTooltip(Component.translatable("organellium.options.lumina.resolution.tooltip"));
        return option;
    }

    private static net.vulkanmod.config.option.Option<Boolean> entityShadowsOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.entity_shadows.name"),
                v -> settings.entityShadows = v,
                LuminaConfig::entityShadowsEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.entity_shadows.tooltip"));
    }

    private static net.vulkanmod.config.option.Option<Boolean> blockShadowsOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.block_shadows.name"),
                v -> settings.blockShadows = v,
                LuminaConfig::blockShadowsEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.block_shadows.tooltip"));
    }
}
