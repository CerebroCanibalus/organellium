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
        node = constantFold(node);
        node = identityEliminate(node);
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
}
