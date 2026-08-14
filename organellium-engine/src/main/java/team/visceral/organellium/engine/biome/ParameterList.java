package team.visceral.organellium.engine.biome;

import java.util.List;

/**
 * Port of MC's {@code Climate.ParameterList} (1.21.1) — the (ParameterPoint,
 * value) pairs with an {@link RTree} index. Verified against bytecode
 * 2026-08-12: findValue → findValueIndex → RTree.search with the node-distance
 * metric; findValueBruteForce scans the list.
 */
// [DELTA] — F8.1: ParameterList de Climate portado (índice de biomas).
public final class ParameterList<T> {

    private final List<RTree.Entry<T>> values;
    private final RTree<T> index;

    public ParameterList(List<RTree.Entry<T>> values) {
        this.values = values;
        this.index = RTree.create(values);
    }

    public List<RTree.Entry<T>> values() {
        return values;
    }

    /** MC {@code findValue(TargetPoint)} — the closest value via the R-tree. */
    public T findValue(TargetPoint target) {
        return findValueIndex(target);
    }

    /** MC {@code findValueBruteForce} — the closest value by linear scan. */
    public T findValueBruteForce(TargetPoint target) {
        long bestDistance = Long.MAX_VALUE;
        T best = null;
        for (RTree.Entry<T> entry : values) {
            long d = entry.point().fitness(target);
            if (d < bestDistance) {
                bestDistance = d;
                best = entry.value();
            }
        }
        return best;
    }

    public T findValueIndex(TargetPoint target) {
        return findValueIndex(target, (node, params) -> node.distance(params));
    }

    protected T findValueIndex(TargetPoint target, RTree.DistanceMetric<T> metric) {
        return index.search(target, metric);
    }
}
