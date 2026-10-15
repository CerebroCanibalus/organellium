// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/gui/console/ConsoleHooks.java
// Organellium module: neoforge
package team.visceral.organellium.render.gui.console;

import net.minecraft.client.gui.GuiGraphics;

public class ConsoleHooks {
    public static void render(GuiGraphics drawContext, double currentTime) {
        ConsoleRenderer.INSTANCE.update(Console.INSTANCE, currentTime);
        ConsoleRenderer.INSTANCE.draw(drawContext);
    }
}
