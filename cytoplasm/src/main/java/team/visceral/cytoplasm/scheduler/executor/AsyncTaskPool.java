// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.executor;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Supplier;

/**
 * Lock-free object pool for {@link AsyncTask} instances, designed for the
 * FASE 1.B scheduler hot path.
 *
 * <p>Tasks are allocated by a {@link Supplier} factory when the pool is
 * empty, and returned to the pool when the work is done. This keeps the
 * executor's steady-state allocation rate at zero — every submit/obtain
 * pair reuses the same instance.</p>
 *
 * <p>Thread-safe via {@link ArrayDeque} guarded by synchronized blocks
 * (the pool is only touched on submit / completion, never on the hot path
 * between scheduling and execution).</p>
 *
 * <p>Inspired by FlowSched's {@code SimpleObjectPool} but without the
 * generic factory interface (we only pool one type here — the task).</p>
 *
 * @param <T> the task type pooled
 */
public class AsyncTaskPool<T extends AsyncTask> {

    private final Supplier<T> factory;
    private final Deque<T> free;
    private final int maxCapacity;
    /** Approximate count of allocated instances (free + in-flight). */
    private int allocated;

    /**
     * @param factory     creates a new instance when the pool is empty
     * @param initialSize number of instances to pre-allocate
     * @param maxCapacity hard cap on total instances (free + in-flight);
     *                    beyond this, {@link #obtain} returns null instead
     *                    of allocating. Use {@link Integer#MAX_VALUE} for
     *                    "unbounded".
     */
    public AsyncTaskPool(Supplier<T> factory, int initialSize, int maxCapacity) {
        if (factory == null) {
            throw new NullPointerException("factory");
        }
        if (initialSize < 0 || maxCapacity < 1) {
            throw new IllegalArgumentException("initialSize=" + initialSize + " maxCapacity=" + maxCapacity);
        }
        this.factory = factory;
        this.maxCapacity = maxCapacity;
        this.free = new ArrayDeque<>(initialSize);
        for (int i = 0; i < initialSize; i++) {
            free.add(factory.get());
            allocated++;
        }
    }

    /**
     * Acquires a task instance, resetting its fields. Returns {@code null}
     * when the pool is at capacity (caller should drop the work or back off).
     */
    public T obtain(Object key, int priority, AsyncTask.Lane lane) {
        T instance;
        synchronized (this) {
            instance = free.pollFirst();
            if (instance == null) {
                if (allocated >= maxCapacity) {
                    return null;
                }
                allocated++;
                instance = factory.get();
            }
        }
        instance.reset(key, priority, lane);
        return instance;
    }

    /** Returns a task instance to the pool for reuse. */
    public void release(T task) {
        if (task == null) {
            return;
        }
        synchronized (this) {
            // Cap the free list — extra instances above the cap are let go
            // for GC. This keeps memory bounded when load drops.
            if (free.size() < maxCapacity) {
                free.addFirst(task);
            } else {
                allocated--;
            }
        }
    }

    /** Number of free instances currently available. Approximate. */
    public synchronized int freeSize() {
        return free.size();
    }

    /** Number of allocated instances (free + in-flight). Approximate. */
    public synchronized int allocatedSize() {
        return allocated;
    }
}