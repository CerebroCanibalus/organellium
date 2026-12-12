// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk.compile.executor;

import team.visceral.organellium.render.chunk.compile.ChunkBuildOutput;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Memory-aware chunk job collector.
 * Instead of a simple task count budget, tracks estimated memory usage.
 * This provides more accurate backpressure during chunk storms.
 *
 * The estimatePerChunk is a conservative upper-bound per chunk build.
 * Actual mesh sizes vary (32KB-512KB) but 128KB is a reasonable default.
 *
 * Extends ChunkJobCollector so it can be used wherever ChunkJobCollector is expected.
 */
// Sustituye el conteo de tareas por estimación de memoria (512MB, ~128KB/chunk).
// Collectors: urgent sin límite (IMPORTANT_*), normal con budget (REBUILD/SORT).
public class MemBudgetCollector extends ChunkJobCollector {
    /**
     * [DELTA] MEMORIA (2026-12-12): el techo ya NO es una constante de 512 MB: lo pone
     * {@link PresupuestoMallas}, que lo adapta al pico de la cola (y se puede clavar en runtime).
     * La estimacion por malla vive alli para que haya UNA verdad.
     */
    private static final long DEFAULT_ESTIMATE_BYTES = PresupuestoMallas.ESTIMADO_POR_CHUNK;       // 128KB per chunk

    private final long budgetBytes;
    private final long estimatePerChunk;
    private final AtomicLong reservedBytes = new AtomicLong(0);

    public MemBudgetCollector(long budgetBytes, long estimatePerChunk, Consumer<ChunkJobResult<ChunkBuildOutput>> collector) {
        // Parent budget is unused (we override canOffer), set to MAX_VALUE
        super(Integer.MAX_VALUE, collector);
        this.budgetBytes = budgetBytes;
        this.estimatePerChunk = estimatePerChunk;
    }

    public MemBudgetCollector(Consumer<ChunkJobResult<ChunkBuildOutput>> collector) {
        this(PresupuestoMallas.limiteBytes(), DEFAULT_ESTIMATE_BYTES, collector);
    }

    @Override
    public void onJobFinished(ChunkJobResult<ChunkBuildOutput> result) {
        this.reservedBytes.addAndGet(-this.estimatePerChunk);
        super.onJobFinished(result);
    }

    @Override
    public void addSubmittedJob(ChunkJob job) {
        this.reservedBytes.addAndGet(this.estimatePerChunk);
        super.addSubmittedJob(job);
    }

    @Override
    public boolean canOffer() {
        return (this.reservedBytes.get() + this.estimatePerChunk) <= this.budgetBytes;
    }

    public long getReservedBytes() {
        return this.reservedBytes.get();
    }

    public long getBudgetBytes() {
        return this.budgetBytes;
    }
}
