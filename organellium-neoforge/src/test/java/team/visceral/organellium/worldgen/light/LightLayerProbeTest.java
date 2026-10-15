// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato del probe de cache getLayer (gate de diseno 2a): conteos, tasa y vacio.
 */
public class LightLayerProbeTest {

    @BeforeEach
    void clean() {
        LightLayerProbe.reset();
    }

    @Test
    void conteosYTasa() {
        for (int i = 0; i < 90; i++) {
            LightLayerProbe.recordCall();
        }
        for (int i = 0; i < 30; i++) {
            LightLayerProbe.recordMiss();
        }
        LightLayerProbe.recordClear();

        assertEquals(90, LightLayerProbe.calls());
        assertEquals(30, LightLayerProbe.misses());
        String report = LightLayerProbe.report();
        assertTrue(report.contains("calls=90"), report);
        assertTrue(report.contains("misses=30"), report);
        assertTrue(report.contains("hit=66.67%"), report);
        assertTrue(report.contains("clears=1"), report);
    }

    @Test
    void reportVacioSinLlamadas() {
        assertEquals("", LightLayerProbe.report());
    }

    @Test
    void resetLimpia() {
        LightLayerProbe.recordCall();
        LightLayerProbe.recordMiss();
        LightLayerProbe.reset();
        assertEquals(0, LightLayerProbe.calls());
        assertEquals(0, LightLayerProbe.misses());
        assertEquals("", LightLayerProbe.report());
    }

    @Test
    void flagPorDefectoApagado() {
        assertFalse(LightLayerProbe.isEnabled(),
                "la JVM de tests corre con " + LightLayerProbe.FLAG + "=true: revisar reforward");
    }
}
