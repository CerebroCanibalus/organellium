// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE L1: LAS REGLAS DE AGREGACION DEL PRODUCTOR DE LOD.
//
// La parte que puede estar mal sin que nadie lo note es la aritmetica: el redondeo del techo, el
// suelo del acantilado y la regla del agua. Un bloque de error ahi se ve como una capa flotante o
// como un oceano un bloque alto, y es de las cosas mas dificiles de atribuir a posteriori. Por eso
// la agregacion es una funcion pura y se prueba aqui, sin campo ni servidor.
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LodProductorTest {

    /**
     * El techo es la superficie MAS ALTA y se redondea HACIA ABAJO: una altura de 63,99 significa
     * que el bloque solido mas alto empieza en 63. Redondear hacia arriba pondria el quad un bloque
     * por encima del terreno y se veria como un escalon flotante.
     */
    @Test
    void elTechoEsLaMasAltaYRedondeaHaciaAbajo() {
        assertEquals(70, LodProductor.techoDe(new double[]{63.2d, 70.9d, 65.0d}));
        assertEquals(63, LodProductor.techoDe(new double[]{63.99d}));
        assertEquals(63, LodProductor.techoDe(new double[]{63.0d}));
    }

    /** Alturas negativas (el overworld empieza en Y=-64): el suelo tambien redondea hacia abajo. */
    @Test
    void lasAlturasNegativasRedondeanHaciaAbajo() {
        assertEquals(-11, LodProductor.techoDe(new double[]{-10.5d}));
        assertEquals(-11, LodProductor.sueloDe(new double[]{-10.5d}));
    }

    /** El suelo es la superficie mas BAJA: es el faldon que tapa el acantilado. */
    @Test
    void elSueloEsLaMasBaja() {
        assertEquals(40, LodProductor.sueloDe(new double[]{40.7d, 90.1d, 55.0d}));
    }

    /** Sin muestras no hay celda: MIN_VALUE, que es lo que `vacia()` reconoce. */
    @Test
    void sinMuestrasLaCeldaEstaVacia() {
        assertEquals(Integer.MIN_VALUE, LodProductor.techoDe(new double[0]));
        assertEquals(Integer.MIN_VALUE, LodProductor.sueloDe(new double[0]));
        assertTrue(LodProductor.Celda.VACIA.vacia());
        assertFalse(new LodProductor.Celda(64, 64, -1).vacia());
    }

    /** Bajo el nivel del mar la celda se inunda hasta el nivel del mar (regla del acuifero). */
    @Test
    void bajoElNivelDelMarHayAguaHastaElNivelDelMar() {
        assertEquals(63, LodProductor.aguaDe(50, 63));
        assertEquals(63, LodProductor.aguaDe(62, 63));
    }

    /** Justo en el nivel del mar o por encima, seca. */
    @Test
    void enElNivelDelMarOporEncimaNoHayAgua() {
        assertEquals(-1, LodProductor.aguaDe(63, 63));
        assertEquals(-1, LodProductor.aguaDe(120, 63));
    }

    /** Una celda vacia nunca esta inundada: si no, el horizonte se llenaria de agua flotante. */
    @Test
    void unaCeldaVaciaNoSeInunda() {
        assertEquals(-1, LodProductor.aguaDe(Integer.MIN_VALUE, 63));
    }

    /** Fuera de la rejilla se devuelve VACIA en vez de reventar con un indice. */
    @Test
    void fueraDeLaRejillaDevuelveVacia() {
        var celdas = new LodProductor.Celda[]{
                new LodProductor.Celda(64, 64, -1),
                new LodProductor.Celda(65, 65, -1),
                new LodProductor.Celda(66, 66, -1),
                new LodProductor.Celda(67, 67, -1),
        };
        var r = new LodProductor.Rejilla(0, 0, 32, 2, 2, celdas);

        assertEquals(64, r.en(0, 0).techo());
        assertEquals(67, r.en(1, 1).techo(), "el orden es x + nX*z");
        assertTrue(r.en(-1, 0).vacia());
        assertTrue(r.en(2, 0).vacia());
        assertTrue(r.en(0, 2).vacia());
    }

    /** El tamaño en bytes es el que se usa para la puerta de VRAM: 12 B por celda. */
    @Test
    void elTamanoEnBytesEsDocePorCelda() {
        var r = new LodProductor.Rejilla(0, 0, 32, 100, 50, new LodProductor.Celda[5000]);

        assertEquals(60_000L, r.bytes());
        assertEquals(12, LodProductor.BYTES_POR_CELDA);
    }

    /**
     * El hueco interior es lo que hace barato un anillo: el interior lo cubre el anillo fino. Es
     * Chebyshev (cuadrado), no euclideo: si fuera circulo habria celdas medio tapadas.
     */
    @Test
    void elHuecoEsChebyshevYElBordeNoSeSalta() {
        // Dentro del hueco.
        assertTrue(LodProductor.enHueco(0, 0, 0, 0, 1024));
        assertTrue(LodProductor.enHueco(1023, 0, 0, 0, 1024));
        // Chebyshev: una esquina a (1000,1000) esta DENTRO aunque su distancia euclidea sea 1414.
        assertTrue(LodProductor.enHueco(1000, 1000, 0, 0, 1024));
        // El BORDE exacto NO se salta: esa celda hace de costura con el anillo de dentro.
        assertFalse(LodProductor.enHueco(1024, 0, 0, 0, 1024));
        assertFalse(LodProductor.enHueco(1100, 10, 0, 0, 1024));
    }

    /** Sin hueco (0) no se salta nada: es la version que usa el anillo mas externo. */
    @Test
    void sinHuecoNoSeSaltaNingunaCelda() {
        assertFalse(LodProductor.enHueco(0, 0, 0, 0, 0));
        assertFalse(LodProductor.enHueco(0, 0, 0, 0, -5));
    }

    /** El hueco se mide desde el CENTRO que se le pasa, no desde el origen. */
    @Test
    void elHuecoSeMideDesdeSuCentro() {
        assertTrue(LodProductor.enHueco(5000, 5000, 5000, 5000, 100));
        assertFalse(LodProductor.enHueco(5200, 5000, 5000, 5000, 100));
    }
}
