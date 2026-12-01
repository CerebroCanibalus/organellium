// [DELTA]
package team.visceral.organellium.glue.config;

import java.io.IOException;
import java.nio.file.Path;

/**
 * [DELTA] LUMINA (2026-10-21): el estado JUGABLE de las cuatro perillas de la iluminacion.
 *
 * <p>Vive en {@code config/organellium-light.properties} (el archivo que escribe
 * {@link LuminaConfig} en la primera jugada y que el jugador puede editar a mano) =&gt; "lo que el
 * jugador toca en el menu" y "lo que el motor lee al arrancar" son la MISMA cosa.</p>
 *
 * <p>El motor lee los valores de este archivo (o de un -D explicito, que manda) en
 * {@link LuminaConfig}; el menu escribe aqui.</p>
 *
 * <p>MC-free a proposito: testeable en JUnit puro (como {@link EngineSettings}).</p>
 */
public final class LuminaSettings {

    public static final String KEY_ENGINE = LuminaConfig.KEY_ENABLED;
    public static final String KEY_RESOLUTION = LuminaConfig.KEY_RESOLUTION;
    public static final String KEY_ENTITY_SHADOWS = LuminaConfig.KEY_ENTITY_SHADOWS;
    public static final String KEY_BLOCK_SHADOWS = LuminaConfig.KEY_BLOCK_SHADOWS;
    public static final String KEY_BLOOM3D = LuminaConfig.KEY_BLOOM3D;

    public static final String[] KEYS = {
            KEY_ENGINE, KEY_RESOLUTION, KEY_ENTITY_SHADOWS, KEY_BLOCK_SHADOWS, KEY_BLOOM3D
    };

    /** El motor LUMINA entero (OFF = la luz de vanilla). */
    public boolean engine;

    /** Los sub-bloques por bloque del atlas de sombras (1, 2 o 4). */
    public int resolution;

    /** La silueta de los mobs proyectada sobre la luz. */
    public boolean entityShadows;

    /** La sombra que proyecta la geometria (el sol). */
    public boolean blockShadows;

    /** [DELTA] 2026-11-22: el BLOOM de las luces ("Bloom 3D" en el menu). */
    public boolean bloom3d;

    /** Fuente de lectura del archivo (para tests: inyectar Path). */
    @FunctionalInterface
    public interface ValueSource {
        String read(String key);
    }

    /** Carga production: el archivo del jugador, luego el -D explicito, luego el default. */
    public static LuminaSettings load() {
        return loadFrom(LuminaConfig::readUserValue);
    }
    static LuminaSettings loadFrom(ValueSource fileSource) {
        LuminaSettings s = new LuminaSettings();
        s.engine = resolve(fileSource, KEY_ENGINE, true);
        s.resolution = resolveResolution(fileSource);
        s.entityShadows = resolve(fileSource, KEY_ENTITY_SHADOWS, false);
        s.blockShadows = resolve(fileSource, KEY_BLOCK_SHADOWS, true);
        // [DELTA] S5-V3 (2026-11-23): ON por defecto. El 23-11 se apago porque el halo de un emisor
        // tapado se pintaba encima del terreno; el splat ya muestrea el depth y lo descarta. (⌒‿⌒)
        s.bloom3d = resolve(fileSource, KEY_BLOOM3D, true);
        return s;
    }

    private static boolean resolve(ValueSource fileSource, String key, boolean def) {
        String value = fileSource.read(key);
        if (value == null) {
            value = System.getProperty(key);
        }
        if (value == null) {
            return def;
        }
        String t = value.trim();
        if (t.isEmpty()) {
            return def;
        }
        return "true".equalsIgnoreCase(t) || "1".equals(t) || "yes".equalsIgnoreCase(t);
    }

    private static int resolveResolution(ValueSource fileSource) {
        String value = fileSource.read(KEY_RESOLUTION);
        if (value == null) {
            value = System.getProperty(KEY_RESOLUTION);
        }
        int n = LuminaConfig.DEFAULT_RESOLUTION;
        if (value != null) {
            try {
                n = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                n = LuminaConfig.DEFAULT_RESOLUTION;
            }
        }
        if (n != 1 && n != 2 && n != 4) {
            n = LuminaConfig.DEFAULT_RESOLUTION;   // solo potencias de dos => la rejilla del atlas sale exacta
        }
        return n;
    }

    /** Persiste las cuatro claves al archivo del jugador (via de la UI). */
    public void persist() {
        try {
            LuminaConfig.writeUserValue(KEY_ENGINE, Boolean.toString(engine));
            LuminaConfig.writeUserValue(KEY_RESOLUTION, Integer.toString(resolution));
            LuminaConfig.writeUserValue(KEY_ENTITY_SHADOWS, Boolean.toString(entityShadows));
            LuminaConfig.writeUserValue(KEY_BLOCK_SHADOWS, Boolean.toString(blockShadows));
            LuminaConfig.writeUserValue(KEY_BLOOM3D, Boolean.toString(bloom3d));
        } catch (IOException e) {
            throw new RuntimeException("No pude escribir " + LuminaConfig.FILE_NAME, e);
        }
    }

    /** Solo para tests: carga con Path inyectado. */
    static LuminaSettings loadFrom(Path file) {
        return loadFrom(key -> LuminaConfig.readUserValue(file, key));
    }}
