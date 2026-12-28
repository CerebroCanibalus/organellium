// [DELTA] MERMA (2026-12-23) - Module: neoforge
//
// LAS OPCIONES DE MERMA EN EL MENU UNICO (pagina Graficos, bloque "Distancias").
//
// Para que el jugador no tenga que saber que es un "paso de malla" o un "anillo cercano", MERMA
// se ensena como DOS distancias que se tocan, con la de degradado ARRIBA:
//   - DISTANCIA DE DEGRADADO: hasta donde el mundo es de verdad (bloques, cofres, criaturas).
//     Es `organellium.merma.cerca`; a partir de ahi el paisaje se dibuja cada vez mas simple.
//   - DISTANCIA DE VISION: hasta donde se ve (2..1024). Hasta 32 es el mundo normal; por encima
//     de 32 MERMA dibuja el lejano y por encima de 512 AVISA de alto consumo. Es la opcion
//     renderDistance de vanilla extendida; >32 se guarda en `organellium.render.distancia` y se
//     aplica con DistanciaVista.forzar.
//
// En multijugador remoto manda el servidor: MERMA no se enciende (ver Merma.actualizarSolicitada)
// y la distancia que sirve es la del servidor. ASCII puro. (o_-)
package team.visceral.organellium.render.gui;

import java.io.IOException;
import net.minecraft.network.chat.Component;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.RangeOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.EngineAutoConfig;
import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.render.DistanciaVista;
import team.visceral.organellium.render.merma.Merma;

public final class MermaVendorOptions {

    /** Claves de texto (las comprueba MenuLangTest en los 8 idiomas). (o_-) */
    public static final String CLAVE_BLOQUE = "organellium.options.blocks.distance";
    public static final String CLAVE_NOMBRE_DEGRADADO = "organellium.options.merma.degradado.nombre";
    public static final String CLAVE_TOOLTIP_DEGRADADO = "organellium.options.merma.degradado.tooltip";
    public static final String CLAVE_NOMBRE_VISION = "organellium.options.merma.vision.nombre";
    public static final String CLAVE_TOOLTIP_VISION = "organellium.options.merma.vision.tooltip";
    public static final String CLAVE_VALOR_ALTO = "organellium.options.merma.vision.valor_alto";
    public static final String CLAVE_AVISO_VISION = "organellium.options.merma.vision.aviso";
    /** Clave de la distancia de degradado (`organellium.merma.cerca`). (o_-) */
    public static final String CLAVE_DEGRADADO = "organellium.merma.cerca";
    /** Anillo de bloques reales por defecto (chunks). (o_-) */
    public static final int DEGRADADO_DEFECTO = 16;
    public static final int DEGRADADO_MIN = 4;
    public static final int DEGRADADO_MAX = 32;
    public static final int DEGRADADO_PASO = 4;
    /** [DELTA] MERMA (2026-12-24) OPCIONES: la vista se ajusta en MULTIPLOS de 16 chunks
     *  (16, 32, ..., 1024: 64 posiciones) para que el deslizador sea comodo de arrastrar. (o_-) */
    public static final int VISION_PASO = 16;
    public static final int VISION_MIN = VISION_PASO;
    public static final int VISION_MAX = Merma.VISTA_MAX;
    /** Umbral a partir del cual el deslizador y el tooltip AVISAN de alto consumo. (o_-) */
    public static final int VISION_AVISO = Merma.VISTA_AVISO;

    private MermaVendorOptions() {
    }

    /** Cuanta distancia es "mundo real" antes de que empiece el degradado. (o_-) */
    public static Option<Integer> degradadoOpcion() {
        RangeOption o = new RangeOption(
                Component.translatable(CLAVE_NOMBRE_DEGRADADO),
                DEGRADADO_MIN, DEGRADADO_MAX, DEGRADADO_PASO,
                v -> Component.translatable("options.chunks", v),
                v -> escribir(CLAVE_DEGRADADO, Integer.toString(v)),
                () -> {
                    int v = OrganelliumFlags.getInt(CLAVE_DEGRADADO, DEGRADADO_DEFECTO);
                    return Math.max(DEGRADADO_MIN, Math.min(DEGRADADO_MAX, v));
                });
        o.setTooltip(Component.translatable(CLAVE_TOOLTIP_DEGRADADO)
                .copy().append("\n\n")
                .append(Component.translatable(ModulosVendorOptions.CLAVE_REINICIO)));
        o.setActivationFn(MermaVendorOptions::soloCuandoMandaElMundoLocal);
        return o;
    }

    /**
     * [DELTA] MERMA (2026-12-23) OPCIONES: en un servidor remoto la distancia de degradado no se
     * puede tocar (MERMA no corre alli y la distancia la decide el servidor). En el menu principal
     * o en un mundo local, si. (o_-)
     */
    private static boolean soloCuandoMandaElMundoLocal() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            return mc == null || mc.level == null || mc.getSingleplayerServer() != null;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Hasta donde se ve (2..1024; por encima de 32 enciende MERMA). Al pasar de 512 el valor del
     * deslizador y el tooltip AVISAN de que puede consumir muchisimos recursos. (o_-)
     */
    public static Option<Integer> visionOpcion() {
        RangeOption o = new RangeOption(
                Component.translatable(CLAVE_NOMBRE_VISION),
                VISION_MIN, VISION_MAX, VISION_PASO,
                v -> v > VISION_AVISO
                        ? Component.translatable(CLAVE_VALOR_ALTO, v)
                        : Component.translatable("options.chunks", v),
                DistanciaVista::aplicarDesdeMenu,
                () -> redondearVision(DistanciaVista.vistaActual()));
        o.setTooltip(v -> v > VISION_AVISO
                ? Component.translatable(CLAVE_TOOLTIP_VISION).copy().append("\n\n")
                        .append(Component.translatable(CLAVE_AVISO_VISION))
                : Component.translatable(CLAVE_TOOLTIP_VISION));
        return o;
    }

    /**
     * [DELTA] MERMA (2026-12-24) OPCIONES: la vista guardada o la vanilla pueden no ser multiplo
     * (12 de vanilla, 124 de un flag viejo). El deslizador pinta multiplos de 16; se redondea al
     * mas cercano para la posicion del pulgar SIN tocar el valor real (el setter solo corre si el
     * jugador mueve el deslizador). (o_-)
     */
    public static int redondearVision(int v) {
        int r = Math.round(v / (float) VISION_PASO) * VISION_PASO;
        return Math.max(VISION_MIN, Math.min(VISION_MAX, r));
    }

    private static void escribir(String clave, String valor) {
        try {
            EngineAutoConfig.writeUserValue(clave, valor);
        } catch (IOException e) {
            Organellium.logger().warn("[Menu] no pude guardar {} en organellium-engine.properties: {}",
                    clave, e.toString());
        }
    }
}
