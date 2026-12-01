// [DELTA] S5-V38 (2026-11-24): LA PUERTA DEL REINTENTO DEL HORNEADO.
//
// QUE VIGILA: que una seccion que espera al registro de emisores NO agote su paciencia en un solo
// frame. MEDIDO en la escena `estres` (33 luces de 10 bloques): 23 salieron APAGADAS y el log decia
// `tilesValidos=8000`, o sea "todo horneado". La causa: la cola es LIFO, asi que re-encolar la
// seccion que espera la dejaba arriba otra vez y las 240 esperas de `ESPERAS_EMISORES_MAX` se
// gastaban en un frame; la seccion se horneaba negra con el registro vacio y su tile quedaba
// `BAKED=true`, que no se reintenta NUNCA.
//
// POR QUE SE PRUEBA `turnoEmisores` Y NO EL BUCLE: el bucle vive dentro de `bake`, que necesita un
// `VkCommandBuffer` (no hay device en JUnit). La cuenta -cuando se espera, cuando se corta y cuando
// se agota la paciencia- si es pura, y es exactamente la que estaba mal. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BakeReintentoTest {

    /** Un slot distinto por test: los contadores son estaticos y compartidos. (o_-) */
    private static final int SLOT_A = 101;
    private static final int SLOT_B = 102;
    private static final int SLOT_C = 103;
    private static final int SLOT_D = 104;


    @Test
    void conElRegistroListoSeHornea() {
        assertEquals(OrganelliumField.HORNEAR,
                OrganelliumField.turnoEmisores(SLOT_A, true, 7L),
                "con el bit de emisores puesto la seccion se hornea");
    }

    @Test
    void sinRegistroSeEsperaYLaCuentaSubeUnaVezPorFrame() {
        // el MISMO frame, muchas veces: es lo que hacia el bucle LIFO
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_B, false, 1L));
        for (int i = 0; i < 500; i++) {
            assertEquals(OrganelliumField.ESPERAR_CORTE,
                    OrganelliumField.turnoEmisores(SLOT_B, false, 1L),
                    "dentro del MISMO frame ya no se cuenta: el bucle solo puede cortar");
        }
        // y en el frame siguiente vuelve a contar UNA vez
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_B, false, 2L));
    }

    @Test
    void laPacienciaSeAgotaPorFramesYNoPorVueltasDelBucle() {
        // OJO: los sellos empiezan en 1. `bakeStamp++` corre ANTES de usar el sello, asi que en el
        // juego nunca vale 0; en el test, un sello 0 coincidiria con el array recien creado y la
        // primera llamada saldria ESPERAR_CORTE. (x_x)
        int frame;
        // 239 frames con las dos respuestas (la ultima espera deja el contador en 240)
        for (frame = 1; frame <= 239; frame++) {
            assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_C, false, frame),
                    "frame " + frame + ": todavia tiene paciencia");
            // y dentro de ese frame, cortar no la gasta
            assertEquals(OrganelliumField.ESPERAR_CORTE, OrganelliumField.turnoEmisores(SLOT_C, false, frame));
        }
        // la 240 sigue esperando (la paciencia es 240, no 239)
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_C, false, 240),
                "la vuelta 240 todavia espera");
        // agotada: se hornea igual (el caso "chunk que no carga nunca" no puede bloquear la cola)
        assertEquals(OrganelliumField.HORNEAR, OrganelliumField.turnoEmisores(SLOT_C, false, 241),
                "agotadas las 240 vueltas se hornea, como decia el javadoc");
    }

    @Test
    void elRegistroQueLlegaTardeDevuelveLaPaciencia() {
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_D, false, 50L));
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_D, false, 51L));
        // llega el bit: se hornea y el contador vuelve a cero, asi que un mundo que se mueve no
        // arrastra la paciencia gastada de la seccion anterior del mismo slot del anillo
        assertEquals(OrganelliumField.HORNEAR, OrganelliumField.turnoEmisores(SLOT_D, true, 52L));
        assertEquals(OrganelliumField.ESPERAR, OrganelliumField.turnoEmisores(SLOT_D, false, 53L));
    }

    @Test
    void sinCajaAncladaNoSeEspera() {
        // en JUnit no hay caja (`originSx` = MIN_VALUE): bloquear seria esperar 240 frames por
        // nada. La vecindad contesta "listo" y el compute descarta lo que caiga fuera. (o_-)
        org.junit.jupiter.api.Assertions.assertTrue(
                OrganelliumField.vecindadLista(0, 0, 0),
                "sin caja anclada la puerta no puede bloquear el horneado");
    }
}
