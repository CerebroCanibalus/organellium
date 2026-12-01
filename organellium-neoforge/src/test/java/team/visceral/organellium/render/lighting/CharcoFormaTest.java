// [DELTA] (2026-11-17, noche 5) LA FORMA DEL CHARCO, EN NUMEROS.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **EL CHARCO TIENE QUE SER UN CIRCULO, UNIFORME DESDE EL CENTRO Y MONOTONO.**
 *
 * <p>Es la puerta del reporte del General: <i>"es muy caotico, en los bordes tiene mas intensidad de
 * forma desorganizada y la intensidad no es uniforme desde el centro"</i> + <i>"quiero que sea lo mas
 * circular posible"</i>. Se mide con la LEY (Java, sin GPU, sin mundo y sin captura): un emisor, el
 * suelo un bloque por debajo, y tres numeros:</p>
 *
 * <ul>
 *   <li><b>perfil axial</b> (dx) y <b>perfil diagonal</b> (dx = dz) -> con L1 el diagonal valia casi la
 *       mitad que el axial a la misma distancia REAL, y eso es el diamante;</li>
 *   <li><b>circularidad</b> = min/max del anillo a radio euclidiano constante (1 = circulo);</li>
 *   <li><b>monotonia</b> = ningun anillo mas brillante que uno interior (el anillo brillante del
 *       17-11 no puede volver).</li>
 * </ul>
 *
 * <p>OJO: el horneado NO usa estas funciones (usa enteros para que `[FieldProbe]` compare bytes
 * exactos), asi que aqui tambien se comprueba que las dos cuentas dicen lo mismo. (o_O)</p>
 */
class CharcoFormaTest {

    /** Una antorcha: nivel 14. */
    private static final int NIVEL = 14;
    private static final double ALCANCE = PaseLuz.alcanceDe(NIVEL);

    /** Brillo de la muestra del SUELO (un bloque por debajo del emisor). */
    private static double suelo(int dx, int dz) {
        return PaseLuz.brilloDeUnaFuente(ALCANCE, PaseLuz.distanciaDelCharco(dx, -1, dz));
    }

    /** Brillo de una muestra cualquiera (para el march del kernel, que es 3D). */
    private static double muestra(int dx, int dy, int dz) {
        return PaseLuz.brilloDeUnaFuente(ALCANCE, PaseLuz.distanciaDelCharco(dx, dy, dz));
    }

    /**
     * **EL MISMO BRILLO EN TODAS LAS DIRECCIONES A LA MISMA DISTANCIA REAL** (el circulo).
     *
     * <p>Se mira el anillo de radio euclidiano `r` sobre el suelo: con L1 habia una diferencia de hasta
     * un 30 % entre el eje y la diagonal; con Euclidiana el anillo es plano salvo el redondeo de la
     * rejilla de 1 muestra/bloque (que el vertex interpola). (⌒‿⌒)</p>
     */
    @Test
    void elCharcoEsUnCirculo() {
        System.out.println("[charco] d   axial   diagonal   (antorcha nivel 14, suelo bajo el emisor)");
        for (int d = 0; d <= 13; d++) {
            System.out.printf(Locale.ROOT, "        %2d   %.4f   %.4f%n", d, suelo(d, 0), suelo(d, d));
        }

        System.out.println("[charco] anillo   min      max    mediana   circularidad  bloques");
        double anterior = Double.MAX_VALUE;
        for (int r = 1; r <= 9; r++) {
            double min = Double.MAX_VALUE;
            double max = 0;
            double suma = 0;
            int n = 0;
            for (int dx = -13; dx <= 13; dx++) {
                for (int dz = -13; dz <= 13; dz++) {
                    double radio = PaseLuz.distanciaDelCharco(dx, -1, dz);
                    if (Math.abs(radio - r) > 0.5) {
                        continue;
                    }
                    double v = suelo(dx, dz);
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                    suma += v;
                    n++;
                }
            }
            if (n == 0) {
                continue;
            }
            double mediana = suma / n;
            double circ = (max <= 0) ? 1.0 : (min / max);
            System.out.printf(Locale.ROOT, "        %2d     %.4f   %.4f   %.4f      %.3f      %d%n",
                    r, min, max, mediana, circ, n);
            assertTrue(circ >= 0.90,
                    "el anillo a " + r + " bloques tiene que ser CIRCULO (min/max = " + circ
                            + "); con L1 era un rombo y el brillo cambiaba hasta un 30 % segun la"
                            + " direccion");
            assertTrue(mediana <= anterior + 1e-9,
                    "el anillo de " + r + " es mas brillante que el de " + (r - 1)
                            + ": el charco tiene un ANILLO (el defecto del 17-11)");
            anterior = mediana;
        }
    }

    /**
     * **Y NO HAY CORTE EN EL BORDE**: la curva llega a 0 sola. Si el ultimo escalon valiera mucho, el
     * charco acabaria en un escalon duro (lo que se ve como "borde cuadrado").
     */
    @Test
    void elBordeSeApagaSolo() {
        double ultimo = suelo(0, 13);
        System.out.printf(Locale.ROOT, "[charco] ultimo escalon (d=13): %.4f%n", ultimo);
        assertTrue(ultimo < 0.05, "el borde del charco tiene que valer casi nada, no un escalon");
        assertEquals(0.0, suelo(0, 20), 1e-12, "fuera del alcance no hay luz");
    }

    /**
     * **EL AREA PUBLICADA**: un circulo de radio = nivel ocupa `pi*r^2`; el rombo de vanilla ocupaba
     * `2*r^2`. Se publica el area (no se esconde): es el precio de "circular".
     */
    @Test
    void elAreaDelCirculoSePublica() {
        int dentro = 0;
        for (int dx = -20; dx <= 20; dx++) {
            for (int dz = -20; dz <= 20; dz++) {
                if (suelo(dx, dz) > 0.0) {
                    dentro++;
                }
            }
        }
        double circulo = PaseLuz.areaDe(NIVEL);
        double rombo = 2.0 * ALCANCE * ALCANCE;
        System.out.printf(Locale.ROOT,
                "[charco] bloques del suelo con luz = %d (circulo teorico %.0f, rombo de vanilla %.0f,"
                        + " factor %.2fx)%n", dentro, circulo, rombo, circulo / rombo);
        assertTrue(dentro > 0.85 * circulo && dentro < 1.05 * circulo,
                "el area tiene que ser la del circulo publicado (" + dentro + " contra " + circulo + ")");
    }

    /**
     * **LA LEY DEL KERNEL ES ESTA MISMA LEY.** El horneado (`field_bake.csh`) y su espejo de CPU
     * (`OrganelliumField.referenceChecksum`) trabajan en enteros; si su cuenta y esta divergen, la forma
     * que mide este test no es la que se ve en el juego. Se comparan los DOS: la curva y la distancia.
     */
    @Test
    void elHorneadoUsaLaMismaLey() {
        int peor = 0;
        for (int dx = -13; dx <= 13; dx++) {
            for (int dy = -13; dy <= 13; dy++) {
                for (int dz = -13; dz <= 13; dz++) {
                    int reach = NIVEL;
                    int d2 = dx * dx + dy * dy + dz * dz;
                    int dist = (int) Math.sqrt(d2);                 // lo que hace el kernel
                    if (dist >= reach) {
                        continue;
                    }
                    int w = reach - dist;
                    long i255 = (long) w * 255L / (60L - 3L * w);    // la curva del kernel
                    int ley = (int) Math.round(255.0 * muestra(dx, dy, dz));
                    peor = Math.max(peor, Math.abs((int) i255 - ley));
                }
            }
        }
        System.out.println("[charco] diferencia maxima entre el kernel y la ley: " + peor + "/255");
        assertTrue(peor <= 1,
                "el horneado y esta ley tienen que decir lo mismo (diferencia " + peor + "/255): si no,"
                        + " la forma que se mide aqui no es la que se ve en el juego");
    }

    /**
     * **LA LUZ DINAMICA (EL SPLAT) USA LA MISMA FORMA Y LA MISMA CURVA.**
     *
     * <p>[DELTA] (2026-11-17, noche 11) El reporte del General -"cuando hay varias luces en un lugar
     * salen muchos parches"- tenia una causa de diseno: la antorcha COLOCADA iba por `field_bake.csh`
     * (euclidiana + `notGamma`) y la misma antorcha en la MANO por `field_splat.csh` (Chebyshev +
     * rampa LINEAL). Dos formas y dos curvas en el mismo campo: donde las dos se cruzaban, el borde
     * caia en sitios distintos y el brillo no coincidia. Con varias luces, el cruce se multiplica.</p>
     *
     * <p>La cuenta del splat va en 1/16 de bloque, asi que NO es identica bloque a bloque: es la
     * version CONTINUA (mide desde la posicion real de la fuente y desde el centro de la muestra).
     * Aqui se comprueban las dos cosas: (a) donde `d2` es un cuadrado perfecto -o sea, la fuente en un
     * bloque entero- las dos cuentas dan EXACTAMENTE el mismo byte, y (b) el corte es una ESFERA
     * (la diagonal a 14,14 esta fuera; con Chebyshev entraba). (⌒‿⌒)</p>
     */
    @Test
    void elSplatUsaLaMismaFormaYLaMismaCurva() {
        int reach = NIVEL;
        int reach16 = reach * 16;

        // (a) Mismos bytes donde la distancia es entera: la columna, un eje y dos ternas pitagoricas.
        int peor = 0;
        int[][] puntos = {{0, 0, 0}, {5, 0, 0}, {0, 7, 0}, {3, 4, 0}, {2, 3, 6}, {0, 0, 13}};
        for (int[] p : puntos) {
            int d2 = p[0] * p[0] + p[1] * p[1] + p[2] * p[2];
            int dist = (int) Math.floor(Math.sqrt(d2));
            if (dist >= reach) {
                continue;
            }
            int w = reach - dist;
            int horneado = w * 255 / (60 - 3 * w);                       // field_bake.csh
            int splat = splat255(p[0] * 16, p[1] * 16, p[2] * 16, reach16);  // field_splat.csh
            peor = Math.max(peor, Math.abs(horneado - splat));
        }
        System.out.println("[charco] splat contra horneado en bloques enteros: " + peor + "/255");
        assertEquals(0, peor, "en un bloque entero las dos cuentas tienen que dar el MISMO byte");

        // (b) El corte es la esfera: (10,10) esta a 14,14 => FUERA de una antorcha de nivel 14.
        // Con Chebyshev (10 bloques) entraba, y de ahi el charco CUADRADO.
        assertEquals(0, splat255(10 * 16, 10 * 16, 0, reach16), "la diagonal a 14,14 tiene que estar FUERA");
        assertTrue(splat255(9 * 16, 9 * 16, 0, reach16) > 0, "y a 12,7 tiene que estar DENTRO (esfera)");
        System.out.printf(Locale.ROOT, "[charco] diagonal 14,14 = %d ; 12,7 = %d (Chebyshev habria dado luz en las dos)%n",
                splat255(10 * 16, 10 * 16, 0, reach16), splat255(9 * 16, 9 * 16, 0, reach16));

        // (c) Y la puerta de TEXTO: el kernel no puede volver a Chebyshev ni a la rampa lineal.
        try {
            String csh = Files.readString(Path.of(
                    "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh"));
            assertFalse(csh.contains("dist16 = max(abs"),
                    "el splat volvio a Chebyshev: la luz dinamica seria un CUBO y la colocada un circulo");
            assertTrue(csh.contains("int(sqrt(float(d2)))"),
                    "el splat tiene que usar la raiz, como el horneado");
            assertTrue(csh.contains("960u - 3u * w16"),
                    "el splat tiene que usar la curva de vanilla (notGamma), no la rampa lineal");
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer el kernel del splat: " + e.getMessage(), e);
        }
    }

    /** La cuenta del splat, en 1/16 de bloque, tal cual (`field_splat.csh`). (o_-) */
    private static int splat255(int dx16, int dy16, int dz16, int reach16) {
        int d2 = dx16 * dx16 + dy16 * dy16 + dz16 * dz16;
        if (d2 >= reach16 * reach16) {
            return 0;
        }
        int dist16 = (int) Math.floor(Math.sqrt(d2));
        int w16 = reach16 - dist16;
        int den16 = 960 - 3 * w16;
        return w16 * 255 / den16;
    }
}
