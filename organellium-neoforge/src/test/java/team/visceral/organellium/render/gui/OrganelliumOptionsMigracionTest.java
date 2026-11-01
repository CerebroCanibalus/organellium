// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE DE LA MIGRACION DEL FICHERO DE OPCIONES.
//
// POR QUE EXISTE: la migracion es lo UNICO que hace que un cambio de default llegue a la pantalla
// de alguien. GSON escribe el valor del fichero ENCIMA del default del codigo, asi que sin ella
// "ajustar la niebla" es un cambio que se queda en el .java (le paso al `fogStart`: el fichero del
// General decia 0,55 mientras el codigo decia 0,18). Es codigo que se ejecuta UNA vez por maquina y
// en un arranque, o sea que si se rompe nadie se entera hasta que alguien mira una captura.
//
// LAS REGLAS QUE FIJA:
//  1. Un fichero viejo (v0) con los defaults viejos acaba en los valores nuevos.
//  2. Una eleccion DISTINTA del jugador se respeta (la migracion arregla el default, no las
//     decisiones).
//  3. Es idempotente: la segunda pasada no toca nada.
package team.visceral.organellium.render.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class OrganelliumOptionsMigracionTest {

    /** [DELTA] (2026-10-31) Un fichero de la era anterior: 0,55 y el motor apagado. (o_-) */
    @Test
    void unFicheroViejoAcabaEnLaBandaNuevaYConElMotorEncendido() {
        OrganelliumOptions o = new OrganelliumOptions();
        o.quality.fogStart = 0.55f;
        o.quality.fogGpu = false;
        o.configVersion = 0;

        o.migrar();

        assertEquals(0.70f, o.quality.fogStart, 1.0e-6f, "la banda tiene que quedar en la frontera");
        assertTrue(o.quality.fogGpu, "el motor tiene que quedar encendido");
        assertEquals(OrganelliumOptions.CONFIG_VERSION, o.configVersion, "la version se sube");
    }

    /** [DELTA] (2026-10-31) El 0,18 tambien es un default viejo conocido. (o_-) */
    @Test
    void elOtroDefaultViejoTambienSeMigra() {
        OrganelliumOptions o = new OrganelliumOptions();
        o.quality.fogStart = 0.18f;
        o.configVersion = 0;

        o.migrar();

        assertEquals(0.70f, o.quality.fogStart, 1.0e-6f);
    }

    /**
     * [DELTA] (2026-10-31) UNA ELECCION DEL JUGADOR NO SE TOCA.
     *
     * <p>0,42 no es ninguno de los dos defaults viejos, asi que es una decision: se queda. Y la
     * version sube igual (si no, la migracion se reintentaria en cada arranque). (o_-)</p>
     */
    @Test
    void unaBandaElegidaPorElJugadorSeRespeta() {
        OrganelliumOptions o = new OrganelliumOptions();
        o.quality.fogStart = 0.42f;
        o.configVersion = 0;

        o.migrar();

        assertEquals(0.42f, o.quality.fogStart, 1.0e-6f, "la eleccion del jugador se respeta");
        assertEquals(OrganelliumOptions.CONFIG_VERSION, o.configVersion);
    }

    /**
     * [DELTA] (2026-10-31) ES IDEMPOTENTE, Y NO REABRE LO QUE EL JUGADOR APAGUE DESPUES.
     *
     * <p>La segunda pasada no toca nada: si alguien apaga el motor a mano despues de migrar, la
     * migracion no se lo vuelve a encender en el arranque siguiente. (x_x)</p>
     */
    @Test
    void laSegundaPasadaNoTocaNada() {
        OrganelliumOptions o = new OrganelliumOptions();
        o.quality.fogStart = 0.55f;
        o.configVersion = 0;

        o.migrar();

        o.quality.fogGpu = false;   // el jugador lo apaga DESPUES de migrar
        o.quality.fogStart = 0.35f;

        o.migrar();

        assertFalse(o.quality.fogGpu, "la migracion ya corrio: no vuelve a encender el motor");
        assertEquals(0.35f, o.quality.fogStart, 1.0e-6f, "ni reescribe la banda");
    }
}
