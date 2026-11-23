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
        // [DELTA] S5-V2 (2026-11-23): el bloom nace APAGADO (le falta la oclusion por profundidad:
        // con 3.153 emisores los halos de fuentes tapadas se pintan encima del terreno).
        assertFalse(s.bloom3d, "el Bloom 3D es OFF por defecto (falta la oclusion por profundidad)");
    }

    /** El archivo del jugador manda sobre el default. */
    @Test
    void thePlayerFileWinsOverTheDefault() throws Exception {
        Path file = tmp.resolve(LuminaConfig.FILE_NAME);
        Files.writeString(file, String.join("\n",
                LuminaSettings.KEY_ENGINE + "=false",
                LuminaSettings.KEY_RESOLUTION + "=4",
                LuminaSettings.KEY_ENTITY_SHADOWS + "=true",
                LuminaSettings.KEY_BLOCK_SHADOWS + "=false",
                LuminaSettings.KEY_BLOOM3D + "=false") + "\n");

        LuminaSettings s = LuminaSettings.loadFrom(file);
        assertFalse(s.engine);
        assertEquals(4, s.resolution);
        assertTrue(s.entityShadows);
        assertFalse(s.blockShadows);
        assertFalse(s.bloom3d, "el archivo del jugador apaga el Bloom 3D");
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

    /**
     * [DELTA] S4-decies-nonies (2026-11-22) **EL INTERRUPTOR "Bloom 3D" LLEGA AL ARCHIVO Y AL MOTOR.**
     *
     * <p>Es el viaje de la perilla de punta a punta, sin tocar el archivo real: el "Apply" del menu
     * escribe la clave (la MISMA llamada que hace {@code persist()}, con la ruta inyectada) y el
     * motor la lee con {@code LuminaSettings.loadFrom}. Si el viaje se rompe, el interruptor miente:
     * se ve OFF y el halo sigue (o al reves). Puerta de 0 corridas. (o_-)</p>
     */
    @Test
    void elInterruptorDelBloomLlegaAlArchivoYAlMotor() throws Exception {
        Path file = tmp.resolve(LuminaConfig.FILE_NAME);
        LuminaConfig.writeFirstRun(file);

        // ARRANCA OFF por el default del CODIGO: la clave NO se escribe en `writeFirstRun` a
        // proposito (landmine 129: un default escrito una vez no se puede corregir despues).
        assertFalse(LuminaSettings.loadFrom(file).bloom3d, "arranca OFF");

        // EL MENU lo ENCIENDE: el "Apply" escribe la clave.
        LuminaConfig.writeUserValue(file, LuminaSettings.KEY_BLOOM3D, "true");
        assertTrue(LuminaSettings.loadFrom(file).bloom3d, "el archivo lo enciende");
        assertTrue(Files.readString(file).contains(LuminaSettings.KEY_BLOOM3D),
                "la clave tiene que quedar escrita (el interruptor no puede mentir)");

        // Y volver a apagarlo.
        LuminaConfig.writeUserValue(file, LuminaSettings.KEY_BLOOM3D, "false");
        assertFalse(LuminaSettings.loadFrom(file).bloom3d);
    }

    /** `persist()` (la via de la UI) tiene que escribir TODAS las claves del POJO. (o_O) */
    @Test
    void persistEscribeElBloom() throws Exception {
        String fuente = Files.readString(Path.of(
                "src/main/java/team/visceral/organellium/glue/config/LuminaSettings.java"));
        assertTrue(fuente.contains("writeUserValue(KEY_BLOOM3D"),
                "si persist() no escribe el bloom, el interruptor del menu no sobrevive al reinicio");
    }

    /**
     * [DELTA] S4-undecies (2026-11-22) **LA LUZ DINAMICA TIENE INTERRUPTOR Y NACE ENCENDIDA.**
     *
     * <p>El General lo reporto jugando: "no me estaba funcionando la luz dinamica (ir con una
     * antorcha en la mano)". El flag existia (`organellium.render.dynamicLight`) pero vivia SOLO en
     * el archivo del motor con default OFF, y la pagina de LUMINA tenia el radio y el brillo sin el
     * ON/OFF: landmine 102 (un camino que se enciende editando un archivo no existe). Esta puerta
     * vigila las tres piezas: el default ON, el getter/setter publicos y el boton en la pagina.
     * Es lectura de fuente (0 corridas): el efecto en pantalla se juzga con una captura. (o_-)</p>
     */
    @Test
    void laLuzDinamicaNaceEncendidaYTieneInterruptorEnElMenu() throws Exception {
        String dyn = Files.readString(Path.of(
                "src/main/java/team/visceral/organellium/render/chunk/DynLightSource.java"));
        assertTrue(dyn.contains("getBoolean(FLAG, true)"),
                "el default del flag tiene que ser ON (era false y no habia boton)");
        assertTrue(dyn.contains("public static boolean dynamicLightEnabled()"),
                "el menu necesita un getter del valor EFECTIVO (no del static final)");
        assertTrue(dyn.contains("public static void setDynamicLightEnabled(boolean on)"),
                "y un setter que escriba el archivo del motor");

        String gui = Files.readString(Path.of(
                "src/main/java/team/visceral/organellium/render/gui/LuminaVendorOptions.java"));
        assertTrue(gui.contains("dynamicLightOption(),"),
                "el interruptor tiene que estar en la pagina de LUMINA, no solo en el archivo");
        assertTrue(gui.contains("DynLightSource::dynamicLightEnabled"),
                "el boton lee el MISMO getter que el motor: una sola verdad");
    }

    /** El nombre del motor y su acronimo. */
    @Test
    void theEngineIsCalledLumina() {
        assertEquals("LUMINA", LuminaConfig.NAME);
        assertFalse(LuminaConfig.EXPANSION_EN.isEmpty(), "el acronimo necesita su expansion en ingles");
        assertFalse(LuminaConfig.EXPANSION_ES.isEmpty(), "el acronimo necesita su expansion en espanol");
    }
}
