// [DELTA] S5-D2 (2026-11-23): LA PUERTA DEL DIFERIDO TRASERO. (⌒‿⌒)
//
// "Si no ve las luces para nada, que no se calculen": un cambio de luz DETRAS de la camara no
// aporta a ningun pixel. `detras` es una funcion PURA (sin GPU) y aqui se fija su contrato: nunca
// difiere algo que pueda verse, y lo pegado a la camara no se difiere (la direccion no esta definida).
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DiferirAtrasTest {

    private static final float COS = -0.5f;   // 120 grados de apertura total

    /** Mirando a +Z, un punto a -Z esta detras: se difiere. (o_-) */
    @Test
    void loQueQuedaDetrasSeDifiere() {
        assertTrue(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 0, 0, -10, COS));
        assertTrue(OrganelliumField.detras(0, 0, 0, 0, 0, 1, -10, 0, -10, COS));
    }

    /** Lo que esta delante NUNCA se difiere: seria un parche negro al girar. (x_x) */
    @Test
    void loQueQuedaDelanteNoSeDifiere() {
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 0, 0, 10, COS));
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 10, 0, 10, COS));
    }

    /** El lateral tampoco: el cono es de 120 grados, no un hemisferio perfecto. (o_-) */
    @Test
    void elLateralNoSeDifiere() {
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 10, 0, 0, COS));
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 0, 10, 0, COS));
    }

    /** Pegado a la camara no se difiere: sin direccion, diferir seria adivinar. (o_-) */
    @Test
    void pegadoALaCamaraNoSeDifiere() {
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 0, 0, -0.5, COS));
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1, 0, 0, 0, COS));
    }

    /** El BORDE es conservador: a 120 grados justos NO se difiere; a 121 si. (⌒‿⌒) */
    @Test
    void elBordeEsConservador() {
        double a120 = Math.toRadians(120.0);
        double a121 = Math.toRadians(121.0);
        // angulo medido desde la mirada (+Z): x = sin, z = cos
        assertFalse(OrganelliumField.detras(0, 0, 0, 0, 0, 1,
                Math.sin(a120) * 10, 0, Math.cos(a120) * 10, COS));
        assertTrue(OrganelliumField.detras(0, 0, 0, 0, 0, 1,
                Math.sin(a121) * 10, 0, Math.cos(a121) * 10, COS));
    }
}
