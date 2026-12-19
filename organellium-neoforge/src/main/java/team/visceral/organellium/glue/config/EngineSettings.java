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
     * [DELTA] (2026-12-18) **DOS ESTADOS, NO TRES**(decision del General): el motor de CPU (MARX)
     * se DESECHA. `KEY_MOTOR` pasa a ser el interruptor maestro de NUESTRO worldgen:
     *
     * <ul>
     *   <li><b>ON</b> = nuestro generador (el coral, GPU/OpenCL). Es el UNICO motor propio: no hay
     *       "Tier 2" de CPU de reserva; si no hay OpenCL, el motor queda OFF y se dice.</li>
     *   <li><b>OFF</b> = no tocamos worldgen: genera vanilla o el mod que el jugador ponga (C2ME,
     *       etc.).</li>
     * </ul>
     *
     * <p>Historia: hasta hoy `organellium.motor.enabled` era el "motor paralelo de CPU" (MARX) y
     * `organellium.gpu` (KEY_ENGINE) elegia MARX/LENIN. El selector y todo lo que solo existia
     * para MARX (hilosMarx, fastNoise, rustSurface, smoothSending) se retiraron con el motor de
     * CPU. (o_-)</p>
     */
    public boolean motor;

    /**
     * [DELTA] MEJORAS VISUALES DEL WORLDGEN. Son de nuestro motor (el coral): el que aplica el
     * dither, la corona y los oceanos es la via GPU. En el menu se apagan (gris) con el motor OFF
     * en vez de mentir con un interruptor que no cambia nada.
     *
     * <p>Cambian el TERRENO: la etiqueta roja del menu avisa de que no se pueden cambiar despues de
     * generar el mundo. (mu_mu)</p>
     */
    public int biomasFranja;
    public boolean biomasDither;
    public boolean biomasCorona;
    public int oceanosProfundidad;
    public int oceanosTransicion = 64;

    public static final String KEY_BIOMAS_FRANJA = "organellium.biomas.franja";
    public static final String KEY_BIOMAS_DITHER = "organellium.biomas.dither";
    public static final String KEY_BIOMAS_CORONA = "organellium.biomas.corona";
    public static final String KEY_OCEANOS_PROFUNDIDAD = "organellium.oceanos.profundidad";
    public static final String KEY_OCEANOS_TRANSICION = "organellium.oceanos.transicion";

    /**
     * HILOS PROPIOS DEL DRIVER DE NUESTRO MOTOR. **0 = automatico** (el valor de siempre).
     *
     * <p>{@code organellium.driver.threads}: con el trabajo pesado en la GPU, lo que queda en CPU
     * es la orquestacion; 0 = compartir el pool de fases (el default, ya medido como el bueno).
     * {@code organellium.threading.pool} (los hilos de MARX) se retiro con el motor de CPU.
     * (x_x)</p>
     */
    public int hilosLenin;

    public static final String KEY_HILOS_LENIN = "organellium.driver.threads";

    /**
     * [DELTA] (2026-11-07) LOS ARBOLES "GRACIOSOS": la forma VIEJA del generador de LENIN.
     *
     * <p>Un jugador pidio conservarla porque le hacia gracia: la copa se estiraba con el tronco y
     * quedaba un arbol enlongado con un pincho arriba (ver {@code ArbolGenerador.FORMA_LOCA}). Es un
     * defecto, y por eso va APAGADA por defecto: el arbol normal es el anclado al tronco real.</p>
     *
     * <p>Solo tiene efecto con LENIN (es el unico motor que usa el generador propio). Se lee en un
     * {@code static final} =&gt; se aplica al reiniciar. (mu_mu)</p>
     */
    public boolean arbolesLocos;

    public static final String KEY_ARBOLES_LOCA = "organellium.arboles.forma.loca";

    /**
     * [DELTA] (2026-11-15) EL LOD YA NO TIENE CLAVE EN ESTE ARCHIVO.
     *
     * <p>El subsistema del terreno lejano quedo DESCARTADO para el primer playtest publico: se saco
     * del menu y con el la clave {@code organellium.lod.experimental} que lo encendia. [DELTA]
     * (2026-12-12) El subsistema se BORRO por completo, asi que ya no hay ninguna via que lo
     * encienda, ni de jugador ni de desarrollo. (o_-)</p>
     */

    /** Fuente de lectura del archivo (para tests: inyectar Path). */
    @FunctionalInterface
    public interface ValueSource {
        String read(String key);
    }

    /**
     * [DELTA] (2026-10-29) Entero del archivo, con default. Un valor que no es numero NO revienta
     * el arranque: cae al default. Un archivo de configuracion mal escrito no puede impedir jugar.
     * (o_-)
     */
    static int entero(ValueSource fileSource, String clave, int defecto) {
        String v = fileSource.read(clave);

        if (v == null || v.isBlank()) {
            return defecto;
        }

        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return defecto;
        }
    }

    /** Carga production: archivo del jugador, luego sysprop efectiva, luego false. */
    public static EngineSettings load() {
        return loadFrom(EngineAutoConfig::readUserValue);
    }

    static EngineSettings loadFrom(ValueSource fileSource) {
        EngineSettings s = new EngineSettings();
        s.motor = resolve(fileSource, KEY_MOTOR);
        s.biomasFranja = entero(fileSource, KEY_BIOMAS_FRANJA, 0);
        s.biomasDither = resolve(fileSource, KEY_BIOMAS_DITHER);
        s.biomasCorona = resolve(fileSource, KEY_BIOMAS_CORONA);
        s.oceanosProfundidad = entero(fileSource, KEY_OCEANOS_PROFUNDIDAD, 0);
        s.oceanosTransicion = entero(fileSource, KEY_OCEANOS_TRANSICION, 64);
        s.hilosLenin = entero(fileSource, KEY_HILOS_LENIN, 0);
        // [DELTA] (2026-11-07) Los arboles graciosos (solo LENIN). APAGADO por defecto: es un
        // defecto cosmetico que se conserva porque lo pidieron, no la forma buena. (mu_mu)
        s.arbolesLocos = resolve(fileSource, KEY_ARBOLES_LOCA);
        // [DELTA] (2026-11-15) El LOD ya NO se lee de aqui: se retiro del menu y con el su clave.
        // [DELTA] (2026-12-12) El subsistema se borro: no queda ninguna clave del LOD. (o_-)
        return s;
    }

    private static boolean resolve(ValueSource fileSource, String key) {
        String value = fileSource.read(key);
        if (value == null) {
            value = System.getProperty(key);
        }
        return value != null && Boolean.parseBoolean(value.trim());
    }

    /** Persiste las claves al archivo del jugador (via de la UI). (^-^) */
    public void persist() {
        try {
            EngineAutoConfig.writeUserValue(KEY_MOTOR, Boolean.toString(motor));
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_FRANJA, Integer.toString(biomasFranja));
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_DITHER, Boolean.toString(biomasDither));
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_CORONA, Boolean.toString(biomasCorona));
            EngineAutoConfig.writeUserValue(KEY_OCEANOS_PROFUNDIDAD, Integer.toString(oceanosProfundidad));
            EngineAutoConfig.writeUserValue(KEY_OCEANOS_TRANSICION, Integer.toString(oceanosTransicion));
            EngineAutoConfig.writeUserValue(KEY_HILOS_LENIN, Integer.toString(hilosLenin));
            EngineAutoConfig.writeUserValue(KEY_ARBOLES_LOCA, Boolean.toString(arbolesLocos));
        } catch (IOException e) {
            throw new RuntimeException("No pude escribir organellium-engine.properties", e);
        }
    }

    /** Solo para tests: carga con Path inyectado. */
    static EngineSettings loadFrom(Path file) {
        return loadFrom(key -> EngineAutoConfig.readUserValue(file, key));
    }
}
