package team.visceral.organellium.engine.biome;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Port of MC's {@code Climate.RTree} (1.21.1) — the R-tree index that finds
 * the closest {@link ParameterPoint} to a {@link TargetPoint}.
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>{@code create} validates 7 dimensions, maps to leaves, builds with
 *       dimension = 7</li>
 *   <li>{@code build}: 1 child → itself; ≤6 → SubTree sorted by the current
 *       dimension; else tries every dimension (0..dimension-1), sorts,
 *       bucketizes and picks the lowest-cost split, then recurses with
 *       dimension+1 per bucket</li>
 *   <li>{@code bucketize}: bucket size = {@code 6^floor(log6(size-0.01))}
 *       (the largest power of 6 ≤ size)</li>
 *   <li>{@code cost} = sum of abs(max-min) spans</li>
 *   <li>{@code search} prunes children whose distance ≥ the current best;
 *       a {@code lastResult} cache (mutable — the engine is worker-local)</li>
 *   <li>{@code Node.distance} = sum of squared parameter distances (7D)</li>
 * </ul>
 */
// [DELTA] — F8.1: RTree de Climate portado (índice de biomas).
public final class RTree<T> {

    private static final int CHILDREN_PER_NODE = 6;
    private static final int DIMENSIONS = 7;

    private final Node<T> root;
    private Leaf<T> lastResult;

    private RTree(Node<T> root) {
        this.root = root;
    }

    public static <T> RTree<T> create(List<Entry<T>> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("Need at least one value to build the search tree.");
        }
        int dims = values.get(0).point().parameterSpace().size();
        if (dims != DIMENSIONS) {
            throw new IllegalStateException("Expected parameter space of " + DIMENSIONS
                    + " dimensions, got " + dims);
        }
        List<Leaf<T>> leaves = new ArrayList<>(values.size());
        for (Entry<T> value : values) {
            leaves.add(new Leaf<>(value.point(), value.value()));
        }
        return new RTree<>(build(dims, leaves));
    }

    public T search(TargetPoint target, DistanceMetric<T> metric) {
        long[] params = target.toParameterArray();
        Leaf<T> best = root.search(params, lastResult, metric);
        lastResult = best;
        return best.value;
    }

    /** MC {@code DistanceMetric} — distance from a node to the target array. */
    public interface DistanceMetric<T> {
        long distance(Node<T> node, long[] target);
    }

    /** MC {@code RTree$Node} — abstract node with a 7D parameter space. */
    public abstract static class Node<T> {

        protected final Parameter[] parameterSpace;

        protected Node(List<Parameter> parameterSpace) {
            this.parameterSpace = parameterSpace.toArray(new Parameter[0]);
        }

        protected abstract Leaf<T> search(long[] target, Leaf<T> best, DistanceMetric<T> metric);

        protected long distance(long[] target) {
            long d = 0;
            for (int i = 0; i < DIMENSIONS; i++) {
                long dist = parameterSpace[i].distance(target[i]);
                d += dist * dist;
            }
            return d;
        }
    }

    /** MC {@code RTree$Leaf} — a single value; search returns itself. */
    static final class Leaf<T> extends Node<T> {

        final T value;

        Leaf(ParameterPoint point, T value) {
            super(point.parameterSpace());
            this.value = value;
        }

        @Override
        protected Leaf<T> search(long[] target, Leaf<T> best, DistanceMetric<T> metric) {
            return this;
        }
    }

    /** MC {@code RTree$SubTree} — a group of children with pruned search. */
    static final class SubTree<T> extends Node<T> {

        final Node<T>[] children;

        SubTree(List<? extends Node<T>> children) {
            this(buildParameterSpace(children), children);
        }

        SubTree(List<Parameter> parameterSpace, List<? extends Node<T>> children) {
            super(parameterSpace);
            @SuppressWarnings("unchecked")
            Node<T>[] arr = children.toArray(new Node[0]);
            this.children = arr;
        }

        @Override
        protected Leaf<T> search(long[] target, Leaf<T> best, DistanceMetric<T> metric) {
            long bestDistance = best == null ? Long.MAX_VALUE : metric.distance(best, target);
            Leaf<T> result = best;
            for (Node<T> child : children) {
                long childDistance = metric.distance(child, target);
                if (bestDistance > childDistance) {
                    Leaf<T> candidate = child.search(target, result, metric);
                    long d = child == candidate ? childDistance : metric.distance(candidate, target);
                    if (bestDistance > d) {
                        bestDistance = d;
                        result = candidate;
                    }
                }
            }
            return result;
        }
    }

    /** The (point, value) pair of the index. */
    public record Entry<T>(ParameterPoint point, T value) {
    }

    private static <T> Node<T> build(int dimension, List<? extends Node<T>> children) {
        if (children.isEmpty()) {
            throw new IllegalStateException("Need at least one child to build a node");
        }
        if (children.size() == 1) {
            return children.get(0);
        }
        if (children.size() <= CHILDREN_PER_NODE) {
            children.sort(comparator(dimension, false));
            return new SubTree<>(children);
        }
        long bestCost = Long.MAX_VALUE;
        int bestDim = -1;
        List<SubTree<T>> best = null;
        for (int d = 0; d < dimension; d++) {
            sort(children, 1, d, false);
            List<SubTree<T>> buckets = bucketize(children);
            long cost = 0;
            for (SubTree<T> bucket : buckets) {
                cost += cost(bucket.parameterSpace);
            }
            if (cost < bestCost) {
                bestCost = cost;
                bestDim = d;
                best = buckets;
            }
        }
        sort(best, 1, bestDim, true);
        List<Node<T>> rebuilt = new ArrayList<>(best.size());
        for (SubTree<T> bucket : best) {
            rebuilt.add(build(dimension + 1, Arrays.asList(bucket.children)));
        }
        return new SubTree<>(rebuilt);
    }

    private static <T> void sort(List<? extends Node<T>> nodes, int start, int dimension, boolean reversed) {
        Comparator<Node<T>> comparator = comparator(dimension, reversed);
        for (int i = 1; i < start; i++) {
            comparator = comparator.thenComparing(comparator((i + dimension) % start, reversed));
        }
        nodes.sort(comparator);
    }

    private static <T> Comparator<Node<T>> comparator(int dimension, boolean reversed) {
        int dim = dimension % DIMENSIONS;
        return Comparator.comparingLong(node -> {
            Parameter p = node.parameterSpace[dim];
            long center = (p.min() + p.max()) / 2;
            return reversed ? Math.abs(center) : center;
        });
    }

    private static <T> List<SubTree<T>> bucketize(List<? extends Node<T>> nodes) {
        List<SubTree<T>> buckets = new ArrayList<>();
        int bucketSize = (int) Math.pow(6.0, Math.floor(Math.log((double) nodes.size() - 0.01) / Math.log(6.0)));
        List<Node<T>> current = new ArrayList<>();
        for (Node<T> node : nodes) {
            current.add(node);
            if (current.size() >= bucketSize) {
                buckets.add(new SubTree<>(current));
                current = new ArrayList<>();
            }
        }
        if (!current.isEmpty()) {
            buckets.add(new SubTree<>(current));
        }
        return buckets;
    }

    private static long cost(Parameter[] params) {
        long cost = 0;
        for (Parameter p : params) {
            cost += Math.abs(p.max() - p.min());
        }
        return cost;
    }

    static List<Parameter> buildParameterSpace(List<? extends Node<?>> nodes) {
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("SubTree needs at least one child");
        }
        List<Parameter> result = new ArrayList<>(DIMENSIONS);
        for (int i = 0; i < DIMENSIONS; i++) {
            result.add(null);
        }
        for (Node<?> node : nodes) {
            for (int i = 0; i < DIMENSIONS; i++) {
                Parameter p = result.get(i);
                result.set(i, p == null ? node.parameterSpace[i] : p.span(node.parameterSpace[i]));
            }
        }
        return result;
    }
}
