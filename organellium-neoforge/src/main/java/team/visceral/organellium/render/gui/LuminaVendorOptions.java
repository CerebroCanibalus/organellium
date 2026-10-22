// [DELTA]
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.config.gui.ModSettingsEntry;
import net.vulkanmod.config.gui.ModSettingsRegistry;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.OptionPage;
import net.vulkanmod.config.option.SwitchOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.LuminaConfig;
import team.visceral.organellium.glue.config.LuminaQuality;
import team.visceral.organellium.glue.config.LuminaSettings;

import java.util.List;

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
 * en la columna izquierda de su pantalla. Nos registramos ahi => la pagina LUMINA aparece en
 * Opciones -> Video, con el backend que sea.</p>
 *
 * <p><b>EL ESTADO</b>: el MISMO {@link LuminaSettings} (el POJO del archivo
 * {@code config/organellium-light.properties}). El getter de cada opcion lee el valor EFECTIVO del
 * motor ({@link LuminaConfig}, que ya aplica -D > archivo > default) y el setter escribe en el
 * POJO; el "Apply" de la pantalla lo persiste en el archivo. Los cambios se aplican al
 * <b>reiniciar</b> (los flags del motor se leen en {@code static final}).</p>
 */
public final class LuminaVendorOptions {

    /** El icono del mod (el mismo que usa nuestra pantalla). */
    private static final ResourceLocation ICON = ResourceLocation.fromNamespaceAndPath(
            Organellium.MODID, "textures/organellium/gui/logo_transparent.png");

    /** El estado vivo (se recarga del archivo cada vez que se abre la pantalla). */
    private static LuminaSettings settings = LuminaSettings.load();

    private LuminaVendorOptions() {
    }

    /**
     * Registra la entrada de Organellium en la pantalla de opciones del vendor.
     * Idempotente: si ya esta registrada, no hace nada.
     */
    public static void register() {
        try {
            for (ModSettingsEntry entry : ModSettingsRegistry.INSTANCE.getModEntries()) {
                if (LuminaVendorOptions.class.getName().equals(entry.modName.getString())) {
                    return;                 // ya registrada
                }
            }
            ModSettingsRegistry.INSTANCE.addModEntry(new ModSettingsEntry(
                    Component.literal(Organellium.MODNAME),
                    () -> ICON,
                    LuminaVendorOptions::pages,
                    () -> {
                        settings.persist();
                        Organellium.logger().info(
                                "[LUMINA] cambios guardados en organellium-light.properties (se aplican al reiniciar)");
                    }));
            Organellium.logger().info("[LUMINA] pagina de opciones registrada en la pantalla de video (Vulkan)");
        } catch (Throwable t) {
            // NUNCA reventar el arranque por una pagina de opciones: sin menu, el motor funciona igual.
            Organellium.logger().warn("[LUMINA] no pude registrar la pagina de opciones: " + t);
        }
    }

    /** Las paginas que el vendor dibuja. */
    private static List<OptionPage> pages() {
        settings = LuminaSettings.load();          // recarga del archivo (el jugador pudo editarlo a mano)
        return List.of(new OptionPage(
                Component.translatable("organellium.options.pages.lumina").getString(),
                new OptionBlock[] {
                        new OptionBlock("", new net.vulkanmod.config.option.Option<?>[] {
                                engineOption(),
                                resolutionOption(),
                                entityShadowsOption(),
                                blockShadowsOption()
                        })
                }));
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
