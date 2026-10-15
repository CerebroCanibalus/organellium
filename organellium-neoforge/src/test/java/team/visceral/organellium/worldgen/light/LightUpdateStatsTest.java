// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato de la sonda W4.0: acumulacion por motor, batch, reset y contenido del
 * reporte. Es pura (sin MC) - los mixins solo la llaman.
 */
public class LightUpdateStatsTest {

    @BeforeEach
    void clean() {
        LightUpdateStats.reset();
    }

    @Test
    void propagacionSeAcumulaPorMotor() {
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_SKY, 0L, 1_000_000L, 42);
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_SKY, 0L, 500_000L, 8);
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_BLOCK, 0L, 2_000_000L, 7);

        assertEquals(2, LightUpdateStats.propCalls(LightUpdateStats.KIND_SKY));
        assertEquals(1_500_000L, LightUpdateStats.propNanos(LightUpdateStats.KIND_SKY));
        assertEquals(50, LightUpdateStats.propNodes(LightUpdateStats.KIND_SKY));
        assertEquals(1_000_000L, LightUpdateStats.propMax(LightUpdateStats.KIND_SKY));
        assertEquals(1, LightUpdateStats.propCalls(LightUpdateStats.KIND_BLOCK));
        assertEquals(2_000_000L, LightUpdateStats.propNanos(LightUpdateStats.KIND_BLOCK));
        assertEquals(0, LightUpdateStats.propCalls(LightUpdateStats.KIND_OTHER));
    }

    @Test
    void batchSeAcumula() {
        LightUpdateStats.recordBatch(0L, 3_000_000L);
        LightUpdateStats.recordBatch(10_000_000L, 14_000_000L);

        assertEquals(2, LightUpdateStats.batchCalls());
        assertEquals(7_000_000L, LightUpdateStats.batchNanos());
    }

    @Test
    void histogramaDeBatchPorBuckets() {
        // bounds: <1 <5 <10 <50 <100 <250 >=250 (ms)
        LightUpdateStats.recordBatch(0L, 500_000L);      // 0.5ms  -> bucket 0
        LightUpdateStats.recordBatch(0L, 7_000_000L);    // 7ms    -> bucket 2
        LightUpdateStats.recordBatch(0L, 300_000_000L);  // 300ms  -> bucket 6 (tail)
        assertEquals(1, LightUpdateStats.batchBucketCount(0));
        assertEquals(1, LightUpdateStats.batchBucketCount(2));
        assertEquals(1, LightUpdateStats.batchBucketCount(6));
        assertEquals(0, LightUpdateStats.batchBucketCount(5));
        String report = LightUpdateStats.report(1_000_000_000L);
        assertTrue(report.contains("BATCH hist"), report);
        assertTrue(report.contains(">=250=1"), report);
    }

    @Test
    void duracionNegativaSeSaturaEnCero() {
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_SKY, 100L, 50L, 1);
        assertEquals(0, LightUpdateStats.propNanos(LightUpdateStats.KIND_SKY));
        assertEquals(1, LightUpdateStats.propCalls(LightUpdateStats.KIND_SKY));
    }

    @Test
    void kindDesconocidoCaeEnOther() {
        LightUpdateStats.recordPropagation(99, 0L, 1_000L, 0);
        assertEquals(1, LightUpdateStats.propCalls(LightUpdateStats.KIND_OTHER));
    }

    @Test
    void reporteContieneTotalesPorcentajeYHilos() {
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_SKY, 0L, 5_000_000L, 100);
        LightUpdateStats.recordBatch(0L, 8_000_000L);

        String report = LightUpdateStats.report(1_000_000_000L); // wall 1s
        assertTrue(report.contains("PROPAGATION"), report);
        assertTrue(report.contains("BATCH"), report);
        assertTrue(report.contains("sky"), report);
        assertTrue(report.contains("% del wall"), report);
        assertTrue(report.contains("POR HILO"), report);
        // 5ms de propagacion sobre wall de 1000ms = 0.5%
        assertTrue(report.contains("0.5000%"), report);
    }

    @Test
    void resetLimpiaTodo() {
        LightUpdateStats.recordPropagation(LightUpdateStats.KIND_SKY, 0L, 1_000L, 5);
        LightUpdateStats.recordBatch(0L, 2_000L);
        LightUpdateStats.reset();

        assertEquals(0, LightUpdateStats.propCalls(LightUpdateStats.KIND_SKY));
        assertEquals(0, LightUpdateStats.propNanos(LightUpdateStats.KIND_SKY));
        assertEquals(0, LightUpdateStats.batchCalls());
        assertEquals(0, LightUpdateStats.batchNanos());
    }

    @Test
    void flagPorDefectoEstaApagado() {
        // En la JVM de tests nadie pasa -Dorganellium.light.stats -> el gate de mixins
        // debe dejar vanilla puro. (Si algun dia se corre con el flag, este test lo dice.)
        assertFalse(LightUpdateStats.isEnabled(),
                "la JVM de tests corre con " + LightUpdateStats.FLAG + "=true: revisar reforward");
    }
}
