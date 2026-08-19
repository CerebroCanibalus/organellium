package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.VanillaDfAst.*;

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

    private VanillaTreeWalker() {
    }

    public static AstNode walk(DensityFunction df) {
        if (df == null) return null;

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

        // HolderHolder — wraps a Holder<DensityFunction>, unwrap it
        if (className.startsWith(DF_PREFIX + "HolderHolder")) {
            Object holder = invokeObject(df, "function");
            if (holder != null) {
                Object innerDf = invokeObject(holder, "value");
                if (innerDf instanceof DensityFunction inner) {
                    AstNode result = walk(inner);
                    System.err.println("[DFC] HolderHolder -> " +
                        (result != null ? result.getClass().getSimpleName() : "null") +
                        " inner=" + inner.getClass().getSimpleName());
                    return result;
                }
                System.err.println("[DFC] HolderHolder: value() returned " +
                    (innerDf == null ? "null" : innerDf.getClass().getName()));
            } else {
                System.err.println("[DFC] HolderHolder: function() returned null");
            }
        }

        // Unknown type
        System.err.println("[DFC Walker] Opaque: " + className);
        return new OpaqueNode(df);
    }

    private static AstNode walkMarker(DensityFunction df) {
        Object type = invokeObject(df, "type");
        DensityFunction wrapped = invokeDF(df, "wrapped");
        AstNode inner = walk(wrapped);
        if (inner == null) return null;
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
        DensityFunction child = invokeDF(df, "argument");
        AstNode childAst = walk(child);
        if (childAst == null) return null;
        UnaryOp op = switch (invokeObject(df, "type").toString()) {
            case "ABS" -> UnaryOp.ABS;
            case "SQUARE" -> UnaryOp.SQUARE;
            case "CUBE" -> UnaryOp.CUBE;
            case "HALF_NEGATIVE" -> UnaryOp.HALF_NEGATIVE;
            case "QUARTER_NEGATIVE" -> UnaryOp.QUARTER_NEGATIVE;
            case "SQUEEZE" -> UnaryOp.SQUEEZE;
            default -> null;
        };
        return op != null ? new UnaryOpNode(op, childAst) : new OpaqueNode(df);
    }

    private static AstNode walkClamp(DensityFunction df) {
        AstNode childAst = walk(invokeDF(df, "argument"));
        if (childAst == null) return null;
        return new ClampNode(invokeDouble(df, "minValue"), invokeDouble(df, "maxValue"), childAst);
    }

    private static AstNode walkAp2(DensityFunction df) {
        AstNode left = walk(invokeDF(df, "argument1"));
        AstNode right = walk(invokeDF(df, "argument2"));
        if (left == null || right == null) return null;
        BinaryOp op = switch (invokeObject(df, "type").toString()) {
            case "ADD" -> BinaryOp.ADD;
            case "MUL" -> BinaryOp.MUL;
            case "MIN" -> BinaryOp.MIN;
            case "MAX" -> BinaryOp.MAX;
            default -> null;
        };
        return op != null ? new BinaryOpNode(op, left, right) : new OpaqueNode(df);
    }

    private static AstNode walkMulOrAdd(DensityFunction df) {
        AstNode inputAst = walk(invokeDF(df, "input"));
        if (inputAst == null) return null;
        AstNode constNode = new ConstantNode(invokeDouble(df, "argument"));
        return switch (invokeObject(df, "type").toString()) {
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
        AstNode sx = walk(invokeDF(df, "shiftX"));
        AstNode sy = walk(invokeDF(df, "shiftY"));
        AstNode sz = walk(invokeDF(df, "shiftZ"));
        if (sx == null || sy == null || sz == null) return null;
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
        AstNode inputAst = walk(invokeDF(df, "input"));
        AstNode inRange = walk(invokeDF(df, "whenInRange"));
        AstNode outRange = walk(invokeDF(df, "whenOutOfRange"));
        if (inputAst == null || inRange == null || outRange == null) return null;
        return new RangeChoiceNode(inputAst, invokeDouble(df, "minInclusive"),
            invokeDouble(df, "maxExclusive"), inRange, outRange);
    }

    private static AstNode walkYClampedGradient(DensityFunction df) {
        return new YClampedGradientNode(invokeInt(df, "fromY"), invokeInt(df, "toY"),
            invokeDouble(df, "fromValue"), invokeDouble(df, "toValue"));
    }

    // === Reflection utilities ===

    private static DensityFunction invokeDF(DensityFunction df, String name) {
        try { return (DensityFunction) getMethod(df.getClass(), name).invoke(df); }
        catch (Exception e) { return null; }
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
