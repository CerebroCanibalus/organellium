// [DELTA] LUMINA 2.0 (2026-11-17) - puerta de la TABLA DE EMISORES.
//
// El formato tiene que ir y volver sin perder un bit, y lo que no cabe tiene que LANZAR: un valor truncado
// en silencio es la clase de bug que aparece tres dias despues y en otro sitio. (o_-)
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TablaEmisoresTest {

    /** Los 16 niveles x los 8 grupos de parpadeo x los dos estados, ida y vuelta sin perder nada. (o_-) */
    @Test
    void elNivelYLosFlagsVanYVuelven() {
        for (int nivel = 0; nivel <= Ley.NIVEL_MAX; nivel++) {
            for (int parpadeo = 0; parpadeo <= 7; parpadeo++) {
                for (int d = 0; d <= 1; d++) {
                    int p = TablaEmisores.empaquetarNivel(nivel, d == 1, parpadeo);
                    assertEquals(nivel, TablaEmisores.nivelDe(p), "nivel perdido");
                    assertEquals(d == 1, TablaEmisores.esDinamico(p), "flag perdido");
                    assertEquals(parpadeo, TablaEmisores.parpadeoDe(p), "parpadeo perdido");
                }
            }
        }
    }

    /** Lo que no cabe LANZA. Truncar en silencio es el bug de las constantes duplicadas. (o_-) */
    @Test
    void loQueNoCabeNoSeTrunca() {
        assertThrows(IllegalArgumentException.class, () -> TablaEmisores.empaquetarNivel(16, false, 0));
        assertThrows(IllegalArgumentException.class, () -> TablaEmisores.empaquetarNivel(-1, false, 0));
        assertThrows(IllegalArgumentException.class, () -> TablaEmisores.empaquetarNivel(14, false, 8));
        assertThrows(IllegalArgumentException.class, () -> TablaEmisores.empaquetarTono(256, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> TablaEmisores.empaquetarFase(0, 300));
    }

    /** El tono es cromaticidad: se normaliza a luma 1 y por eso NO cambia el brillo de la luz. (o_-) */
    @Test
    void elTonoConservaElBrilloYNoSePasaDeUno() {
        int[] colores = { TablaEmisores.empaquetarTono(255, 200, 60), TablaEmisores.empaquetarTono(255, 45, 3),
                TablaEmisores.empaquetarTono(170, 96, 255), TablaEmisores.empaquetarTono(255, 255, 255) };
        float[] c = new float[3];
        for (int tono : colores) {
            TablaEmisores.tonoNormalizado(tono, c);
            float pico = Math.max(c[0], Math.max(c[1], c[2]));
            assertEquals(1.0f, pico, 2.0e-3f, "el pico del tono tiene que ser 1");
            float luma = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
            assertTrue(luma >= 0.30f, "una fuente saturada no puede quedarse sin energia: " + luma);
            for (int i = 0; i < 3; i++) {
                assertTrue(c[i] >= 0.0f && c[i] <= 1.0f, "un canal fuera de 0..1: " + c[i]);
            }
        }
    }

    /** La cromaticidad de la fuente NO se puede mover al normalizar (dividir por un escalar no la toca). (o_-) */
    @Test
    void laNormalizacionConservaLaCromaticidad() {
        int tono = TablaEmisores.empaquetarTono(255, 200, 60);
        float[] c = new float[3];
        TablaEmisores.tonoNormalizado(tono, c);
        assertEquals(200.0f / 255.0f, c[1] / c[0], 2.0e-3f, "la proporcion rojo/verde tiene que sobrevivir");
        assertEquals(60.0f / 255.0f, c[2] / c[0], 2.0e-3f, "la proporcion rojo/azul tiene que sobrevivir");
    }

    /** El indice viaja en un byte del texel: 256 entradas y dos reservadas. (o_-) */
    @Test
    void elIndiceCabeEnUnByteYLasReservadasNoSePisan() {
        assertEquals(256, TablaEmisores.CAPACIDAD);
        assertTrue(TablaEmisores.indiceValido(0));
        assertTrue(TablaEmisores.indiceValido(255));
        assertFalse(TablaEmisores.indiceValido(256));
        assertFalse(TablaEmisores.indiceValido(-1));
        assertTrue(TablaEmisores.INDICE_AGREGADO != TablaEmisores.INDICE_NINGUNO,
                "el agregado y el 'ninguno' tienen que ser indices distintos");
    }

    /** La fase del parpadeo va y vuelve: es el escalar que hace que el fuego no rehornee nada. (o_-) */
    @Test
    void laFaseDelParpadeoVaYVuelve() {
        for (int fase = 0; fase <= 255; fase += 17) {
            for (int amp = 0; amp <= 255; amp += 51) {
                int p = TablaEmisores.empaquetarFase(fase, amp);
                assertEquals(fase, TablaEmisores.faseDe(p));
                assertEquals(amp, TablaEmisores.amplitudDe(p));
            }
        }
    }

    /** El struct del SSBO mide lo que dice medir (24 B): si cambia, el espejo Java/GLSL se rompe. (o_-) */
    @Test
    void elTamanoDelEmisorEsElDeclarado() {
        assertEquals(24, TablaEmisores.BYTES_POR_EMISOR);
        assertEquals(24 * TablaEmisores.CAPACIDAD, 6144, "256 emisores son 6 KiB");
    }
}
