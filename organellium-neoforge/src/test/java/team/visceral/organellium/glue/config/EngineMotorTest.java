// [DELTA] (2026-12-18) - Module: neoforge
//
// DOS ESTADOS, NO TRES (decision del General). El motor de CPU (MARX) se DESECHO: lo que fija
// este test es el contrato nuevo: `organellium.motor.enabled` es el interruptor maestro de
// NUESTRO worldgen (GPU); no hay selector de motores ni se leen las claves que solo existian
// para el motor de CPU. (o_-)
package team.visceral.organellium.glue.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EngineMotorTest {

    /** Sin archivo ni sysprop el interruptor esta apagado: la casa manda por el archivo. */
    @Test
    void sinArchivoElMotorEstaApagado() {
        assertFalse(EngineSettings.loadFrom(key -> null).motor);
    }

    /** El interruptor es booleano: `true` = nuestro worldgen (GPU); `false` = vanilla / otro mod. */
    @Test
    void elInterruptorBooleanoEnciendeOApagaElMotor() {
        assertTrue(EngineSettings.loadFrom(
                key -> EngineSettings.KEY_MOTOR.equals(key) ? "true" : null).motor);
        assertFalse(EngineSettings.loadFrom(
                key -> EngineSettings.KEY_MOTOR.equals(key) ? "false" : null).motor);
    }

    /**
     * [DELTA] (2026-12-18) UN ARCHIVO VIEJO CON `organellium.gpu=on` NO RESUCITA NADA: el selector
     * MARX/LENIN ya no se lee. Lo unico que decide es el interruptor. (x_x)
     */
    @Test
    void elSelectorViejoYaNoEnciendeElMotor() {
        EngineSettings viejo = EngineSettings.loadFrom(
                key -> "organellium.gpu".equals(key) ? "on" : null);
        assertFalse(viejo.motor, "sin el interruptor, el motor esta apagado");
    }

    /**
     * [DELTA] (2026-12-18) LOS ARBOLES GRACIOSOS SIGUEN SIENDO OPT-IN: es un defecto cosmetico que
     * se conserva porque lo pidieron, no la forma buena. Sin archivo => APAGADO. (mu_mu)
     */
    @Test
    void losArbolesLocosSonOptIn() {
        assertFalse(EngineSettings.loadFrom(key -> null).arbolesLocos);
        assertTrue(EngineSettings.loadFrom(
                key -> EngineSettings.KEY_ARBOLES_LOCA.equals(key) ? "true" : null).arbolesLocos);
    }
}
