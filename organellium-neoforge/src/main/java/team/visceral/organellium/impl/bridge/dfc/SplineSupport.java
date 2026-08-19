package team.visceral.organellium.impl.bridge.dfc;

/**
 * Helper for spline evaluation — binary search + Hermite interpolation.
 * Port of C2ME's SplineSupport (28 LOC) for MC 1.21.1 CubicSpline.Multipoint.
 *
 * <p>F8.4 Phase A — Spline walker + optimization passes.</p>
 */
// [DELTA] — F8.4.A: helper para evaluación de splines en el DFC.
public final class SplineSupport {

    private SplineSupport() {
    }

    /**
     * Find the interval start index for a given x value in the locations array.
     * Equivalent to Mth.binarySearch(0, len, x < locations[i]) - 1 in vanilla.
     *
     * @param locations sorted float array of spline locations
     * @param x the coordinate value to search for
     * @return the interval index, or -1 if x is before the first location
     */
    public static int findRangeForLocation(float[] locations, float x) {
        int len = locations.length;
        if (len == 0) return -1;
        if (len == 1) return 0;

        // Binary search: find the largest i where locations[i] <= x
        int lo = 0;
        int hi = len;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (x < locations[mid]) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        // lo is the first index where locations[lo] > x
        // We want the interval start: lo - 1
        return lo - 1;
    }

    /**
     * Hermite interpolation within a spline interval.
     * Port of vanilla's CubicSpline.Multipoint.apply() interpolation.
     *
     * @param k normalized position within interval [0, 1]
     * @param n value at start of interval
     * @param o value at end of interval
     * @param p derivative-adjusted term at start
     * @param q derivative-adjusted term at end
     * @return interpolated value
     */
    public static float hermite(float k, float n, float o, float p, float q) {
        // Mth.lerp(k, n, o) + k * (1 - k) * Mth.lerp(k, p, q)
        return lerp(k, n, o) + k * (1.0f - k) * lerp(k, p, q);
    }

    /**
     * Linear interpolation — MathHelper.lerp equivalent.
     */
    public static float lerp(float t, float a, float b) {
        return a + t * (b - a);
    }

    /**
     * Linear extension outside the spline range.
     * If derivative is 0, returns the edge value; otherwise extrapolates linearly.
     *
     * @param point the coordinate value
     * @param locations the locations array
     * @param value the edge value
     * @param derivatives the derivatives array
     * @param i the edge index
     * @return extrapolated or edge value
     */
    public static float sampleOutsideRange(float point, float[] locations, float value,
                                            float[] derivatives, int i) {
        if (derivatives[i] == 0.0f) {
            return value;
        }
        return value + derivatives[i] * (point - locations[i]);
    }
}
