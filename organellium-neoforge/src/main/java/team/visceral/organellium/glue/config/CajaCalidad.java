// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// EL ALCANCE DE LA LUZ, EN TRES PASOS PARA EL MENU.
//
// QUE ES (para el jugador): cuanta distancia a su alrededor ilumina el sistema de luz. Con "Corta" la
// luz solo llega a lo que tiene cerca; con "Larga" llega mas lejos (una antorcha se ve desde mas
// distancia, y al entrar al mundo se tarda mas en encenderse). El numero que hay detras son SECCIONES
// por eje (16 = 256 bloques de lado, 24 = 384) y lo que cuesta es MEMORIA de la tarjeta: 67 / 131 /
// 226 MB de atlas.
//
// POR QUE UN ENUM Y NO UN NUMERO: el jugador no elige "20", elige "Normal". Y el enum es lo que hace
// que el control del menu no acepte un valor intermedio que el motor normalizaria en silencio.
//
// OJO: esta perilla se aplica AL REINICIAR (los shaders se compilan con el numero y el atlas se
// dimensiona con el). El menu lo avisa con `OptionFlag.REQUIRES_GAME_RESTART` y el texto lo dice.
//
// ASCII puro. (^_^)
package team.visceral.organellium.glue.config;

import net.minecraft.network.chat.Component;
import team.visceral.organellium.api.options.TextProvider;

public enum CajaCalidad implements TextProvider {
    CORTA(16, "organellium.options.lumina.box.corta"),
    NORMAL(20, "organellium.options.lumina.box.normal"),
    LARGA(24, "organellium.options.lumina.box.larga");

    /** El tamano de la caja, en secciones por eje. */
    public final int secciones;

    private final String translationKey;

    CajaCalidad(int secciones, String translationKey) {
        this.secciones = secciones;
        this.translationKey = translationKey;
    }

    /**
     * El paso que corresponde a un tamano (normalizado con la MISMA regla que el motor).
     *
     * <p>Si no se usara `VoxelOccupancyBuffer.normalizarCaja`, el menu podria ensenar "Normal" para un
     * archivo con 23 mientras el motor arranca con 24: el jugador veria un valor y tendria otro. (o_-)</p>
     */
    public static CajaCalidad de(int secciones) {
        int n = team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.normalizarCaja(secciones);
        for (CajaCalidad c : values()) {
            if (c.secciones == n) {
                return c;
            }
        }
        return NORMAL;
    }

    @Override
    public Component getLocalizedName() {
        return Component.translatable(this.translationKey);
    }
}
