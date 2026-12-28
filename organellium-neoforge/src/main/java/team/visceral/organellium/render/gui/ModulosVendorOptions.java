// [DELTA] MODULOS EN EL MENU (2026-12-19) - Module: neoforge
//
// LAS PERILLAS DE LOS MODULOS PROPIOS EN EL MENU UNICO.
//
// POR QUE EXISTE: GRANO, VITRINA, BRUJULA, CALMA (y los nuevos RITMO, PUNTUAL, LIGERO, MATE) se
// leian solo del archivo o de un -D. Un flag que no esta en la pantalla que el jugador abre NO
// EXISTE (landmine 102). Esta clase los expone como OptionBlock[], con el MISMO contrato que
// LuminaVendorOptions / NieblaOpciones: el getter lee el valor EFECTIVO (OrganelliumFlags: -D >
// archivo > default), el setter escribe en config/organellium-engine.properties, y todos avisan de
// que se aplican al REINICIAR (son static final en el motor). (o_-)
//
// DONDE VAN (lo decide OrganelliumVendorMenu):
//   - GRANO  -> Graficos (es la imagen: dither anti-banding)
//   - VITRINA -> Rendimiento (culling/cache de block entities)
//   - CALMA y LIGERO -> Rendimiento (arranque y carga de recursos)
//   - RITMO y PUNTUAL -> Rendimiento (suavidad y orden de tick)
//   - MATE -> Rendimiento (matematica)
//   - BRUJULA -> Generacion del mundo (es una consulta a /locate)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.RangeOption;
import net.vulkanmod.config.option.SwitchOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.bootstrap.Calma;
import team.visceral.organellium.glue.config.EngineAutoConfig;
import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.glue.mate.Matematicas;
import team.visceral.organellium.glue.pulso.Pulso;
import team.visceral.organellium.glue.ritmo.Ritmo;
import team.visceral.organellium.render.be.Vitrina;
import team.visceral.organellium.render.ligero.Ligero;
import team.visceral.organellium.render.post.Grano;
import team.visceral.organellium.worldgen.busqueda.Brujula;

import java.io.IOException;
import java.util.Locale;
import java.util.function.Function;

/**
 * [DELTA] MODULOS EN EL MENU (2026-12-19) Bloques de opciones de los modulos propios. (o_-)
 */
public final class ModulosVendorOptions {

    /** Clave del texto comun que avisa de que el cambio se aplica al reiniciar. (o_-) */
    public static final String CLAVE_REINICIO = "organellium.options.modulos.reinicio";

    private ModulosVendorOptions() {
    }

    // ------------------------------------------------------------------ bloques por modulo

    /** GRANO: dither de cuantizacion del present. (o_-) */
    public static OptionBlock[] granoBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.grano"), new Option<?>[] {
                        interruptor(Grano.CLAVE, true,
                                "organellium.options.grano.activo.nombre",
                                "organellium.options.grano.activo.tooltip"),
                        centesimas(Grano.CLAVE_FUERZA, 1.0f, 0, 200, 5,
                                "organellium.options.grano.fuerza.nombre",
                                "organellium.options.grano.fuerza.tooltip"),
                        interruptor(Grano.CLAVE_HDR, true,
                                "organellium.options.grano.hdr.nombre",
                                "organellium.options.grano.hdr.tooltip")
                })
        };
    }

    /** VITRINA: politica y cache de block entities. (o_-) */
    public static OptionBlock[] vitrinaBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.vitrina"), new Option<?>[] {
                        interruptor(Vitrina.CLAVE_CACHE, true,
                                "organellium.options.vitrina.cache.nombre",
                                "organellium.options.vitrina.cache.tooltip"),
                        entero(Vitrina.CLAVE_DISTANCIA, Vitrina.DISTANCIA_DEFECTO,
                                Vitrina.DISTANCIA_MIN, Vitrina.DISTANCIA_MAX, 16,
                                v -> Component.literal(v + " bl"),
                                "organellium.options.vitrina.distancia.nombre",
                                "organellium.options.vitrina.distancia.tooltip"),
                        interruptor(Vitrina.CLAVE_CAJA, true,
                                "organellium.options.vitrina.caja.nombre",
                                "organellium.options.vitrina.caja.tooltip"),
                        interruptor(Vitrina.CLAVE_GLOBALES, true,
                                "organellium.options.vitrina.globales.nombre",
                                "organellium.options.vitrina.globales.tooltip")
                })
        };
    }

    /** CALMA: hilos y prioridad del pool de fondo al arrancar. (o_-) */
    public static OptionBlock[] calmaBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.calma"), new Option<?>[] {
                        entero(Calma.CLAVE_HILOS, 0, 0, 64, 1,
                                v -> v == 0 ? Component.translatable("organellium.options.valor.auto")
                                        : Component.literal(Integer.toString(v)),
                                "organellium.options.calma.hilos.nombre",
                                "organellium.options.calma.hilos.tooltip"),
                        entero(Calma.CLAVE_PRIORIDAD, 0, 0, 10, 1,
                                v -> v == 0 ? Component.translatable("organellium.options.valor.auto")
                                        : Component.literal(Integer.toString(v)),
                                "organellium.options.calma.prioridad.nombre",
                                "organellium.options.calma.prioridad.tooltip")
                })
        };
    }

    /** LIGERO: memo de busquedas de recursos durante la recarga. (o_-) */
    public static OptionBlock[] ligeroBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.ligero"), new Option<?>[] {
                        interruptor(Ligero.CLAVE, true,
                                "organellium.options.ligero.activo.nombre",
                                "organellium.options.ligero.activo.tooltip")
                })
        };
    }

    /** RITMO: cadencia en singleplayer y suavidad de animaciones. (o_-) */
    public static OptionBlock[] ritmoBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.ritmo"), new Option<?>[] {
                        interruptor(Ritmo.CLAVE, true,
                                "organellium.options.ritmo.activo.nombre",
                                "organellium.options.ritmo.activo.tooltip"),
                        interruptor(Ritmo.CLAVE_CADENCIA, true,
                                "organellium.options.ritmo.cadencia.nombre",
                                "organellium.options.ritmo.cadencia.tooltip"),
                        interruptor(Ritmo.CLAVE_ANIMACION, true,
                                "organellium.options.ritmo.animacion.nombre",
                                "organellium.options.ritmo.animacion.tooltip")
                })
        };
    }

    /** PUNTUAL: orden del tracker de entidades al final del tick (MC-297196). (o_-) */
    public static OptionBlock[] pulsoBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.pulso"), new Option<?>[] {
                        interruptor(Pulso.CLAVE, true,
                                "organellium.options.pulso.activo.nombre",
                                "organellium.options.pulso.activo.tooltip")
                })
        };
    }

    /** MATE: micro-optimizaciones de matematica (FMA, clamp). (o_-) */
    public static OptionBlock[] mateBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.mate"), new Option<?>[] {
                        interruptor(Matematicas.CLAVE, true,
                                "organellium.options.mate.activo.nombre",
                                "organellium.options.mate.activo.tooltip")
                })
        };
    }

    /** BRUJULA: /locate paralelo sin generar chunks. (o_-) */
    public static OptionBlock[] brujulaBloques() {
        return new OptionBlock[] {
                new OptionBlock(titulo("organellium.options.blocks.brujula"), new Option<?>[] {
                        interruptor(Brujula.CLAVE, true,
                                "organellium.options.brujula.activa.nombre",
                                "organellium.options.brujula.activa.tooltip")
                })
        };
    }

    // ------------------------------------------------------------------ constructores de perillas

    private static Option<Boolean> interruptor(String clave, boolean defecto, String nombre, String tooltip) {
        Option<Boolean> o = new SwitchOption(
                Component.translatable(nombre),
                v -> escribir(clave, Boolean.toString(v)),
                () -> OrganelliumFlags.getBoolean(clave, defecto));
        o.setTooltip(conReinicio(tooltip));
        return o;
    }

    private static Option<Integer> entero(String clave, int defecto, int min, int max, int paso,
                                          Function<Integer, Component> etiqueta, String nombre, String tooltip) {
        RangeOption o = new RangeOption(
                Component.translatable(nombre), min, max, paso, etiqueta,
                v -> escribir(clave, Integer.toString(v)),
                () -> {
                    int v = OrganelliumFlags.getInt(clave, defecto);
                    return Math.max(min, Math.min(max, v));
                });
        o.setTooltip(conReinicio(tooltip));
        return o;
    }

    /** Entero en centesimas: el archivo guarda un decimal con punto (1.00 = 100). (o_-) */
    private static Option<Integer> centesimas(String clave, float defecto, int min, int max, int paso,
                                              String nombre, String tooltip) {
        RangeOption o = new RangeOption(
                Component.translatable(nombre), min, max, paso,
                v -> Component.literal(String.format(Locale.ROOT, "%.2f", v / 100.0f)),
                v -> escribir(clave, String.format(Locale.ROOT, "%.2f", v / 100.0f)),
                () -> {
                    int v = Math.round(OrganelliumFlags.getFloat(clave, defecto) * 100.0f);
                    return Math.max(min, Math.min(max, v));
                });
        o.setTooltip(conReinicio(tooltip));
        return o;
    }

    private static void escribir(String clave, String valor) {
        try {
            EngineAutoConfig.writeUserValue(clave, valor);
        } catch (IOException e) {
            Organellium.logger().warn("[Menu] no pude guardar {} en organellium-engine.properties: {}", clave, e.toString());
        }
    }

    private static String titulo(String key) {
        return Component.translatable(key).getString();
    }

    private static Component conReinicio(String tooltipKey) {
        return Component.translatable(tooltipKey).copy()
                .append("\n\n")
                .append(Component.translatable(CLAVE_REINICIO));
    }
}
