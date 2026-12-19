// [DELTA] (2026-11-07, reescrito 2026-12-18) - Module: neoforge
//
// LA PUERTA DEL REFRESCO DEL MENU. Hasta hoy el General reporto: "las opciones debajo no cambian
// cuando cambio entre motores" (MARX/LENIN). Con la decision del 18-12 (DOS ESTADOS, NO TRES) el
// selector de motores se fue: queda el interruptor maestro de NUESTRO worldgen (GPU). Lo que esta
// puerta fija ahora es lo mismo que aquel defecto: al mover el interruptor, las perillas que solo
// existen con motor ON se tienen que repintar (gris <-> vivo) SIN "Apply". (o_-)
package team.visceral.organellium.render.gui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.glue.config.EngineSettings;

import java.util.ArrayList;
import java.util.List;

class WorldgenVendorOptionsTest {

    private static final String MOTOR = "organellium.options.worldgen.motor.name";
    private static final String HILOS = "organellium.options.worldgen.hilos_lenin.name";
    private static final String ARBOLES_LOCOS = "organellium.options.worldgen.arboles_locos.name";

    /** Todas las perillas de la pagina, en el orden en que la pantalla las pinta. (o_-) */
    private static Option<?>[] plana(EngineSettings estado) {
        OptionBlock[] bloques = WorldgenVendorOptions.engineBlocks(estado);
        List<Option<?>> opciones = new ArrayList<>();
        for (OptionBlock bloque : bloques) {
            for (Option<?> opcion : bloque.options()) {
                opciones.add(opcion);
            }
        }
        return opciones.toArray(new Option<?>[0]);
    }

    /**
     * La perilla con esa clave. Falla RUIDOSAMENTE si desaparecio (una puerta vacia no mide nada).
     *
     * <p>OJO: los deslizadores ({@code RangeOption}) sobrescriben {@code getName()} y devuelven
     * "clave: valor", asi que la comparacion es por PREFIJO. (x_x)</p>
     */
    private static Option<?> porClave(Option<?>[] opciones, String clave) {
        for (Option<?> opcion : opciones) {
            String nombre = opcion.getName().getString();
            if (nombre.equals(clave) || nombre.startsWith(clave + ":")) {
                return opcion;
            }
        }
        throw new AssertionError("no encuentro la perilla '" + clave + "' en la pagina de worldgen");
    }

    @Test
    void laPaginaEstaPartidaEnBloquesConCabecera() {
        OptionBlock[] bloques = WorldgenVendorOptions.engineBlocks(new EngineSettings());

        assertTrue(bloques.length >= 4,
                "worldgen tiene que venir en bloques (motor / biomas / oceanos / experimental), hay "
                        + bloques.length);

        for (OptionBlock bloque : bloques) {
            assertNotNull(bloque.title(), "bloque sin cabecera");
            assertFalse(bloque.title().isEmpty(), "bloque con cabecera vacia");
            assertTrue(bloque.options().length > 0, "bloque sin perillas: " + bloque.title());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void alApagarElMotorSeGrisanLasDependientes() {
        EngineSettings estado = new EngineSettings();
        estado.motor = true;
        Option<?>[] o = plana(estado);

        Option<?> hilos = porClave(o, HILOS);
        Option<?> locos = porClave(o, ARBOLES_LOCOS);
        Option<Boolean> motor = (Option<Boolean>) porClave(o, MOTOR);

        // 1) La pantalla crea TODOS los widgets y despues aplica el estado inicial.
        for (Option<?> x : o) {
            x.getWidget();
        }
        for (Option<?> x : o) {
            x.updateActiveState();
        }

        assertTrue(hilos.getWidget().active, "con el motor ON los hilos del driver tienen que estar vivos");
        assertTrue(locos.getWidget().active, "con el motor ON los arboles graciosos se pueden tocar");

        // 2) EL BUG: mover el interruptor (sin "Apply") tiene que repintar el gris.
        motor.setNewValue(false);

        assertFalse(hilos.getWidget().active, "con el motor OFF los hilos van en gris");
        assertFalse(locos.getWidget().active, "con el motor OFF los arboles van en gris");

        // 3) Y volver atras tambien (el gris no puede quedarse pegado).
        motor.setNewValue(true);

        assertTrue(hilos.getWidget().active, "al volver a ON los hilos reviven");
        assertTrue(locos.getWidget().active, "al volver a ON los arboles reviven");
    }
}
