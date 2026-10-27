// [DELTA] Organellium (2026-10-22) - Fuente propia del mod: pixel art CC0 (Scabber, GGBotNet).
// La licencia completa esta en docs/licenses/Scabber-CC0.txt (CC0 1.0: dominio publico).
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;
import team.visceral.organellium.Organellium;

/**
 * La fuente de la MARCA. Una sola definicion a 16 px, que es su rejilla nativa: por debajo o por
 * encima se emborrona, y una fuente de pixel art borrosa no vale nada. (o_o)
 *
 * Scabber es gruesa e irregular a proposito (parece cortada, no dibujada): es la que le da el tono de
 * horror al nombre. El texto normal de la interfaz NO la usa: ahi manda la fuente de vanilla, que es
 * la que el jugador lee sin esfuerzo. (^_^)
 */
public final class OrganelliumFonts {

    /** La marca del mod, a 16 px (su rejilla). Para "Organellium" y nada mas. (^_^) */
    public static final ResourceLocation BRAND = ResourceLocation.fromNamespaceAndPath(Organellium.MODID, "organellium_brand");

    private OrganelliumFonts() {
    }

    /** Un literal con la fuente de la marca, para no repetir el lambda en cada sitio. (o.o) */
    public static MutableComponent literal(String text) {
        return Component.literal(text).withStyle(style -> style.withFont(BRAND));
    }

    /** El estilo suelto, cuando el texto lo construye otra clase (traducciones, etc). (u_u) */
    public static Style style() {
        return Style.EMPTY.withFont(BRAND);
    }
}
