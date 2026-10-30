// [DELTA] (2026-10-30) - Module: neoforge
//
// LAS PERILLAS DE LA NIEBLA EN EL MENU (docs/plans/niebla-gpu.md).
//
// CLASE PROPIA (y no en `LuminaVendorOptions`) por DOS razones:
//   1. La niebla no tiene nada que ver con LUMINA: su estado son tres numeros del json del jugador.
//   2. `LuminaVendorOptions` tiene un `static` que LEE el archivo del jugador al cargarse => sus
//      perillas no se pueden construir en un test sin el arranque de vanilla (NPE) => un bug del
//      menu seria invisible hasta que alguien abriera la pantalla de opciones en un cliente.
//
// OJO: el menu del vendor se come en silencio una excepcion al construir las paginas: la pantalla
// se queda a medio construir y el Apply se dispara solo. El gate es `NieblaMenuTest`.
package team.visceral.organellium.render.fog;

import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.RangeOption;
import net.vulkanmod.config.option.SwitchOption;

import team.visceral.organellium.Organellium;

/**
 * [DELTA] (2026-10-30) El bloque de perillas de la niebla (pagina de Graficos).
 */
public final class NieblaOpciones {

    private NieblaOpciones() {
    }

    /** El bloque con las cuatro perillas: el motor y sus tres dials. */
    public static OptionBlock[] bloques() {
        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.niebla").getString(),
                        new Option<?>[] {
                                motor(),
                                inicio(),
                                altura(),
                                ominoso()
                        })
        };
    }

    private static Option<Boolean> motor() {
        Option<Boolean> option = new SwitchOption(
                Component.translatable("organellium.options.niebla.engine.name"),
                v -> Organellium.options().quality.fogGpu = v,
                // El getter lee el valor EFECTIVO (el system property PISA al json: si esta fijado, el
                // motor esta encendido aunque el interruptor del json diga que no). Es el mismo
                // patron que LUMINA ("el getter lee el valor efectivo del motor").
                () -> Niebla.pasActivo());
        option.setTooltip(Component.translatable("organellium.options.niebla.engine.tooltip"));
        return option;
    }

    private static Option<Integer> inicio() {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.niebla.start.name"),
                30, 90, 5,
                v -> Component.literal(v + "%"),
                v -> Organellium.options().quality.fogStart = v / 100.0f,
                () -> Math.round(Organellium.options().quality.fogStart * 100.0f));
        option.setTooltip(Component.translatable("organellium.options.niebla.start.tooltip"));
        return option;
    }

    private static Option<Integer> altura() {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.niebla.height.name"),
                0, 40, 1,
                v -> Component.literal(v + " bl"),
                v -> Organellium.options().quality.fogHeight = v,
                () -> Math.round(Organellium.options().quality.fogHeight));
        option.setTooltip(Component.translatable("organellium.options.niebla.height.tooltip"));
        return option;
    }

    private static Option<Integer> ominoso() {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.niebla.ominous.name"),
                0, 100, 5,
                v -> Component.literal(v + "%"),
                v -> Organellium.options().quality.fogOminous = v / 100.0f,
                () -> Math.round(Organellium.options().quality.fogOminous * 100.0f));
        option.setTooltip(Component.translatable("organellium.options.niebla.ominous.tooltip"));
        return option;
    }
}
