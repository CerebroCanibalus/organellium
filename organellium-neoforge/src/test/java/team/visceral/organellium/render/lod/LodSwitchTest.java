// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE DEL INTERRUPTOR DEL LOD.
//
// POR QUE EXISTE: el LOD se enciende desde el MENU y desde una system property, y la regla entre los
// dos (property > menu) es exactamente el tipo de cosa que se escribe al reves y no se nota: el
// sintoma es "el interruptor del menu no hace nada" o "el A/B no puede contradecir al archivo", y
// ninguno da un error. Aqui se fija la regla sin archivo, sin menu y sin Minecraft.
//
// LAS REGLAS QUE FIJA:
//  1. Sin property (o vacia) manda el MENU.
//  2. Con property, manda ella, aunque diga lo contrario que el menu.
//  3. Solo `false`/`0`/`off`/`no` apagan; `1` y `on` ENCIENDEN (landmine 72: `Boolean.getBoolean`
//     solo acepta "true" y dejaba la bandera apagada en silencio).
//  4. El maestro NO enciende el camino viejo (alturas) ni el cargador de chunks: esos son de
//     desarrollo y sin property estan apagados.
package team.visceral.organellium.render.lod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LodSwitchTest {

    @AfterEach
    void limpiar() {
        for (String f : new String[]{LodSwitch.FLAG_MAESTRO, LodSwitch.FLAG_DIBUJO,
                LodSwitch.FLAG_ALMACEN, LodSwitch.FLAG_CARGA, LodSwitch.FLAG_CHUNKS}) {
            System.clearProperty(f);
        }

        LodSwitch.olvidarMenu();
    }

    /** [DELTA] (2026-10-31) Sin property, manda el menu. (o_-) */
    @Test
    void sinPropertyMandaElMenu() {
        assertTrue(LodSwitch.efectivo(null, true), "menu encendido => encendido");
        assertFalse(LodSwitch.efectivo(null, false), "menu apagado => apagado");
    }

    /**
     * [DELTA] (2026-10-31) UNA PROPERTY VACIA ES "EL FLAG LLEGO ROTO", NO "APAGALO".
     *
     * <p>Un `-Dfoo=bar` que cruza a un `.bat` pierde el valor (landmine 54), asi que vacio tiene que
     * significar "no hay valor" y caer al menu. Tratarlo como apagado apagaria el LOD en silencio
     * por un fallo del banco. (x_x)</p>
     */
    @Test
    void unaPropertyVaciaCaeAlMenu() {
        assertTrue(LodSwitch.efectivo("", true), "vacia + menu on => on");
        assertTrue(LodSwitch.efectivo("   ", true), "en blanco + menu on => on");
        assertFalse(LodSwitch.efectivo("", false), "vacia + menu off => off");
    }

    /** [DELTA] (2026-10-31) Con property, manda ella aunque contradiga al menu. (o_O) */
    @Test
    void laPropertyMandaSobreElMenu() {
        assertTrue(LodSwitch.efectivo("true", false), "el A/B enciende aunque el menu diga que no");
        assertFalse(LodSwitch.efectivo("false", true), "el A/B apaga aunque el menu diga que si");
    }

    /**
     * [DELTA] (2026-10-31) `1` Y `on` ENCIENDEN (landmine 72).
     *
     * <p>El banco pasa `=1`; con `Boolean.getBoolean` eso dejaba la bandera APAGADA sin un solo
     * error, y el banco comparaba dos veces el mismo camino. (x_x)</p>
     */
    @Test
    void unoYOnEncienden() {
        assertTrue(LodSwitch.efectivo("1", false), "=1 tiene que encender");
        assertTrue(LodSwitch.efectivo("on", false), "=on tiene que encender");
        assertTrue(LodSwitch.efectivo("TRUE", false), "mayusculas tambien");
    }

    /** [DELTA] (2026-10-31) Las cuatro formas de decir "no". (o_-) */
    @Test
    void lasCuatroFormasDeApagar() {
        for (String v : new String[]{"false", "0", "off", "no", "FALSE", "Off"}) {
            assertFalse(LodSwitch.efectivo(v, true), "'" + v + "' tiene que apagar");
        }
    }

    /**
     * [DELTA] (2026-10-31) EL MAESTRO NO ENCIENDE EL CAMINO VIEJO.
     *
     * <p>Sin properties, `alturas()`, `carga()` y `chunks()` estan APAGADOS aunque el maestro (el
     * menu) este encendido: son el productor de alturas, el cargador de chunks (el que producia los
     * tirones medidos) y el camino de alturas. Encenderlos "de rebote" al encender el LOD seria
     * volver a pagar lo que se midio como malo. (x_x)</p>
     */
    @Test
    void elMaestroNoEnciendeElCaminoViejo() {
        assertFalse(LodSwitch.alturas(), "el productor de alturas es de desarrollo");
        assertFalse(LodSwitch.carga(), "el cargador de chunks es de desarrollo");
        assertFalse(LodSwitch.chunks(), "el camino de alturas es de desarrollo");
    }

    /**
     * [DELTA] (2026-10-31) Y LAS DOS QUE DIBUJAN SIGUEN AL MAESTRO.
     *
     * <p>Sin properties ni archivo (el default es APAGADO), `dibujo()` y `almacen()` tienen que dar
     * lo mismo que `activo()`: son las dos piezas que el interruptor del menu enciende. (o_-)</p>
     */
    @Test
    void dibujoYAlmacenSiguenAlMaestro() {
        boolean maestro = LodSwitch.activo();

        assertFalse(maestro, "sin archivo ni property el default es APAGADO");
        assertTrue(LodSwitch.dibujo() == maestro, "el dibujo sigue al maestro");
        assertTrue(LodSwitch.almacen() == maestro, "el almacen sigue al maestro");
    }

    /** [DELTA] (2026-10-31) Y la property de dibujo manda sobre el maestro. (o_-) */
    @Test
    void laPropertyDeDibujoMandaSobreElMaestro() {
        System.setProperty(LodSwitch.FLAG_MAESTRO, "false");
        System.setProperty(LodSwitch.FLAG_DIBUJO, "true");

        assertFalse(LodSwitch.activo(), "el maestro esta apagado");
        assertTrue(LodSwitch.dibujo(), "pero el dibujo se puede encender solo (para medirlo)");
    }
}
