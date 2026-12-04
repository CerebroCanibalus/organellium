// [DELTA] (2026-11-07) - Module: neoforge
//
// LA PUERTA DEL REFRESCO DEL MENU. El General reporto: "las opciones debajo no cambian cuando
// cambio entre motores". Eran DOS causas, y las dos se miden aqui sin abrir el juego:
//   (1) el predicado leia `settings.engine`, que el `CyclingOption` NO toca hasta el "Apply"
//       (solo mueve `newValue`) => el gris no se recalculaba al ciclar; y
//   (2) nadie llamaba a `updateActiveState()` al cambiar => aunque el predicado hubiera sido
//       correcto, el widget seguia pintado como estaba.
// El test reproduce el ORDEN REAL de la pantalla: crear los widgets (VOptionList.addAll), aplicar
// el estado inicial (OptionPage.updateOptionStates) y despues ciclar el selector. (^o^)
//
// [DELTA] (2026-11-15) EL TEST YA NO CUENTA POSICIONES. Antes fijaba el orden de UN bloque de trece
// filas por indice (`o[8]` era "arboles locos"), asi que partir la pagina en bloques con cabecera
// (Motor / Biomas / Oceanos / Experimental) lo habria dejado midiendo otra cosa sin avisar. Ahora
// las perillas se buscan por su CLAVE, que es lo que de verdad las identifica. (o_O)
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

    private static final String MOTOR = "organellium.options.worldgen.engine.name";
    private static final String PARALELO = "organellium.options.worldgen.motor.name";
    private static final String HILOS_MARX = "organellium.options.worldgen.hilos_marx.name";
    private static final String HILOS_LENIN = "organellium.options.worldgen.hilos_lenin.name";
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
    void alCambiarDeMotorSeRefrescanLasOpcionesDependientes() {
        EngineSettings estado = new EngineSettings();        // MARX por defecto
        Option<?>[] o = plana(estado);

        Option<?> paralelo = porClave(o, PARALELO);
        Option<?> hilosMarx = porClave(o, HILOS_MARX);
        Option<?> hilosLenin = porClave(o, HILOS_LENIN);
        Option<?> locos = porClave(o, ARBOLES_LOCOS);

        // El selector es el unico `CyclingOption` del bloque; el cast solo devuelve el tipo.
        @SuppressWarnings("unchecked")
        Option<EngineSettings.Motor> motor = (Option<EngineSettings.Motor>) porClave(o, MOTOR);

        // 1) La pantalla crea TODOS los widgets y despues aplica el estado inicial.
        for (Option<?> x : o) {
            x.getWidget();
        }
        for (Option<?> x : o) {
            x.updateActiveState();
        }

        assertTrue(paralelo.getWidget().active, "con MARX el motor paralelo tiene que estar vivo");
        assertTrue(hilosMarx.getWidget().active, "con MARX los hilos de MARX tienen que estar vivos");
        assertFalse(hilosLenin.getWidget().active, "con MARX los hilos de LENIN van en gris");
        assertFalse(locos.getWidget().active, "con MARX los arboles de LENIN van en gris");

        // 2) EL BUG: ciclar el selector (sin "Apply") tiene que repintar el gris.
        motor.setNewValue(EngineSettings.Motor.LENIN);

        assertFalse(paralelo.getWidget().active, "con LENIN el motor paralelo tiene que ir en gris");
        assertFalse(hilosMarx.getWidget().active, "con LENIN los hilos de MARX van en gris");
        assertTrue(hilosLenin.getWidget().active, "con LENIN los hilos de LENIN tienen que estar vivos");
        assertTrue(locos.getWidget().active, "con LENIN los arboles graciosos se pueden tocar");

        // 3) Y volver atras tambien (el gris no puede quedarse pegado).
        motor.setNewValue(EngineSettings.Motor.MARX);

        assertTrue(paralelo.getWidget().active, "al volver a MARX el paralelo revive");
        assertFalse(hilosLenin.getWidget().active, "al volver a MARX los hilos de LENIN se apagan");
    }
}