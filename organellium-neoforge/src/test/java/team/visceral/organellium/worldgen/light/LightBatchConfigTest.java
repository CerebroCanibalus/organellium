// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato del ataque 3 (corte de batch): default = vanilla, clamp 32..1000,
 * gate booleano. Propiedades de la JVM se salvan/restauran (mismo patron que
 * EngineAutoConfigTest) para no envenenar otras suites.
 */
public class LightBatchConfigTest {

    private String priorSplit;
    private String priorSize;

    @BeforeEach
    void saveProps() {
        priorSplit = System.getProperty(LightBatchConfig.FLAG);
        priorSize = System.getProperty(LightBatchConfig.SIZE_FLAG);
        System.clearProperty(LightBatchConfig.FLAG);
        System.clearProperty(LightBatchConfig.SIZE_FLAG);
    }

    @AfterEach
    void restoreProps() {
        restore(LightBatchConfig.FLAG, priorSplit);
        restore(LightBatchConfig.SIZE_FLAG, priorSize);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void defaultEsVanilla() {
        assertFalse(LightBatchConfig.isEnabled());
        assertEquals(1000, LightBatchConfig.current());
    }

    @Test
    void tamanoNormalSeUsaTalCual() {
        System.setProperty(LightBatchConfig.SIZE_FLAG, "128");
        assertEquals(128, LightBatchConfig.current());
    }

    @Test
    void clampBajoSubeA32() {
        System.setProperty(LightBatchConfig.SIZE_FLAG, "10");
        assertEquals(32, LightBatchConfig.current());
        System.setProperty(LightBatchConfig.SIZE_FLAG, "-5");
        assertEquals(32, LightBatchConfig.current());
    }

    @Test
    void clampAltoBajaA1000() {
        System.setProperty(LightBatchConfig.SIZE_FLAG, "5000");
        assertEquals(1000, LightBatchConfig.current());
    }

    @Test
    void tamanoInvalidoCaeEnDefault() {
        System.setProperty(LightBatchConfig.SIZE_FLAG, "banana");
        assertEquals(1000, LightBatchConfig.current());
    }

    @Test
    void gateSoloConTrue() {
        System.setProperty(LightBatchConfig.FLAG, "false");
        assertFalse(LightBatchConfig.isEnabled());
        System.setProperty(LightBatchConfig.FLAG, "true");
        assertTrue(LightBatchConfig.isEnabled());
    }
}
