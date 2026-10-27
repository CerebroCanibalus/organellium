package team.visceral.cytoplasm.parity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Tests de las utilidades de paridad bit-exacta. */
class BitExactTest {

    @Test
    void identicalArraysAreBitExact() {
        double[] a = {0.1, -0.0, Double.NaN, 3.5, 1e-300};
        var r = BitExact.compare(a, a.clone());
        assertTrue(r.isBitExact());
        assertEquals(5, r.total);
        assertEquals(0, r.mismatches);
    }

    @Test
    void zeroSignIsDistinguished() {
        // +0.0 y -0.0 tienen bits distintos: la paridad con vanilla los distingue.
        assertFalse(BitExact.equalsBits(0.0, -0.0));
        var r = BitExact.compare(new double[]{0.0}, new double[]{-0.0});
        assertEquals(1, r.mismatches);
    }

    @Test
    void categoriesClassifyCorrectly() {
        // [match, gpu-cero/java-NZ, ambos-cero(match), diffNZ]
        double[] expected = {2.5, 7.0, 0.0, 4.0};
        double[] actual   = {2.5, 0.0, 0.0, 9.0};
        var r = BitExact.compare(expected, actual);
        assertFalse(r.isBitExact());
        assertEquals(2, r.matched);
        assertEquals(2, r.mismatches);
        assertEquals(1, r.actualZeroExpectedNonZero);
        assertEquals(1, r.bothZero);           // el match de ceros
        assertEquals(1, r.bothNonZeroButDifferent);
        assertEquals(1, r.firstMismatchIndex);
        assertEquals(7.0, r.expectedAtFirstMismatch);
        assertEquals(0.0, r.actualAtFirstMismatch);
    }

    @Test
    void ulpDistanceCountsRepresentableValuesInBetween() {
        double base = 1.0;
        double next = Math.nextUp(base);
        assertEquals(0, BitExact.ulpDistance(base, next));      // adyacentes
        double twoAway = Math.nextUp(next);
        assertEquals(1, BitExact.ulpDistance(base, twoAway));   // uno en medio
        assertEquals(-1, BitExact.ulpDistance(1.0, -1.0));      // signos opuestos
        assertEquals(-1, BitExact.ulpDistance(Double.NaN, 1.0));
    }

    @Test
    void floatUlpDistanceWorksForSplines() {
        float base = 1.0f;
        float next = Math.nextUp(base);
        assertEquals(0, BitExact.ulpDistance(base, next));
    }

    @Test
    void lengthMismatchThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> BitExact.compare(new double[3], new double[4]));
    }
}
