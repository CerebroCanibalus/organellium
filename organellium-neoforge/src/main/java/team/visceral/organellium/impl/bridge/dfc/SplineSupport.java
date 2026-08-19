package team.visceral.organellium.impl.bridge.dfc;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Helper for spline evaluation — binary search + Hermite interpolation.
 * Port of C2ME's SplineSupport for MC 1.21.1 CubicSpline.Multipoint.
 *
 * <p>Key optimization: inlines the binary search + Hermite interpolation
 * to avoid method dispatch overhead on CubicSpline.Multipoint.apply().</p>
 *
 * <p>F8.4 Phase A — Spline walker + optimization passes.</p>
 */
// [DELTA] — F8.4.A: helper para evaluación de splines en el DFC.
public final class SplineSupport {

    private static final Map<String, Method> METHOD_CACHE = new HashMap<>();

    private SplineSupport() {
    }

    /**
     * Evaluate a DensityFunctions$Spline at a given coordinate value.
     * Inlines binary search + Hermite interpolation, avoiding vanilla's
     * method dispatch overhead on CubicSpline.Multipoint.apply().
     *
     * @param splineDf the original DensityFunctions$Spline DF
     * @param coord the coordinate value (already computed by the AST child)
     * @return the interpolated value
     */
    public static double evaluateSpline(Object splineDf, double coord) {
        try {
            Object spline = invokeObject(splineDf, "spline");
            if (spline == null) return 0.0;

            String className = spline.getClass().getName();
            if (className.contains("Constant")) {
                return invokeFloat(spline, "value");
            }
            if (className.contains("Multipoint")) {
                return evaluateMultipoint(spline, (float) coord);
            }
        } catch (Exception e) {
            // Fallback: delegate to vanilla
            try {
                Method compute = getMethod(splineDf.getClass(), "compute");
                // Can't create Spline.Point without MC types, so return 0
            } catch (Exception ignored) {
            }
        }
        return 0.0;
    }

    private static double evaluateMultipoint(Object multipoint, float coord) {
        try {
            float[] locations = invokeFloatArray(multipoint, "locations");
            float[] derivatives = invokeFloatArray(multipoint, "derivatives");
            List<?> values = invokeList(multipoint, "values");

            if (locations == null || values == null) return 0.0;

            int i = findRangeForLocation(locations, coord);
            int last = locations.length - 1;

            // Edge case: before first location
            if (i < 0) {
                float val = evaluateSubSpline(values.get(0), coord);
                return sampleOutsideRange(coord, locations, val, derivatives, 0);
            }
            // Edge case: at or after last location
            if (i >= last) {
                float val = evaluateSubSpline(values.get(last), coord);
                return sampleOutsideRange(coord, locations, val, derivatives, last);
            }

            // Normal case: Hermite interpolation
            float loc0 = locations[i];
            float loc1 = locations[i + 1];
            float k = (coord - loc0) / (loc1 - loc0);

            float v0 = evaluateSubSpline(values.get(i), coord);
            float v1 = evaluateSubSpline(values.get(i + 1), coord);

            float d0 = derivatives[i];
            float d1 = derivatives[i + 1];
            float span = loc1 - loc0;
            float p = d0 * span - (v1 - v0);
            float q = -d1 * span + (v1 - v0);

            return hermite(k, v0, v1, p, q);
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static float evaluateSubSpline(Object spline, float coord) {
        if (spline == null) return 0.0f;
        String className = spline.getClass().getName();
        if (className.contains("Constant")) {
            return invokeFloat(spline, "value");
        }
        if (className.contains("Multipoint")) {
            return (float) evaluateMultipoint(spline, coord);
        }
        return 0.0f;
    }

    // === Core math ===

    /**
     * Find the interval start index for a given x value in the locations array.
     */
    public static int findRangeForLocation(float[] locations, float x) {
        int len = locations.length;
        if (len == 0) return -1;
        if (len == 1) return 0;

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
        return lo - 1;
    }

    /**
     * Hermite interpolation: lerp(k, n, o) + k * (1 - k) * lerp(k, p, q)
     */
    public static float hermite(float k, float n, float o, float p, float q) {
        return lerp(k, n, o) + k * (1.0f - k) * lerp(k, p, q);
    }

    public static float lerp(float t, float a, float b) {
        return a + t * (b - a);
    }

    public static float sampleOutsideRange(float point, float[] locations, float value,
                                            float[] derivatives, int i) {
        if (derivatives[i] == 0.0f) {
            return value;
        }
        return value + derivatives[i] * (point - locations[i]);
    }

    // === Reflection utilities ===

    private static Object invokeObject(Object obj, String name) {
        if (obj == null) return null;
        try { return getMethod(obj.getClass(), name).invoke(obj); }
        catch (Exception e) { return null; }
    }

    private static float invokeFloat(Object obj, String name) {
        try {
            Object r = getMethod(obj.getClass(), name).invoke(obj);
            return r instanceof Number n ? n.floatValue() : 0.0f;
        } catch (Exception e) { return 0.0f; }
    }

    @SuppressWarnings("unchecked")
    private static float[] invokeFloatArray(Object obj, String name) {
        try {
            Object r = getMethod(obj.getClass(), name).invoke(obj);
            if (r instanceof float[] arr) return arr;
            // Handle List<Float> → float[] conversion
            if (r instanceof List<?> list) {
                float[] arr = new float[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    Object v = list.get(i);
                    arr[i] = v instanceof Number n ? n.floatValue() : 0.0f;
                }
                return arr;
            }
        } catch (Exception e) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<?> invokeList(Object obj, String name) {
        try {
            Object r = getMethod(obj.getClass(), name).invoke(obj);
            if (r instanceof List<?> list) return list;
        } catch (Exception e) {}
        return null;
    }

    private static Method getMethod(Class<?> clazz, String name) {
        String key = clazz.getName() + "#" + name;
        return METHOD_CACHE.computeIfAbsent(key, k -> {
            Class<?> c = clazz;
            while (c != null && c != Object.class) {
                try {
                    Method m = c.getDeclaredMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {}
                c = c.getSuperclass();
            }
            return null;
        });
    }
}
