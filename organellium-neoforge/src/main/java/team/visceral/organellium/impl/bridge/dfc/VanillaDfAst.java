package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;
import java.util.List;

/**
 * AST representation of a vanilla density function tree.
 * Immutable, sealed hierarchy for exhaustive pattern matching.
 * Each node type maps 1:1 to a vanilla DF implementation class.
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: AST para el Density Function Compiler.
public final class VanillaDfAst {

    private VanillaDfAst() {
    }

    // === Root interface ===

    /** Base interface for all AST nodes. */
    public sealed interface AstNode permits
        ConstantNode, YClampedGradientNode, NoiseNode, ShiftedNoiseNode,
        UnaryOpNode, ClampNode, BinaryOpNode,
        RangeChoiceNode, EndIslandNode, SplineNode,
        CacheMarkerNode, OpaqueNode {

        default List<AstNode> children() { return List.of(); }
        double minValue();
        double maxValue();
    }

    // === Leaf nodes ===

    public record ConstantNode(double value) implements AstNode {
        @Override public double minValue() { return value; }
        @Override public double maxValue() { return value; }
        @Override public String toString() { return "Const(" + value + ")"; }
    }

    public record YClampedGradientNode(int fromY, int toY,
                                        double fromValue, double toValue) implements AstNode {
        @Override public double minValue() { return Math.min(fromValue, toValue); }
        @Override public double maxValue() { return Math.max(fromValue, toValue); }
        @Override public String toString() {
            return "YClampedGrad(" + fromY + "->" + toY + ", " + fromValue + "->" + toValue + ")";
        }
    }

    /** Noise evaluation — stores NormalNoise (has getValue(x,y,z)). */
    public record NoiseNode(Object noise,
                            double xzScale, double yScale) implements AstNode {
        @Override public double minValue() { return -Double.MAX_VALUE; }
        @Override public double maxValue() { return Double.MAX_VALUE; }
        @Override public String toString() {
            return "Noise(xz=" + xzScale + ", y=" + yScale + ")";
        }
    }

    public record ShiftedNoiseNode(AstNode shiftX, AstNode shiftY, AstNode shiftZ,
                                    double xzScale, double yScale,
                                    Object noise) implements AstNode {
        @Override public List<AstNode> children() { return List.of(shiftX, shiftY, shiftZ); }
        @Override public double minValue() { return -Double.MAX_VALUE; }
        @Override public double maxValue() { return Double.MAX_VALUE; }
        @Override public String toString() {
            return "ShiftedNoise(xz=" + xzScale + ", y=" + yScale + ")";
        }
    }

    // === Unary nodes ===

    public enum UnaryOp {
        ABS, SQUARE, CUBE, HALF_NEGATIVE, QUARTER_NEGATIVE, SQUEEZE;

        public double apply(double v) {
            return switch (this) {
                case ABS -> Math.abs(v);
                case SQUARE -> v * v;
                case CUBE -> v * v * v;
                case HALF_NEGATIVE -> v < 0 ? v * 2 : v;
                case QUARTER_NEGATIVE -> v < 0 ? v * 4 : v;
                case SQUEEZE -> {
                    double clamped = Math.max(-1, Math.min(1, v));
                    yield clamped / 2.0 - clamped * clamped * clamped / 24.0;
                }
            };
        }
    }

    public record UnaryOpNode(UnaryOp op, AstNode child) implements AstNode {
        @Override public List<AstNode> children() { return List.of(child); }
        @Override public double minValue() { return op == UnaryOp.ABS ? Math.max(0, child.minValue()) : -Double.MAX_VALUE; }
        @Override public double maxValue() { return Double.MAX_VALUE; }
        @Override public String toString() { return op + "(" + child + ")"; }
    }

    public record ClampNode(double min, double max, AstNode child) implements AstNode {
        @Override public List<AstNode> children() { return List.of(child); }
        @Override public double minValue() { return min; }
        @Override public double maxValue() { return max; }
        @Override public String toString() { return "Clamp(" + child + ", " + min + ", " + max + ")"; }
    }

    // === Binary nodes ===

    public enum BinaryOp {
        ADD, MUL, MIN, MAX;

        public double apply(double a, double b) {
            return switch (this) {
                case ADD -> a + b;
                case MUL -> a * b;
                case MIN -> Math.min(a, b);
                case MAX -> Math.max(a, b);
            };
        }
    }

    public record BinaryOpNode(BinaryOp op, AstNode left, AstNode right) implements AstNode {
        @Override public List<AstNode> children() { return List.of(left, right); }
        @Override public double minValue() {
            return switch (op) {
                case ADD -> left.minValue() + right.minValue();
                case MUL -> Math.min(
                    Math.min(left.minValue() * right.minValue(), left.minValue() * right.maxValue()),
                    Math.min(left.maxValue() * right.minValue(), left.maxValue() * right.maxValue()));
                case MIN -> Math.min(left.minValue(), right.minValue());
                case MAX -> Math.max(left.minValue(), right.minValue());
            };
        }
        @Override public double maxValue() {
            return switch (op) {
                case ADD -> left.maxValue() + right.maxValue();
                case MUL -> Math.max(
                    Math.max(left.minValue() * right.minValue(), left.minValue() * right.maxValue()),
                    Math.max(left.maxValue() * right.minValue(), left.maxValue() * right.maxValue()));
                case MIN -> Math.min(left.maxValue(), right.maxValue());
                case MAX -> Math.max(left.maxValue(), right.maxValue());
            };
        }
        @Override public String toString() { return op + "(" + left + ", " + right + ")"; }
    }

    // === Control flow ===

    public record RangeChoiceNode(AstNode input, double minInclusive, double maxExclusive,
                                   AstNode whenInRange, AstNode whenOutOfRange) implements AstNode {
        @Override public List<AstNode> children() { return List.of(input, whenInRange, whenOutOfRange); }
        @Override public double minValue() { return Math.min(whenInRange.minValue(), whenOutOfRange.minValue()); }
        @Override public double maxValue() { return Math.max(whenInRange.maxValue(), whenOutOfRange.maxValue()); }
        @Override public String toString() {
            return "RangeChoice(" + input + ", [" + minInclusive + "," + maxExclusive + "), " + whenInRange + ", " + whenOutOfRange + ")";
        }
    }

    // === Complex nodes ===

    public record EndIslandNode(long seed) implements AstNode {
        @Override public double minValue() { return -Double.MAX_VALUE; }
        @Override public double maxValue() { return Double.MAX_VALUE; }
        @Override public String toString() { return "EndIsland(" + seed + ")"; }
    }

    /**
     * Spline node — wraps a CubicSpline with its walked coordinate sub-DF.
     * The bytecode generator inspects the CubicSpline structure at generation time
     * to inline binary search + Hermite interpolation.
     */
    public record SplineNode(AstNode coordinateAst, Object splineDf) implements AstNode {
        @Override public List<AstNode> children() {
            return coordinateAst != null ? List.of(coordinateAst) : List.of();
        }
        @Override public double minValue() { return -Double.MAX_VALUE; }
        @Override public double maxValue() { return Double.MAX_VALUE; }
        @Override public String toString() { return "Spline(coordinate=" + coordinateAst + ")"; }
    }

    // === Cache marker nodes (CRITICAL — preserve vanilla caches) ===

    /**
     * Base interface for cache marker nodes that reference vanilla cache objects.
     * These nodes are the KEY innovation of our DFC — they call vanilla's cache
     * methods directly instead of replacing them.
     */
    public sealed interface CacheMarkerNode extends AstNode
            permits InterpolatedNode, CacheAllInCellNode, Cache2DNode, CacheOnceNode, FlatCacheNode {
        /** The vanilla cache instance (NoiseInterpolator, Cache2D, etc.). */
        Object vanillaCache();
        /** The wrapped DF (for tree walking). */
        AstNode inner();
    }

    /** Interpolated cache — trilinear interpolation within cells. */
    public record InterpolatedNode(Object vanillaCache, AstNode inner) implements CacheMarkerNode {
        @Override public List<AstNode> children() { return List.of(inner); }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public String toString() { return "Interpolated(" + inner + ")"; }
    }

    /** CacheAllInCell — pre-computed values for entire cell. */
    public record CacheAllInCellNode(Object vanillaCache, AstNode inner) implements CacheMarkerNode {
        @Override public List<AstNode> children() { return List.of(inner); }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public String toString() { return "CacheAllInCell(" + inner + ")"; }
    }

    /** Cache2D — per-column cache. */
    public record Cache2DNode(Object vanillaCache, AstNode inner) implements CacheMarkerNode {
        @Override public List<AstNode> children() { return List.of(inner); }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public String toString() { return "Cache2D(" + inner + ")"; }
    }

    /** CacheOnce — computed once per interpolation counter. */
    public record CacheOnceNode(Object vanillaCache, AstNode inner) implements CacheMarkerNode {
        @Override public List<AstNode> children() { return List.of(inner); }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public String toString() { return "CacheOnce(" + inner + ")"; }
    }

    /** FlatCache — 5x5 quart table. */
    public record FlatCacheNode(Object vanillaCache, AstNode inner) implements CacheMarkerNode {
        @Override public List<AstNode> children() { return List.of(inner); }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public String toString() { return "FlatCache(" + inner + ")"; }
    }

    // === Fallback ===

    /** Opaque node — wraps a vanilla DF that we can't decompose. */
    public record OpaqueNode(DensityFunction vanillaDf) implements AstNode {
        @Override public double minValue() { return vanillaDf.minValue(); }
        @Override public double maxValue() { return vanillaDf.maxValue(); }
        @Override public String toString() { return "Opaque(" + vanillaDf.getClass().getSimpleName() + ")"; }
    }
}
