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
package team.visceral.organellium.render.gui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.glue.config.EngineSettings;

class WorldgenVendorOptionsTest {

    /** El orden del bloque es el contrato de `WorldgenVendorOptions.build()`. (o_-) */
    private static final int MOTOR = 0;
    private static final int HILOS_MARX = 1;
    private static final int HILOS_LENIN = 2;
    private static final int ARBOLES_LOCOS = 8;
    private static final int PARALELO = 9;

    @Test
    void alCambiarDeMotorSeRefrescanLasOpcionesDependientes() {
        EngineSettings estado = new EngineSettings();        // MARX por defecto
        Option<?>[] o = WorldgenVendorOptions.engineBlocks(estado)[0].options();
        // El selector es el unico `CyclingOption` del bloque; el cast solo devuelve el tipo.
        @SuppressWarnings("unchecked")
        Option<EngineSettings.Motor> motor = (Option<EngineSettings.Motor>) o[MOTOR];

        // 1) La pantalla crea TODOS los widgets y despues aplica el estado inicial.
        for (Option<?> x : o) {
            x.getWidget();
        }
        for (Option<?> x : o) {
            x.updateActiveState();
        }

        assertTrue(o[PARALELO].getWidget().active, "con MARX el motor paralelo tiene que estar vivo");
        assertTrue(o[HILOS_MARX].getWidget().active, "con MARX los hilos de MARX tienen que estar vivos");
        assertFalse(o[HILOS_LENIN].getWidget().active, "con MARX los hilos de LENIN van en gris");
        assertFalse(o[ARBOLES_LOCOS].getWidget().active, "con MARX los arboles de LENIN van en gris");

        // 2) EL BUG: ciclar el selector (sin "Apply") tiene que repintar el gris.
        motor.setNewValue(EngineSettings.Motor.LENIN);

        assertFalse(o[PARALELO].getWidget().active, "con LENIN el motor paralelo tiene que ir en gris");
        assertFalse(o[HILOS_MARX].getWidget().active, "con LENIN los hilos de MARX van en gris");
        assertTrue(o[HILOS_LENIN].getWidget().active, "con LENIN los hilos de LENIN tienen que estar vivos");
        assertTrue(o[ARBOLES_LOCOS].getWidget().active, "con LENIN los arboles graciosos se pueden tocar");

        // 3) Y volver atras tambien (el gris no puede quedarse pegado).
        motor.setNewValue(EngineSettings.Motor.MARX);

        assertTrue(o[PARALELO].getWidget().active, "al volver a MARX el paralelo revive");
        assertFalse(o[HILOS_LENIN].getWidget().active, "al volver a MARX los hilos de LENIN se apagan");
    }
}
