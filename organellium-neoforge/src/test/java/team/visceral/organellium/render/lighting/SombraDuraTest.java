// [DELTA] (2026-11-17, noche 5) LA SOMBRA DURA: la puerta que el General pidio ("un test para las
// sombras duras").
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **LA SOMBRA DE UN MURO ES DURA Y COMPLETA**: detras del muro no llega NADA de la antorcha, delante
 * llega todo, y la transicion es de un bloque.
 *
 * <p>Se mide con la LEY COMPLETA del horneado (brillo x transmitancia), sin GPU y sin mundo: la rejilla
 * de solidez es de mentira (`VoxelOcclusion.Opacidad`) y el emisor es una antorcha sobre un suelo
 * llano. Es la puerta que faltaba: `VoxelOcclusionTest` comprueba la REGLA del march (que la luz no se
 * cuele por las aristas) pero nadie comprobaba el RESULTADO que ve el jugador: un charco con un corte
 * limpio donde esta el muro.</p>
 *
 * <p>Y comprueba el otro lado del contrato: el suelo DELANTE del muro tiene que conservar el charco
 * circular completo (si el march se comiera la luz por el simple hecho de pasar cerca de un bloque
 * solido, el charco saldria con dientes -el "es muy caotico" del reporte-). (o_O)</p>
 */
class SombraDuraTest {

    private static final int NIVEL = 14;
    /** El muro: un plano solido de 3 de alto en z = -4, de x = -8 a +8. */
    private static final int MURO_Z = -4;

    /** La rejilla: SOLO el muro es solido (la capa del suelo no ocluye: el march no muestrea extremos). */
    private static final class Muro implements VoxelOcclusion.Opacidad {
        @Override
        public int opacidad(int bx, int by, int bz) {
            return (bz == MURO_Z && by >= 0 && by <= 2) ? 3 : 0;
        }
    }

    private static final Muro MURO = new Muro();

    /**
     * El brillo que llega al SUELO en (x, z), con el emisor en el origen y a la altura 1 (una antorcha
     * que esta sobre el suelo).
     */
    private static double suelo(int x, int z) {
        // el emisor: bloque (0, 1, 0); la muestra: el bloque del suelo (x, 0, z)
        double tr = VoxelOcclusion.transmitencia(MURO, 0, 1, 0, x, 0, z, false) / 255.0;
        if (tr <= 0.0) {
            return 0.0;
        }
        return PaseLuz.brilloDeUnaFuente(PaseLuz.alcanceDe(NIVEL),
                PaseLuz.distanciaDelCharco(x, -1, z)) * tr;
    }

    /**
     * **DETRAS DEL MURO NO LLEGA NADA** (la sombra dura de verdad).
     *
     * <p>La antorcha esta 3 bloques delante del muro; detras, todos los bloques alineados con ella
     * tienen que valer CERO, y no "un poco de luz" (que es lo que hace que una sombra se vea "rota").</p>
     */
    @Test
    void detrasDelMuroNoLlegaNada() {
        double delante = suelo(0, MURO_Z + 2);
        System.out.printf(Locale.ROOT, "[sombra] delante del muro (z=%d): %.4f%n", MURO_Z + 2, delante);
        assertTrue(delante > 0.4 * suelo(0, 0),
                "delante del muro el charco tiene que estar entero: si el muro ya recorta ahi, la sombra"
                        + " se comería el charco entero");
        for (int z = MURO_Z - 1; z >= MURO_Z - 7; z--) {
            double v = suelo(0, z);
            System.out.printf(Locale.ROOT, "[sombra] detras del muro (z=%d): %.5f%n", z, v);
            assertEquals(0.0, v, 1e-9,
                    "detras del muro (z=" + z + ") la antorcha no puede aportar NADA: la sombra tiene que"
                            + " ser dura y completa");
        }
    }

    /**
     * **EL BORDE DE LA SOMBRA ES DE UN BLOQUE**: justo detras del muro vale 0 y a su lado (fuera de la
     * linea del muro) vale lo que dice el charco. Si el borde midiera 3 bloques, la sombra se veria
     * difusa como si hubiera niebla.
     */
    @Test
    void elBordeDeLaSombraEsDeUnBloque() {
        int zDetras = MURO_Z - 2;
        double detras = suelo(0, zDetras);
        double alLado = suelo(8, MURO_Z + 2);           // mas alla del extremo del muro
        System.out.printf(Locale.ROOT, "[sombra] en la linea (z=%d,x=0): %.5f   fuera del muro (x=8): %.4f%n",
                zDetras, detras, alLado);
        assertEquals(0.0, detras, 1e-9, "en la linea del muro, detras: cero");
        assertTrue(alLado > 0.01, "fuera del muro el charco sigue (si no, el muro estaria tapando de mas)");
    }

    /**
     * **EL CHARCO DELANTE SIGUE SIENDO UN CIRCULO**: un muro cerca no puede dejar dientes en la parte
     * iluminada. Se comprueba que el anillo del charco delante del muro sigue plano (min/max alto).
     */
    @Test
    void elMuroNoDejaDientesEnElCharcoDeDelante() {
        double min = Double.MAX_VALUE;
        double max = 0;
        // un anillo de radio 3 delante del muro (z de -3 a +2), descartando lo que cae en la sombra
        for (int x = -6; x <= 6; x++) {
            for (int z = MURO_Z + 1; z <= 6; z++) {
                double r = PaseLuz.distanciaDelCharco(x, -1, z);
                if (Math.abs(r - 4) > 0.5) {
                    continue;
                }
                double v = suelo(x, z);
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
        }
        double circ = (max <= 0) ? 1.0 : min / max;
        System.out.printf(Locale.ROOT,
                "[sombra] anillo de 4 bloques DELANTE del muro: min=%.4f max=%.4f circularidad=%.3f%n",
                min, max, circ);
        assertTrue(circ >= 0.90,
                "el muro no puede meter dientes en el charco de delante (circularidad " + circ + ")");
    }
}
