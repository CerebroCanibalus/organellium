// [DELTA] VANILLA EN EL MENU (2026-12-19) - Module: neoforge
//
// LAS OPCIONES VANILLA QUE FALTABAN EN NUESTRA PANTALLA UNICA.
//
// POR QUE EXISTE: el General reporto que no habia control de FOV ni de tamano de HUD, y pidio
// revisar que otras opciones vanilla faltaban. La pantalla unica sustituye a VideoSettingsScreen,
// pero FOV vive en la pantalla principal de Opciones y el resto (efectos de camara, chat, HUD) en
// subpantallas que el menu del vendor nunca mostro. Aqui se exponen como OptionBlock[] con el
// MISMO patron: getter lee el OptionInstance de vanilla, setter lo escribe; "Apply" de la pantalla
// persiste todo con Minecraft.options.save() (ver OrganelliumVendorMenu.apply). (o_-)
//
// REPARTO:
//   - visionBlocks(): FOV y efectos de camara/pantalla (Graficos).
//   - hudBlocks(guiScale): tamano de HUD (guiScale, que antes estaba en Pantalla) + blur del menu.
//   - chatBlocks()/chatExtraBlocks(): chat (escala, ancho, alto, opacidad, color, enlaces,
//     subtitulos, debug reducido...) en Interfaz.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.RangeOption;
import net.vulkanmod.config.option.SwitchOption;

/**
 * [DELTA] VANILLA EN EL MENU (2026-12-19) FOV, HUD y chat de vanilla dentro de la pantalla unica.
 * (o_-)
 */
public final class VanillaVendorOptions {

    private VanillaVendorOptions() {
    }

    /** Camara y vision: FOV y los efectos de pantalla/camara de vanilla. (o_-) */
    public static OptionBlock[] visionBlocks() {
        Minecraft mc = Minecraft.getInstance();
        Options o = mc.options;
        return new OptionBlock[] {
                new OptionBlock(Component.translatable("organellium.options.blocks.vision").getString(),
                        new Option<?>[] {
                                fov(o),
                                porcentaje(o.fovEffectScale(), "options.fovEffectScale.tooltip"),
                                porcentaje(o.screenEffectScale(), "options.screenEffectScale.tooltip"),
                                porcentaje(o.darknessEffectScale(), "options.darknessEffectScale.tooltip"),
                                porcentaje(o.glintSpeed(), "options.glintSpeed.tooltip"),
                                porcentaje(o.glintStrength(), "options.glintStrength.tooltip"),
                                porcentaje(o.damageTiltStrength(), "options.damageTiltStrength.tooltip")
                        })
        };
    }

    /** HUD: tamano de la interfaz (guiScale) y el desenfoque de fondo de menus. (o_-) */
    public static OptionBlock[] hudBlocks(Option<?> guiScale) {
        Minecraft mc = Minecraft.getInstance();
        Options o = mc.options;
        RangeOption blur = new RangeOption(
                o.menuBackgroundBlurriness().caption,
                0, 10, 1,
                v -> v == 0 ? Component.translatable("options.off") : Component.literal(Integer.toString(v)),
                v -> o.menuBackgroundBlurriness().set(v),
                () -> o.menuBackgroundBlurriness().get());
        blur.setTooltip(Component.translatable("options.accessibility.menu_background_blurriness.tooltip"));
        return new OptionBlock[] {
                new OptionBlock(Component.translatable("organellium.options.blocks.hud").getString(),
                        new Option<?>[] { guiScale, blur })
        };
    }

    /** Chat: aspecto y tamano (escala, ancho, alto, opacidad, espaciado). (o_-) */
    public static OptionBlock[] chatBlocks() {
        Minecraft mc = Minecraft.getInstance();
        Options o = mc.options;
        CyclingOption<ChatVisiblity> visibilidad = new CyclingOption<>(
                o.chatVisibility().caption,
                ChatVisiblity.values(),
                v -> o.chatVisibility().set(v),
                () -> o.chatVisibility().get());
        visibilidad.setTranslator(ChatVisiblity::getCaption);
        return new OptionBlock[] {
                new OptionBlock(Component.translatable("organellium.options.blocks.chat").getString(),
                        new Option<?>[] {
                                visibilidad,
                                porcentaje(o.chatScale(), null),
                                porcentaje(o.chatWidth(), null),
                                porcentaje(o.chatHeightFocused(), null),
                                porcentaje(o.chatHeightUnfocused(), null),
                                porcentaje(o.chatOpacity(), null),
                                porcentaje(o.chatLineSpacing(), null),
                                porcentaje(o.textBackgroundOpacity(), null)
                        })
        };
    }

    /** Chat: interruptores de mensajes, enlaces, subtitulos y debug reducido. (o_-) */
    public static OptionBlock[] chatExtraBlocks() {
        Minecraft mc = Minecraft.getInstance();
        Options o = mc.options;
        return new OptionBlock[] {
                new OptionBlock(Component.translatable("organellium.options.blocks.chat_extra").getString(),
                        new Option<?>[] {
                                interruptor(o.chatColors()),
                                interruptor(o.chatLinks()),
                                interruptor(o.chatLinksPrompt()),
                                interruptor(o.backgroundForChatOnly()),
                                interruptor(o.autoSuggestions()),
                                interruptor(o.reducedDebugInfo()),
                                interruptor(o.showSubtitles())
                        })
        };
    }

    // ------------------------------------------------------------------ perillas vanilla

    /** FOV (30..110): la etiqueta de vanilla para 70 ("normal") y 110 ("quake pro"). (o_-) */
    private static Option<Integer> fov(Options o) {
        return new RangeOption(
                o.fov().caption,
                30, 110, 1,
                v -> {
                    if (v == 70) {
                        return Component.translatable("options.fov.min");
                    }
                    if (v == 110) {
                        return Component.translatable("options.fov.max");
                    }
                    return Component.literal(Integer.toString(v));
                },
                v -> o.fov().set(v),
                () -> o.fov().get());
    }

    /** Opcion doble de vanilla expuesta como porcentaje 0..100. (o_-) */
    private static RangeOption porcentaje(OptionInstance<Double> inst, String tooltipKey) {
        RangeOption o = new RangeOption(
                inst.caption,
                0, 100, 5,
                v -> Component.literal(v + "%"),
                v -> inst.set(v / 100.0),
                () -> (int) Math.round(inst.get() * 100.0));
        if (tooltipKey != null) {
            o.setTooltip(Component.translatable(tooltipKey));
        }
        return o;
    }

    private static Option<Boolean> interruptor(OptionInstance<Boolean> inst) {
        return new SwitchOption(inst.caption, v -> inst.set(v), () -> inst.get());
    }
}
