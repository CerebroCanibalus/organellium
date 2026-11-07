// [DELTA]
package team.visceral.organellium.glue.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato de EngineAutoConfig (tres requisitos del General 2026-10-07):
 * escritura unica, -D explicito con prioridad, ediciones del jugador intactas.
 */
public class EngineAutoConfigTest {

    /** Claves del set conservador (si cambia el set, cambiar aca). */
    private static final String[] MANAGED_KEYS = {
            "organellium.motor.enabled",
            "organellium.fastnoise",
            "organellium.smoothSending",
            "ferrumius.enabled",
    };

    @TempDir
    Path tmp;

    /** Estado previo real de la JVM de tests (capturado antes de tocar nada). */
    private static final java.util.Map<String, String> PRIOR = new java.util.HashMap<>();

    static {
        for (String key : MANAGED_KEYS) {
            String v = System.getProperty(key);
            if (v != null) {
                PRIOR.put(key, v);
            }
        }
    }

    /** Clave suya del jugador (test de preservacion). */
    private static final String CUSTOM_KEY = "organellium.custom.player";

    @AfterEach
    void restoreSysprops() {
        // Los tests inyectan system properties: restaurar el estado previo EXACTO
        // para no envenenar la JVM compartida de tests.
        for (String key : java.util.Arrays.asList(MANAGED_KEYS) ) {
            String prior = PRIOR.get(key);
            if (prior == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, prior);
            }
        }
        System.clearProperty(CUSTOM_KEY);
    }

    @Test
    void detectProfile_gatedMotor_porCores() {
        Properties low = EngineAutoConfig.detectProfile(2);
        Properties ok = EngineAutoConfig.detectProfile(4);
        Properties big = EngineAutoConfig.detectProfile(16);

        assertEquals("false", low.getProperty("organellium.motor.enabled"),
                "2 cores = sin headroom de paralelismo -> motor OFF");
        assertEquals("true", ok.getProperty("organellium.motor.enabled"));
        assertEquals("true", big.getProperty("organellium.motor.enabled"));

        for (String key : MANAGED_KEYS) {
            assertTrue(ok.getProperty(key) != null, "falta clave en el perfil: " + key);
        }
        assertEquals("true", ok.getProperty("ferrumius.enabled"));
        assertEquals("true", ok.getProperty("organellium.fastnoise"));
        assertEquals("true", ok.getProperty("organellium.smoothSending"));
    }

    /**
     * [DELTA] (2026-11-07) EL PRIMER ARRANQUE ELIGE MARX, con GPU y sin ella. LENIN es opt-in
     * (decision del General: es demasiado experimental para que lo elija la casa). (o_-)
     */
    @Test
    void elPrimerArranqueEligeMarxAunqueHayaGpu() {
        assertEquals("off", EngineAutoConfig.detectProfile(8, EngineAutoConfig.detectEngine())
                .getProperty("organellium.gpu"));
        assertEquals("off", EngineAutoConfig.detectEngine());
    }

    @Test
    void firstRun_writesFile_thenApplies() throws Exception {
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        assertFalse(Files.exists(file));

        EngineAutoConfig.writeFirstRun(file);
        assertTrue(Files.exists(file), "primera jugada debe crear el archivo");

        String content = Files.readString(file);
        assertTrue(content.startsWith("# Organellium"), "header explicativo para el jugador");
        for (String key : MANAGED_KEYS) {
            assertTrue(content.contains(key), "archivo sin clave: " + key);
        }

        EngineAutoConfig.applyIfAbsent(file);
        for (String key : MANAGED_KEYS) {
            assertTrue(System.getProperty(key) != null, "no se aplico: " + key);
        }
        assertEquals("true", System.getProperty("ferrumius.enabled"));
    }

    @Test
    void secondRun_neverRewrites_playerEditsSurvive() throws Exception {
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        EngineAutoConfig.writeFirstRun(file);

        // El jugador edita: motor OFF y una clave suya nueva.
        String edited = Files.readString(file)
                .replace("organellium.motor.enabled=true", "organellium.motor.enabled=false")
                + CUSTOM_KEY + "=42\n";
        Files.writeString(file, edited);

        // Segundo arranque: existe -> NO se re-escribe; se aplica lo del jugador.
        assertFalse(Files.notExists(file));
        EngineAutoConfig.applyIfAbsent(file);

        String after = Files.readString(file);
        assertTrue(after.contains("organellium.motor.enabled=false"), "el valor del jugador se conserva");
        assertTrue(after.contains(CUSTOM_KEY + "=42"), "claves nuevas del jugador se conservan");
        assertEquals("false", System.getProperty("organellium.motor.enabled"));
        assertEquals("42", System.getProperty(CUSTOM_KEY));
    }

    @Test
    void explicitDashD_wins_overFile() throws Exception {
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        EngineAutoConfig.writeFirstRun(file);

        // -D explicito (dev/bench) presente: el archivo NO lo pisa.
        System.setProperty("ferrumius.enabled", "false");
        EngineAutoConfig.applyIfAbsent(file);

        assertEquals("false", System.getProperty("ferrumius.enabled"),
                "-D explicito tiene prioridad sobre el archivo");
    }

    @Test
    void writeUserValue_preservesHeader_comments_andOtherKeys() throws Exception {
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        EngineAutoConfig.writeFirstRun(file);

        // El menu de opciones cambia UNA clave (camino del jugador).
        EngineAutoConfig.writeUserValue(file, "organellium.motor.enabled", "false");
        EngineAutoConfig.writeUserValue(file, "organellium.custom.keep", "7");

        String content = Files.readString(file);
        assertTrue(content.startsWith("# Organellium"), "el header se conserva");
        assertTrue(content.contains("organellium.motor.enabled=false"), "clave actualizada");
        assertTrue(content.contains("organellium.fastnoise=true"), "las demas claves intactas");
        assertTrue(content.contains("organellium.custom.keep=7"), "claves nuevas agregadas");
        // Reemplazo idempotente: escribir dos veces no duplica la linea.
        EngineAutoConfig.writeUserValue(file, "organellium.motor.enabled", "true");
        long occurrences = Files.readString(file).lines()
                .filter(l -> l.trim().startsWith("organellium.motor.enabled=")).count();
        assertEquals(1, occurrences, "linea unica tras re-escribir");
        assertEquals("true", EngineAutoConfig.readUserValue(file, "organellium.motor.enabled"));
        assertEquals(null, EngineAutoConfig.readUserValue(file, "organellium.no.existe"));
    }

    @Test
    void engineSettings_load_fromFile_thenSysprop_thenFalse() throws Exception {
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        EngineAutoConfig.writeFirstRun(file);
        // El jugador apaga el motor en el menu.
        EngineAutoConfig.writeUserValue(file, EngineSettings.KEY_MOTOR, "false");

        // 1) Valor del archivo manda.
        EngineSettings fromFile = EngineSettings.loadFrom(file);
        assertFalse(fromFile.motor, "valor del jugador (false) manda sobre el perfil");
        assertTrue(fromFile.rustSurface, "perfil auto-tune intacto en las demas claves");

        // 2) Sin archivo -> sysprop efectiva.
        for (String key : MANAGED_KEYS) {
            System.clearProperty(key);
        }
        System.setProperty(EngineSettings.KEY_FAST_NOISE, "true");
        EngineSettings fromSysprop = EngineSettings.loadFrom(tmp.resolve("no-existe.properties"));
        assertTrue(fromSysprop.fastNoise, "fallback a system property");
        assertFalse(fromSysprop.motor, "sin archivo ni sysprop -> default false");
        assertFalse(fromSysprop.rustSurface);
        assertFalse(fromSysprop.smoothSending);
    }

    /**
     * [DELTA] (2026-10-31) EL LOD EXPERIMENTAL: default APAGADO (01-11: el General lo aclaro => lo
     * que se enciende por defecto es `organellium.fog.depthDirect`, NO el LOD), se persiste y se lee
     * SOLO del archivo.
     *
     * <p>Las tres cosas importan. (a) Default apagado: el subsistema esta en rewrite y no puede
     * encenderse sin que el jugador lo pida. (b) Se persiste: el interruptor del menu tiene que
     * sobrevivir al reinicio (que es cuando se aplica). (c) <b>Solo del archivo</b>: es el unico de
     * la pagina que NO cae a la system property, porque un `-D` de desarrollo haria que el menu
     * mostrara (y luego persistiera) una eleccion que no es del jugador. La property manda en el
     * MOTOR (`LodSwitch`), no en lo que el menu ensena. (x_x)</p>
     */
    @Test
    void elLodEsApagadoPorDefectoYSeLeeSoloDelArchivo() throws Exception {
        // (a) Sin archivo: APAGADO, aunque haya un -D de desarrollo.
        System.setProperty(EngineSettings.KEY_LOD, "true");
        EngineSettings sinArchivo = EngineSettings.loadFrom(tmp.resolve("no-existe.properties"));
        assertFalse(sinArchivo.lod, "el menu NO puede leer el -D (esa eleccion no es del jugador)");

        // (b) El perfil de la primera vez lo deja apagado.
        Path file = tmp.resolve(EngineAutoConfig.FILE_NAME);
        EngineAutoConfig.writeFirstRun(file);
        EngineSettings porDefecto = EngineSettings.loadFrom(file);
        assertFalse(porDefecto.lod, "el perfil de la primera vez lo deja apagado");

        // (c) El interruptor del menu se persiste (y el -D de desarrollo NO lo puede encender:
        // el menu solo lee el archivo).
        EngineAutoConfig.writeUserValue(file, EngineSettings.KEY_LOD, "true");
        assertTrue(EngineSettings.loadFrom(file).lod, "el interruptor del menu se persiste");

        // Y se puede apagar.
        EngineAutoConfig.writeUserValue(file, EngineSettings.KEY_LOD, "false");
        assertFalse(EngineSettings.loadFrom(file).lod);

        System.clearProperty(EngineSettings.KEY_LOD);
    }
}
