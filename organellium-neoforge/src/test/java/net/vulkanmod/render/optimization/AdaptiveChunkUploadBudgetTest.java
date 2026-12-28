// [DELTA] FASE A TAMIZ (2026-12-24) - Module: neoforge
//
// GATE DEL TECHO DE SUBIDA: con atraso (cola >= 48) el techo es 48/frame y manda el reloj
// (`uploadTimeBudgetNanos` = 8 ms); sin atraso manda el valor configurado. Si alguien vuelve a
// bajar el techo a 16, el humo y este test lo cazan: `[pipe] n=1408/s` con `uploads=16`. (o_-)
package net.vulkanmod.render.optimization;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AdaptiveChunkUploadBudgetTest {

    @ParameterizedTest(name = "configurado={0} pendientes={1} -> {2}")
    @CsvSource({
            "16, 0, 16",
            "16, 47, 16",
            "16, 48, 48",
            "8, 128, 48",
            "4, 200, 48",
            "32, 128, 48"
    })
    void elTechoDeSubidaSoloSeAbreConAtraso(int configurado, int pendientes, int esperado) {
        assertEquals(esperado,
                AdaptiveChunkUploadBudget.chooseBudget(configurado, pendientes),
                "chooseBudget(" + configurado + "," + pendientes + ")"); // (o_-)
    }
}
