// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.scheduler;

import team.visceral.organellium.render.bridge.cauce.metrics.CauceLaneMetrics;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

// Enruta tareas a lanes por tipo (rebuild/sort), gestiona ciclo de vida de workers
// y cancela tareas obsoletas mediante CauceCancellationToken.
public final class CauceScheduler {
    private final Map<CauceLane, CauceLaneExecutor> executors;
    private volatile boolean started = false;

    public CauceScheduler() {
        Map<CauceLane, CauceLaneExecutor> map = new EnumMap<>(CauceLane.class);

        for (CauceLane lane : CauceLane.values()) {
            map.put(lane, new CauceLaneExecutor(lane));
        }

        this.executors = Collections.unmodifiableMap(map);
    }

    public synchronized void start() {
        if (this.started) {
            return;
        }

        this.started = true;
    }

    public void submit(CauceLane lane, Runnable task) {
        submit(lane, task, CauceLaneExecutor.Priority.NORMAL);
    }

    public void submit(CauceLane lane, Runnable task, CauceLaneExecutor.Priority priority) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        executor.submit(task, priority);
    }

    public <T> Future<T> submit(CauceLane lane, Callable<T> task) {
        return submit(lane, task, CauceLaneExecutor.Priority.NORMAL);
    }

    public <T> Future<T> submit(CauceLane lane, Callable<T> task, CauceLaneExecutor.Priority priority) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        return executor.submit(task, priority);
    }

    public CauceLaneMetrics metrics(CauceLane lane) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        return executor.snapshot();
    }

    public void setWorkers(CauceLane lane, int workers) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        executor.setWorkers(workers);
    }

    public void setCapacity(CauceLane lane, int capacity) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        executor.setCapacity(capacity);
    }

    public void resize(CauceLane lane, int workers, int capacity) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        executor.resize(workers, capacity);
    }

    public int workers(CauceLane lane) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        return executor.workers();
    }

    public int capacity(CauceLane lane) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        return executor.capacity();
    }

    /**
     * W8 BACKPRESSURE REAL: retorna cuántos tasks están realmente en vuelo
     * (procesando ahora + esperando en la PriorityBlockingQueue) para el lane.
     * Refleja la saturación real del worker pool, no la admission permisiva del semáforo.
     */
    public int inFlight(CauceLane lane) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            throw new IllegalArgumentException("Unknown lane: " + lane);
        }

        return executor.inFlight();
    }

    public Map<CauceLane, CauceLaneMetrics> snapshotMetrics() {
        Map<CauceLane, CauceLaneMetrics> snapshot = new EnumMap<>(CauceLane.class);

        for (var entry : this.executors.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().snapshot());
        }

        return Collections.unmodifiableMap(snapshot);
    }

    public synchronized void shutdown() {
        if (!this.started) {
            return;
        }

        this.started = false;

        for (CauceLaneExecutor executor : this.executors.values()) {
            executor.shutdown();
        }
    }

    public boolean isStarted() {
        return this.started;
    }

    // [DELTA] (2026-10-28) Cauce-V C1: espera de terminacion del carril (cierre ordenado). (u_u)
    public boolean awaitTermination(CauceLane lane, long timeout, java.util.concurrent.TimeUnit unit) {
        CauceLaneExecutor executor = this.executors.get(lane);

        if (executor == null) {
            return true;
        }

        return executor.awaitTermination(timeout, unit);
    }

    public boolean isShutdown() {
        return !this.started;
    }
}
