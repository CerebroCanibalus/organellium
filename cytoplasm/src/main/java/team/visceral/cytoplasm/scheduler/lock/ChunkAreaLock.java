// [DELTA] Organellium (2026-09-18) - Module: cytoplasm - ADR 0006 paso 1.2b-2a
//
// Mecanismo de C2ME (c2me-base LockTokenImpl + ScheduledTask + runTaskWithLockRadius):
// una tarea declara los chunks que va a TOCAR (area (2r+1)^2 segun el
// blockStateWriteRadius del step) y solo corre cuando TODOS esos chunks estan
// libres. Adquisicion ATOMICA (all-or-nothing) para no deadlockear. Release al
// completar el future.
//
// Esto es lo que hace seguro paralelizar FEATURES: radius 1 -> area 3x3 ->
// vecinos solapados se serializan, lejanos paralelizan. SURFACE/CARVERS/NOISE
// tienen radius 0 -> lock de 1 chunk -> paralelismo total entre chunks.
//
// Puro Java (sin Minecraft) -> testeable con JUnit.

package team.visceral.cytoplasm.scheduler.lock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * ADR 0006 paso 1.2b-2a — locks por area de chunks.
 */
public final class ChunkAreaLock {

    private final Map<Long, Integer> held = new HashMap<>();
    private final Deque<Pending> waiters = new ArrayDeque<>();

    private static final class Pending {
        final long[] positions;
        final Supplier<CompletableFuture<?>> action;
        final CompletableFuture<Object> future;

        Pending(long[] positions, Supplier<CompletableFuture<?>> action,
                CompletableFuture<Object> future) {
            this.positions = positions;
            this.action = action;
            this.future = future;
        }
    }

    /** Variante {@code Void} de {@link #submitFuture}. */
    public CompletableFuture<Void> submit(long[] positions, Supplier<CompletableFuture<Void>> action) {
        return submitFuture(positions, action);
    }

    /**
     * Encola {@code action} para correr cuando TODOS los {@code positions} esten
     * libres. Si estan libres ya, corre inmediatamente.
     *
     * @return future que completa cuando la accion termina (y los locks se liberan)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> CompletableFuture<T> submitFuture(long[] positions,
                                                 Supplier<CompletableFuture<T>> action) {
        CompletableFuture<T> future = new CompletableFuture<>();
        boolean runNow;
        synchronized (this) {
            if (canAcquire(positions)) {
                acquire(positions);
                runNow = true;
            } else {
                waiters.add(new Pending(positions, (Supplier) action, (CompletableFuture) future));
                runNow = false;
            }
        }
        if (runNow) {
            run(positions, (Supplier) action, (CompletableFuture) future);
        }
        return future;
    }

    /** Numero de tareas esperando locks. */
    public synchronized int waiterCount() {
        return waiters.size();
    }

    // ---- internals ----

    private boolean canAcquire(long[] positions) {
        for (long p : positions) {
            if (held.getOrDefault(p, 0) > 0) {
                return false;
            }
        }
        return true;
    }

    private void acquire(long[] positions) {
        for (long p : positions) {
            held.merge(p, 1, Integer::sum);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void run(long[] positions, Supplier action, CompletableFuture future) {
        CompletableFuture work;
        try {
            work = (CompletableFuture) action.get();
        } catch (Throwable t) {
            release(positions);
            future.completeExceptionally(t);
            return;
        }
        if (work == null) {
            release(positions);
            future.complete(null);
            return;
        }
        work.whenComplete((value, error) -> {
            release(positions);
            if (error != null) {
                future.completeExceptionally((Throwable) error);
            } else {
                future.complete(value);
            }
        });
    }

    private void release(long[] positions) {
        List<Pending> toRun = new ArrayList<>();
        synchronized (this) {
            for (long p : positions) {
                Integer count = held.get(p);
                if (count == null) {
                    continue;
                }
                if (count <= 1) {
                    held.remove(p);
                } else {
                    held.put(p, count - 1);
                }
            }
            // Despertar waiters en FIFO a los que ya se les libero el area.
            Iterator<Pending> it = waiters.iterator();
            while (it.hasNext()) {
                Pending w = it.next();
                if (canAcquire(w.positions)) {
                    acquire(w.positions);
                    it.remove();
                    toRun.add(w);
                }
            }
        }
        for (Pending w : toRun) {
            run(w.positions, w.action, w.future);
        }
    }
}
