// [DELTA] S5-C3 (2026-11-23): LA PUERTA DE LA HISTERESIS DEL PRESUPUESTO. (⌒‿⌒)
//
// MEDIDO en la partida del General: con 3.153 emisores (lava/incendio) el bake no vaciaba la cola
// (`pendientes=866 apagados=562`) y la luz desaparecia. El presupuesto de 2 ms es correcto en
// regimen; con muchas luces tiene que subir. Aqui se fija el contrato: sube con la cola alta, vuelve
// con la baja, y NO oscila en la banda media.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PresupuestoColaTest {

    private static final double BASE = 2.0;
    private static final double MAX = 8.0;

    /** Con la cola alta, 8 frames suben el presupuesto; y sigue subiendo hasta el techo. (o_-) */
    @Test
    void laColaAltaSubeElPresupuestoHastaElTecho() {
        OrganelliumField.reiniciarHisteresis();
        double p = BASE;
        for (int i = 0; i < 8; i++) {
            p = OrganelliumField.ajustarPresupuesto(p, 500, BASE, MAX);
        }
        assertTrue(p > BASE, "8 frames con 500 pendientes tienen que subir el presupuesto");
        for (int i = 0; i < 200; i++) {
            p = OrganelliumField.ajustarPresupuesto(p, 500, BASE, MAX);
        }
        assertEquals(MAX, p, 1e-6, "y no puede pasar del techo");
    }

    /** Con la cola baja, 30 frames lo devuelven al base. (⌒‿⌒) */
    @Test
    void laColaBajaDevuelveElPresupuestoAlBase() {
        OrganelliumField.reiniciarHisteresis();
        double p = MAX;
        for (int i = 0; i < 200; i++) {
            p = OrganelliumField.ajustarPresupuesto(p, 10, BASE, MAX);
        }
        assertEquals(BASE, p, 1e-6);
    }

    /** En la banda media (ni alta ni baja) no se toca: una histeresis que oscila es peor que ninguna. */
    @Test
    void laBandaMediaNoOscila() {
        OrganelliumField.reiniciarHisteresis();
        double p = BASE;
        for (int i = 0; i < 100; i++) {
            p = OrganelliumField.ajustarPresupuesto(p, 100, BASE, MAX);
        }
        assertEquals(BASE, p, 1e-6);
    }

    /** Un pico aislado no dispara la subida: hacen falta 8 frames seguidos. (x_x) */
    @Test
    void unPicoAisladoNoDispara() {
        OrganelliumField.reiniciarHisteresis();
        double p = BASE;
        p = OrganelliumField.ajustarPresupuesto(p, 500, BASE, MAX);   // 1 frame
        p = OrganelliumField.ajustarPresupuesto(p, 100, BASE, MAX);   // vuelve a la banda
        p = OrganelliumField.ajustarPresupuesto(p, 500, BASE, MAX);   // 1 frame
        assertEquals(BASE, p, 1e-6);
    }
}
