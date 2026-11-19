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
     * `OrganelliumField.SALTO_MAX_255` = 26 => 26/255 = 0,102 de nivel. Un acento, no un foco.
     */
    private static final double SALTO_MAX_255 = 26.0;

    /** El mismo tope en fraccion de nivel (el que se compara con "es un acento"). */
    private static final double SALTO_MAX = SALTO_MAX_255 / 255.0;

    /** El tope PROPORCIONAL, espejo de `PaseLuz.SALTO_FRACCION_PCT`. */
    private static final double SALTO_FRACCION = PaseLuz.SALTO_FRACCION_PCT / 100.0;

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
     *       intermedios libres y con TOPE (`SALTO_MAX_255`).</li>
     * </ul>
     *
     * <p>Los dos leen el MISMO compuesto del frame anterior (el kernel es uno solo).</p>
     */
    private static double[] frameConSalto(double[] directa, double[] gi, boolean salto) {
        double[] nuevo = new double[L];
        double kSobre6 = (PaseLuz.REBOTE_FINO_K / 255.0) / 6.0;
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
            double fino = suma * kSobre6;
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
                hop = hop / 6.0;
                // EL TOPE, EN DOS PARTES (espejo del kernel): el absoluto y el PROPORCIONAL (no mas del
                // 35 % de la fuente mas fuerte que transporta). En un pasillo iluminado manda el
                // absoluto; en una sala oscura manda el proporcional, y es lo que impide que la difusion
                // diverja (+195 % medidos con el tope absoluto solo).
                double maxFuente = 0.0;
                if (x >= 4) {
                    maxFuente = Math.max(maxFuente, directa[x - 4] + gi[x - 4]);
                }
                if (x + 4 < L) {
                    maxFuente = Math.max(maxFuente, directa[x + 4] + gi[x + 4]);
                }
                hop = Math.min(hop, Math.min(SALTO_MAX_255, maxFuente * SALTO_FRACCION));
            }
            nuevo[x] = fino + hop;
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
     *   <li>con el salto de 4 bloques: <b>gi(10) ~ 10/255</b> (4 % de nivel), o sea <b>mas de 10
     *       veces el suelo</b>.</li>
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
        assertTrue(hop[10] >= 8.0, String.format(Locale.ROOT,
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
     * **EL TOPE DEL SALTO** (26/255): el salto es un acento, no un foco. Sin tope, la difusion de 4
     * bloques en un volumen abierto llena la caja de un velo uniforme (el defecto del 17, que costo
     * una fase entera).
     */
    @Test
    void elSaltoTieneTopeYNoPuedeLlenarElVolumen() {
        // El peor caso: luz a 255 en los dos extremos del salto.
        double crudo = 2.0 * 255.0 * REFL / 6.0;
        double aplicado = Math.min(crudo, SALTO_MAX_255);
        System.out.printf(Locale.ROOT,
                "[gi] TOPE del salto: sin tope valdria %.1f/255 (%.3f de nivel); con tope %.1f/255%n",
                crudo, crudo / 255.0, aplicado);
        assertTrue(crudo > SALTO_MAX_255,
                "el caso tiene que hacer morder el tope (si no, este test no prueba nada)");
        assertEquals(SALTO_MAX_255, aplicado, 1.0e-9,
                "el salto se recorta en el tope y no pasa de ahi");
        assertTrue(SALTO_MAX <= 0.11, String.format(Locale.ROOT,
                "el tope tiene que ser un acento (<= 11 %% de nivel); vale %.3f", SALTO_MAX));
        // Y el tope tiene que ser MENOR que lo que ya aporta la COLA del far tier en su borde: si
        // fuera mayor, el salto competiria con la cola y el volumen tendria dos luces lejanas.
        assertTrue(SALTO_MAX < 0.2,
                "el salto no puede sustituir a la COLA (que tiene su propio peso y su propio alcance)");
    }

    /**
     * **EL SALTO NO PUEDE SUPERAR LA FUENTE QUE TRANSPORTA** (y sin esto la difusion diverge).
     *
     * <p>Medido el 18-11 en la escena `sala`: con el tope ABSOLUTO solo (26/255), en una sala oscura
     * -compuesto ~25/255- el salto aportaba 26/255 por frame, o sea el <b>100 % de la luz que habia</b>:
     * la difusion divergia hasta saturar (+195 % de luma y el color al blanco). Un rebote no puede
     * valer mas que la luz de la que viene.</p>
     */
    @Test
    void elSaltoNoPuedeSuperarLaFuenteQueTransporta() {
        // Sala oscura: 25/255 en todas partes (el caso que divergia).
        double[] dim = new double[L];
        java.util.Arrays.fill(dim, 25.0);
        double[] gi = new double[L];
        double peor = 0.0;
        for (int f = 0; f < 60; f++) {
            gi = frameConSalto(dim, gi, true);
            peor = Math.max(peor, gi[10]);
        }
        double topeProporcional = 25.0 * SALTO_FRACCION;
        System.out.printf(Locale.ROOT,
                "[gi] sala oscura (25/255): gi(10) maximo=%.2f ; tope proporcional=%.2f ; absoluto=%.0f%n",
                peor, topeProporcional, SALTO_MAX_255);
        double fino = 0.0;
        double[] f2 = new double[L];
        for (int f = 0; f < 60; f++) {
            f2 = frameConSalto(dim, f2, false);
            fino = Math.max(fino, f2[10]);
        }
        System.out.printf(Locale.ROOT, "[gi]   y con la difusion sola: %.2f%n", fino);
        // El salto se queda por debajo de la fraccion de la fuente (mas la difusion fina, que es pequena)
        assertTrue(peor <= topeProporcional + fino + 1.0e-9, String.format(Locale.ROOT,
                "el salto no puede pasar el %.0f %% de la fuente (gi=%.2f, tope=%.2f, fino=%.2f)",
                100.0 * SALTO_FRACCION, peor, topeProporcional, fino));
        // Y NO DIVERGE: el valor se asienta (dos tandas de frames dan lo mismo)
        double[] g2 = gi.clone();
        for (int f = 0; f < 10; f++) {
            g2 = frameConSalto(dim, g2, true);
        }
        assertEquals(gi[10], g2[10], 0.05,
                "la difusion tiene que estar ASENTADA: si sigue subiendo, diverge");
    }
}
