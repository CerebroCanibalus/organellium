// [DELTA] MERMA (2026-12-24) - Module: neoforge
//
// Gate de la LUPA del catalejo y del ORDEN radial del trabajador: con zoom el paso se calcula
// a la distancia dividida por el factor (escalon 8 con histeresis), y la cola prefiere lo que
// esta en el frustum y lo mas cercano (de dentro hacia fuera). Sin cliente. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaZoomTest {

    @ParameterizedTest(name = "estaba={0} base={1} fov={2} -> {3}")
    @CsvSource({
            // sin zoom: factor 1
            "false, 70, 70, 1.0",
            "false, 70, 50, 1.0",
            "false, 70, 39, 1.0",
            // catalejo: FOV 0.1x => crudo 10, latch a escalon 8
            "false, 70, 7, 8.0",
            "false, 110, 11, 8.0",
            "false, 70, 38, 8.0",
            // histeresis: ya encendido aguanta hasta 1.35; apagado exige 1.8
            "true, 70, 50, 8.0",
            "true, 70, 55, 1.0",
            // FOV raro (crudo > 16) se acota y sigue siendo zoom
            "false, 70, 3, 8.0"
    })
    void elZoomEsUnEscalonConHisteresis(boolean estaba, double base, double fov, double esperado) {
        double crudo = Merma.factorCrudo(base, fov);
        assertEquals(esperado, Merma.factorZoom(estaba, crudo),
                "factorZoom(" + estaba + ", crudo=" + crudo + ")"); // (o_-)
    }

    @ParameterizedTest(name = "dist={0} zoom={1} -> paso {2}")
    @CsvSource({
            "600, 1.0, -1",
            "600, 8.0, 2",
            "1024, 8.0, 2",
            "3072, 8.0, 2",
            "3073, 8.0, 4",
            "16384, 8.0, 16",
            "1200, 2.0, 4",
            "4000, 2.0, 16"
    })
    void laLupaUsaElPasoDeLaDistanciaDivididaPorElZoom(double dist, double zoom, int esperado) {
        assertEquals(esperado, Merma.pasoParaZoom(dist, zoom),
                "pasoParaZoom(" + dist + ", " + zoom + ")"); // (o_-)
    }

    @ParameterizedTest(name = "({0},{1}) vs ({2},{3}) -> gana {4}")
    @CsvSource({
            // en el frustum gana aunque este mas lejos
            "true, 900, false, 100, 0",
            "false, 100, true, 900, 1",
            // dentro del frustum gana la mas cercana (frente de dentro hacia fuera)
            "true, 500, true, 400, 1",
            "true, 400, true, 500, 0",
            // fuera del frustum tambien manda la distancia
            "false, 700, false, 600, 1"
    })
    void laColaPrefiereFrustumYLoMasCercano(boolean f1, double d1, boolean f2, double d2, int gana) {
        long p1 = Merma.prioridad(f1, d1);
        long p2 = Merma.prioridad(f2, d2);
        assertTrue(gana == 0 ? p1 < p2 : p2 < p1,
                "prioridad(" + f1 + "," + d1 + ")=" + p1 + " vs (" + f2 + "," + d2 + ")=" + p2);
        // el frente radial: distancia creciente = prioridad creciente. (o_-)
        assertTrue(Merma.prioridad(true, 300.0) < Merma.prioridad(true, 600.0));
        assertTrue(Merma.prioridad(true, 600.0) < Merma.prioridad(true, 900.0));
    }
}
