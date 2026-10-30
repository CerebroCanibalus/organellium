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

    /** El tamaño en bytes es el que se usa para la puerta de VRAM. */
    @Test
    void elTamanoEnBytesEsElQueSePublica() {
        var r = new LodProductor.Rejilla(0, 0, 32, 100, 50, new LodProductor.Celda[5000]);

        // [DELTA] (2026-10-29) L1.1: la celda lleva material y tinte, o sea 5 enteros en vez de 3.
        // El numero publicado se actualiza con ella: un tamano que miente a la baja es peor que no
        // tenerlo, porque la puerta de VRAM se calcula con el. (x_x)
        assertEquals(140_000L, r.bytes());
        assertEquals(28, LodProductor.BYTES_POR_CELDA);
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
        // [DELTA] (2026-10-29) EUCLIDEO: una esquina a (1000,1000) esta FUERA (distancia 1414).
        // Antes era Chebyshev y estaba dentro, y eso dejaba las esquinas del hueco sin chunks ni LOD.
        assertFalse(LodProductor.enHueco(1000, 1000, 0, 0, 1024));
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

    /**
     * [DELTA] (2026-10-30) LA PUERTA DEL SOLAPE, que costo 7,4 s y una captura.
     *
     * <p>La esquina del CUADRADO de un anillo {@code hasta=544} llega a r=769. Sin tope exterior esa
     * celda la producia este anillo Y el siguiente (su hueco circular de 544 no la cubre), o sea que
     * la escalera se pagaba dos veces. Lo que se exige aqui es la particion: dentro del hueco no, a
     * partir de `hasta` tampoco, y el borde de `hasta` es del anillo de FUERA (por eso `<`).</p>
     */
    @Test
    void laCoronaCullaElBordeExteriorYNoSeSolapaConElAnilloSiguiente() {
        // La esquina del cuadrado: la produce este anillo sin tope, y NO con tope.
        assertTrue(LodProductor.enCorona(700, 700, 0, 0, 512, 0));
        assertFalse(LodProductor.enCorona(700, 700, 0, 0, 512, 544));
        // Dentro del hueco.
        assertFalse(LodProductor.enCorona(511, 0, 0, 0, 512, 544));
        // La corona.
        assertTrue(LodProductor.enCorona(543, 0, 0, 0, 512, 544));
        // El borde exacto de `hasta` es del anillo de FUERA: `<` estricto, o se paga dos veces.
        assertFalse(LodProductor.enCorona(544, 0, 0, 0, 512, 544));
        // Sin hueco y sin tope no se culla nada (el caso de antes de esta campana).
        assertTrue(LodProductor.enCorona(9999, -9999, 0, 0, 0, 0));
        // Un anillo exterior de verdad: `hasta` manda y el hueco no.
        assertFalse(LodProductor.enCorona(2000, 0, 0, 0, 1536, 1600));
        assertTrue(LodProductor.enCorona(1550, 0, 0, 0, 1536, 1600));
    }
}
