// [DELTA] (2026-10-29) - Module: neoforge
//
// EL MAPEO DEL MOTOR, fijado por test. El archivo del jugador guarda `organellium.gpu` con texto
// libre (`on`/`off`/`auto`/lo que escriba a mano), y de ahi sale MARX o LENIN. Si alguien cambia el
// parseo sin querer, esto lo dice antes que un jugador con el mundo a medio generar. (o_-)
package team.visceral.organellium.glue.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class EngineMotorTest {

    @Test
    void onGpuLeninYTrueSonLenin() {
        assertEquals(EngineSettings.Motor.LENIN, EngineSettings.resolverMotor("on"));
        assertEquals(EngineSettings.Motor.LENIN, EngineSettings.resolverMotor("ON"));
        assertEquals(EngineSettings.Motor.LENIN, EngineSettings.resolverMotor("true"));
        assertEquals(EngineSettings.Motor.LENIN, EngineSettings.resolverMotor("gpu"));
        assertEquals(EngineSettings.Motor.LENIN, EngineSettings.resolverMotor(" LENIN "));
    }

    /** `auto` y lo desconocido caen a MARX: el motor seguro es el que funciona en cualquier maquina. */
    @Test
    void offAutoYBasuraSonMarx() {
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor("off"));
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor("false"));
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor("auto"));
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor(""));
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor("loquesea"));
        assertEquals(EngineSettings.Motor.MARX, EngineSettings.resolverMotor(null));
    }

    /** Sin archivo, el default de codigo es MARX (el arranque lo reescribe si hay device). */
    @Test
    void elDefaultDeCodigoEsMarx() {
        EngineSettings s = EngineSettings.loadFrom(key -> null);
        assertEquals(EngineSettings.Motor.MARX, s.engine);
    }
}
