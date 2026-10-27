// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato de la sonda de procedencia (LUX-1.G0): contexto con save/restore y
 * reentrancia, conteos por causa, reporte y flag.
 */
public class LightProvenanceTest {

    @BeforeEach
    void clean() {
        LightProvenance.reset();
        // Fuerza contexto inicial NONE (pop escribe directo; no usar pop(push(..))
        // porque eso RESTAURARIA el valor previo en vez de forzarlo).
        LightProvenance.pop(LightProvenance.CTX_NONE);
    }

    @AfterEach
    void tearDown() {
        LightProvenance.pop(LightProvenance.CTX_NONE);
        LightProvenance.reset();
    }

    @Test
    void contextoConSaveRestoreYReentrancia() {
        assertEquals(LightProvenance.CTX_NONE, LightProvenance.current());

        int prevCheck = LightProvenance.push(LightProvenance.CTX_CHECK);
        assertEquals(LightProvenance.CTX_CHECK, LightProvenance.current());

        // Anidamiento checkNode -> updateSourcesInColumn.
        int prevSources = LightProvenance.push(LightProvenance.CTX_SOURCES);
        assertEquals(LightProvenance.CTX_SOURCES, LightProvenance.current());
        LightProvenance.pop(prevSources);

        assertEquals(LightProvenance.CTX_CHECK, LightProvenance.current());
        LightProvenance.pop(prevCheck);
        assertEquals(LightProvenance.CTX_NONE, LightProvenance.current());
    }

    @Test
    void registrosAtribuidosAlContextoActual() {
        LightProvenance.push(LightProvenance.CTX_SEEDING);
        LightProvenance.recordIncrease();
        LightProvenance.recordIncrease();
        LightProvenance.pop(LightProvenance.CTX_NONE);

        LightProvenance.push(LightProvenance.CTX_FLOOD_INC);
        LightProvenance.recordIncrease();
        LightProvenance.recordDecrease();
        LightProvenance.pop(LightProvenance.CTX_NONE);

        LightProvenance.recordDecrease(); // sin contexto = other/block

        assertEquals(2, LightProvenance.incCalls(LightProvenance.CTX_SEEDING));
        assertEquals(0, LightProvenance.decCalls(LightProvenance.CTX_SEEDING));
        assertEquals(1, LightProvenance.incCalls(LightProvenance.CTX_FLOOD_INC));
        assertEquals(1, LightProvenance.decCalls(LightProvenance.CTX_FLOOD_INC));
        assertEquals(1, LightProvenance.decCalls(LightProvenance.CTX_NONE));
    }

    @Test
    void reporteConPorcentajesYSkyTotal() {
        LightProvenance.push(LightProvenance.CTX_SEEDING);
        for (int i = 0; i < 7; i++) {
            LightProvenance.recordIncrease();
        }
        LightProvenance.pop(LightProvenance.CTX_NONE);
        LightProvenance.push(LightProvenance.CTX_FLOOD_INC);
        for (int i = 0; i < 3; i++) {
            LightProvenance.recordIncrease();
        }
        LightProvenance.pop(LightProvenance.CTX_NONE);

        String report = LightProvenance.report();
        assertTrue(report.contains("PROVENANCE"), report);
        assertTrue(report.contains("sky=10"), report);
        assertTrue(report.contains("seeding"), report);
        assertTrue(report.contains("( 70.0%)"), report);
        assertTrue(report.contains("floodIncrease"), report);
        assertTrue(report.contains("( 30.0%)"), report);
    }

    @Test
    void reportVacioSinLlamadas() {
        assertEquals("", LightProvenance.report());
    }

    @Test
    void resetLimpiaTodo() {
        LightProvenance.push(LightProvenance.CTX_CHECK);
        LightProvenance.recordIncrease();
        LightProvenance.pop(LightProvenance.CTX_NONE);
        LightProvenance.reset();
        assertEquals("", LightProvenance.report());
        assertEquals(0, LightProvenance.incCalls(LightProvenance.CTX_CHECK));
    }

    @Test
    void flagPorDefectoApagado() {
        assertFalse(LightProvenance.isEnabled(),
                "la JVM de tests corre con " + LightProvenance.FLAG + "=true: revisar reforward");
    }
}
