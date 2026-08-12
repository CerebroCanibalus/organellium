package team.visceral.cytoplasm.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * A generic directed acyclic graph of tasks with dependencies — the foundation for
 * the Organellium Engine chunk scheduler (F8).
 *
 * <p>Chunk worldgen is a status-advancing DAG: a chunk at {@code NOISE} depends on
 * neighbours reaching a certain status, and its own {@code FEATURES} phase depends on
 * it reaching {@code SURFACE}. This class models the generic shape; the engine maps
 * {@code ChunkStatus} phases onto it.</p>
 *
 * <p>Pure logic, no Minecraft dependency, no executor (execution strategy is the caller's
 * concern — the engine will plug this into its worker pool).</p>
 */
// [DELTA] — Cytoplasm: task graph genérico (base Engine F8).
public class TaskGraph<T> {

    /** A task node with a payload and zero or more dependencies (by task key). */
    public static final class Node<T> {
        private final Object key;
        private final T payload;
        private final List<Object> dependencies = new ArrayList<>();
        private boolean done;

        Node(Object key, T payload) {
            this.key = key;
            this.payload = payload;
        }

        public Object key() {
            return key;
        }

        public T payload() {
            return payload;
        }

        /** Dependency keys; a task may only run once all are marked done. */
        public List<Object> dependencies() {
            return Collections.unmodifiableList(dependencies);
        }

        public boolean isDone() {
            return done;
        }

        void addDependency(Object depKey) {
            dependencies.add(depKey);
        }
    }

    private final IdentityHashMap<Object, Node<T>> nodes = new IdentityHashMap<>();

    /**
     * Adds or returns the node for a key with the given payload.
     * If the node already exists, the existing payload is kept.
     */
    public Node<T> node(Object key, T payload) {
        return nodes.computeIfAbsent(key, k -> new Node<>(key, payload));
    }

    /**
     * Adds a directed edge {@code dependent → dependency}: {@code dependent} cannot run
     * until {@code dependency} is done. Both nodes are created on demand.
     */
    public void dependsOn(Object dependentKey, Object dependencyKey) {
        node(dependentKey, null).addDependency(dependencyKey);
        node(dependencyKey, null);
    }

    /**
     * Returns the keys of all tasks whose dependencies are satisfied and that are not
     * yet done — the set that may run next.
     */
    public List<Object> readyTasks() {
        List<Object> ready = new ArrayList<>();
        for (Node<T> node : nodes.values()) {
            if (node.isDone()) {
                continue;
            }
            boolean satisfied = true;
            for (Object dep : node.dependencies()) {
                Node<T> depNode = nodes.get(dep);
                if (depNode == null || !depNode.isDone()) {
                    satisfied = false;
                    break;
                }
            }
            if (satisfied) {
                ready.add(node.key());
            }
        }
        return ready;
    }

    /** Marks a task done, potentially unblocking its dependents. */
    public void markDone(Object key) {
        Node<T> node = nodes.get(key);
        if (node == null) {
            throw new IllegalArgumentException("No such task: " + key);
        }
        node.done = true;
    }

    public boolean isDone(Object key) {
        Node<T> node = nodes.get(key);
        return node != null && node.isDone();
    }

    /** Number of task nodes. */
    public int size() {
        return nodes.size();
    }

    /** All nodes (unmodifiable view of values). */
    public Set<Node<T>> nodes() {
        return Collections.unmodifiableSet(java.util.Set.copyOf(nodes.values()));
    }

    public void clear() {
        nodes.clear();
    }
}
