// [DELTA] Organellium (2026-10-22) - Module: neoforge | la paleta del vendor es NUESTRA.
// Los cuatro colores de aqui los usa TODA la pantalla de opciones que se abre de verdad con Vulkan
// (Opciones -> Video): botones, filas, deslizadores, tooltips, buscador. Cambiarlos aqui es cambiar
// el tema entero de golpe; por eso no hay literales repartidos por los widgets. (o_o)
package net.vulkanmod.config.gui.util;

import net.vulkanmod.vulkan.util.ColorUtil;
import team.visceral.organellium.render.gui.DefaultColors;

public class VGuiConstants {
    /** Texto principal (y el "ON" de los interruptores): hueso. (^_^) */
    public static final int COLOR_WHITE = DefaultColors.BONE;

    /** Fondos: cavidad, no negro puro (se transparenta el panorama de detras). (o_o) */
    public static final int COLOR_BLACK = DefaultColors.CAVITY;

    /** Texto desactivado / secundario: hueso sucio. (._.) */
    public static final int COLOR_GRAY = DefaultColors.TEXT_DIM;

    /** El acento: rojo arterial. Es lo que marca "aqui estas" y "esto esta tocado". (^-^) */
    public static final int COLOR_RED = DefaultColors.ELEMENT_ACTIVATED;

    public static final int PAGE_BUTTON_WIDTH = 144;
    public static final int WIDGET_HEIGHT = 20;
    public static final int WIDGET_MARGIN = 5;

}
