// [DELTA] (2026-11-17, noche 5) LA FORMA DEL CHARCO, EN NUMEROS.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
