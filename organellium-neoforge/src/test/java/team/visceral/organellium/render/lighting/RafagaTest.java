// [DELTA] S5-C1 (2026-11-23): LA PUERTA DE LA RAFAGA. (⌒‿⌒)
//
// El defecto: `pending() > 32 => 128 dispatches` metia la MISMA rafaga para un movimiento de caja
// (donde evita el parche negro, P7-fix) que para una colada de lava o un incendio (donde es el
// tiron). La politica ahora es una funcion PURA y se prueba aqui, sin GPU.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RafagaTest {

    private static final int POR_FRAME = 8;
    private static final int MAX_RAFAGA = 128;
    private static final int MAX_ESTABLE = 16;

    /** Una colada de lava (sin capa que entro) NO pide la rafaga: se drena a 16. (o_-) */
    @Test
    void unaColaDeMundoSeDrenaAlTechoEstable() {
        assertEquals(16, OrganelliumField.presupuestoDeFrame(500, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
        assertEquals(16, OrganelliumField.presupuestoDeFrame(500, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
    }

    /** La capa que ENTRO si la pide, y dura mientras queden bakes de la capa. (⌒‿⌒) */
    @Test
    void laCapaQueEntroPideLaRafaga() {
        assertEquals(100, OrganelliumField.presupuestoDeFrame(500, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
        // Con 1 sola seccion de capa, la rafaga NO arrastra 128 de la cola de lava: 1 + el estable.
        assertEquals(16, OrganelliumField.presupuestoDeFrame(500, 1, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
        // Y una capa enorme sigue topada en el techo de la rafaga.
        assertEquals(128, OrganelliumField.presupuestoDeFrame(500, 400, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
    }

    /** Con la cola por debajo del minimo no se sube nada: no hay nada que repartir. (o_-) */
    @Test
    void unaColaPequenaNoSeToca() {
        assertEquals(5, OrganelliumField.presupuestoDeFrame(5, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
        assertEquals(8, OrganelliumField.presupuestoDeFrame(8, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
    }

    /** Nunca se piden mas secciones de las que hay, ni con rafaga. (x_x) */
    @Test
    void noSePidenMasSeccionesDeLasQueHay() {
        assertEquals(3, OrganelliumField.presupuestoDeFrame(3, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
        assertEquals(0, OrganelliumField.presupuestoDeFrame(0, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE));
    }
}
