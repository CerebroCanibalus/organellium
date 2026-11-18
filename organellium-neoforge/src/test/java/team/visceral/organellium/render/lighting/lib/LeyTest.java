// [DELTA] LUMINA 2.0 (2026-11-17) - puerta de la LEY.
//
// Fija la ley de vanilla tal como esta en `build/_extract/.../LightTexture.java`, para que no vuelva a
// haber tres copias que se desincronicen. Los numeros NO son inventados: cada uno sale de una linea de la
// fuente y esta citado en el test.
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LeyTest {

    private static final float EPS = 1.0e-5f;

    /**
     * `LightTexture.getBrightness`: `f = nivel/15; f1 = f/(4-3f)`. En los extremos y en el medio.
     * (o_-)
     */
    @Test
    void laCurvaDeNivelEsLaDeVanilla() {
        assertEquals(0.0f, Ley.curvaNivel(0.0f), EPS, "nivel 0 tiene que dar 0");
        assertEquals(1.0f, Ley.curvaNivel(1.0f), EPS, "nivel 15 tiene que dar 1");
        assertEquals(0.2f, Ley.curvaNivel(0.5f), EPS, "0,5/(4-1,5) = 0,2");
        float anterior = -1.0f;
        for (int i = 0; i <= 15; i++) {
            float c = Ley.curvaNivel(i / 15.0f);
            assertTrue(c > anterior, "la curva tiene que ser monotona en el nivel " + i);
            anterior = c;
        }
        // y satura fuera de rango en vez de explotar
        assertEquals(1.0f, Ley.curvaNivel(3.0f), EPS);
        assertEquals(0.0f, Ley.curvaNivel(-2.0f), EPS);
    }

    /** El ambiente entra DENTRO de `getBrightness`, no se suma aparte (Nether 0,1 / End 0). (o_-) */
    @Test
    void elAmbienteNoSeSumaDosVeces() {
        assertEquals(0.0f, Ley.brilloDeNivel(0, 0.0f), EPS);
        assertEquals(1.0f, Ley.brilloDeNivel(15, 0.0f), EPS);
        assertEquals(0.1f, Ley.brilloDeNivel(0, 0.1f), EPS, "nivel 0 en el Nether es SU ambiente");
        assertEquals(1.0f, Ley.brilloDeNivel(15, 0.1f), EPS, "el nivel maximo sigue siendo 1");
        for (int n = 0; n <= 15; n++) {
            assertTrue(Ley.brilloDeNivel(n, 0.1f) <= 1.0f, "nunca puede pasar de 1");
            assertTrue(Ley.brilloDeNivel(n, 0.1f) >= 0.1f, "nunca puede bajar del ambiente");
        }
    }

    /**
     * `LightTexture:114-116`: la luz de bloque NO es blanca. A media intensidad el canal rojo manda y el
     * azul se queda muy corto: es el ambar de la antorcha. (o_-)
     */
    @Test
    void laLuzDeBloqueEsAmbar() {
        float[] c = new float[3];
        Ley.colorBloque(0.5f, c);
        assertEquals(0.5f, c[0], EPS, "el rojo es el nivel tal cual");
        assertEquals(0.5f * ((0.5f * 0.6f + 0.4f) * 0.6f + 0.4f), c[1], EPS);
        assertEquals(0.5f * (0.5f * 0.5f * 0.6f + 0.4f), c[2], EPS);
        assertTrue(c[0] > c[1] && c[1] > c[2], "tiene que decrecer: ambar, no blanco");
        float[] maximo = new float[3];
        Ley.colorBloque(1.0f, maximo);
        assertEquals(1.0f, maximo[0], EPS);
        assertEquals(1.0f, maximo[1], EPS, "a tope el ambar se cierra en blanco");
        assertEquals(1.0f, maximo[2], EPS);
    }

    /** `LightTexture:106`: el cielo es AZULADO cuando no es pleno dia. (o_-) */
    @Test
    void elCieloEsAzulado() {
        float[] pleno = new float[3];
        Ley.colorCielo(1.0f, 1.0f, pleno);
        assertEquals(1.0f, pleno[0], EPS);
        assertEquals(1.0f, pleno[2], EPS);
        float[] noche = new float[3];
        Ley.colorCielo(0.2f, 1.0f, noche);
        assertTrue(noche[2] > noche[0], "de noche el cielo tira a azul");
        assertEquals(1.0f, noche[2], EPS);
    }

    /**
     * LA COMPOSICION. Sin cielo y sin bloque, vanilla NO da negro: los dos `lerp(0,75,0,04)` dejan un suelo
     * de 0,0588 (15/255). Es el "el mundo nunca es negro del todo" del juego, y hay que reproducirlo.
     * (o_-)
     */
    @Test
    void elSueloDeLaLuzEsElDeVanillaYNoCero() {
        float[] c = new float[3];
        Ley.luzDeNiveles(0, 0, 0.0f, 0.0f, false, 1.0f, c);
        assertEquals(0.0588f, c[0], 2.0e-4f, "el suelo es la desaturacion doble, no 0");
        assertEquals(c[0], c[1], EPS);
        assertEquals(c[0], c[2], EPS);
    }

    /** La oclusion solo puede quitar luz del termino de bloque, y es monotona. (o_-) */
    @Test
    void laOclusionSoloBajaElTerminoDeBloque() {
        float[] libre = new float[3];
        float[] tapado = new float[3];
        float[] soloCielo = new float[3];
        Ley.luzDeNiveles(14, 8, 0.0f, 1.0f, false, 1.0f, libre);
        Ley.luzDeNiveles(14, 8, 0.0f, 1.0f, false, 0.0f, tapado);
        Ley.luzDeNiveles(0, 8, 0.0f, 1.0f, false, 1.0f, soloCielo);
        assertTrue(libre[0] > tapado[0], "tapado tiene que ser mas oscuro");
        assertEquals(soloCielo[0], tapado[0], 2.0e-3f,
                "con oclusion 0 el termino de bloque desaparece: queda el cielo, igual que con bloque 0");
        for (float o = 0.0f; o <= 1.0f; o += 0.125f) {
            float[] c = new float[3];
            Ley.luzDeNiveles(14, 0, 0.0f, 1.0f, false, o, c);
            assertTrue(c[0] <= libre[0] + EPS, "mas oclusion no puede dar mas luz");
        }
    }

    /** La inversa sirve para leer un brillo de vuelta a nivel (la usan las puertas y el horneado). (o_-) */
    @Test
    void laInversaDevuelveElNivel() {
        for (int n = 0; n <= 15; n++) {
            float b = Ley.brilloDeNivel(n, 0.0f);
            assertEquals((float) n, Ley.nivelDeBrillo(b, 0.0f), 1.0e-3f, "la inversa falla en el nivel " + n);
        }
        for (int n = 0; n <= 15; n++) {
            float b = Ley.brilloDeNivel(n, 0.1f);
            assertEquals((float) n, Ley.nivelDeBrillo(b, 0.1f), 1.0e-3f, "la inversa falla con ambiente en " + n);
        }
    }

    /** El rayo sube el techo del cielo a 1 sin cambiar la ley (LightTexture:87-91). (o_-) */
    @Test
    void elRayoSubeElCieloAlMaximo() {
        assertEquals(1.0f, Ley.factorDeSol(0.2f, true), EPS);
        assertEquals(0.2f * 0.95f + 0.05f, Ley.factorDeSol(0.2f, false), EPS);
    }
}
