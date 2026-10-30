// [DELTA] (2026-10-30) - Module: neoforge
//
// EL GATE DEL CONTRATO DE 64 BITS.
//
// Es la pieza que puede estar mal sin que nadie lo note: si un campo se solapa con otro, el terreno
// sigue saliendo, solo que con el bioma metido en el bloque o la luz metida en el bioma, y eso se
// ve como "colores raros" semanas despues. Por eso se prueba aqui, sin mundo y sin GPU. (o_-)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class VoxelTest {

    /** Ida y vuelta con los extremos de cada campo: es donde un solape se nota. (^o^) */
    @Test
    void idaYVueltaEnLosExtremos() {
        int[] bloques = {0, 1, 255, 65_535, Voxel.MAX_BLOQUE};
        int[] biomas = {0, 1, 255, Voxel.MAX_BIOMA};
        int[] luces = {0, 1, 0xF0, Voxel.MAX_LUZ};

        for (int b : bloques) {
            for (int bi : biomas) {
                for (int l : luces) {
                    long v = Voxel.de(b, bi, l);
                    assertEquals(b, Voxel.bloque(v), "bloque " + b + "/" + bi + "/" + l);
                    assertEquals(bi, Voxel.bioma(v), "bioma " + b + "/" + bi + "/" + l);
                    assertEquals(l, Voxel.luz(v), "luz " + b + "/" + bi + "/" + l);
                }
            }
        }
    }

    /** Aire = bloque 0, aunque lleve bioma y luz. (o_-) */
    @Test
    void elAireEsElBloqueCero() {
        assertTrue(Voxel.aire(Voxel.AIRE));
        assertTrue(Voxel.aire(Voxel.de(0, 7, 0xF0)));
        assertFalse(Voxel.aire(Voxel.de(1, 0, 0)));
        // Un voxel de aire con bioma NO es "terreno con bioma": es nada. (x_x)
        assertTrue(Voxel.aire(Voxel.deCielo(0, 3, true)));
    }

    /** La luz va partida en cielo (alto) y bloque (bajo), como en Voxy. (μ_μ) */
    @Test
    void laLuzSeParteEnCieloYBloque() {
        long v = Voxel.de(5, 5, (0xF << 4) | 0x3);
        assertEquals(15, Voxel.luzCielo(v));
        assertEquals(3, Voxel.luzBloque(v));
        assertEquals(0xF3, Voxel.luz(v));

        long cielo = Voxel.deCielo(5, 5, true);
        assertEquals(15, Voxel.luzCielo(cielo));
        assertEquals(0, Voxel.luzBloque(cielo));
    }

    /**
     * Los campos no se pisan: se comprueba bit a bit que cada mascara cae donde dice la cabecera.
     * Si alguien mueve un desplazamiento, esto lo dice por su nombre. (o_O)
     */
    @Test
    void losCamposNoSeSolapan() {
        assertEquals(0b1111_1111L << 56, ((long) Voxel.MASCARA_LUZ) << Voxel.DESP_LUZ);
        assertEquals(0b1_1111_1111L << 47, ((long) Voxel.MASCARA_BIOMA) << Voxel.DESP_BIOMA);
        assertEquals(0xF_FFFFL << 27, Voxel.MASCARA_BLOQUE << Voxel.DESP_BLOQUE);

        // El unico hueco es el de los 27 bits bajos, que el contrato deja libres a proposito. (o_-)
        assertEquals(0L, ((long) Voxel.MASCARA_LUZ) << Voxel.DESP_LUZ
                & ((long) Voxel.MASCARA_BIOMA) << Voxel.DESP_BIOMA);
        assertEquals(0L, ((long) Voxel.MASCARA_BIOMA) << Voxel.DESP_BIOMA
                & Voxel.MASCARA_BLOQUE << Voxel.DESP_BLOQUE);
    }

    /** Un valor fuera de rango se DICE: recortarlo en silencio convertiria el bloque en otro. (o_O) */
    @Test
    void fueraDeRangoLanza() {
        assertThrows(IllegalArgumentException.class, () -> Voxel.de(-1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Voxel.de(Voxel.MAX_BLOQUE + 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Voxel.de(1, Voxel.MAX_BIOMA + 1, 0));
        assertThrows(IllegalArgumentException.class, () -> Voxel.de(1, 0, Voxel.MAX_LUZ + 1));
    }

    /** Los `con*` cambian un campo y dejan los otros dos intactos. (o_-) */
    @Test
    void conCambiaSoloSuCampo() {
        long v = Voxel.de(10, 20, 0x5A);

        assertEquals(99, Voxel.bloque(Voxel.conBloque(v, 99)));
        assertEquals(20, Voxel.bioma(Voxel.conBloque(v, 99)));
        assertEquals(0x5A, Voxel.luz(Voxel.conBloque(v, 99)));

        assertEquals(10, Voxel.bloque(Voxel.conBioma(v, 400)));
        assertEquals(400, Voxel.bioma(Voxel.conBioma(v, 400)));
        assertEquals(0x5A, Voxel.luz(Voxel.conBioma(v, 400)));

        assertEquals(10, Voxel.bloque(Voxel.conLuz(v, 0x11)));
        assertEquals(20, Voxel.bioma(Voxel.conLuz(v, 0x11)));
        assertEquals(0x11, Voxel.luz(Voxel.conLuz(v, 0x11)));
    }

    /**
     * La regla de "quien se queda" al bajar resolucion: opaco gana a no opaco, no-aire gana a aire.
     * Es lo que hace que un arbol sobreviva al mip y un charco de aire no. (⌒‿⌒)
     */
    @Test
    void elPreferidoEsOpacoAntesQueAire() {
        long piedra = Voxel.de(1, 0, 0);
        long aire = Voxel.AIRE;

        assertEquals(piedra, Voxel.preferido(aire, false, piedra, true));
        assertEquals(piedra, Voxel.preferido(piedra, true, aire, false));
        assertEquals(piedra, Voxel.preferido(aire, false, piedra, false));
        // Empate de opacidad: gana el id mas alto, para que sea determinista. (o_-)
        assertEquals(Voxel.de(9, 0, 0), Voxel.preferido(Voxel.de(3, 0, 0), false,
                Voxel.de(9, 0, 0), false));
    }
}
