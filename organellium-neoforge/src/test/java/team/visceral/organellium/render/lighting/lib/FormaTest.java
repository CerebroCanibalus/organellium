// [DELTA] LUMINA 2.0 (2026-11-17) - puerta de la FORMA (G1b).
//
// El circulo tiene que medir lo mismo en el eje que en la diagonal; el diamante de vanilla mide 0,707.
// Si `form=circulo` y el cociente sale 0,707, alguien dejo el diamante puesto. (o_-)
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FormaTest {

    private static final float EPS = 2.0e-3f;

    /** Vanilla propaga a 6 vecinos: su distancia es L1 y su iso-superficie es un octaedro. (o_-) */
    @Test
    void elDiamanteEsLaDistanciaDeVanilla() {
        assertEquals(3.0f, Forma.DIAMANTE.distancia(1.0f, -1.0f, 1.0f), EPS);
        assertEquals(0.0f, Forma.DIAMANTE.distancia(0.0f, 0.0f, 0.0f), EPS);
        assertEquals(14.0f, Forma.DIAMANTE.alcanceEnElEje(14.0f), 0.05f);
    }

    /** El circulo: la iso-superficie es una esfera y el alcance en el eje es el nivel mismo. (o_-) */
    @Test
    void elCirculoAlcanzaLoQueDiceSuNivel() {
        assertEquals(5.0f, Forma.CIRCULO.distancia(3.0f, 4.0f, 0.0f), EPS);
        assertEquals(14.0f, Forma.CIRCULO.alcanceEnElEje(14.0f), 0.05f);
        assertEquals(14.0f, Forma.CIRCULO.alcanceEnLaDiagonal(14.0f), 0.05f);
    }

    /** **G1b**: la firma de la forma. 1,0 = circulo; 0,707 = el diamante del juego. (o_-) */
    @Test
    void laCircularidadDistingueLasDosFormas() {
        float circulo = Forma.CIRCULO.circularidad(14.0f);
        float diamante = Forma.DIAMANTE.circularidad(14.0f);
        System.out.printf("[forma] circularidad: circulo=%.4f diamante=%.4f%n", circulo, diamante);
        assertEquals(1.0f, circulo, 0.02f, "el circulo mide igual en el eje y en la diagonal");
        assertEquals(0.7071f, diamante, 0.02f, "el diamante de vanilla mide 1/raiz(2)");
        assertTrue(circulo > diamante + 0.2f, "la diferencia tiene que ser grande: es lo que se ve");
    }

    /** El algebra de nivel es una resta, y el nivel nunca sube al alejarse. (o_-) */
    @Test
    void elNivelBajaConLaDistancia() {
        assertEquals(14.0f, Forma.CIRCULO.nivelEn(14.0f, 0.0f, 0.0f, 0.0f), EPS);
        assertEquals(10.0f, Forma.CIRCULO.nivelEn(14.0f, 4.0f, 0.0f, 0.0f), EPS);
        assertTrue(Forma.CIRCULO.nivelEn(14.0f, 20.0f, 0.0f, 0.0f) < 0.0f, "fuera de alcance es negativo");
    }

    /** Un nivel 0 no alumbra nada, y no puede dar NaN por divisiones. (o_-) */
    @Test
    void elNivelCeroNoAlumbra() {
        assertEquals(0.0f, Forma.CIRCULO.alcanceEnElEje(0.0f), EPS);
        assertEquals(0.0f, Forma.CIRCULO.alcanceEnLaDiagonal(0.0f), EPS);
        assertEquals(0.0f, Forma.DIAMANTE.alcanceEnElEje(0.0f), EPS);
        assertTrue(!Float.isNaN(Forma.CIRCULO.circularidad(0.0f)));
    }

    /** La valvula: por defecto circulo, y `diamante` existe para poder comparar. (o_-) */
    @Test
    void laFormaSeLeeDeLaConfiguracionSinRomper() {
        assertEquals(Forma.CIRCULO, Forma.de(null));
        assertEquals(Forma.CIRCULO, Forma.de("circulo"));
        assertEquals(Forma.CIRCULO, Forma.de("lo-que-sea"));
        assertEquals(Forma.DIAMANTE, Forma.de("diamante"));
        assertEquals(Forma.DIAMANTE, Forma.de("DIAMANTE"));
    }
}
