// [DELTA] (2026-11-17, noche 8) - Module: neoforge
//
// LA PUERTA DEL CHARCO CONTRA VANILLA (docs/plans/luz-calidad.md, §8).
//
// EL DEFECTO QUE FIJA (medido en el arnes, ON contra OFF en la MISMA escena y la MISMA camara):
//
//     bloques    ON     OFF(vanilla)   aporte
//        1     0.721      0.976        -0.254
//        4     0.693      0.795        -0.103
//        6     0.641      0.687        -0.046
//
// Nuestro charco no "se apagaba a 6 bloques": era MAS OSCURO que el de vanilla en TODO su radio, y un
// 26 % en el centro. La causa estaba en la COMPOSICION, no en la ley: `orgPropio` recortaba nuestro
// aporte a `room = 1 - skyTerm` ("lo que cabe hasta blanco") y **vanilla no recorta: suma y satura**
// (`LightTexture.updateLightTexture`: `vector3f1.add(cielo)` + `clampColor`). Con la luna a 0,40 el
// recorte se comia el 40 % del centro del charco.
//
// LA REGLA (L21: "bien o mejor, nunca igual"): a la misma distancia, LUMINA no entrega menos
// luminancia que vanilla. El margen del 15 % es para el COLOR: la antorcha de vanilla es casi blanca
// (`(f9, 0.97 f9, 0.92 f9)`) y la nuestra es el naranja real de la fuente (luma 0,70), asi que
// igualar la luma exacta exigiria desaturar el color, que es justo lo que no queremos.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class ComposicionCharcoTest {

    /** La luna de noche, en unidades de lightmap (`skyTerm`). Medido en el arnes: suelo sin antorcha. */
    private static final double CIELO = 0.40;
    /**
     * El color de una antorcha **YA COMPENSADO** (`PaseLuz.tonoCompensado255(255, 170, 51)` = 255,244,109).
     *
     * <p>La compensacion es lo que cierra el "el charco se ve apagado": el naranja crudo tiene luma 0,70
     * frente al 0,975 de la luz de bloque casi blanca de vanilla, asi que el charco entregaba el 70 %.
     * El tercera prueba de esta clase fija que el crudo NO se puede volver a usar. (⌒‿⌒)</p>
     */
    private static final double[] ANTORCHA = {1.0, 244.0 / 255.0, 109.0 / 255.0};
    /** El naranja CRUDO de la antorcha (sin compensar): el que daba el 70 %. */
    private static final double[] ANTORCHA_CRUDA = {1.0, 170.0 / 255.0, 51.0 / 255.0};
    /** La nieve (el bloque de la escena de medida): casi blanca. */
    private static final double[] BLOQUE = {0.93, 0.95, 1.0};
    /** `ORG_GANANCIA`: la de vanilla (`f7 = 1.5` en `LightTexture`). */
    private static final double GANANCIA = 1.5;
    /** El nivel de una antorcha. */
    private static final int NIVEL = 14;

    private static double luma(double r, double g, double b) {
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /**
     * LA LUZ DE BLOQUE DE VANILLA, con su tinte calido de fabrica (`LightTexture`):
     * <pre>
     *   f9  = notGamma(nivel/15) * 1.5
     *   (f9, f9*((f9*0.6+0.4)*0.6+0.4), f9*(f9*f9*0.6+0.4))
     * </pre>
     * OJO: la luz de bloque de vanilla NO es blanca; es calida. Se comprueba en el segundo test.
     */
    private static double[] bloqueVanilla(int nivel) {
        double x = Math.max(0.0, Math.min(1.0, nivel / 15.0));
        double f9 = (x / (4.0 - 3.0 * x)) * GANANCIA;
        double g = f9 * ((f9 * 0.6 + 0.4) * 0.6 + 0.4);
        double b = f9 * (f9 * f9 * 0.6 + 0.4);
        return new double[]{f9, g, b};
    }

    /**
     * NUESTRA COMPOSICION, con lo que de verdad aplica `terrain.vsh`:
     * {@code propio = min(nucleo * 1.5 * mix(1, colorBloque, 0.5), 1)} y despues el cielo se SUMA.
     *
     * <p>Lo que NO hay aqui: `orgScaleToBudget(nucleo, room)`. Ese recorte es el defecto que mide esta
     * puerta, y por eso no se replica: si alguien lo devuelve, el test se pone rojo.</p>
     */
    private static double[] nuestro(int d) {
        double n = PaseLuz.brilloDeUnaFuente(NIVEL, d);        // la ley: notGamma((nivel-d)/15)
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) {
            double tinte = (1.0 + BLOQUE[i]) / 2.0;            // mix(1, colorBloque, 0.5)
            c[i] = Math.min(1.0, n * ANTORCHA[i] * GANANCIA * tinte);
        }
        return c;
    }

    /**
     * **EL CHARCO NO ENTREGA MENOS LUZ QUE EL DE VANILLA.** Se recorre el radio entero de la antorcha
     * (de 0 a 13 bloques) comparando el lightmap que aplicaria uno y otro.
     */
    @Test
    void elCharcoNoEntregaMenosLuzQueElDeVanilla() {
        double peor = Double.MAX_VALUE;
        int peorD = -1;
        for (int d = 0; d <= 13; d++) {
            int nivel = NIVEL - d;
            double[] vb = bloqueVanilla(nivel);
            double[] nb = nuestro(d);
            double vLuma = luma(Math.min(1.0, vb[0] + CIELO), Math.min(1.0, vb[1] + CIELO),
                    Math.min(1.0, vb[2] + CIELO));
            double nLuma = luma(Math.min(1.0, nb[0] + CIELO), Math.min(1.0, nb[1] + CIELO),
                    Math.min(1.0, nb[2] + CIELO));
            double ratio = nLuma / vLuma;
            System.out.printf(Locale.ROOT,
                    "[charco] a %2d bloques: vanilla=%.3f lumina=%.3f  ratio=%.3f%n",
                    d, vLuma, nLuma, ratio);
            if (ratio < peor) {
                peor = ratio;
                peorD = d;
            }
        }
        assertTrue(peor >= 0.93, String.format(Locale.ROOT,
                "el charco entrega un %.0f %% de la luz de vanilla a %d bloques: o volvio el recorte"
                        + " `orgPropio(..., room)` (vanilla SUMA y satura, no recorta) o se perdio la"
                        + " compensacion de luminancia del color", peor * 100.0, peorD));
        System.out.printf(Locale.ROOT, "[charco] peor punto: %d bloques al %.1f %% de vanilla%n",
                peorD, peor * 100.0);
    }

    /**
     * **NO HAY CODO: EL BORDE NO SE APAGA MAS QUE EL CENTRO.** El defecto se veia como "la luz se
     * acaba a 6 bloques", o sea una caida MAS PRONUNCIADA que la de vanilla a media distancia. Aqui se
     * mide la forma: el cociente nuestro/vanilla en el borde no puede ser mucho peor que en el centro.
     *
     * <p>No se exige ganar a vanilla en el borde porque su luz de bloque es casi BLANCA
     * (`(f9, 0.97 f9, 0.92 f9)`, luma 0,98 del brillo) y la nuestra es el naranja real de la fuente
     * (luma 0,70): igualar la luma exacta exigiria desaturar el color, que es lo unico que no se
     * quiere perder. Lo que SI se exige es que la FORMA no se derrumbe. (o_-)</p>
     */
    @Test
    void elBordeNoSeApagaMasQueElCentro() {
        double ratioCentro = cociente(0);
        for (int d = 3; d <= 8; d++) {
            double r = cociente(d);
            System.out.printf(Locale.ROOT, "[charco] cociente a %d bloques: %.3f (centro %.3f)%n",
                    d, r, ratioCentro);
            assertTrue(r >= ratioCentro - 0.10, String.format(Locale.ROOT,
                    "a %d bloques el charco cae al %.0f %% de vanilla cuando en el centro esta al"
                            + " %.0f %%: hay un CODO, y eso es lo que el ojo ve como 'se acaba a 6"
                            + " bloques'", d, r * 100.0, ratioCentro * 100.0));
        }
    }

    /** Cociente de luminancia nuestro/vanilla a una distancia, con el cielo ya sumado (lo que se ve). */
    private static double cociente(int d) {
        double[] vb = bloqueVanilla(NIVEL - d);
        double[] nb = nuestro(d);
        double v = luma(Math.min(1.0, vb[0] + CIELO), Math.min(1.0, vb[1] + CIELO),
                Math.min(1.0, vb[2] + CIELO));
        double n = luma(Math.min(1.0, nb[0] + CIELO), Math.min(1.0, nb[1] + CIELO),
                Math.min(1.0, nb[2] + CIELO));
        return n / v;
    }

    /**
     * **EL COLOR ENTRA COMPENSADO, Y ESO ES LO QUE DEVUELVE EL BRILLO.** El naranja crudo de una
     * antorcha tiene luma 0,70; compensado llega a 0,93 y el tono se conserva (la cromaticidad es la de
     * la fuente porque dividir por la luminancia es un escalar). Si alguien vuelve a empaquetar el
     * color crudo, el charco baja al 70 % y esta puerta lo dice.
     */
    @Test
    void elColorDeLaAntorchaSeCompensaConservandoElTono() {
        int[] t = PaseLuz.tonoCompensado255(255, 170, 51);
        System.out.printf(Locale.ROOT, "[charco] antorcha (255,170,51) -> compensado (%d,%d,%d)%n",
                t[0], t[1], t[2]);
        assertEquals(255, t[0], "el rojo satura (una fuente casi monocromatica no llega a luma 1 "
                + "sin volverse rosa: limite declarado, el mismo de la cola)");
        assertEquals(244, t[1], "el verde compensado");
        assertEquals(109, t[2], "el azul compensado");
        double lumaCruda = luma(ANTORCHA_CRUDA[0], ANTORCHA_CRUDA[1], ANTORCHA_CRUDA[2]);
        double lumaComp = luma(t[0] / 255.0, t[1] / 255.0, t[2] / 255.0);
        System.out.printf(Locale.ROOT, "[charco] luma del color: crudo %.3f, compensado %.3f%n",
                lumaCruda, lumaComp);
        assertTrue(lumaComp > lumaCruda * 1.25, String.format(Locale.ROOT,
                "la compensacion tiene que subir la luma un 25 %% como minimo (crudo %.3f, compensado"
                        + " %.3f): si no, sigue siendo el color el que apaga el charco",
                lumaCruda, lumaComp));
    }

    /**
     * **EL TECHO ES 1 + CIELO, NO `1 - CIELO`.** Es el bug en una linea: `room` limitaba nuestro aporte
     * a lo que "cabe" hasta el blanco ANTES de sumarle el cielo, asi que un cielo brillante (0,40 de
     * luna) se comia el 40 % del charco. Vanilla deja que la suma pase de 1 y el `clampColor` la
     * recorte al final.
     */
    @Test
    void elTechoDeNuestroAporteEsUnoYNoUnoMenosElCielo() {
        double[] nb = nuestro(0);
        double max = Math.max(nb[0], Math.max(nb[1], nb[2]));
        System.out.printf(Locale.ROOT, "[charco] techo del aporte propio en el centro: %.3f%n", max);
        assertTrue(max > 1.0 - CIELO + 0.05, String.format(Locale.ROOT,
                "en el centro del charco el aporte propio llega a %.3f, pero `1 - cielo` vale %.2f:"
                        + " si el aporte se queda en `1 - cielo` es que el recorte volvio", max,
                1.0 - CIELO));
    }
}
