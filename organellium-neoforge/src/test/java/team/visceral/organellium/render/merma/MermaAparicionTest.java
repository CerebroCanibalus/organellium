// [DELTA] MERMA (2026-12-24) - Module: neoforge
//
// Gate de la APARICION con dither de una tesela nueva: mismo contrato que el fade de chunks de
// vanilla (400 ms, alpha 0..1; 0 = ya visible sin animacion). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaAparicionTest {

    @ParameterizedTest(name = "edad={0}ms -> alpha {1}")
    @CsvSource({
            "-10, 0.0",
            "0, 0.0",
            "1, 0.004",
            "100, 0.25",
            "200, 0.5",
            "399, 0.9975",
            "400, 0.0",
            "5000, 0.0"
    })
    void elAlphaSubeDeCeroAVisiblesEnCuatrocientosMs(long edadMs, double esperado) {
        assertEquals(400_000_000L, Merma.FADE_APARICION_NS, "duracion = fade de chunks (400 ms)");
        // Se compara contra el valor exacto (edad/dur) salvo el piso de 0,004. (o_-)
        assertEquals(esperado, Merma.alphaAparicion(edadMs * 1_000_000L), 1e-4,
                "alphaAparicion(" + edadMs + " ms)"); // (o_-)
    }
}
