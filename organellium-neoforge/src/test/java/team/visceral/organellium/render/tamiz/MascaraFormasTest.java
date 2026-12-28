// [DELTA] TAMIZ T7 FORMAS (2026-12-26) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MascaraFormasTest {

    @ParameterizedTest(name = "bloque={0} bits={1}")
    @CsvSource({
            "0, 0", "0, 63", "1, 42", "2, 127", "3, 64",
            "4, 63", "137, 21", "4095, 127"
    })
    void idaYVueltaAislaLosCuatroBloquesDelUint(int bloque, int bits) {
        int[] m = MascaraFormas.crear();
        MascaraFormas.poner(m, bloque, bits);
        assertEquals(bits, MascaraFormas.leer(m, bloque));
        for (int i = 0; i < ExtraccionMalla.BLOQUES; i++) {
            if (i != bloque) {
                assertEquals(0, MascaraFormas.leer(m, i), "bloque " + i);
            }
        }
        int base = bloque & ~3;
        for (int k = 0; k < 4; k++) {
            if (base + k != bloque) {
                MascaraFormas.poner(m, base + k, 0x15 + k);
            }
        }
        assertEquals(bits, MascaraFormas.leer(m, bloque));
        for (int k = 0; k < 4; k++) {
            if (base + k != bloque) {
                assertEquals(0x15 + k, MascaraFormas.leer(m, base + k));
            }
        }
    }

    @Test
    void elTamanoEsElContratoDelCompute() {
        assertEquals(1024, MascaraFormas.UINTS);
        assertEquals(4096, ExtraccionMalla.BLOQUES);
        assertEquals(0x3F, MascaraFormas.BITS_CARAS);
        assertEquals(0x40, MascaraFormas.BIT_UP_TRASERA);
    }
}
