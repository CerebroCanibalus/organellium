// [DELTA] MERMA (2026-12-24) - Module: neoforge
//
// PUERTA DE ARRANQUE DE MERMA (lagazos al entrar): la foto del anillo cercano no nace con los
// primeros chunks ni se rehace con cada vaiven del contador; espera carga estable y solo crece
// con +25 % y fuera del cooldown. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaArranqueTest {

    @ParameterizedTest(name = "mapa={0} movido={1} estable={2} ultimo={3} snap={4} frames={5} -> {6}")
    @CsvSource({
            // primera foto: espera a que la carga se calme (>=3 muestras y >64 chunks)
            "false, false, 0, 195, 0, 0, false",
            "false, false, 2, 195, 0, 0, false",
            "false, false, 3, 63, 0, 0, false",
            "false, false, 3, 64, 0, 0, true",
            // ya hay foto: estable no basta, hace falta crecer >=25 % y pasar el cooldown
            "true, false, 10, 1332, 195, 1000, true",
            "true, false, 2, 1332, 195, 1000, false",
            "true, false, 10, 1369, 1332, 1000, false",
            "true, false, 10, 1332, 195, 100, false",
            "true, false, 10, 195, 195, 1000, false",
            // moverse >6 chunks reconstruye ya
            "true, true, 0, 195, 195, 0, true"
    })
    void laFotoEsperaCargaEstableYNoSeRehacePorCualquierCrecimiento(
            boolean hayMapa, boolean movido, int estable, int ultimo, int snap, long frames,
            boolean esperado) {
        assertEquals(esperado, Merma.tocaFoto(hayMapa, movido, estable, ultimo, snap, frames),
                "tocaFoto(hayMapa, movido, estable, ultimo, snapshot, framesUltima)"); // (o_-)
    }
}
