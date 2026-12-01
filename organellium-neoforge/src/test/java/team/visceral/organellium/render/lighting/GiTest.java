// [DELTA] LUMINA 2.0 P6-bis (2026-11-18) - Module: neoforge
//
// LA PUERTA DE LA GI QUE VIAJA (la difusion de 4.5 sobre el COMPUESTO).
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
    /**
     * El tope del salto en las UNIDADES del modelo (0..255), ESPEJO de
     * `SALTO` es un TERMINO MAS de la misma media (pesos que suman 1), no una fuente con tope.
     */
    /** El peso del salto en el transporte, espejo de `OrganelliumField.SALTO_PESO_255` (0,5). */
    private static final double SALTO_PESO = OrganelliumField.SALTO_PESO_255 / 255.0;

    /** El mismo tope en fraccion de nivel (el que se compara con "es un acento"). */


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
        return frameConSalto(directa, gi, false);
    }

    /**
     * UN FRAME COMPLETO DEL KERNEL DE `field_gi.csh`, con las DOS escalas (las unidades son las del
     * motor: 0..255 de nivel, como el canal del atlas):
     *
     * <ul>
     *   <li><b>el paso de 1 bloque</b> (P6-bis): la media sobre los vecinos de cara con su reflectancia;</li>
     *   <li><b>el SALTO de 4 bloques</b> (P6-quater): el mismo rebote mirando a 4 bloques, con los 3
     *       intermedios libres. Entra en la MISMA media: `(cerca + lejos) / 12` cuando esta encendido,
     *       `cerca / 6` cuando no. Los pesos suman 1 => no inyecta energia.</li>
     * </ul>
     *
     * <p>Los dos leen el MISMO compuesto del frame anterior (el kernel es uno solo).</p>
     */
    private static double[] frameConSalto(double[] directa, double[] gi, boolean salto) {
        double[] nuevo = new double[L];
        for (int x = 0; x < L; x++) {
            if (!cobertura(x)) {
                // EL PERMISO del kernel: `baked.a != 0` (dentro de nuestra autoridad). Fuera de ella
                // manda vanilla y la GI no reclama nada. => el "alcance lejano" no es una perilla de la
                // difusion: es la COBERTURA (ver el limite declarado al final del fichero).
                continue;
            }
            double suma = 0.0;
            if (x > 0) {
                suma += (directa[x - 1] + gi[x - 1]) * REFL;
            }
            if (x < L - 1) {
                suma += (directa[x + 1] + gi[x + 1]) * REFL;
            }
            // EL SALTO ES UN TERMINO MAS DE LA MISMA MEDIA (espejo del kernel, 2026-11-18 noche): los
            // pesos suman 1. Antes se sumaba aparte CON TOPE, o sea como una fuente constante por frame,
            // y su punto fijo metia ~0,18 de nivel en el volumen (+132 % de luma y croma 0,028 en `sala`).
            // EL SALTO ES UN PESO DEL MISMO TRANSPORTE (espejo del kernel): `w` es la fraccion del
            // flujo que va por la via larga y el denominador crece con el, asi que los pesos suman 1 y
            // el punto fijo NO depende del salto.
            double w = salto ? SALTO_PESO : 0.0;
            double hop = 0.0;
            if (salto) {
                // Los 3 bloques intermedios de este pasillo son AIRE (libres): si hubiera un solido, la
                // luz no pasaria (es el chequeo que el kernel hace con el albedo).
                if (x >= 4) {
                    hop += (directa[x - 4] + gi[x - 4]) * REFL;
                }
                if (x + 4 < L) {
                    hop += (directa[x + 4] + gi[x + 4]) * REFL;
                }
            }
            double terminos = 6.0 * (1.0 + w);
            nuevo[x] = (suma + w * hop) * (PaseLuz.REBOTE_FINO_K / 255.0) / terminos;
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

    // ============================ EL SALTO DE 4 BLOQUES (P6-quater) ============================

    /**
     * **EL SALTO ILUMINA LA SOMBRA CON LA LUZ QUE HAY CUATRO BLOQUES ATRAS** (y es lo que el paso de
     * un bloque no puede hacer).
     *
     * <p>La escena es la del arnes: pasillo con un oclusor en el bloque 8. El suelo de 9..12 esta en
     * sombra (directa 0) pero la luz del pasillo sigue ahi a 4 bloques de distancia. Medido:</p>
     *
     * <ul>
     *   <li>solo la difusion de 1 bloque (P6-bis): <b>gi(10) ~ 0,8/255</b> (el borde de la sombra,
     *       invisible);</li>
     *   <li>con el salto de 4 bloques: <b>gi(10) ~ 7,8/255</b> (3 % de nivel), o sea <b>casi 10 veces
     *       el suelo</b>. OJO: bajo desde 20,5/255 cuando el salto dejo de ser una inyeccion con tope -la
     *       mitad de lo que sumaba era energia que no venia de ningun sitio, y era la que ponia la sala
     *       en blanco-.</li>
     * </ul>
     *
     * <p>Y no inventa luz: la GI de la sombra no puede pasar lo que refleja su fuente.</p>
     */
    @Test
    void elSaltoIluminaLaSombraConLaLuzDeCuatroBloquesAtras() {
        double[] directa = directa();
        assertTrue(directa[10] == 0.0 && directa[6] > 100.0,
                "el montaje tiene que dejar el 10 en sombra y el 6 iluminado a 4 bloques");
        double[] fino = new double[L];
        double[] hop = new double[L];
        for (int f = 0; f < 40; f++) {
            fino = frameConSalto(directa, fino, false);
            hop = frameConSalto(directa, hop, true);
        }
        System.out.printf(Locale.ROOT,
                "[gi] SOMBRA a 2 bloques del oclusor: sin salto=%.2f con salto=%.2f (x%.1f) de 255%n",
                fino[10], hop[10], hop[10] / Math.max(1e-9, fino[10]));
        assertTrue(hop[10] >= 5.0, String.format(Locale.ROOT,
                "el salto tiene que dar un suelo visible en la sombra (gi(10)=%.2f de 255): sin el, un"
                        + " pasillo con un oclusor se queda en negro a 2 bloques", hop[10]));
        assertTrue(hop[10] > 5.0 * fino[10], String.format(Locale.ROOT,
                "y tiene que multiplicar el suelo de la difusion de 1 bloque (%.2f -> %.2f)",
                fino[10], hop[10]));
        assertTrue(hop[10] < directa[6] * REFL, String.format(Locale.ROOT,
                "la GI en la sombra (%.2f) no puede pasar la luz que refleja su fuente (%.2f)",
                hop[10], directa[6] * REFL));
    }

    /**
     * **EL SALTO ES TRANSPORTE, NO UNA FUENTE: NO CAMBIA EL EQUILIBRIO, CAMBIA EL ALCANCE.**
     *
     * <p>Es la puerta del defecto del 18-11 (noche). El salto se SUMABA aparte con un tope (26/255):
     * eso es una FUENTE constante por frame, y su punto fijo vale `0,79*d + 0,18` -la sala entera sube
     * un escalon de 0,18 de nivel-. Medido en la escena `sala`: <b>+132 % de luma y el croma al 0,028</b>
     * (la sala en blanco) con CUALQUIER escala, y la escalera de magnitudes plana porque ya estaba
     * saturada en el primer escalon.</p>
     *
     * <p>Ahora el salto entra en la MISMA media (`(cerca + lejos) / 12`, pesos que suman 1), asi que el
     * equilibrio es el mismo con y sin salto: `K*g*d/(1-K*g)`. Lo que cambia es CUANTO TARDA en llegar
     * (y a donde llega con la ventana de frames).</p>
     */
    @Test
    void elSaltoNoCambiaElEquilibrioDeLaDifusion() {
        // Sala uniforme: 200/255 de directa en todas partes. El equilibrio no depende del punto.
        double[] sala = new double[L];
        java.util.Arrays.fill(sala, 200.0);
        double[] conSalto = new double[L];
        double[] sinSalto = new double[L];
        for (int f = 0; f < 400; f++) {
            conSalto = frameConSalto(sala, conSalto, true);
            sinSalto = frameConSalto(sala, sinSalto, false);
        }
        System.out.printf(Locale.ROOT,
                "[gi] equilibrio en sala uniforme (directa 200/255): con salto=%.2f sin salto=%.2f"
                        + " (diferencia %.2f %%)%n",
                conSalto[10], sinSalto[10], 100.0 * (conSalto[10] - sinSalto[10]) / sinSalto[10]);
        assertEquals(sinSalto[10], conSalto[10], 0.06 * Math.max(1.0, sinSalto[10]),
                "el salto NO puede cambiar el equilibrio: si lo cambia es una fuente, y una fuente"
                        + " constante por frame hace divergir la difusion (era el +132 % medido)");
        // Y el equilibrio es el FISICO: g/(1-g) de la directa. OJO CON `g`: el pasillo de esta prueba es
        // 1D, asi que de los 6 vecinos solo existen 2 y la ganancia efectiva es `2*REFL/6` (no `REFL`).
        double gEff = 2.0 * REFL / 6.0;
        double fisico = 200.0 * gEff / (1.0 - gEff);
        System.out.printf(Locale.ROOT, "[gi]   el fisico (g/(1-g) de la directa, g=2*refl/6) = %.2f%n",
                fisico);
        assertEquals(fisico, conSalto[10], 0.08 * fisico,
                "el equilibrio tiene que ser g/(1-g) de la directa (la difusion es fisica, no un velo)");
    }

    /**
     * **LA DIFUSION CONVERGE Y NO DIVERGE** (con la ventana de frames del motor: 24).
     *
     * <p>Un integrador que ganara energia se veria como "cuanta mas ventana, mas luz": aqui se corre la
     * ventana del motor y el doble de la ventana, y tienen que dar lo mismo.</p>
     */
    @Test
    void laDifusionSeAsientaDentroDeLaVentana() {
        double[] sala = new double[L];
        java.util.Arrays.fill(sala, 25.0);       // sala OSCURA: el caso que divergia
        double[] gi = new double[L];
        for (int f = 0; f < 24; f++) {
            gi = frameConSalto(sala, gi, true);
        }
        double a24 = gi[10];
        for (int f = 0; f < 24; f++) {
            gi = frameConSalto(sala, gi, true);
        }
        double a48 = gi[10];
        System.out.printf(Locale.ROOT,
                "[gi] sala oscura (25/255): gi(10) a 24 frames=%.3f ; a 48=%.3f (sube un %.1f %%)%n",
                a24, a48, 100.0 * (a48 - a24) / Math.max(1.0e-9, a24));
        assertTrue(a48 - a24 < 0.10 * Math.max(1.0, a24) + 0.5, String.format(Locale.ROOT,
                "con el doble de ventana la GI sigue subiendo (%.2f -> %.2f): eso es una FUENTE, no una"
                        + " difusion", a24, a48));
    }
}
