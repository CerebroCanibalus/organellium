// [DELTA] TAMIZ T7 FORMAS (2026-12-26) - Module: neoforge
package team.visceral.organellium.render.tamiz;

/**
 * [DELTA] TAMIZ T7 FORMAS (2026-12-26): formato de las mascaras por bloque que viajan al compute
 * `terrain_build.csh`: 4 bloques por uint, 8 bits por bloque (bits 0..5 = cara visible de
 * `Direction.ordinal`, bit 6 = cara UP trasera del liquido). Mismo indice que
 * `localIdx(x, y, z) = x + 16 * (y + 16 * z)` y el `bIdx` del shader. (o_-)
 */
public final class MascaraFormas {

    public static final int UINTS = ExtraccionMalla.BLOQUES / 4;
    public static final int BITS_CARAS = 0x3F;
    public static final int BIT_UP_TRASERA = 0x40;

    private MascaraFormas() {
    }

    public static int[] crear() {
        return new int[UINTS];
    }

    public static void poner(int[] mascara, int indiceBloque, int bits) {
        mascara[indiceBloque >> 2] |= (bits & 0xFF) << ((indiceBloque & 3) * 8);
    }

    public static int leer(int[] mascara, int indiceBloque) {
        return (mascara[indiceBloque >> 2] >>> ((indiceBloque & 3) * 8)) & 0xFF;
    }
}
