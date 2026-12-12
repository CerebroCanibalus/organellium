// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA PUERTA DEL TECHO ADAPTATIVO DE MALLAS.
//
// Lo que puede romperse en silencio: que el techo deje de seguir al pico (vuelve a ser un numero
// muerto como los 512 MB), que un override manual no mande, o que los topes no se respeten (otra
// vez un techo de 512 MB). Se fija la REGLA pura con valores exactos y la integracion en tres pasos.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.chunk.compile.executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PresupuestoMallasTest {

    @BeforeEach
    void limpio() {
        PresupuestoMallas.reiniciar();
    }

    @ParameterizedTest
    @CsvSource({
            "130, 16, 260",     // el pico medido en el banco (antes: techo fijo de 512 MB)
            "0, 16, 128",       // calma: el minimo (16 MB)
            "900, 16, 1024",    // tormenta: el maximo (128 MB)
            "40, 5, 128",       // poco mas que lo drenable en dos frames: minimo
            "100, 5, 244",      // pico real: crece con el
    })
    void elTechoEsDosVecesElPicoUtilAcotado(double pico, int uploads, int esperado) {
        assertEquals(esperado, PresupuestoMallas.techoPara(pico, uploads));
    }

    @Test
    void elOverrideManualMandaYAutoLoDevuelve() {
        for (int i = 0; i < 4000; i++) {
            PresupuestoMallas.muestra(900, 16);
        }
        assertEquals(PresupuestoMallas.CHUNKS_MAX, PresupuestoMallas.limiteChunks(),
                "un pico sostenido tiene que saturar el maximo");
        PresupuestoMallas.fijar(200);
        PresupuestoMallas.muestra(900, 16);
        assertEquals(200, PresupuestoMallas.limiteChunks(), "el manual manda sobre el controlador");
        assertTrue(PresupuestoMallas.esManual());
        PresupuestoMallas.auto();
        for (int i = 0; i < 4000; i++) {
            PresupuestoMallas.muestra(900, 16);
        }
        assertEquals(PresupuestoMallas.CHUNKS_MAX, PresupuestoMallas.limiteChunks(),
                "auto vuelve al controlador");
    }

    @Test
    void losTopesNoSePuedenSaltar() {
        PresupuestoMallas.fijar(1);
        assertEquals(PresupuestoMallas.CHUNKS_MIN, PresupuestoMallas.limiteChunks());
        PresupuestoMallas.fijar(100000);
        assertEquals(PresupuestoMallas.CHUNKS_MAX, PresupuestoMallas.limiteChunks());
    }
}
