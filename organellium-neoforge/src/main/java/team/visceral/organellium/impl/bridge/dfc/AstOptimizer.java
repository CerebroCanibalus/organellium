package team.visceral.organellium.impl.bridge.dfc;

import team.visceral.organellium.impl.bridge.dfc.VanillaDfAst.*;

/**
 * AST optimization passes — constant folding, identity elimination, dead code removal.
 * Runs on the AST after walking and before bytecode generation.
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: optimizador de AST para el DFC.
public final class AstOptimizer {

    private AstOptimizer() {
    }

    /** Run all optimization passes. */
    public static AstNode optimize(AstNode node) {
        if (node == null) return null;
        // Iterate until convergence
        AstNode prev;
        do {
            prev = node;
            node = constantFold(node);
            node = identityEliminate(node);
            node = branchEliminate(node);
            node = shortCircuitMinMax(node);
        } while (node != prev && !node.equals(prev));
        return node;
    }

    /** Constant folding: evaluate operations on constant children. */
    private static AstNode constantFold(AstNode node) {
        if (node == null) return null;

        // Recurse children first (bottom-up)
        node = switch (node) {
            case UnaryOpNode u -> new UnaryOpNode(u.op(), constantFold(u.child()));
            case ClampNode c -> new ClampNode(c.min(), c.max(), constantFold(c.child()));
            case BinaryOpNode b -> new BinaryOpNode(b.op(), constantFold(b.left()), constantFold(b.right()));
            case RangeChoiceNode r -> new RangeChoiceNode(
                constantFold(r.input()), r.minInclusive(), r.maxExclusive(),
                constantFold(r.whenInRange()), constantFold(r.whenOutOfRange()));
            case ShiftedNoiseNode sn -> new ShiftedNoiseNode(
                constantFold(sn.shiftX()), constantFold(sn.shiftY()), constantFold(sn.shiftZ()),
                sn.xzScale(), sn.yScale(), sn.noise());
            case InterpolatedNode i -> new InterpolatedNode(i.vanillaCache(), constantFold(i.inner()));
            case CacheAllInCellNode c -> new CacheAllInCellNode(c.vanillaCache(), constantFold(c.inner()));
            case Cache2DNode c -> new Cache2DNode(c.vanillaCache(), constantFold(c.inner()));
            case CacheOnceNode c -> new CacheOnceNode(c.vanillaCache(), constantFold(c.inner()));
            case FlatCacheNode f -> new FlatCacheNode(f.vanillaCache(), constantFold(f.inner()));
            case SplineNode s -> new SplineNode(constantFold(s.coordinateAst()), s.splineDf());
            default -> node;
        };

        // Now fold this node
        if (node instanceof UnaryOpNode u && u.child() instanceof ConstantNode c) {
            return new ConstantNode(u.op().apply(c.value()));
        }
        if (node instanceof ClampNode cl && cl.child() instanceof ConstantNode c) {
            return new ConstantNode(Math.max(cl.min(), Math.min(cl.max(), c.value())));
        }
        if (node instanceof BinaryOpNode b && b.left() instanceof ConstantNode l && b.right() instanceof ConstantNode r) {
            return new ConstantNode(b.op().apply(l.value(), r.value()));
        }

        return node;
    }

    /** Identity elimination: remove no-op operations. */
    private static AstNode identityEliminate(AstNode node) {
        if (node == null) return null;

        // Recurse children first (bottom-up)
        node = switch (node) {
            case UnaryOpNode u -> new UnaryOpNode(u.op(), identityEliminate(u.child()));
            case ClampNode c -> new ClampNode(c.min(), c.max(), identityEliminate(c.child()));
            case BinaryOpNode b -> new BinaryOpNode(b.op(), identityEliminate(b.left()), identityEliminate(b.right()));
            case RangeChoiceNode r -> new RangeChoiceNode(
                identityEliminate(r.input()), r.minInclusive(), r.maxExclusive(),
                identityEliminate(r.whenInRange()), identityEliminate(r.whenOutOfRange()));
            case ShiftedNoiseNode sn -> new ShiftedNoiseNode(
                identityEliminate(sn.shiftX()), identityEliminate(sn.shiftY()), identityEliminate(sn.shiftZ()),
                sn.xzScale(), sn.yScale(), sn.noise());
            case InterpolatedNode i -> new InterpolatedNode(i.vanillaCache(), identityEliminate(i.inner()));
            case CacheAllInCellNode c -> new CacheAllInCellNode(c.vanillaCache(), identityEliminate(c.inner()));
            case Cache2DNode c -> new Cache2DNode(c.vanillaCache(), identityEliminate(c.inner()));
            case CacheOnceNode c -> new CacheOnceNode(c.vanillaCache(), identityEliminate(c.inner()));
            case FlatCacheNode f -> new FlatCacheNode(f.vanillaCache(), identityEliminate(f.inner()));
            case SplineNode s -> new SplineNode(identityEliminate(s.coordinateAst()), s.splineDf());
            default -> node;
        };

        if (node instanceof BinaryOpNode b) {
            // ADD x 0 -> x
            if (b.op() == BinaryOp.ADD && b.right() instanceof ConstantNode c && c.value() == 0.0) {
                return b.left();
            }
            if (b.op() == BinaryOp.ADD && b.left() instanceof ConstantNode c && c.value() == 0.0) {
                return b.right();
            }
            // MUL x 1 -> x
            if (b.op() == BinaryOp.MUL && b.right() instanceof ConstantNode c && c.value() == 1.0) {
                return b.left();
            }
            if (b.op() == BinaryOp.MUL && b.left() instanceof ConstantNode c && c.value() == 1.0) {
                return b.right();
            }
            // MUL x 0 -> 0
            if (b.op() == BinaryOp.MUL && (b.right() instanceof ConstantNode c && c.value() == 0.0
                    || b.left() instanceof ConstantNode c2 && c2.value() == 0.0)) {
                return new ConstantNode(0.0);
            }
        }

        return node;
    }

    /**
     * BranchElimination: RangeChoice with constant input → pick the winning branch.
     * If whenInRange == whenOutOfRange → replace with input (no branch needed).
     */
    private static AstNode branchEliminate(AstNode node) {
        if (node == null) return null;

        // Recurse children first (bottom-up)
        node = switch (node) {
            case UnaryOpNode u -> new UnaryOpNode(u.op(), branchEliminate(u.child()));
            case ClampNode c -> new ClampNode(c.min(), c.max(), branchEliminate(c.child()));
            case BinaryOpNode b -> new BinaryOpNode(b.op(), branchEliminate(b.left()), branchEliminate(b.right()));
            case RangeChoiceNode r -> {
                AstNode input = branchEliminate(r.input());
                AstNode inRange = branchEliminate(r.whenInRange());
                AstNode outRange = branchEliminate(r.whenOutOfRange());
                yield new RangeChoiceNode(input, r.minInclusive(), r.maxExclusive(), inRange, outRange);
            }
            case ShiftedNoiseNode sn -> new ShiftedNoiseNode(
                branchEliminate(sn.shiftX()), branchEliminate(sn.shiftY()), branchEliminate(sn.shiftZ()),
                sn.xzScale(), sn.yScale(), sn.noise());
            case InterpolatedNode i -> new InterpolatedNode(i.vanillaCache(), branchEliminate(i.inner()));
            case CacheAllInCellNode c -> new CacheAllInCellNode(c.vanillaCache(), branchEliminate(c.inner()));
            case Cache2DNode c -> new Cache2DNode(c.vanillaCache(), branchEliminate(c.inner()));
            case CacheOnceNode c -> new CacheOnceNode(c.vanillaCache(), branchEliminate(c.inner()));
            case FlatCacheNode f -> new FlatCacheNode(f.vanillaCache(), branchEliminate(f.inner()));
            case SplineNode s -> new SplineNode(branchEliminate(s.coordinateAst()), s.splineDf());
            default -> node;
        };

        // RangeChoice with constant input → pick the branch at compile time
        if (node instanceof RangeChoiceNode r && r.input() instanceof ConstantNode c) {
            double v = c.value();
            if (v >= r.minInclusive() && v < r.maxExclusive()) {
                return r.whenInRange();
            } else {
                return r.whenOutOfRange();
            }
        }

        // RangeChoice with identical branches → eliminate the branch
        if (node instanceof RangeChoiceNode r) {
            if (r.whenInRange().equals(r.whenOutOfRange())) {
                return r.whenInRange();
            }
        }

        return node;
    }

    /**
     * Short-circuit Min/Max: if minValue() >= 0 for one operand,
     * Math.min(a, b) with a >= 0 can skip the comparison in some cases.
     * More practically: if one operand's range is entirely >= 0 and the other's is too,
     * we can sometimes eliminate the Min/Max.
     *
     * Simplified version: MIN(ConstantNode, x) where constant >= maxValue(x) → x
     *                   MAX(ConstantNode, x) where constant <= minValue(x) → x
     */
    private static AstNode shortCircuitMinMax(AstNode node) {
        if (node == null) return null;

        // Recurse children first (bottom-up)
        node = switch (node) {
            case UnaryOpNode u -> new UnaryOpNode(u.op(), shortCircuitMinMax(u.child()));
            case ClampNode c -> new ClampNode(c.min(), c.max(), shortCircuitMinMax(c.child()));
            case BinaryOpNode b -> new BinaryOpNode(b.op(), shortCircuitMinMax(b.left()), shortCircuitMinMax(b.right()));
            case RangeChoiceNode r -> new RangeChoiceNode(
                shortCircuitMinMax(r.input()), r.minInclusive(), r.maxExclusive(),
                shortCircuitMinMax(r.whenInRange()), shortCircuitMinMax(r.whenOutOfRange()));
            case ShiftedNoiseNode sn -> new ShiftedNoiseNode(
                shortCircuitMinMax(sn.shiftX()), shortCircuitMinMax(sn.shiftY()), shortCircuitMinMax(sn.shiftZ()),
                sn.xzScale(), sn.yScale(), sn.noise());
            case InterpolatedNode i -> new InterpolatedNode(i.vanillaCache(), shortCircuitMinMax(i.inner()));
            case CacheAllInCellNode c -> new CacheAllInCellNode(c.vanillaCache(), shortCircuitMinMax(c.inner()));
            case Cache2DNode c -> new Cache2DNode(c.vanillaCache(), shortCircuitMinMax(c.inner()));
            case CacheOnceNode c -> new CacheOnceNode(c.vanillaCache(), shortCircuitMinMax(c.inner()));
            case FlatCacheNode f -> new FlatCacheNode(f.vanillaCache(), shortCircuitMinMax(f.inner()));
            case SplineNode s -> new SplineNode(shortCircuitMinMax(s.coordinateAst()), s.splineDf());
            default -> node;
        };

        if (node instanceof BinaryOpNode b && b.left() instanceof ConstantNode c) {
            // MIN(const, x) where const >= x.maxValue() → x
            if (b.op() == BinaryOp.MIN && c.value() >= b.right().maxValue()) {
                return b.right();
            }
            // MAX(const, x) where const <= x.minValue() → x
            if (b.op() == BinaryOp.MAX && c.value() <= b.right().minValue()) {
                return b.right();
            }
        }
        if (node instanceof BinaryOpNode b && b.right() instanceof ConstantNode c) {
            // MIN(x, const) where const >= x.maxValue() → x
            if (b.op() == BinaryOp.MIN && c.value() >= b.left().maxValue()) {
                return b.left();
            }
            // MAX(x, const) where const <= x.minValue() → x
            if (b.op() == BinaryOp.MAX && c.value() <= b.left().minValue()) {
                return b.left();
            }
        }

        return node;
    }
}
