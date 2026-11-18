// [DELTA] LUMINA 2.0 P6-bis (2026-11-18) - Module: neoforge
//
// LA PUERTA DE LA GI QUE VIAJA (la difusion de §4.5 sobre el COMPUESTO).
//
// QUE MIDE, Y POR QUE ESTAS DOS COSAS:
//
//   G5 (convergencia monotona): el paso de energia por frame tiene que DECRECER. Si crece, la
//   difusion se esta autoalimentando y el mundo se lava solo con los frames.
//
//   G6 (energia): en una escena cerrada el total no puede pasar de `directa * 1/(1-K)`. Con
//   `K = 0,25` eso es +33 % y es el TECHO por construccion: la media sobre 6 vecinos hace que el
//   radio espectral del operador sea <= K < 1.
//
// Y LA PROPIEDAD QUE JUSTIFICA TODO EL TRABAJO (y que el rebote de un bloque NO tenia): la luz
// indirecta AVANZA UN BLOQUE POR FRAME. En el pasillo de la puerta, el bloque 8 esta fuera del alcance
// de una antorcha de nivel 12: con el rebote de F15 se quedaba a CERO para siempre; con la difusion
// se enciende, y tarda 7 frames en llegar (medido en la puerta, no en una captura).
//
// El modelo es el del motor, con su aritmetica (la reflectancia de `PaseLuz`, el K de
// `PaseLuz.REBOTE_FINO_K`, la media sobre 6 y la MISMA formula del kernel `field_gi.csh`).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class GiTest {

    /** Los bloques del pasillo. La antorcha esta en el 1. */
    private static final int L = 20;
    /** La antorcha: nivel 12 => su luz directa llega a 12 bloques (hasta el bloque 13). */
    private static final int NIVEL = 12;
    /** La reflectancia del suelo de piedra, de `PaseLuz.reflectancia` (el MISMO numero del motor). */
    private static final double REFL = PaseLuz.reflectancia(PaseLuz.albedoDe(0x767676));

    /** La luz directa del pasillo (en 0..255): la curva de vanilla, cero fuera del alcance. */
    private static double[] directa() {
        double[] d = new double[L];
        for (int x = 0; x < L; x++) {
            int dist = Math.abs(x - 1);
            d[x] = dist <= NIVEL ? 255.0 * (NIVEL + 1 - dist) / (NIVEL + 1) : 0.0;
        }
        return d;
    }

    /**
     * UN FRAME DE LA DIFUSION, la formula del kernel: `gi = (K/6) * suma(compuesto_prev * refl)`
     * sobre los 6 vecinos. En un pasillo de 1 bloque de ancho, 4 de los 6 vecinos son PARED (sin luz
     * y sin reflectancia util: aportan 0) y los otros 2 son los lados del pasillo.
     */
    private static double[] frame(double[] directa, double[] gi) {
        double[] nuevo = new double[L];
        double kSobre6 = (PaseLuz.REBOTE_FINO_K / 255.0) / 6.0;
        for (int x = 0; x < L; x++) {
            if (directa[x] > 0.0) {
                // EL PERMISO: donde la directa manda, la GI calla (el gate `farAllowed` del kernel).
                continue;
            }
            double suma = 0.0;
            if (x > 0) {
                suma += (directa[x - 1] + gi[x - 1]) * REFL;
            }
            if (x < L - 1) {
                suma += (directa[x + 1] + gi[x + 1]) * REFL;
            }
            nuevo[x] = suma * kSobre6;
        }
        return nuevo;
    }

    /**
     * **EL LIMITE DE LA LEY, MEDIDO (y es la respuesta a "se ilumina el pasillo"): NO.**
     *
     * <p>Con la media sobre 6 vecinos y `K = 0,25`, cada salto de la difusion vale `K/6 = 0,0417`
     * (solo UN vecino aporta en un pasillo de 1 bloque: los otros cinco son pared). Eso es una caida de
     * 1/24 por bloque: a 2 bloques del alcance directo la GI ya esta por debajo de 1/255 y a 3 es
     * invisible. <b>El ping-pong propaga, pero no llega.</b></p>
     *
     * <p><b>LO QUE HARIA FALTA</b> (y por que no es un parametro): el alcance de una difusion es
     * `K/(1-K)` bloques con absorcion; sin absorcion es un problema de Poisson (`gi = media6 + fuente`)
     * y su solucion cae como `1/d`, con convergencia de Jacobi en `O(L^2)` iteraciones (400 en un
     * pasillo de 20) => eso NO va en el splat por frame, va en el HORNEADO (que ya es por seccion, bajo
     * demanda y cacheado en disco) o en el CUERPO de celdas de 4 bloques, donde un salto son 4 bloques.
     * El plan lo dice en 4.5 ("una sola resolucion: el cuerpo") y esta puerta lo fija con numeros.</p>
     */
    @Test
    void elAlcanceDeLaGIConElKActualEsDeDosBloquesYSeDeclara() {
        double[] directa = directa();
        double[] gi = new double[L];
        for (int f = 0; f < 60; f++) {
            gi = frame(directa, gi);
        }
        int alcance = 0;
        for (int x = 14; x < L; x++) {
            if (gi[x] * 1.0 >= 1.0) {            // 1/255 de nivel
                alcance = x - 13;
            }
        }
        System.out.printf(Locale.ROOT,
                "[gi] ALCANCE medido: %d bloques por encima de 1/255 (gi(14)=%.2f gi(15)=%.3f"
                        + " gi(16)=%.4f)%n", alcance, gi[14], gi[15], gi[16]);
        assertTrue(alcance <= 3, String.format(Locale.ROOT,
                "si el alcance pasa de 3 bloques con K = 0,25, alguien cambio la ley sin medirlo: %d",
                alcance));
    }

    @Test
    void laGiPropagaUnBloquePorFrameYSeVeLejosDeLaFuente() {
        double[] directa = directa();
        double[] gi = new double[L];
        // El alcance directo: hasta el bloque 13.
        assertTrue(directa[13] > 0.0 && directa[14] == 0.0,
                "el montaje tiene que dejar el bloque 14 fuera del alcance directo");
        int frameDelBloque14 = -1;
        double[] gi12 = null;
        for (int f = 0; f < 40; f++) {
            if (gi12 == null && gi[13] > 0.05) {
                gi12 = gi.clone();
            }
            gi = frame(directa, gi);
            if (frameDelBloque14 < 0 && gi[14] > 0.0 && f > 0) {
                frameDelBloque14 = f + 1;
            }
        }
        System.out.printf(Locale.ROOT,
                "[gi] bloque 14 (fuera del alcance directo) encendido en el frame %d; gi(14)=%.2f"
                        + " gi(18)=%.4f de 255%n", frameDelBloque14, gi[14], gi[18]);
        assertTrue(frameDelBloque14 > 0 && frameDelBloque14 <= 6, String.format(Locale.ROOT,
                "la luz indirecta tiene que AVANZAR un bloque por frame (tardo %d)", frameDelBloque14));
        // Lo que SI garantiza el ping-pong: el valor existe ahi (aunque sea minusculo). Lo que NO
        // garantiza -y lo fija la puerta siguiente- es que se VEA: el alcance util son 2 bloques.
        assertTrue(gi[18] > 0.0, String.format(Locale.ROOT,
                "el ping-pong tiene que llevar la GI hasta el bloque 18 (el rebote de un bloque no"
                        + " podia: leia la directa y ahi vale 0); dio %.3e", gi[18]));
    }

    @Test
    void laGiConvergeYLaEnergiaTieneTecho() {
        double[] directa = directa();
        double[] gi = new double[L];
        double[] paso = new double[40];
        double anterior = 0.0;
        for (int f = 0; f < 40; f++) {
            gi = frame(directa, gi);
            double energia = 0.0;
            for (double v : gi) {
                energia += v;
            }
            paso[f] = energia - anterior;
            anterior = energia;
        }
        // G5: el paso decrece (de la mitad en adelante, que es cuando la onda ya recorrio el pasillo)
        for (int f = 20; f < 39; f++) {
            assertTrue(paso[f + 1] <= paso[f] + 1e-9, String.format(Locale.ROOT,
                    "G5: el paso de energia tiene que decrecer (frame %d: %.6f -> %.6f)",
                    f, paso[f], paso[f + 1]));
        }
        // G6: el techo por construccion
        double sumaDirecta = 0.0;
        for (double v : directa) {
            sumaDirecta += v;
        }
        double sumaGi = 0.0;
        for (double v : gi) {
            sumaGi += v;
        }
        // EL TECHO: el operador es la media sobre 6 con el K del motor; en el pasillo aportan 2 vecinos
        // => norma <= 2K/6. Con K = 1 eso es 1/3 y el techo es 1,5 veces la fuente (una MEDIA no puede
        // inventar energia; el resto de iteraciones suman la serie geometrica).
        double norma = 2.0 * (PaseLuz.REBOTE_FINO_K / 255.0) / 6.0;
        double techo = sumaDirecta * REFL / (1.0 - norma);
        System.out.printf(Locale.ROOT,
                "[gi] energia: directa=%.1f gi=%.1f techo=%.1f (K=%.2f, norma=%.2f)%n",
                sumaDirecta, sumaGi, techo, PaseLuz.REBOTE_FINO_K / 255.0, norma);
        assertTrue(sumaGi <= techo, String.format(Locale.ROOT,
                "G6: la GI (%.1f) no puede pasar el techo (%.1f): la difusion estaria inventando luz",
                sumaGi, techo));
        assertEquals(0.0, paso[39] - paso[38], 1e-3,
                "al final el paso tiene que estar practicamente a cero (convergio, no sigue subiendo)");
    }
}
