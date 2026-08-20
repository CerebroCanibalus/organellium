package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.VanillaDfAst.*;

import net.minecraft.core.Holder;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Walks a vanilla {@link DensityFunction} tree and builds an {@link AstNode} AST.
 *
 * <p><b>CRITICAL</b>: MC 1.21.1's {@code DensityFunctions} inner classes are ALL
 * package-private or protected. We use reflection to identify types by class name.</p>
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: walker del árbol de DFs vanilla → AST (reflection-based).
public final class VanillaTreeWalker {

    private static final Map<String, Method> METHOD_CACHE = new HashMap<>();
    private static final String DF_PREFIX = "net.minecraft.world.level.levelgen.DensityFunctions$";
    
    // F8.4.D.1: Diagnostic counters for OpaqueNode types
    private static final Map<String, Integer> OPAQUE_COUNTERS = new HashMap<>();
    private static int totalOpaque = 0;
    private static int totalWalked = 0;

    private VanillaTreeWalker() {
    }
    
    /**
     * Get diagnostic report of OpaqueNode types encountered during walking.
     */
    public static String getOpaqueReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("[DFC Walker Diagnostics]\n");
        sb.append("  Total nodes walked: ").append(totalWalked).append("\n");
        sb.append("  Total OpaqueNodes: ").append(totalOpaque).append("\n");
        if (!OPAQUE_COUNTERS.isEmpty()) {
            sb.append("  OpaqueNode types:\n");
            OPAQUE_COUNTERS.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> sb.append("    ").append(e.getKey()).append(": ").append(e.getValue()).append("\n"));
        }
        return sb.toString();
    }
    
    /**
     * Reset diagnostic counters.
     */
    public static void resetDiagnostics() {
        OPAQUE_COUNTERS.clear();
        totalOpaque = 0;
        totalWalked = 0;
    }

    public static AstNode walk(DensityFunction df) {
        if (df == null) return null;
        totalWalked++;

        String className = df.getClass().getName();

        if (className.startsWith(DF_PREFIX + "Marker")) return walkMarker(df);
        if (className.startsWith(DF_PREFIX + "Constant")) return new ConstantNode(invokeDouble(df, "value"));
        if (className.startsWith(DF_PREFIX + "Mapped")) return walkMapped(df);
        if (className.startsWith(DF_PREFIX + "Clamp")) return walkClamp(df);
        if (className.startsWith(DF_PREFIX + "Ap2")) return walkAp2(df);
        if (className.startsWith(DF_PREFIX + "MulOrAdd")) return walkMulOrAdd(df);
        if (className.startsWith(DF_PREFIX + "Noise")) return walkNoise(df);
        if (className.startsWith(DF_PREFIX + "ShiftedNoise")) return walkShiftedNoise(df);
        if (className.startsWith(DF_PREFIX + "ShiftA") || className.startsWith(DF_PREFIX + "ShiftB")) return walkShift(df);
        if (className.startsWith(DF_PREFIX + "RangeChoice")) return walkRangeChoice(df);
        if (className.startsWith(DF_PREFIX + "YClampedGradient")) return walkYClampedGradient(df);
        if (className.startsWith(DF_PREFIX + "EndIslandDensityFunction")) return new EndIslandNode(invokeLong(df, "seed"));
        if (className.startsWith(DF_PREFIX + "BlendDensity")) return walk(invokeDF(df, "input"));
        if (className.startsWith(DF_PREFIX + "BlendAlpha")) return new ConstantNode(1.0);
        if (className.startsWith(DF_PREFIX + "BlendOffset")) return new ConstantNode(0.0);
        if (className.startsWith(DF_PREFIX + "Spline")) return walkSpline(df);

        // HolderHolder — wraps a Holder<DensityFunction>, unwrap it
        if (className.startsWith(DF_PREFIX + "HolderHolder")) {
            Object holder = invokeObject(df, "function");
            if (holder != null) {
                Object innerDf = invokeObject(holder, "value");
                if (innerDf instanceof DensityFunction inner) {
                    return walk(inner);
                }
            }
        }

        // Unknown type — track for diagnostics
        totalOpaque++;
        OPAQUE_COUNTERS.merge(className, 1, Integer::sum);
        return new OpaqueNode(df);
    }

    private static AstNode walkMarker(DensityFunction df) {
        Object type = invokeObject(df, "type");
        DensityFunction wrapped = invokeDF(df, "wrapped");
        if (wrapped == null || type == null) return new OpaqueNode(df);
        AstNode inner = walkOrOpaque(wrapped);
        return switch (type.toString()) {
            case "Interpolated" -> new InterpolatedNode(df, inner);
            case "FlatCache" -> new FlatCacheNode(df, inner);
            case "Cache2D" -> new Cache2DNode(df, inner);
            case "CacheOnce" -> new CacheOnceNode(df, inner);
            case "CacheAllInCell" -> new CacheAllInCellNode(df, inner);
            default -> new OpaqueNode(df);
        };
    }

    private static AstNode walkMapped(DensityFunction df) {
        DensityFunction childDf = invokeDF(df, "input");
        if (childDf == null) return new OpaqueNode(df);
        Object typeObj = invokeObject(df, "type");
        if (typeObj == null) return new OpaqueNode(df);
        UnaryOp op = switch (typeObj.toString()) {
            case "ABS" -> UnaryOp.ABS;
            case "SQUARE" -> UnaryOp.SQUARE;
            case "CUBE" -> UnaryOp.CUBE;
            case "HALF_NEGATIVE" -> UnaryOp.HALF_NEGATIVE;
            case "QUARTER_NEGATIVE" -> UnaryOp.QUARTER_NEGATIVE;
            case "SQUEEZE" -> UnaryOp.SQUEEZE;
            default -> null;
        };
        if (op == null) return new OpaqueNode(df);
        AstNode childAst = walkOrOpaque(childDf);
        return new UnaryOpNode(op, childAst);
    }

    private static AstNode walkClamp(DensityFunction df) {
        DensityFunction childDf = invokeDF(df, "input");
        if (childDf == null) return new OpaqueNode(df);
        AstNode childAst = walkOrOpaque(childDf);
        return new ClampNode(invokeDouble(df, "minValue"), invokeDouble(df, "maxValue"), childAst);
    }

    private static AstNode walkAp2(DensityFunction df) {
        DensityFunction leftDf = invokeDF(df, "argument1");
        DensityFunction rightDf = invokeDF(df, "argument2");
        Object typeObj = invokeObject(df, "type");
        if (typeObj == null) return new OpaqueNode(df);
        BinaryOp op = switch (typeObj.toString()) {
            case "ADD" -> BinaryOp.ADD;
            case "MUL" -> BinaryOp.MUL;
            case "MIN" -> BinaryOp.MIN;
            case "MAX" -> BinaryOp.MAX;
            default -> null;
        };
        if (op == null) return new OpaqueNode(df);
        AstNode left = leftDf != null ? walkOrOpaque(leftDf) : new OpaqueNode(df);
        AstNode right = rightDf != null ? walkOrOpaque(rightDf) : new OpaqueNode(df);
        return new BinaryOpNode(op, left, right);
    }

    private static AstNode walkMulOrAdd(DensityFunction df) {
        DensityFunction inputDf = invokeDF(df, "input");
        if (inputDf == null) return new OpaqueNode(df);
        AstNode inputAst = walkOrOpaque(inputDf);
        AstNode constNode = new ConstantNode(invokeDouble(df, "argument"));
        Object typeObj = invokeObject(df, "type");
        if (typeObj == null) return new OpaqueNode(df);
        return switch (typeObj.toString()) {
            case "MUL" -> new BinaryOpNode(BinaryOp.MUL, inputAst, constNode);
            case "ADD" -> new BinaryOpNode(BinaryOp.ADD, inputAst, constNode);
            default -> new OpaqueNode(df);
        };
    }

    private static AstNode walkNoise(DensityFunction df) {
        Object noiseHolder = invokeObject(df, "noise");
        Object noise = invokeObject(noiseHolder, "noise");
        // noise is NormalNoise (NOT ImprovedNoise) — NormalNoise.getValue(x,y,z)
        return new NoiseNode(noise,
            invokeDouble(df, "xzScale"), invokeDouble(df, "yScale"));
    }

    private static AstNode walkShiftedNoise(DensityFunction df) {
        DensityFunction sxDf = invokeDF(df, "shiftX");
        DensityFunction syDf = invokeDF(df, "shiftY");
        DensityFunction szDf = invokeDF(df, "shiftZ");
        if (sxDf == null || syDf == null || szDf == null) return new OpaqueNode(df);
        AstNode sx = walkOrOpaque(sxDf);
        AstNode sy = walkOrOpaque(syDf);
        AstNode sz = walkOrOpaque(szDf);
        Object noiseHolder = invokeObject(df, "noise");
        Object noise = invokeObject(noiseHolder, "noise");
        return new ShiftedNoiseNode(sx, sy, sz,
            invokeDouble(df, "xzScale"), invokeDouble(df, "yScale"), noise);
    }

    private static AstNode walkShift(DensityFunction df) {
        Object noiseHolder = invokeObject(df, "noise");
        Object noise = invokeObject(noiseHolder, "noise");
        return new NoiseNode(noise, 256.0, 0.0);
    }

    private static AstNode walkRangeChoice(DensityFunction df) {
        DensityFunction inputDf = invokeDF(df, "input");
        DensityFunction inRangeDf = invokeDF(df, "whenInRange");
        DensityFunction outRangeDf = invokeDF(df, "whenOutOfRange");
        if (inputDf == null || inRangeDf == null || outRangeDf == null) return new OpaqueNode(df);
        AstNode inputAst = walkOrOpaque(inputDf);
        AstNode inRange = walkOrOpaque(inRangeDf);
        AstNode outRange = walkOrOpaque(outRangeDf);
        return new RangeChoiceNode(inputAst, invokeDouble(df, "minInclusive"),
            invokeDouble(df, "maxExclusive"), inRange, outRange);
    }

    private static AstNode walkYClampedGradient(DensityFunction df) {
        return new YClampedGradientNode(invokeInt(df, "fromY"), invokeInt(df, "toY"),
            invokeDouble(df, "fromValue"), invokeDouble(df, "toValue"));
    }

    private static AstNode walkSpline(DensityFunction df) {
        // DensityFunctions$Spline has field: CubicSpline<Point, Coordinate> spline()
        // CubicSpline.Multipoint has: Coordinate coordinate (wraps Holder<DensityFunction>)
        // We walk the coordinate's inner DF as the child; the CubicSpline structure
        // is inspected by the bytecode generator at codegen time.
        Object splineObj = invokeObject(df, "spline");
        if (splineObj == null) return new OpaqueNode(df);

        String splineClassName = splineObj.getClass().getName();
        AstNode coordinateAst = null;

        if (splineClassName.contains("Multipoint")) {
            // CubicSpline.Multipoint -> get coordinate -> get function -> unwrap Holder -> walk DF
            Object coordinate = invokeObject(splineObj, "coordinate");
            if (coordinate != null) {
                Object holder = invokeObject(coordinate, "function");
                if (holder != null) {
                    Object innerDf = invokeObject(holder, "value");
                    if (innerDf instanceof DensityFunction inner) {
                        coordinateAst = walkOrOpaque(inner);
                    }
                }
            }
        }
        // Constant spline: coordinateAst stays null → bytecode inlines the constant value

        return new SplineNode(coordinateAst, df);
    }

    // === Reflection utilities ===

    private static DensityFunction invokeDF(DensityFunction df, String name) {
        try {
            Object result = getMethod(df.getClass(), name).invoke(df);
            // Unwrap Holder<DensityFunction> if present (MC 1.21.1 uses Holders in some trees)
            if (result instanceof Holder<?> holder) {
                Object value = holder.value();
                if (value instanceof DensityFunction dfn) return dfn;
                return null;
            }
            if (result instanceof DensityFunction dfn) return dfn;
            return null;
        } catch (Exception e) { return null; }
    }

    /**
     * Walks a child DF, returning OpaqueNode if walk returns null.
     * Prevents null propagation from collapsing the entire tree.
     */
    private static AstNode walkOrOpaque(DensityFunction df) {
        if (df == null) return null;
        AstNode node = walk(df);
        return node != null ? node : new OpaqueNode(df);
    }

    private static Object invokeObject(Object obj, String name) {
        if (obj == null) return null;
        try { return getMethod(obj.getClass(), name).invoke(obj); }
        catch (Exception e) { return null; }
    }

    private static double invokeDouble(DensityFunction df, String name) {
        try {
            Object r = getMethod(df.getClass(), name).invoke(df);
            return r instanceof Number n ? n.doubleValue() : 0.0;
        } catch (Exception e) { return 0.0; }
    }

    private static int invokeInt(DensityFunction df, String name) {
        try {
            Object r = getMethod(df.getClass(), name).invoke(df);
            return r instanceof Number n ? n.intValue() : 0;
        } catch (Exception e) { return 0; }
    }

    private static long invokeLong(DensityFunction df, String name) {
        try {
            Object r = getMethod(df.getClass(), name).invoke(df);
            return r instanceof Number n ? n.longValue() : 0L;
        } catch (Exception e) { return 0L; }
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

    // === AST utilities ===

    public static int countNodes(AstNode node) {
        if (node == null) return 0;
        int count = 1;
        for (AstNode child : node.children()) count += countNodes(child);
        return count;
    }

    public static boolean hasOpaqueNodes(AstNode node) {
        if (node == null) return false;
        if (node instanceof OpaqueNode) return true;
        for (AstNode child : node.children()) {
            if (hasOpaqueNodes(child)) return true;
        }
        return false;
    }
}
