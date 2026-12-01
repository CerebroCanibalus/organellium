// [DELTA] S5-C1 (2026-11-23): LA PUERTA DE LA RAFAGA. (⌒‿⌒)
//
// El defecto: `pending() > 32 => 128 dispatches` metia la MISMA rafaga para un movimiento de caja
// (donde evita el parche negro, P7-fix) que para una colada de lava o un incendio (donde es el
// tiron). La politica ahora es una funcion PURA y se prueba aqui, sin GPU.
//
// [DELTA] S5-C4 (2026-11-23): y la cola DESBORDADA tiene su propio techo. MEDIDO en la partida del
// General: con 2.887 emisores, `pendientes=2138 apagados=2002` y la luz desaparecia en 2.002
// secciones porque se seguian haciendo 16 dispatches por frame (0,14 ms de los 8 que C3 ya
// autorizaba). Ahora, por encima de `COLA_ALTA`, el tope es 1024 y quien corta es el RELOJ.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RafagaTest {

    private static final int POR_FRAME = 8;
    private static final int MAX_RAFAGA = 128;
    private static final int MAX_ESTABLE = 16;
    private static final int MAX_COLA = 1024;

    /** Una cola MODERADA (por debajo del desborde) se drena al techo estable de siempre. (o_-) */
    @Test
    void unaColaModeradaSeDrenaAlTechoEstable() {
        assertEquals(16, OrganelliumField.presupuestoDeFrame(100, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
        assertEquals(16, OrganelliumField.presupuestoDeFrame(256, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
    }

    /**
     * LA COLA DESBORDADA NO SE RACIONA A 16: es el defecto del 23-11 (`apagados=2002`). Por encima
     * de `COLA_ALTA` manda el reloj del frame, y el tope solo existe para no irse de madre. (x_x)
     */
    @Test
    void unaColaDesbordadaSeDrenaAlTechoDeCola() {
        assertEquals(500, OrganelliumField.presupuestoDeFrame(500, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA), "500 pendientes se piden ENTEROS: caben en el presupuesto");
        assertEquals(MAX_COLA, OrganelliumField.presupuestoDeFrame(5000, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA), "y una cola enorme se queda en el techo de la cola");
    }

    /** La capa que ENTRO si la pide, y dura mientras queden bakes de la capa. (⌒‿⌒) */
    @Test
    void laCapaQueEntroPideLaRafaga() {
        assertEquals(100, OrganelliumField.presupuestoDeFrame(500, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
        // Con 1 sola seccion de capa, la rafaga NO arrastra 128 de la cola de lava: 1 + el estable.
        assertEquals(16, OrganelliumField.presupuestoDeFrame(500, 1, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
        // Y una capa enorme sigue topada en el techo de la rafaga.
        assertEquals(128, OrganelliumField.presupuestoDeFrame(500, 400, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
    }

    /** Con la cola por debajo del minimo no se sube nada: no hay nada que repartir. (o_-) */
    @Test
    void unaColaPequenaNoSeToca() {
        assertEquals(5, OrganelliumField.presupuestoDeFrame(5, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
        assertEquals(8, OrganelliumField.presupuestoDeFrame(8, 0, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
    }

    /** Nunca se piden mas secciones de las que hay, ni con rafaga. (x_x) */
    @Test
    void noSePidenMasSeccionesDeLasQueHay() {
        assertEquals(3, OrganelliumField.presupuestoDeFrame(3, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
        assertEquals(0, OrganelliumField.presupuestoDeFrame(0, 100, POR_FRAME, MAX_RAFAGA,
                MAX_ESTABLE, MAX_COLA));
    }
}
