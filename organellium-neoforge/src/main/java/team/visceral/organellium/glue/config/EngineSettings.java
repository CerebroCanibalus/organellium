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

    /**
     * [DELTA] (2026-10-29) MEJORAS VISUALES DEL WORLDGEN, POR MOTOR.
     *
     * <p>Estas cinco son de **LENIN**: el que aplica el dither, la corona y los oceanos es el coral,
     * que es el camino GPU. En MARX no hacen nada, asi que en el menu se apagan (gris) cuando el
     * motor es MARX en vez de mentir con un interruptor que no cambia nada.</p>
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
     * [DELTA] (2026-10-29) HILOS POR MOTOR. **0 = automatico** (el valor de siempre).
     *
     * <p>Mapeo a las perillas REALES del motor, no a una inventada:</p>
     * <ul>
     *   <li><b>MARX</b> -&gt; {@code organellium.threading.pool}: los workers que hacen las fases en
     *       CPU. Es el que decide cuantos nucleos se lleva el worldgen.</li>
     *   <li><b>LENIN</b> -&gt; {@code organellium.driver.threads}: los hilos PROPIOS del driver. Con
     *       el trabajo pesado en la GPU, lo que queda en CPU es la orquestacion; 0 = compartir el
     *       pool de fases (el default, que ya esta medido como el bueno).</li>
     * </ul>
     *
     * <p>OJO: los dos escriben claves DISTINTAS a proposito. Si compartieran una, cambiar el motor
     * cambiaria los hilos del otro sin avisar. (x_x)</p>
     */
    public int hilosMarx;
    public int hilosLenin;

    public static final String KEY_HILOS_MARX = "organellium.threading.pool";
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
     * [DELTA] (2026-10-31) EL LOD EXPERIMENTAL: el interruptor del terreno lejano por voxels.
     *
     * <p><b>DEFAULT APAGADO</b> (01-11: el General lo aclaro => lo que se enciende por defecto es
     * `organellium.fog.depthDirect`, NO el LOD). Encendido dibuja el anillo lejano desde el
     * almacen; el subsistema entero depende de este numero ({@code LodSwitch}). Para encenderlo:
     * la clave a `true` en el archivo del jugador, o el interruptor del menu (Worldgen -&gt; LOD
     * experimental).</p>
     *
     * <p><b>EN MULTIJUGADOR NO SE PUEDE</b> (landmine 57): el almacen de voxels no tiene sync de
     * red verificado =&gt; el LOD del cliente no coincide con los chunks del servidor. El guard
     * esta en {@code LodSwitch} (no aqui: aqui solo vive el default).</p>
     *
     * <p><b>SE LEE SOLO DEL ARCHIVO, NO DE LA SYSTEM PROPERTY.</b> Es el unico de la pagina que lo
     * hace, y a proposito: el `-Dorganellium.lod.*` es la via de DESARROLLO y de los A/B (tiene que
     * poder encender el LOD sin tocar el archivo), pero si el menu leyera la property, un arranque
     * con `-D` mostraria el interruptor encendido y el siguiente Apply ESCRIBIRIA esa eleccion en el
     * archivo del jugador. La precedencia (property &gt; menu) vive en `LodSwitch`, que es el que la
     * aplica de verdad. (x_x)</p>
     */
    public static final String KEY_LOD = "organellium.lod.experimental";

    /** El LOD experimental (ver {@link #KEY_LOD}). Default APAGADO. */
    public boolean lod;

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
        s.engine = resolverMotor(fileSource.read(KEY_ENGINE));
        s.rustSurface = resolve(fileSource, KEY_RUST_SURFACE);
        s.fastNoise = resolve(fileSource, KEY_FAST_NOISE);
        s.smoothSending = resolve(fileSource, KEY_SMOOTH_SENDING);
        s.biomasFranja = entero(fileSource, KEY_BIOMAS_FRANJA, 0);
        s.biomasDither = resolve(fileSource, KEY_BIOMAS_DITHER);
        s.biomasCorona = resolve(fileSource, KEY_BIOMAS_CORONA);
        s.oceanosProfundidad = entero(fileSource, KEY_OCEANOS_PROFUNDIDAD, 0);
        s.oceanosTransicion = entero(fileSource, KEY_OCEANOS_TRANSICION, 64);
        s.hilosMarx = entero(fileSource, KEY_HILOS_MARX, 0);
        s.hilosLenin = entero(fileSource, KEY_HILOS_LENIN, 0);
        // [DELTA] (2026-11-07) Los arboles graciosos (solo LENIN). APAGADO por defecto: es un
        // defecto cosmetico que se conserva porque lo pidieron, no la forma buena. (mu_mu)
        s.arbolesLocos = resolve(fileSource, KEY_ARBOLES_LOCA);
        // [DELTA] (2026-11-01) EL LOD: SOLO del archivo (ver `KEY_LOD`). `resolve` miraria la
        // system property y el menu mostraria (y luego persistiria) una eleccion de DESARROLLO. (x_x)
        //
        // [DELTA] (2026-11-01) EL LOD SIGUE **APAGADO POR DEFECTO** (el General lo aclaro: lo
        // que se enciende por defecto es `organellium.fog.depthDirect`, no el LOD). El archivo
        // manda SI TIENE la clave; si no la tiene (o esta vacia) => APAGADO. Para encenderlo: la
        // clave a "true" en `organellium-engine.properties`, o el interruptor del menu.
        String lod = fileSource.read(KEY_LOD);
        s.lod = lod != null && !"false".equalsIgnoreCase(lod.trim()) && !lod.isBlank();
        return s;
    }

    /**
     * Texto del archivo -> motor. `on`/`true`/`gpu`/`lenin` => LENIN; todo lo demas => MARX.
     *
     * <p>`auto` se resuelve como MARX a proposito: si el archivo dice `auto` es un archivo viejo o
     * escrito a mano, y el motor seguro es el que funciona en cualquier maquina. (o_-)</p>
     */
    static Motor resolverMotor(String valor) {        if (valor == null) {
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
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_FRANJA, Integer.toString(biomasFranja));
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_DITHER, Boolean.toString(biomasDither));
            EngineAutoConfig.writeUserValue(KEY_BIOMAS_CORONA, Boolean.toString(biomasCorona));
            EngineAutoConfig.writeUserValue(KEY_OCEANOS_PROFUNDIDAD, Integer.toString(oceanosProfundidad));
            EngineAutoConfig.writeUserValue(KEY_OCEANOS_TRANSICION, Integer.toString(oceanosTransicion));
            EngineAutoConfig.writeUserValue(KEY_HILOS_MARX, Integer.toString(hilosMarx));
            EngineAutoConfig.writeUserValue(KEY_HILOS_LENIN, Integer.toString(hilosLenin));
            EngineAutoConfig.writeUserValue(KEY_ARBOLES_LOCA, Boolean.toString(arbolesLocos));
            EngineAutoConfig.writeUserValue(KEY_LOD, Boolean.toString(lod));
        } catch (IOException e) {
            throw new RuntimeException("No pude escribir organellium-engine.properties", e);
        }
    }

    /** Solo para tests: carga con Path inyectado. */
    static EngineSettings loadFrom(Path file) {
        return loadFrom(key -> EngineAutoConfig.readUserValue(file, key));
    }
}
