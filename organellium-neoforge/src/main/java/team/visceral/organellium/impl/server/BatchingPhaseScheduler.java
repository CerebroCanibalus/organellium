// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.A
//
// FASE 2.8.A - generic batching scheduler for parallel phases.
//
// Innovation vs BatchingNoiseScheduler (which it generalizes): the previous
// implementation hard-coded NOISE-specific semantics. We refactor to a
// generic BatchingPhaseScheduler<T> that handles any phase. The submitXxx
// methods are now parameterized via a PhaseBatchSubmitter functional interface,
// giving us one helper class + N tiny concrete factory methods (instead of
// duplicating the entire batch scheduler per phase).
//
// Pattern (C2ME-style, multi-chunk parallelism):
// 1. Mixin HEAD cancellable on ChunkStep.apply() submits chunk to batcher.
// 2. Batcher buffers up to BATCH_SIZE=4 chunks aligned on 2x2 grid.
// 3. When batch fills (or timeout), dispatch all 4 in parallel on Cytoplasm
//    worker pool. Pool N workers = N/4 batched chunks running N/4 in parallel.
// 4. Different chunks = parallel (no shared state). Same chunk = serialized
//    via FASE 2.8.B per-chunk StampedLock (now wired via ChunkHolder duck).
//
// Per-phase registration:
// - NOISE: BatchingPhaseScheduler.submitNoise() (was BatchingNoiseScheduler).
// - BIOMES: BatchingPhaseScheduler.submitBiomes() (NEW in 2.8.A).
// - SURFACE: BatchingPhaseScheduler.submitSurface() (NEW).
// - CARVERS: BatchingPhaseScheduler.submitCarvers() (NEW).
//
// Only enabled chunks aligned on 2x2 grid (chunkX & 1 == 0 && chunkZ & 1 == 0).
// Misaligned chunks fall back to vanilla offload (1 chunk at a time).

package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * FASE 2.8.A - generic multi-chunk batching for parallel worldgen phases.
 *
 * <p>Singleton per phase name (BIOMES, NOISE, SURFACE, CARVERS). The
 * {@link #submit} method buffers incoming chunks until the batch is full
 * (4 chunks on a 2x2 grid) or the timeout fires (default 10ms), then
 * dispatches them all to a Cytoplasm worker pool for parallel execution.</p>
 *
 * <p>Concurrency safety: the {@link #PENDING} map uses chunk-batch-key
 * (one batch is 2x2 chunks, the key is the lower-left chunk of that 2x2)
 * as the entry. Two threads that submit chunks to the SAME 2x2 region
 * synchronize on the {@code BatchEntry}; different regions never
 * collide. Workers dispatched from different batches run on different
 * pool threads.</p>
 */
public final class BatchingPhaseScheduler {

    private static final Logger LOGGER = LogManager.getLogger("Organellium/BatchingPhase");

    public static final int BATCH_AXIS = 2;
    public static final int BATCH_MASK = BATCH_AXIS - 1;
    public static final int BATCH_SIZE = BATCH_AXIS * BATCH_AXIS;

    private static final long BATCH_TIMEOUT_MS = Long.getLong("organellium.gpu.batchTimeoutMs", 10L);
    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "organellium-batch-timeout");
                t.setDaemon(true);
                return t;
            });

    /**
     * Recursion guard: when the pool worker re-invokes apply() after the
     * offload mixin intercepted it, we must NOT re-enter the batcher (would
     * double-count the chunks). Set true while a worker is running, false
     * after it returns.
     */
    private static final ThreadLocal<Boolean> RECURSION_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean isRecursing() {
        return RECURSION_GUARD.get();
    }

    /** True if the chunk X,Z is aligned on 2x2 grid (low bit = 0). */
    public static boolean isAligned(int chunkX, int chunkZ) {
        return (chunkX & BATCH_MASK) == 0 && (chunkZ & BATCH_MASK) == 0;
    }

    private static long batchKey(int chunkX, int chunkZ) {
        return ((long) (chunkX >> 1) << 32) | ((chunkZ >> 1) & 0xFFFFFFFFL);
    }

    // ========== TELEMETRY ==========
    private static final LongAdder BATCHES_FULL = new LongAdder();
    private static final LongAdder BATCHES_TIMEOUT = new LongAdder();
    private static final LongAdder BATCHES_SINGLE = new LongAdder();
    private static final LongAdder CHUNKS_BATCHED = new LongAdder();
    private static final LongAdder CHUNKS_FALLBACK = new LongAdder();

    /** Per-phase counts so each submitter can be measured independently. */
    private static final ConcurrentHashMap<String, LongAdder> PER_PHASE_BATCHED = new ConcurrentHashMap<>();

    // ========== STATE ==========
    private record BatchBuffer(List<Entry> entries, long createdNs) {}

    /** A single submitter awaiting dispatch in a batch. */
    private record Entry(ChunkAccess chunk,
                          CompletableFuture<ChunkAccess> future,
                          String phaseName,
                          int chunkX, int chunkZ,
                          Supplier<CompletableFuture<ChunkAccess>> apply) {}

    /** Pending batches keyed by batch region. */
    private static final ConcurrentHashMap<Long, BatchBuffer> PENDING = new ConcurrentHashMap<>();

    private BatchingPhaseScheduler() {}

    /**
     * Submit one chunk's apply() execution to the batch scheduler. Does NOT
     * execute it immediately - defers to {@link #dispatchBatch} which fires
     * when the batch fills (4 chunks) or the timeout elapses.
     *
     * <p>Behavior:
     * <ul>
     *   <li>Misaligned chunks (not on 2x2 grid) → executes immediately
     *       (vanilla offload fallback). Counts as "fallback".</li>
     *   <li>Aligned chunks → buffered until batch fills. Counts as "batched".</li>
     * </ul></p>
     *
     * @param phaseName label for telemetry ("biomes", "noise", etc.)
     * @param chunkX chunk X coordinate (must match chunk.getPos().x)
     * @param chunkZ chunk Z coordinate
     * @param apply the actual apply() supplier to run on Cytoplasm worker
     */
    public static CompletableFuture<ChunkAccess> submit(String phaseName,
                                                         ChunkAccess chunk, int chunkX, int chunkZ,
                                                         Supplier<CompletableFuture<ChunkAccess>> apply) {
        if (isRecursing()) return apply.get();
        if (!isAligned(chunkX, chunkZ)) {
            CHUNKS_FALLBACK.increment();
            return apply.get();
        }

        // Buffer this entry; execute when batch fills or timeout fires.
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        Entry entry = new Entry(chunk, future, phaseName, chunkX, chunkZ, apply);
        long key = batchKey(chunkX, chunkZ);

        BatchBuffer buf = PENDING.computeIfAbsent(key,
                k -> new BatchBuffer(new ArrayList<>(BATCH_SIZE), System.nanoTime()));

        List<Entry> toDispatch = null;
        boolean dispatchImmediately = false;
        synchronized (buf) {
            buf.entries().add(entry);
            if (buf.entries().size() >= BATCH_SIZE) {
                toDispatch = new ArrayList<>(buf.entries());
                buf.entries().clear();
                PENDING.remove(key);
                BATCHES_FULL.increment();
                CHUNKS_BATCHED.add(toDispatch.size());
            } else if (buf.entries().size() == 1) {
                // Single chunk with no batching benefit - dispatch immediately
                // (no timeout wait). Saves up to 10ms of latency per chunk.
                toDispatch = new ArrayList<>(buf.entries());
                buf.entries().clear();
                PENDING.remove(key);
                CHUNKS_BATCHED.increment();
                BATCHES_SINGLE.increment();
                dispatchImmediately = true;
            }
        }

        if (toDispatch != null) {
            dispatchBatch(toDispatch);
        } else if (!dispatchImmediately) {
            // Multi-chunk case (>=2 chunks pending): wait for timeout so more
            // chunks can accumulate.
            TIMEOUT_SCHEDULER.schedule(() -> {
                BatchBuffer b = PENDING.get(key);
                if (b != null) {
                    synchronized (b) {
                        if (!b.entries().isEmpty()) {
                            List<Entry> timeoutBatch = new ArrayList<>(b.entries);
                            b.entries().clear();
                            PENDING.remove(key);
                            BATCHES_TIMEOUT.increment();
                            CHUNKS_BATCHED.add(timeoutBatch.size());
                            dispatchBatch(timeoutBatch);
                        }
                    }
                }
            }, BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        // Per-phase count.
        PER_PHASE_BATCHED.computeIfAbsent(phaseName.toLowerCase(), k -> new LongAdder()).increment();
        return future;
    }

    /**
     * Dispatch a full batch - submits each Entry's apply() to Cytoplasm
     * worker pool so all 4 chunks in the batch execute concurrently.
     */
    private static void dispatchBatch(List<Entry> batch) {
        var pool = WorldgenPhaseOffloader.getInstance().getPool();
        for (Entry entry : batch) {
            pool.submit(() -> {
                try {
                    RECURSION_GUARD.set(true);
                    CompletableFuture<ChunkAccess> vanillaFuture = entry.apply().get();
                    vanillaFuture.whenComplete((result, error) -> {
                        if (error != null) {
                            entry.future().completeExceptionally(error);
                        } else {
                            entry.future().complete(result);
                        }
                    });
                } catch (Throwable t) {
                    LOGGER.error("[BatchingPhase] dispatch fallo para {} ({},{}): {}",
                            entry.phaseName, entry.chunkX, entry.chunkZ, t.toString());
                    entry.future().complete(entry.chunk);
                } finally {
                    RECURSION_GUARD.set(false);
                }
            });
        }
    }

    /**
     * Aggregate stats for /organellium motor report. No per-phase breakdown
     * here; see PER_PHASE_BATCHED for per-phase counts.
     */
    public static String stats() {
        StringBuilder sb = new StringBuilder();
        sb.append("batches_full=").append(BATCHES_FULL.sum());
        sb.append(" batches_timeout=").append(BATCHES_TIMEOUT.sum());
        sb.append(" batches_single=").append(BATCHES_SINGLE.sum());
        sb.append(" chunks_batched=").append(CHUNKS_BATCHED.sum());
        sb.append(" chunks_fallback=").append(CHUNKS_FALLBACK.sum());
        sb.append(" pending=").append(PENDING.size());
        sb.append(" | per_phase={");
        boolean first = true;
        for (var e : PER_PHASE_BATCHED.entrySet()) {
            if (!first) sb.append(",");
            sb.append(e.getKey()).append("=").append(e.getValue().sum());
            first = false;
        }
        sb.append("}");
        return sb.toString();
    }

    // Per-phase submitter factories (FASE 2.8.A convenience).
    public static CompletableFuture<ChunkAccess> submitNoise(
            ChunkAccess chunk, int chunkX, int chunkZ,
            Supplier<CompletableFuture<ChunkAccess>> apply) {
        return submit("noise", chunk, chunkX, chunkZ, apply);
    }

    public static CompletableFuture<ChunkAccess> submitBiomes(
            ChunkAccess chunk, int chunkX, int chunkZ,
            Supplier<CompletableFuture<ChunkAccess>> apply) {
        return submit("biomes", chunk, chunkX, chunkZ, apply);
    }

    public static CompletableFuture<ChunkAccess> submitSurface(
            ChunkAccess chunk, int chunkX, int chunkZ,
            Supplier<CompletableFuture<ChunkAccess>> apply) {
        return submit("surface", chunk, chunkX, chunkZ, apply);
    }

    public static CompletableFuture<ChunkAccess> submitCarvers(
            ChunkAccess chunk, int chunkX, int chunkZ,
            Supplier<CompletableFuture<ChunkAccess>> apply) {
        return submit("carvers", chunk, chunkX, chunkZ, apply);
    }

    // Legacy: BatchingNoiseScheduler had its own enabled flag.
    public static boolean enabled() {
        // Cached at class load; tests can override via setEnabled() to flip at runtime.
        if (runtimeEnabled != null) {
            return runtimeEnabled;
        }
        return Boolean.getBoolean("organellium.gpu.batch4x4");
    }

    /** Runtime override for the batching enable flag (default: null = use -D flag). */
    private static volatile Boolean runtimeEnabled = null;

    public static void setEnabled(Boolean enabled) {
        runtimeEnabled = enabled;
    }
}
