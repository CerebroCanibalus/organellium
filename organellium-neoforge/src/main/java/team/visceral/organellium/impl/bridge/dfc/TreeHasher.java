package team.visceral.organellium.impl.bridge.dfc;

import team.visceral.organellium.impl.bridge.dfc.VanillaDfAst.*;

/**
 * Structural hash of a vanilla DF tree for compilation caching.
 * Uses FNV-1a for speed and distribution.
 *
 * <p>Key insight: the hash is based on the TREE STRUCTURE (node types + parameters),
 * NOT on chunk position or seed. Same router structure = same compiled class.</p>
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: hash estructural del árbol de DFs para compilation cache.
public final class TreeHasher {

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private TreeHasher() {
    }

    /** Hash an AST node tree (the primary hash method). */
    public static long hash(AstNode node) {
        if (node == null) return FNV_OFFSET;
        long h = FNV_OFFSET;
        h = hashNode(h, node);
        return h;
    }

    private static long hashNode(long h, AstNode node) {
        h = mix(h, node.getClass().getSimpleName().hashCode());

        if (node instanceof ConstantNode c) {
            h = mixDouble(h, c.value());
        } else if (node instanceof YClampedGradientNode y) {
            h = mix(h, y.fromY());
            h = mix(h, y.toY());
            h = mixDouble(h, y.fromValue());
            h = mixDouble(h, y.toValue());
        } else if (node instanceof NoiseNode n) {
            h = mixDouble(h, n.xzScale());
            h = mixDouble(h, n.yScale());
        } else if (node instanceof UnaryOpNode u) {
            h = mix(h, u.op().ordinal());
        } else if (node instanceof ClampNode cl) {
            h = mixDouble(h, cl.min());
            h = mixDouble(h, cl.max());
        } else if (node instanceof BinaryOpNode b) {
            h = mix(h, b.op().ordinal());
        } else if (node instanceof RangeChoiceNode r) {
            h = mixDouble(h, r.minInclusive());
            h = mixDouble(h, r.maxExclusive());
        } else if (node instanceof EndIslandNode e) {
            h = mix(h, Long.hashCode(e.seed()));
        } else if (node instanceof CacheMarkerNode cm) {
            h = mix(h, cm.vanillaCache().hashCode());
        } else if (node instanceof ShiftedNoiseNode sn) {
            h = mixDouble(h, sn.xzScale());
            h = mixDouble(h, sn.yScale());
        } else if (node instanceof SplineNode s) {
            if (s.splineDf() != null) {
                h = mix(h, System.identityHashCode(s.splineDf()));
            }
        }

        for (AstNode child : node.children()) {
            h = hashNode(h, child);
        }

        return h;
    }

    private static long mix(long h, int value) {
        h ^= value;
        h *= FNV_PRIME;
        return h;
    }

    private static long mixDouble(long h, double value) {
        long bits = Double.doubleToLongBits(value);
        h = mix(h, (int) (bits ^ (bits >>> 32)));
        h = mix(h, (int) (bits >>> 32));
        return h;
    }
}
