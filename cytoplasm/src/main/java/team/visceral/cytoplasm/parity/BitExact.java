// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.parity;

/**
 * [Cytoplasm] Utilidades de paridad BIT-EXACTA para double.
 *
 * <p>Convención de todo el proyecto (W-GPU, FastNoise, comparadores de dumps):
 * dos doubles son "iguales" si y solo si sus bits crudos coinciden
 * ({@link Double#doubleToRawLongBits}). Esto distingue +0.0/-0.0 y NaN payloads,
 * que es exactamente lo que exige la paridad con vanilla.
 */
public final class BitExact {

    private BitExact() {
    }

    /** Reporte inmutable del resultado de comparar dos series. */
    public static final class Report {
        public final int total;
        public final int matched;
        public final int mismatches;
        /** actual == 0.0 && expected != 0.0 — típico de kernels que no escriben. */
        public final int actualZeroExpectedNonZero;
        public final int bothZero;
        public final int bothNonZeroButDifferent;
        public final int firstMismatchIndex; // -1 si no hay
        public final double expectedAtFirstMismatch;
        public final double actualAtFirstMismatch;

        Report(int total, int matched, int mismatches,
               int actualZeroExpectedNonZero, int bothZero, int bothNonZeroButDifferent,
               int firstMismatchIndex, double e, double a) {
            this.total = total;
            this.matched = matched;
            this.mismatches = mismatches;
            this.actualZeroExpectedNonZero = actualZeroExpectedNonZero;
            this.bothZero = bothZero;
            this.bothNonZeroButDifferent = bothNonZeroButDifferent;
            this.firstMismatchIndex = firstMismatchIndex;
            this.expectedAtFirstMismatch = e;
            this.actualAtFirstMismatch = a;
        }

        public boolean isBitExact() {
            return mismatches == 0;
        }

        @Override
        public String toString() {
            if (isBitExact()) {
                return "BIT-EXACTO (" + total + "/" + total + ")";
            }
            return "mismatches=" + mismatches + "/" + total
                    + " [gpu0-javaNZ=" + actualZeroExpectedNonZero
                    + ", ambos0=" + bothZero
                    + ", diffNZ=" + bothNonZeroButDifferent + "]"
                    + " primero@" + firstMismatchIndex
                    + " java=" + expectedAtFirstMismatch
                    + " gpu=" + actualAtFirstMismatch;
        }
    }

    /**
     * Compara dos series bit a bit. Las longitudes deben coincidir.
     *
     * @throws IllegalArgumentException si las longitudes difieren
     */
    public static Report compare(double[] expected, double[] actual) {
        if (expected.length != actual.length) {
            throw new IllegalArgumentException(
                    "longitudes distintas: " + expected.length + " vs " + actual.length);
        }
        int matched = 0, mism = 0, aznz = 0, bothZ = 0, diffNZ = 0;
        int firstBad = -1;
        double eFirst = 0, aFirst = 0;
        for (int i = 0; i < expected.length; i++) {
            double e = expected[i];
            double a = actual[i];
            if (Double.doubleToRawLongBits(e) == Double.doubleToRawLongBits(a)) {
                matched++;
                if (e == 0.0) bothZ++;
            } else {
                mism++;
                if (firstBad < 0) {
                    firstBad = i;
                    eFirst = e;
                    aFirst = a;
                }
                boolean ez = e == 0.0;
                boolean az = a == 0.0;
                if (az && !ez) aznz++;
                else if (ez && az) bothZ++; // imposible aquí, claridad
                else diffNZ++;
            }
        }
        return new Report(expected.length, matched, mism, aznz, bothZ, diffNZ,
                firstBad, eFirst, aFirst);
    }

    /** true si ambos doubles tienen IDENTICOS bits crudos. */
    public static boolean equalsBits(double expected, double actual) {
        return Double.doubleToRawLongBits(expected) == Double.doubleToRawLongBits(actual);
    }

    /**
     * Distancia en ULPs entre dos doubles finitos del MISMO signo.
     * Devuelve -1 si los signos difieren o algún valor es NaN/Infinito
     * (la distancia ULP a través de cero no es lineal en bits).
     */
    public static long ulpDistance(double a, double b) {
        long ba = Double.doubleToRawLongBits(a);
        long bb = Double.doubleToRawLongBits(b);
        if (Double.isNaN(a) || Double.isNaN(b)
                || Double.isInfinite(a) || Double.isInfinite(b)
                || ((ba ^ bb) < 0)) {
            return -1;
        }
        long d = ba - bb;
        return Math.abs(d) - 1; // número de floats/doubles representables ENTRE ellos
    }

    /** Igual que {@link #ulpDistance(double, double)} para float (splines FP32). */
    public static long ulpDistance(float a, float b) {
        int ia = Float.floatToRawIntBits(a);
        int ib = Float.floatToRawIntBits(b);
        if (Float.isNaN(a) || Float.isNaN(b)
                || Float.isInfinite(a) || Float.isInfinite(b)
                || ((ia ^ ib) < 0)) {
            return -1;
        }
        return Math.abs((long) ia - (long) ib) - 1;
    }
}
