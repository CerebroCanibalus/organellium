package team.visceral.cytoplasm.parity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Round-trip exacto de literales hex C99 (compilador DF->CL y generadores). */
class HexLiteralTest {

    @Test
    void doubleHexRoundTripIsExact() {
        double[] values = {0.1, -64.0, 0.9, 1e-300, 3.141592653589793, -0.4583333333333333};
        for (double v : values) {
            String lit = HexLiteral.c99(v);
            double back = Double.parseDouble(lit);
            assertTrue(BitExact.equalsBits(v, back),
                    "round-trip roto para " + v + " -> " + lit + " -> " + back);
        }
    }

    @Test
    void floatHexRoundTripIsExact() {
        float[] values = {0.25f, -0.75f, 0.9f, 1234.5f};
        for (float v : values) {
            String lit = HexLiteral.c99(v);
            assertTrue(lit.endsWith("f"), "sufijo f faltante: " + lit);
            float back = Float.parseFloat(lit);
            assertEquals(Float.floatToRawIntBits(v), Float.floatToRawIntBits(back),
                    "round-trip roto para " + v);
        }
    }

    @Test
    void smartFallsBackToHexForNonIntegers() {
        // 3.5 NO es entero -> debe ir en hex exacto, no decimal.
        String lit = HexLiteral.smart(3.5);
        assertTrue(lit.startsWith("0x"), "esperaba hex para no-entero: " + lit);
        assertEquals(3.5, Double.parseDouble(lit));
    }

    @Test
    void smartWholeNumbersAreDecimal() {
        assertEquals("-64.0", HexLiteral.smart(-64.0));
        assertEquals("0.0", HexLiteral.smart(0.0));
    }

    @Test
    void rejectsNonFinite() {
        assertThrows(IllegalArgumentException.class, () -> HexLiteral.c99(Double.NaN));
        assertThrows(IllegalArgumentException.class,
                () -> HexLiteral.c99(Double.POSITIVE_INFINITY));
    }
}
