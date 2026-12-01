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
// [DELTA] S5-P1 (2026-11-23): LA CURA CAMBIO. Antes el medio se colapsaba a 8 octantes y NO competia
// con los puntuales. Eso arreglaba el reparto pero dejaba el lago como un TABLERO (8 puntos de 8^3).
// Ahora cada tipo tiene su PROPIO presupuesto (32 puntuales + 32 extendidos) y el medio NO se colapsa:
// ocupa hasta 32 celdas de 4^3, cada una con su AABB, y el horneado mide la distancia al VOLUMEN. La
// antorcha sigue entrando SIEMPRE (su cupo es independiente). Este gate fija las dos cosas.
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
        assertEquals(SectionEmitters.EXTENDIDO_MAX, lava,
                "la lava ocupa SU PROPIO presupuesto (32 celdas de 4^3), no se colapsa a octantes");
        assertEquals(SectionEmitters.EXTENDIDO_MAX + 1, n, "32 celdas de lava + 1 antorcha puntual");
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

        assertEquals(SectionEmitters.PUNTUAL_MAX, n,
                "sin medios, los 32 mejores puntuales (SU propio presupuesto, no el total)");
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

        assertEquals(SectionEmitters.PUNTUAL_MAX, n,
                "el enjambre llena los 32 huecos PUNTUALES (uno por celda de 4^3): " + n);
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
    void seccionSoloDeLavaOcupaSuPresupuestoEnCeldasDistintas() {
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

        assertEquals(SectionEmitters.EXTENDIDO_MAX, n,
                "un lago de lava ocupa su PROPIO presupuesto (32 celdas), no 8 octantes");
        java.util.Set<Integer> celdas = new java.util.HashSet<>();
        for (int i = 0; i < n; i++) {
            assertFalse(nivelDe(out0[i]) == 0, "ningun emisor vacio en la salida");
            celdas.add(SectionEmitters.celdaDe(out0[i]));
        }
        assertEquals(n, celdas.size(), "cada emisor viene de una celda de 4^3 DISTINTA");
    }

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19) **EL MEDIO ES UN VOLUMEN: LA PERILLA ABRE HASTA 16 CELDAS.**
     *
     * <p>EL DEFECTO QUE FIJA (reportado el 19-11 tras jugar): "la lava a veces no ilumina en su
     * totalidad... en un lago de lava o una cascada se ve bastante mal". Con 8 representantes por
     * seccion (uno por octante de 8^3) el lago es un tablero: 255 en el punto y 74/255 en el medio de
     * la celda (la curva de vanilla a 5,66 bloques), un cociente de 3,4x a escala de 8 bloques. Con 16
     * (rejilla de 4 bloques) el medio vale 132/255 y el cociente baja a 1,9x.</p>
     *
     * <p>Este gate fija la MECANICA: el presupuesto manda, las celdas son DISTINTAS (no repite la
     * misma) y los 8 primeros siguen siendo los octantes (el reparto no se pierde). Los numeros de
     * nivel salen de la curva del shader y estan en `docs/plans/lumina-2.0.md` 37-sexies. (o_-)</p>
     */
    @Test
    void elMedioEsUnVolumenYLaPerillaAbreElPresupuesto() {
        int[] medio0 = new int[CUBOS];
        int[] medio1 = new int[CUBOS];
        for (int b = 0; b < CUBOS; b++) {
            medio0[b] = repDe(b);
            medio1[b] = p1(255, 120, 40);
        }
        int[] vacio = new int[CUBOS];
        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];

        int n8 = SectionEmitters.elegirEmisores(vacio, vacio, 0, medio0, medio1, CUBOS,
                out0, out1, 8);
        assertEquals(8, n8, "presupuesto 8 = la forma vieja (un representante por octante, para el A/B)");

        int n32 = SectionEmitters.elegirEmisores(vacio, vacio, 0, medio0, medio1, CUBOS,
                out0, out1, SectionEmitters.EXTENDIDO_MAX);
        assertEquals(SectionEmitters.EXTENDIDO_MAX, n32,
                "con el presupuesto lleno el medio ocupa 32 celdas de 4^3 (cada una con su AABB)");
        java.util.Set<Integer> celdas = new java.util.HashSet<>();
        for (int k = 0; k < n32; k++) {
            celdas.add(SectionEmitters.celdaDe(out0[k]));
        }
        assertEquals(n32, celdas.size(), "las 32 son de celdas DISTINTAS (no 32 veces la misma)");

        // Y con antorchas: los extendidos NO se comen los huecos de los puntuales (presupuestos
        // separados). Esto es lo que reemplaza al viejo "quedan 16 para puntos": ahora quedan 32.
        int[] punto0 = new int[SectionEmitters.MAX_RAW];
        int[] punto1 = new int[SectionEmitters.MAX_RAW];
        int puntos = 20;
        for (int k = 0; k < puntos; k++) {
            // celdas de 4^3 DISTINTAS (si se apilan en una fila, el reparto por celda las colapsa)
            punto0[k] = p0((k & 3) * 4, ((k >> 2) & 3) * 4, ((k >> 4) & 3) * 4, 14);
            punto1[k] = p1(255, 200, 120);
        }
        int n = SectionEmitters.elegirEmisores(punto0, punto1, puntos, medio0, medio1, CUBOS,
                out0, out1, SectionEmitters.EXTENDIDO_MAX);
        int lava = 0;
        int antorchas = 0;
        for (int k = 0; k < n; k++) {
            if (nivelDe(out0[k]) == 15) {
                lava++;
            } else {
                antorchas++;
            }
        }
        assertEquals(SectionEmitters.EXTENDIDO_MAX, lava, "la lava llena SU presupuesto");
        assertEquals(puntos, antorchas, "y las 20 antorchas entran ENTERAS (cupo independiente)");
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

    /**
     * **EL AABB DEL VOLUMEN VIAJA EN LA PARTE ALTA DE p0 Y NO PISA EL NIVEL.** (S5-P1)
     *
     * <p>El horneado lee el AABB de `u0 >> 16` (12 bits) y el nivel de `(u0 >> 12) & 15`. Si los dos
     * campos se solaparan, el nivel saldria corrupto y el campo entero se apagaria (o se saturaria) sin
     * un solo error: es la familia de la landmine 175 (un numero/campo mal compartido). Este gate fija
     * que no se pisan y que el AABB llega intacto a la salida. (⌒‿⌒)</p>
     */
    @Test
    void elAabbViajaEnLaParteAltaDeP0SinPisarElNivel() {
        int minX = 0, minY = 1, minZ = 2, maxX = 3, maxY = 2, maxZ = 3;
        int aabb = minX | (minY << 2) | (minZ << 4) | (maxX << 6) | (maxY << 8) | (maxZ << 10);
        int p0Ext = p0(1, 1, 1, 15) | (aabb << SectionEmitters.AABB_SHIFT);

        int[] medio0 = new int[CUBOS];
        int[] medio1 = new int[CUBOS];
        medio0[0] = p0Ext;
        medio1[0] = p1(255, 120, 40) | (1 << SectionEmitters.MARCA_EXTENDIDO);
        int[] vacio = new int[CUBOS];

        int[] out0 = new int[SectionEmitters.MAX_PER_SECTION];
        int[] out1 = new int[SectionEmitters.MAX_PER_SECTION];
        int n = SectionEmitters.elegirEmisores(vacio, vacio, 0, medio0, medio1, CUBOS, out0, out1);

        assertEquals(1, n);
        assertEquals(15, nivelDe(out0[0]), "el nivel (bits 12..15) no lo pisa el AABB");
        assertEquals(aabb, (out0[0] >>> SectionEmitters.AABB_SHIFT) & 0xFFF,
                "el AABB (12 bits min+max) llega intacto a la salida");
        assertTrue((out1[0] & (1 << SectionEmitters.MARCA_EXTENDIDO)) != 0,
                "y la marca de extendido sigue en p1");
    }
}
