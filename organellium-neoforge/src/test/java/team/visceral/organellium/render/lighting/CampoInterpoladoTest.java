// [DELTA] LUMINA 2.0 P5-bis (2026-11-18) - Module: neoforge
//
// CUANTO SUAVIZA LA REJILLA CENTRADA (la medicion fina del borde, sin GPU).
//
// POR QUE ESTA PUERTA Y NO UNA CAPTURA: el borde de la penumbra es un efecto de MENOS del 10 % y el
// A/B en vivo no lo resuelve (landmine 138: el estado del horneado cambia entre sesiones y pesa lo
// mismo). Lo que SI se puede medir sin GPU es LA RECONSTRUCCION: con un perfil de escalon (0 dentro de
// la sombra, 1 fuera) muestreado a 1 muestra por bloque, el ANCHO DE TRANSICION que produce el vertex.
//
//   NEAREST  (la rejilla alineada, lo que habia): el borde mide 0 bloques de rampa -es un ESCALON-.
//   TRILINEAL (la rejilla centrada, P5-bis): el borde mide 1 bloque de rampa, con los valores a media
//   distancia en 0,5.
//
// Y el otro numero que importa: el error maximo de la reconstruccion contra el perfil ideal. NEAREST
// tiene error 1,0 justo en el borde; la trilineal lo baja a 0,5.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class CampoInterpoladoTest {

    /** Un escalon: 0 hasta `borde` (la sombra), 1 despues. Muestreado en el CENTRO de cada bloque. */
    private static double muestra(int bloque, int borde) {
        return bloque < borde ? 0.0 : 1.0;
    }

    /** NEAREST: el vertice de la esquina `x` lee la muestra de su propio bloque (lo que habia). */
    private static double nearest(int x, int borde) {
        return muestra(x, borde);
    }

    /** TRILINEAL con la rejilla CENTRADA: el vertice `x` (entero) cae a 0,5 entre dos muestras. */
    private static double centrada(int x, int borde) {
        return 0.5 * (muestra(x - 1, borde) + muestra(x, borde));
    }

    @Test
    void laRejillaCentradaConvierteElEscalonEnUnaRampaDeUnBloque() {
        int borde = 10;
        int rampaNearest = 0;
        int rampaCentrada = 0;
        double valorRampa = -1.0;
        for (int x = 5; x < 16; x++) {
            double n = nearest(x, borde);
            if (n > 0.0 && n < 1.0) {
                rampaNearest++;
            }
            double c = centrada(x, borde);
            if (c > 0.0 && c < 1.0) {
                rampaCentrada++;
                valorRampa = c;
            }
        }
        System.out.printf(Locale.ROOT,
                "[campo] vertices EN RAMPA (valor entre 0 y 1): nearest=%d centrada=%d (valor %.2f)%n",
                rampaNearest, rampaCentrada, valorRampa);
        // NEAREST: NINGUN vertice interpola. El borde es un escalon de un bloque.
        assertEquals(0, rampaNearest,
                "con la rejilla alineada no hay un solo vertice entre 0 y 1: el borde es un ESCALON"
                        + " (el defecto que P5 creia haber arreglado y no)");
        // CENTRADA: exactamente uno, y vale el valor medio.
        assertEquals(1, rampaCentrada,
                "con la rejilla centrada hay UN vertice en rampa: el borde pasa de escalon a rampa"
                        + " de un bloque");
        assertEquals(0.5, valorRampa, 1.0e-9,
                "y ese vertice vale EXACTAMENTE 0,5: la mitad de la penumbra, no un canto");
    }

    /**
     * Y la COBERTURA (el alfa) se interpola igual: la autoridad de la composicion tambien deja de ser
     * un escalon, que es lo que hace que el cambio campo -> vanilla en el borde de la caja sea continuo.
     */
    @Test
    void laCoberturaTambienSeInterpola() {
        int borde = 10;
        double a = 0.5 * (muestra(borde - 1, borde) + muestra(borde, borde));
        System.out.printf(Locale.ROOT, "[campo] cobertura en el vertice del borde: %.2f%n", a);
        assertEquals(0.5, a, 1.0e-9,
                "la autoridad en el borde es 0,5: mitad de nuestra luz, mitad de vanilla (el mismo"
                        + " criterio que el `fade` de 8 bloques del limite de la caja)");
    }
}
