// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Gate del fade de la malla de banda anterior: la banda arranca EN el umbral (fraccion 0 en el
// cambio de paso => sin pop) y termina en umbral + BANDA_FADE_VIEJO. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaBandaFadeTest {

    @ParameterizedTest(name = "umbral=430 dist={0} fraccion={1}")
    @CsvSource({
            "400.0, 0.0",
            "429.9, 0.0",
            "430.0, 0.0",
            "478.0, 0.5",
            "526.0, 1.0",
            "600.0, 1.0"
    })
    void laFraccionArrancaEnCeroEnElUmbral(double dist, double esperado) {
        // [DELTA] MERMA (2026-12-24): banda 56 -> 96 (radio de tesela ~90): 430 + 96 = 526. (o_-)
        assertEquals(96.0, Merma.BANDA_FADE_VIEJO, 1e-9, "banda >= radio de tesela");
        assertEquals(esperado, Merma.fraccionFadeViejo(430.0, dist), 1e-6,
                "smoothstep(umbral, umbral+96, dist)"); // (o_-)
    }

    @Test
    void laClaveDeTeselaEsEstableYUnica() {
        assertEquals(Merma.claveTesela(7, -3), Merma.claveTesela(7, -3));
        assertNotEquals(Merma.claveTesela(1, 2), Merma.claveTesela(2, 1));
        assertNotEquals(Merma.claveTesela(-1, -2), Merma.claveTesela(1, 2));
        assertEquals(0L, Merma.claveTesela(0, 0));
    }
}
