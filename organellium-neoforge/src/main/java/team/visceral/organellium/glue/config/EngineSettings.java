// [DELTA]
package team.visceral.organellium.glue.config;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Estado jugable de las opciones de motor (seccion Worldgen del menu de
 * opciones, 2026-10-08). Vive en {@code config/organellium-engine.properties}:
 * el mismo archivo que escribe {@link EngineAutoConfig} en la primera jugada,
 * de modo que "lo que el jugador toca en el menu" y "lo que el motor lee al
 * arrancar" son la MISMA cosa, y el contrato se mantiene (el auto-tune jamas
 * re-escribe un archivo ya existente).
 *
 * <p>Carga: archivo del jugador -> system property efectiva -> default
 * {@code false} (los cuatro flags son false en codigo). Persistir escribe
 * las 4 claves en el archivo. Los valores se APLICAN EN EL PROXIMO ARRANQUE
 * (los flags se leen en static final; la UI marca REQUIRES_GAME_RESTART).</p>
 *
 * <p>MC-free a proposito: testeable en JUnit puro.</p>
 */
public final class EngineSettings {

    public static final String KEY_MOTOR = "organellium.motor.enabled";

    /**
     * [DELTA] (2026-10-29) EL MOTOR: MARX (CPU) o LENIN (GPU).
     *
     * <p>Se guarda en `organellium.gpu`, que es la clave que `OrganelliumGpuConfig` ya parsea
     * (`on`/`off`/`auto`). Asi el menu y el motor leen la MISMA cosa sin cableado nuevo.</p>
     *
     * <p>`auto` NO se guarda nunca desde la UI: el primer arranque DETECTA y escribe `on` o `off`,
     * y a partir de ahi manda el jugador. Es lo que pidio el diseno: la eleccion automatica ocurre
     * UNA vez.</p>
     */
    public static final String KEY_ENGINE = "organellium.gpu";

    /** Los dos motores. MARX = CPU (universal). LENIN = GPU (experimental). */
    public enum Motor {
        MARX, LENIN
    }
    public static final String KEY_RUST_SURFACE = "ferrumius.enabled";
    public static final String KEY_FAST_NOISE = "organellium.fastnoise";
    public static final String KEY_SMOOTH_SENDING = "organellium.smoothSending";

    public static final String[] KEYS = { KEY_MOTOR, KEY_RUST_SURFACE, KEY_FAST_NOISE, KEY_SMOOTH_SENDING };

    public boolean motor;
    public Motor engine = Motor.MARX;
    public boolean rustSurface;
    public boolean fastNoise;
    public boolean smoothSending;

    /** Fuente de lectura del archivo (para tests: inyectar Path). */
    @FunctionalInterface
    public interface ValueSource {
        String read(String key);
    }

    /** Carga production: archivo del jugador, luego sysprop efectiva, luego false. */
    public static EngineSettings load() {
        return loadFrom(EngineAutoConfig::readUserValue);
    }

    static EngineSettings loadFrom(ValueSource fileSource) {
        EngineSettings s = new EngineSettings();
        s.motor = resolve(fileSource, KEY_MOTOR);
        s.engine = resolverMotor(fileSource.read(KEY_ENGINE));
        s.rustSurface = resolve(fileSource, KEY_RUST_SURFACE);
        s.fastNoise = resolve(fileSource, KEY_FAST_NOISE);
        s.smoothSending = resolve(fileSource, KEY_SMOOTH_SENDING);
        return s;
    }

    /**
     * Texto del archivo -> motor. `on`/`true`/`gpu`/`lenin` => LENIN; todo lo demas => MARX.
     *
     * <p>`auto` se resuelve como MARX a proposito: si el archivo dice `auto` es un archivo viejo o
     * escrito a mano, y el motor seguro es el que funciona en cualquier maquina. (o_-)</p>
     */
    static Motor resolverMotor(String valor) {
        if (valor == null) {
            return Motor.MARX;
        }
        String v = valor.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "on", "true", "1", "gpu", "lenin" -> Motor.LENIN;
            default -> Motor.MARX;
        };
    }

    private static boolean resolve(ValueSource fileSource, String key) {
        String value = fileSource.read(key);
        if (value == null) {
            value = System.getProperty(key);
        }
        return value != null && Boolean.parseBoolean(value.trim());
    }

    /** Persiste las 4 claves al archivo del jugador (via de la UI). */
    public void persist() {
        try {
            EngineAutoConfig.writeUserValue(KEY_MOTOR, Boolean.toString(motor));
            EngineAutoConfig.writeUserValue(KEY_ENGINE, engine == Motor.LENIN ? "on" : "off");
            EngineAutoConfig.writeUserValue(KEY_RUST_SURFACE, Boolean.toString(rustSurface));
            EngineAutoConfig.writeUserValue(KEY_FAST_NOISE, Boolean.toString(fastNoise));
            EngineAutoConfig.writeUserValue(KEY_SMOOTH_SENDING, Boolean.toString(smoothSending));
        } catch (IOException e) {
            throw new RuntimeException("No pude escribir organellium-engine.properties", e);
        }
    }

    /** Solo para tests: carga con Path inyectado. */
    static EngineSettings loadFrom(Path file) {
        return loadFrom(key -> EngineAutoConfig.readUserValue(file, key));
    }
}
