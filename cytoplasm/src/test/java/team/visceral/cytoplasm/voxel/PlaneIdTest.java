package team.visceral.cytoplasm.voxel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests del codec de identidad de plano (docs/architecture/aa-plane-edge.md).
 *
 * <p>El caso central es el que hacia imposible la mascara por profundidad: dos caras
 * COPLANARES contiguas deben dar la MISMA identidad, y un escalon real debe dar una
 * DISTINTA, sin tolerancias calibradas a mano.</p>
 */
class PlaneIdTest {

    @Test
    void centinelaSinCaraNoTieneInfo() {
        // El clear del 2o attachment es (0,0,0,0): eso es "sin informacion de plano".
        assertFalse(PlaneId.hasInfo(0f, 0f, 0f));
        assertFalse(PlaneId.hasInfo(0.1f, 0f, 0f));
        assertTrue(PlaneId.hasInfo(0f, 1f, 0f));            // tapa/piso
        assertTrue(PlaneId.hasInfo(0.7071f, 0f, 0.7071f));  // hoja (cross-quad diagonal)
    }

    @Test
    void axisOfDaElEjeDeLaCara() {
        assertEquals(PlaneId.AXIS_X, PlaneId.axisOf(1f, 0f, 0f));
        assertEquals(PlaneId.AXIS_Y, PlaneId.axisOf(0f, 1f, 0f));
        assertEquals(PlaneId.AXIS_Z, PlaneId.axisOf(0f, 0f, 1f));
        // Solo importa la magnitud: el signo depende del winding, no de la geometria.
        assertEquals(PlaneId.AXIS_Y, PlaneId.axisOf(0f, -1f, 0f));
        assertEquals(PlaneId.AXIS_X, PlaneId.axisOf(-0.9f, 0.1f, 0.2f));
    }

    @Test
    void lasCarasDiagonalesSonUnaClaseEstable() {
        // Hojas/cross-quads a 45 grados: NINGUN eje domina => clase DIAGONAL.
        // Es el fix del parpadeo medido en cliente ("el pasto a veces azul, a veces rojo"):
        // la normal es (0.707, 0, +-0.707) y el ruido de las derivadas hacia ganar a X o a
        // Z de forma inestable => dos pixeles de la MISMA hoja con ejes distintos.
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.7071f, 0f, 0.7071f));
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.7071f, 0f, -0.7071f));
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.7071f, 0f, 0.5f));
        // El ruido alrededor de 45 grados NO cambia la clase (esto ES el fix).
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.7072f, 0f, 0.7070f));
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.7069f, 0f, 0.7073f));
        assertEquals(PlaneId.AXIS_DIAGONAL, PlaneId.axisOf(0.5f, 0.5f, 0.5f));
    }

    @Test
    void unEjeDominanteSigueSiendoSuEje() {
        // Caras de bloque (y sus modelos casi alineados): el eje domina con margen.
        assertEquals(PlaneId.AXIS_X, PlaneId.axisOf(0.999f, 0.02f, 0.01f));
        assertEquals(PlaneId.AXIS_X, PlaneId.axisOf(0.95f, 0f, 0f));
        assertEquals(PlaneId.AXIS_Y, PlaneId.axisOf(0.01f, 0.99f, 0.02f));
        assertEquals(PlaneId.AXIS_Z, PlaneId.axisOf(0.02f, 0.01f, 0.99f));
    }

    @Test
    void claveDePlanoEsEnteraYExacta() {
        assertEquals(1040, PlaneId.planeKey(65.0f));        // tapa de bloque en y=65
        assertEquals(1024, PlaneId.planeKey(64.0f));
        assertEquals(1008, PlaneId.planeKey(63.0f));
        assertEquals(1032, PlaneId.planeKey(64.5f));        // losa: distinta de la del bloque
    }

    @Test
    void ruidoDeLasDerivadasNoCambiaLaClave() {
        // La normal geometrica sale de dFdx/dFdy: no es exactamente (0,1,0) sino
        // (1e-7, 0.9999999, -2e-7). La constante de plano arrastra ese ruido, y la
        // cuantizacion a 1/16 tiene que absorberlo.
        assertEquals(1040, PlaneId.planeKey(65.00001f));
        assertEquals(1040, PlaneId.planeKey(64.99998f));
        assertEquals(PlaneId.planeKey(65.0f), PlaneId.planeKey(65.0004f));
    }

    @Test
    void deltaDeClavesSeMideEnBloques() {
        assertEquals(1.0f, PlaneId.keyDeltaBlocks(1040, 1024));
        assertEquals(2.0f, PlaneId.keyDeltaBlocks(1040, 1008));
        assertEquals(0.5f, PlaneId.keyDeltaBlocks(1032, 1024)); // losa contra bloque
        assertEquals(0.0f, PlaneId.keyDeltaBlocks(1040, 1040));
    }

    @Test
    void faceSinCaraEsElCentinela() {
        assertSame(PlaneId.Face.NONE, PlaneId.Face.of(0f, 0f, 0f, 0f));
        assertFalse(PlaneId.Face.NONE.hasInfo());

        PlaneId.Face tapa = PlaneId.Face.of(0f, 1f, 0f, 65.0f);
        assertTrue(tapa.hasInfo());
        assertEquals(PlaneId.AXIS_Y, tapa.axis());
        assertEquals(1040, tapa.planeKey());
    }
}
