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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    /**
     * [DELTA] (2026-11-01) LA CONSTANTE NO VIAJA AL FICHERO.
     *
     * <p>EL BUG QUE ESTO FIJA (medido 01-11, y era de ARRANQUE): `excludeFieldsWithModifiers(PRIVATE)`
     * REEMPLAZA la lista por defecto de Gson, no la amplia, asi que `CONFIG_VERSION` (public static
     * final) quedo expuesta. Se escribia en el fichero del jugador como `c_o_n_f_i_g__v_e_r_s_i_o_n`
     * y al leerla Gson intentaba asignar un `static final` =&gt; `JsonIOException` =&gt;
     * `ExceptionInInitializerError` =&gt; **el cliente no arrancaba**. Le paso a cualquiera que
     * hubiera abierto el menu una vez. (x_x)</p>
     */
    @Test
    void laConstanteNoSeEscribeEnElFichero() {
        String json = OrganelliumOptions.GSON.toJson(new OrganelliumOptions());

        assertFalse(json.contains("c_o_n_f_i_g__v_e_r_s_i_o_n"),
                "el static final NO puede viajar al fichero: al leerlo revienta");
        assertTrue(json.contains("config_version"),
                "pero la version de la INSTANCIA si tiene que viajar (es la que migra)");
    }

    /**
     * [DELTA] (2026-11-01) UN FICHERO YA ROTO SE CARGA IGUAL (no tumba el arranque).
     *
     * <p>Los ficheros que quedaron escritos con la clave basura siguen en el disco de la gente. Este
     * test es el que reproduce ESE fichero: con el builder viejo lanzaba `JsonIOException`, con el
     * nuevo la clave se ignora y la instancia carga. (o_-)</p>
     */
    @Test
    void unFicheroConLaClaveRotaCargaSinReventar() {
        String roto = "{\"config_version\":1,\"c_o_n_f_i_g__v_e_r_s_i_o_n\":1,\"quality\":{\"fog_start\":0.7}}";

        OrganelliumOptions o = OrganelliumOptions.GSON.fromJson(roto, OrganelliumOptions.class);

        assertNotNull(o, "el fichero roto NO puede dejar la config en null");
        assertEquals(1, o.configVersion, "la version de la instancia se lee");
        assertEquals(0.70f, o.quality.fogStart, 1.0e-6f, "y el resto del fichero tambien");
    }
}
