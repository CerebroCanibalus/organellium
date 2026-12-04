// [DELTA] (2026-11-15) - Module: neoforge
//
// EL AVISO DE "NO HAY BACKEND", EN VEZ DE UNA PANTALLA A MEDIAS O UN CRASH.
//
// POR QUE EXISTE: la pantalla de opciones del mod es la del motor Vulkan, y esa necesita
// `Initializer.CONFIG` (que solo existe si el motor arranco). Con `-Dorganellium.render.backend=gl`
// el motor NO arranca => construir la pantalla reventaria al pintar la primera perilla (ventana,
// dispositivo, VSR). Antes eso no pasaba porque habia una segunda pantalla para el camino GL, que
// se retiro en la auditoria del playtest: ahora el jugador que fuerza el camino legacy se encuentra
// con esto, que dice que pasa y como volver, en vez de con un boton que no abre nada. (o_O)
package team.visceral.organellium.render.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

public final class PantallaSinBackend extends Screen {

    private final Screen padre;

    public PantallaSinBackend(Screen padre) {
        super(Component.translatable("organellium.options.no_backend.title"));
        this.padre = padre;
    }

    @Override
    protected void init() {
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE,
                        boton -> this.minecraft.setScreen(this.padre))
                .bounds(this.width / 2 - 100, this.height / 2 + 40, 200, 20)
                .build());
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float delta) {
        super.render(guiGraphics, mouseX, mouseY, delta);

        guiGraphics.drawCenteredString(this.font, this.title,
                this.width / 2, this.height / 2 - 34, 0xFFFF5555);

        List<FormattedCharSequence> cuerpo = this.font.split(
                Component.translatable("organellium.options.no_backend.body"), 320);

        int y = this.height / 2 - 16;
        for (FormattedCharSequence linea : cuerpo) {
            guiGraphics.drawString(this.font, linea,
                    this.width / 2 - this.font.width(linea) / 2, y, 0xFFE6E6E6);
            y += 10;
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }
}