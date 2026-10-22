// [DELTA]
package team.visceral.organellium.glue.config;

import team.visceral.organellium.api.options.TextProvider;
import net.minecraft.network.chat.Component;

/**
 * [DELTA] LUMINA (2026-10-21): el NIVEL DE RESOLUCION de la iluminacion, para el menu de
 * opciones (tres pasos en vez de un numero: el jugador elige "Baja/Media/Alta", no "1/2/4").
 *
 * <p>El numero que hay detras (1, 2, 4) es el <b>lattice</b>: los sub-bloques por bloque del atlas
 * de sombras (1 byte por bloque, por medio bloque o por cuarto de bloque).</p>
 */
public enum LuminaQuality implements TextProvider {
    LOW(1, "organellium.options.lumina.quality.low"),
    MEDIUM(2, "organellium.options.lumina.quality.medium"),
    HIGH(4, "organellium.options.lumina.quality.high");

    /** El lattice (los sub-bloques por bloque). */
    public final int lattice;

    private final String translationKey;

    LuminaQuality(int lattice, String translationKey) {
        this.lattice = lattice;
        this.translationKey = translationKey;
    }

    /** El nivel que corresponde a un lattice (o LOW si el numero no vale). */
    public static LuminaQuality ofLattice(int lattice) {
        for (LuminaQuality q : values()) {
            if (q.lattice == lattice) {
                return q;
            }
        }
        return LOW;
    }

    @Override
    public Component getLocalizedName() {
        return Component.translatable(this.translationKey);
    }
}
