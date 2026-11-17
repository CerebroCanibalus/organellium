// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DE LA SELECCION DE EMISORES (`SectionEmitters.elegirEmisores`).
//
// POR QUE EXISTE: el bug del General del 16-11 ("junto a la lava las antorchas a veces no iluminan";
// captura con DOS antorchas en la misma zona, una encendiendo su suelo y la otra en negro) tenia una
// causa concreta y aritmetica: la lava es emision 15 (el MAXIMO) y ocupa un bloque por celda, asi que
// con la seleccion "los 32 de mas emision" las antorchas (14) quedaban SIEMPRE fuera. Cual sobrevivia
// dependia del orden del barrido => "a veces si, a veces no".
//
// La cura: los emisores EXTENDIDOS (lava/fuego) se colapsan a 8 octantes y NO compiten con los
// puntuales por los 32 huecos. Este gate fija EXACTAMENTE eso, y de paso el resto de la seleccion.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SectionEmittersTest {

    private static final int CUBOS = 64;          // BUCKETS (4^3 por seccion)

    /** u0 = x | y<<4 | z<<8 | nivel<<12 (mismo empaquetado que SectionEmitters). */
    private static int p0(int x, int y, int z, int nivel) {
        return x | (y << 4) | (z << 8) | (nivel << 12);
    }

    private static int p1(int r, int g, int b) {
        return r | (g << 8) | (b << 16);
    }

    /** Posicion representativa (esquina) de un cubo de 4^3, para dar una p0 distinta a cada uno. */
    private static int repDe(int cubo) {
        return p0((cubo & 3) * 4, ((cubo >> 2) & 3) * 4, ((cubo >> 4) & 3) * 4, 15);
    }

    private static boolean contiene(int[] out, int n, int valor) {
        for (int i = 0; i < n; i++) {
            if (out[i] == valor) {
                return true;
            }
        }
        return false;
    }

    private static int nivelDe(int p0) {
        return (p0 >>> 12) & 15;
    }

    @Test
    void laAntorchaJuntoALaLavaEntraSiempre() {
        // 64 cubos LLENOS de lava (emision 15) + UNA antorcha (emision 14).
        int[] medio0 = new int[CUBOS];
        int[] medio1 = new int[CUBOS];
        for (int b = 0; b < CUBOS; b++) {
            medio0[b] = repDe(b);
            medio1[b] = p1(255, 120, 40);
        }
        // [DELTA] (2026-11-17, noche 10) LOS PUNTUALES SON UNA LISTA COMPACTA (ver MAX_RAW): la
        // antorcha va en la POSICION 0, no "en el cubo 27". Los extendidos siguen siendo cubos.
        int[] punto0 = new int[CUBOS];
        int[] punto1 = new int[CUBOS];
        int torcha = p0(4 * (27 & 3) + 1, 4 * ((27 >> 2) & 3) + 1, 4 * ((27 >> 4) & 3) + 1, 14);
        punto0[0] = torcha;
        punto1[0] = p1(255, 200, 120);

        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(punto0, punto1, 1,
                medio0, medio1, CUBOS, out0, out1);

        assertTrue(contiene(out0, n, torcha),
                "LA ANTORCHA TIENE QUE ENTRAR aunque la lava llene la seccion (era el bug del 16-11)");
        // Y la lava sigue representada (los 8 octantes), no desaparece por darle paso a la antorcha.
        int lava = 0;
        for (int i = 0; i < n; i++) {
            if (nivelDe(out0[i]) == 15) {
                lava++;
            }
        }
        assertEquals(8, lava, "la lava ocupa sus 8 octantes (no mas, no menos)");
        assertEquals(9, n, "8 octantes de lava + 1 antorcha puntual");
    }

    @Test
    void seccionSoloDeAntorchasDaHasta32Puntuales() {
        int[] punto0 = new int[CUBOS];
        int[] punto1 = new int[CUBOS];
        for (int b = 0; b < 40; b++) {
            punto0[b] = p0((b & 3) * 4, ((b >> 2) & 3) * 4, ((b >> 4) & 3) * 4, 14);
            punto1[b] = p1(255, 200, 120);
        }
        int[] vacio = new int[CUBOS];
        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(punto0, punto1, 40,
                vacio, vacio, 0, out0, out1);

        assertEquals(SectionEmitters.MAX_PER_SECTION, n, "sin medios, los 32 mejores puntuales");
    }

    /**
     * **UN ENJAMBRE QUE NO CABE SE REPARTE POR CELDA DE 4^3 (YA NO SE COLAPSA A 8 OCTANTES).**
     *
     * <p>[DELTA] (2026-11-17, noche 10): ocho puntos en 8 bloques es demasiado grueso -dos antorchas a 2
     * bloques comparten octante y una desaparecia-, y el octante era el techo que dejaba una torre de
     * glowstone en dos puntos. Con la lista cruda, un enjambre de 200 se representa con 32 emisores de
     * 32 celdas DISTINTAS: sigue siendo un reparto por volumen, pero con el doble de resolucion y sin
     * perder las concentraciones que si caben.</p>
     */
    @Test
    void unEnjambreQueNoCabeSeRepartePorCeldaYNoAOctantes() {
        // Bosque de glow berries: 64 celdas con emision 14 y 200 bloques contados.
        int[] punto0 = new int[SectionEmitters.MAX_RAW];
        int[] punto1 = new int[SectionEmitters.MAX_RAW];
        for (int b = 0; b < CUBOS; b++) {
            punto0[b] = p0((b & 3) * 4, ((b >> 2) & 3) * 4, ((b >> 4) & 3) * 4, 14);
            punto1[b] = p1(120, 255, 120);
        }
        int[] vacio = new int[CUBOS];
        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(punto0, punto1, CUBOS,
                vacio, vacio, 0, out0, out1);

        assertEquals(SectionEmitters.MAX_PER_SECTION, n,
                "el enjambre llena los 32 huecos (uno por celda de 4^3): " + n);
        java.util.Set<Integer> celdas = new java.util.HashSet<>();
        for (int k = 0; k < n; k++) {
            celdas.add(SectionEmitters.celdaDe(out0[k]));
        }
        assertEquals(n, celdas.size(),
                "y cada uno viene de una celda DISTINTA (el reparto es por volumen, no 32 veces la misma)");
    }

    /**
     * **UNA COLUMNA DE GLOWSTONE ENTRA ENTERA.** Es el reporte del General: "cuando hay varias luces en
     * un lugar se bugea, salen muchos parches".
     *
     * <p>MEDIDO en la traza: una seccion con 6 bloques de glowstone llevaba `count=2` (uno por celda de
     * 4^3) y la luz de una superficie salia de dos puntos. Con la lista cruda son los 8. (⌒‿⌒)</p>
     */
    @Test
    void unaColumnaDeGlowstoneEntraEnteraYNoEnDosPuntos() {
        int[] punto0 = new int[SectionEmitters.MAX_RAW];
        int[] punto1 = new int[SectionEmitters.MAX_RAW];
        for (int y = 0; y < 8; y++) {                   // la torre: 8 bloques en la MISMA columna
            punto0[y] = p0(0, y, 0, 15);
            punto1[y] = p1(255, 230, 140);
        }
        int[] vacio = new int[CUBOS];
        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(punto0, punto1, 8, vacio, vacio, 0, out0, out1);

        assertEquals(8, n, "los 8 bloques de la columna son 8 emisores (antes eran 2: uno por celda de"
                + " 4^3 en la recogida, y eso hacia que la luz saliera de dos puntos)");
    }

    @Test
    void seccionSoloDeLavaDaOchoOctantes() {
        int[] medio0 = new int[CUBOS];
        int[] medio1 = new int[CUBOS];
        for (int b = 0; b < CUBOS; b++) {
            medio0[b] = repDe(b);
            medio1[b] = p1(255, 120, 40);
        }
        int[] vacio = new int[CUBOS];
        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(vacio, vacio, 0,
                medio0, medio1, CUBOS, out0, out1);

        assertEquals(8, n, "un lago de lava es 8 octantes, como ya hacia el modelo de volumen");
        for (int i = 0; i < n; i++) {
            assertFalse(nivelDe(out0[i]) == 0, "ningun octante vacio en la salida");
        }
    }

    @Test
    void elegirNoMutaLosCubosDeEntrada() {
        // Pureza: el barrido limpia los cubos UNA vez por seccion; si elegir los consumiera, la segunda
        // llamada sobre la misma seccion daria otra cosa. Este gate fija que las entradas se preservan.
        int[] punto0 = new int[CUBOS];
        int[] punto1 = new int[CUBOS];
        int[] medio0 = new int[CUBOS];
        int[] medio1 = new int[CUBOS];
        for (int b = 0; b < CUBOS; b++) {
            punto0[b] = p0((b & 3) * 4, 0, 0, 14);
            punto1[b] = p1(1, 2, 3);
            medio0[b] = repDe(b);
            medio1[b] = p1(9, 9, 9);
        }
        int[] copiaP = punto0.clone();
        int[] copiaM = medio0.clone();

        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        SectionEmitters.elegirEmisores(punto0, punto1, 40, medio0, medio1, CUBOS, out0, out1);

        assertTrue(java.util.Arrays.equals(copiaP, punto0), "los cubos puntuales no se tocan");
        assertTrue(java.util.Arrays.equals(copiaM, medio0), "los cubos extendidos no se tocan");
    }
}
