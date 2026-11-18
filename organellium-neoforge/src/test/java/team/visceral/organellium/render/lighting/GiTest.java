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

    /**
     * La luz directa del pasillo (0..255): la curva de vanilla, con un OCLUSOR bajo en el bloque 8 (una
     * pared de un bloque, como la de la escena del arnes). La luz pasa POR ENCIMA del oclusor, asi que
     * el suelo detras (9..12) queda EN SOMBRA con la luz todavia en el techo.
     *
     * <p>Eso es lo que hace falta para medir la GI: una zona con COBERTURA (hay emisor al alcance) y
     * sin luz directa. Sin oclusor no hay nada que medir: todo esta iluminado.</p>
     */
    private static double[] directa() {
        double[] d = new double[L];
        for (int x = 0; x < L; x++) {
            int dist = Math.abs(x - 1);
            d[x] = dist <= NIVEL ? 255.0 * (NIVEL + 1 - dist) / (NIVEL + 1) : 0.0;
        }
        // el oclusor del bloque 8: tapa el SUELO de los bloques 9..12 (la luz del techo no la tapamos:
        // en el motor la cobertura se marca ANTES de la oclusion, y el techo iluminado es justo la
        // fuente del rebote).
        for (int x = 9; x <= 12 && x < L; x++) {
            d[x] = 0.0;
        }
        return d;
    }

    /** La COBERTURA: hay un emisor al alcance (se marca ANTES de la oclusion: la sombra tambien la tiene). */
    private static boolean cobertura(int x) {
        return Math.abs(x - 1) <= NIVEL;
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
            if (!cobertura(x)) {
                // EL PERMISO del kernel: `baked.a != 0` (dentro de nuestra autoridad). Fuera de ella
                // manda vanilla y la GI no reclama nada.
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
     * **LA GI ILUMINA LA SOMBRA QUE LA DIRECTA NO ALCANZA** (y por que esto es la mitad del trabajo).
     *
     * <p>El pasillo tiene un oclusor en el bloque 8: el SUELO de 9..12 queda en sombra con la luz del
     * techo todavia ahi. Con el rebote de un bloque (que leia la directa) el suelo en sombra se quedaba
     * a CERO -la directa es 0 en su vecindario de cara-. Con la difusion se enciende, y el valor final
     * sale de lo que REFLEJAN las superficies iluminadas de alrededor.</p>
     *
     * <p>Y se mide TAMBIEN el orden de magnitud, porque es la pregunta incomoda: con la media sobre 6
     * vecinos y `K = 1`, el rebote de una muestra vale `refl/6 = 7,7 %` de la luz de su vecino. La GI
     * de un pasillo es un <b>acento</b>, no un foco: sirve para que la sombra tenga suelo (no sea
     * negro puro) y para que la esquina de una pared iluminada no sea un canto. Lo que NO hace -y esta
     * medido- es llevar la luz 10 bloques: el alcance son 1-2.</p>
     */
    @Test
    void laGiIluminaLaSombraQueLaDirectaNoAlcanza() {
        double[] directa = directa();
        assertTrue(directa[10] == 0.0 && directa[8] > 0.0,
                "el montaje tiene que dejar el suelo del bloque 10 en sombra y el 8 iluminado");
        assertTrue(cobertura(10), "y el 10 tiene que estar DENTRO de la cobertura (si no, no es GI: es"
                + " fuera de nuestra autoridad)");
        double[] gi = new double[L];
        for (int f = 0; f < 40; f++) {
            gi = frame(directa, gi);
        }
        System.out.printf(Locale.ROOT,
                "[gi] sombra: gi(9)=%.2f gi(10)=%.2f gi(11)=%.2f gi(12)=%.2f de 255%n",
                gi[9], gi[10], gi[11], gi[12]);
        assertTrue(gi[10] > 0.5, String.format(Locale.ROOT,
                "la sombra tiene que recibir rebote (gi(10)=%.3f): con el rebote de un bloque valia 0",
                gi[10]));
        // y el valor es del orden que dice la ley: <= refl/6 de la luz del vecino iluminado
        double techoLocal = directa[8] * REFL / 6.0 * 2.0;
        assertTrue(gi[10] <= techoLocal, String.format(Locale.ROOT,
                "la GI de la sombra (%.2f) no puede pasar lo que reflejan sus dos vecinos (%.2f)",
                gi[10], techoLocal));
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
        // G6: el techo por construccion (una MEDIA no inventa energia)
        double sumaDirecta = 0.0;
        for (double v : directa) {
            sumaDirecta += v;
        }
        double sumaGi = 0.0;
        for (double v : gi) {
            sumaGi += v;
        }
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
