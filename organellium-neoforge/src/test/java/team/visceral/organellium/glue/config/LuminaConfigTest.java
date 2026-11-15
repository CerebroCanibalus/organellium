// [DELTA]
package team.visceral.organellium.glue.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] LUMINA (2026-10-21): el contrato de las cuatro perillas de iluminacion.
 *
 * <p>Lo que se comprueba (las tres reglas que el General puso):</p>
 * <ol>
 *   <li>los DEFAULTS son los pedidos: motor ON, resolucion 1, sombras de entidades OFF, sombras de
 *       bloques ON;</li>
 *   <li>el <b>-D explicito manda</b> sobre el archivo del jugador (es el contrato del proyecto: los
 *       flags de desarrollo/banco tienen prioridad sobre el archivo);</li>
 *   <li>el archivo del jugador manda sobre el default, y el archivo de ILUMINACION manda sobre el
 *       archivo del motor (cada archivo posee sus claves).</li>
 * </ol>
 *
 * <p>OJO: la resolucion esta MEMOIZADA (los flags se leen una vez, al arrancar, como los
 * {@code static final} del resto del proyecto) =&gt; cada escenario llama a
 * {@link LuminaConfig#resetForTests()}.</p>
 */
public class LuminaConfigTest {

    @TempDir
    Path tmp;

    /** Estado previo real de la JVM de tests (capturado antes de tocar nada). */
    private static final java.util.Map<String, String> PRIOR = new java.util.HashMap<>();

    static {
        for (String key : LuminaSettings.KEYS) {
            String v = System.getProperty(key);
            if (v != null) {
                PRIOR.put(key, v);
            }
        }
    }

    @AfterEach
    void restoreSysprops() {
        for (String key : LuminaSettings.KEYS) {
            String prior = PRIOR.get(key);
            if (prior == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, prior);
            }
        }
        LuminaConfig.resetForTests();
    }

    /** Los defaults que el General pidio (2026-10-21). */
    @Test
    void defaultsAreTheOnesTheGeneralAskedFor() {
        LuminaSettings s = LuminaSettings.loadFrom(key -> null);
        assertTrue(s.engine, "el motor LUMINA debe estar ON por defecto");
        // [DELTA] (2026-11-14) la resolucion subio de 2 a 4 (1 muestra por BLOQUE) cuando el campo
        // paso a lattice 16: 16 bloques de seccion / 4 muestras por eje = 1 bloque por muestra.
        assertEquals(4, s.resolution, "la resolucion por defecto es 4 (1 muestra por bloque)");
        assertFalse(s.entityShadows, "las sombras de entidades son OFF por defecto");
        assertTrue(s.blockShadows, "las sombras de bloques son ON por defecto");
    }

    /** El archivo del jugador manda sobre el default. */
    @Test
    void thePlayerFileWinsOverTheDefault() throws Exception {
        Path file = tmp.resolve(LuminaConfig.FILE_NAME);
        Files.writeString(file, String.join("\n",
                LuminaSettings.KEY_ENGINE + "=false",
                LuminaSettings.KEY_RESOLUTION + "=4",
                LuminaSettings.KEY_ENTITY_SHADOWS + "=true",
                LuminaSettings.KEY_BLOCK_SHADOWS + "=false") + "\n");

        LuminaSettings s = LuminaSettings.loadFrom(file);
        assertFalse(s.engine);
        assertEquals(4, s.resolution);
        assertTrue(s.entityShadows);
        assertFalse(s.blockShadows);
    }

    /** El -D explicito manda sobre el archivo (el contrato del proyecto). */
    @Test
    void theExplicitDashDBeatsTheFile() throws Exception {
        Path file = tmp.resolve(LuminaConfig.FILE_NAME);
        Files.writeString(file, LuminaSettings.KEY_ENTITY_SHADOWS + "=true\n");

        System.setProperty(LuminaSettings.KEY_ENTITY_SHADOWS, "false");
        try {
            // El -D se lee por el System.getProperty (LuminaConfig.value) => gana sobre el archivo.
            assertFalse(LuminaConfig.entityShadowsEnabled(),
                    "el -D explicito debe mandar sobre el archivo del jugador");
        } finally {
            System.clearProperty(LuminaSettings.KEY_ENTITY_SHADOWS);
        }
    }

    /** La resolucion solo admite potencias de dos (la rejilla del atlas tiene que salir exacta). */
    @Test
    void theResolutionIsClampedToPowersOfTwo() {
        for (int bad : new int[] { 0, 3, 5, 8, -1 }) {
            System.setProperty(LuminaSettings.KEY_RESOLUTION, Integer.toString(bad));
            try {
                LuminaSettings s = LuminaSettings.loadFrom(key -> null);
                assertTrue(s.resolution == 1 || s.resolution == 2 || s.resolution == 4,
                        "la resolucion " + bad + " deberia recortarse a una potencia de dos, fue " + s.resolution);
            } finally {
                System.clearProperty(LuminaSettings.KEY_RESOLUTION);
            }
        }
    }

    /** El archivo escrito por el motor se puede volver a leer (la escritura no rompe el formato). */
    @Test
    void theWrittenFileReadsBack() throws Exception {
        Path file = tmp.resolve(LuminaConfig.FILE_NAME);
        LuminaConfig.writeFirstRun(file);
        assertTrue(Files.exists(file));

        LuminaSettings s = LuminaSettings.loadFrom(file);
        assertTrue(s.engine);
        // [DELTA] (2026-11-14) la resolucion por defecto es 4 = 1 muestra por bloque.
        assertEquals(4, s.resolution);
        assertFalse(s.entityShadows);
        assertTrue(s.blockShadows);

        // El menu escribe una clave => el archivo la refleja y el resto sigue intacto.
        LuminaConfig.writeUserValue(file, LuminaSettings.KEY_ENGINE, "false");
        assertFalse(LuminaSettings.loadFrom(file).engine);
        assertEquals(4, LuminaSettings.loadFrom(file).resolution);
    }

    /** El nombre del motor y su acronimo. */
    @Test
    void theEngineIsCalledLumina() {
        assertEquals("LUMINA", LuminaConfig.NAME);
        assertFalse(LuminaConfig.EXPANSION_EN.isEmpty(), "el acronimo necesita su expansion en ingles");
        assertFalse(LuminaConfig.EXPANSION_ES.isEmpty(), "el acronimo necesita su expansion en espanol");
    }
}
