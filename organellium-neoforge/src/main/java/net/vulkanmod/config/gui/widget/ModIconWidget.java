// [DELTA] Organellium (2026-10-22): la cabecera del mod es una ETIQUETA DE ESPECIMEN: la marca en
// nuestra fuente (pixel art CC0, Scabber a 16 px) y debajo un pulso que late. Es lo primero que se ve
// al abrir Opciones -> Video, asi que es donde se nota que la pantalla es nuestra. (o_o)
package net.vulkanmod.config.gui.widget;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.config.gui.render.GuiRenderer;
import net.vulkanmod.config.gui.util.VGuiConstants;
import net.vulkanmod.vulkan.util.ColorUtil;
import team.visceral.organellium.render.gui.DefaultColors;
import team.visceral.organellium.render.gui.OrganelliumFonts;

public class ModIconWidget extends VAbstractWidget {
    final FormattedText name;
    final ResourceLocation icon;

    public ModIconWidget(FormattedText name, ResourceLocation icon, int x0, int y0, int width, int height) {
        this.name = name;
        this.icon = icon;
        this.x = x0;
        this.y = y0;
        this.width = width;
        this.height = height;
    }

    public void render(double mX, double mY) {
        int backgroundColor = ColorUtil.ARGB.multiplyAlpha(VGuiConstants.COLOR_BLACK, 0.6f);
        int width = this.width;
        int height = this.height;
        GuiRenderer.fill(this.x, this.y, this.x + width, this.y + height, backgroundColor);


        int size = this.height - 4;
        int iconX = this.x + 4;
        int iconY = this.y + (height - size) / 2;
        GuiRenderer.guiGraphics.blit(icon, iconX, iconY, 0f, 0f, size, size, size, size);

        size = this.height;
        // Keep the mod name inside the sidebar column; long names scroll instead of
        // overlapping the search field to the right.
        int textX = this.x + 6 + size;
        int availableWidth = this.x + this.width - textX - 4;

        // [DELTA] Organellium (2026-10-22): la marca SIEMPRE se reconstruye con nuestra fuente (no se
        // toca el componente que llega: puede venir de cualquier mod y su estilo no es nuestro). (^_^)
        GuiRenderer.drawScrollingString(Minecraft.getInstance().font, OrganelliumFonts.literal(this.name.getString()),
                textX + availableWidth / 2, this.y + 3, availableWidth, DefaultColors.BONE);

        this.renderPulse(textX, availableWidth);
    }

    /**
     * El pulso de la cabecera: un latido que recorre la fila cada 2 s. Cuesta ~8 pixels por frame y es
     * lo que le dice al ojo "esto esta vivo". (^-^)
     */
    private void renderPulse(int textX, int availableWidth) {
        int x0 = textX;
        int x1 = textX + availableWidth;
        int baseY = this.y + this.height - 5;
        if (x1 <= x0) {
            return;
        }

        // La vena en reposo: sangre seca. (..)
        GuiRenderer.fill(x0, baseY, x1, baseY + 1, 0x5A3A1416);

        int span = x1 - x0;
        double phase = (Util.getMillis() % 2000L) / 2000.0;
        int beatX = x0 + (int) (phase * span);

        // El QRS: pico de 3 px, dos hombros de 1 y una bajada de 1 antes del pico. (u_u)
        int[] offsets = {-3, -2, -1, 0, 1, 2};
        int[] amps = {1, -1, 1, 3, 1, -1};
        for (int i = 0; i < offsets.length; i++) {
            int px = beatX + offsets[i];
            if (px < x0 || px >= x1) {
                continue;
            }
            int amp = amps[i];
            GuiRenderer.fill(px, baseY - amp, px + 1, baseY - amp + 1, DefaultColors.ELEMENT_ACTIVATED);
        }
    }
}
