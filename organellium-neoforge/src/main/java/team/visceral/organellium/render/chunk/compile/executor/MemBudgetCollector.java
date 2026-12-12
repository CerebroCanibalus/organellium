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
     * [DELTA] MEMORIA (2026-12-12): el techo de la cola de mallas construidas, en MB.
     *
     * <p>MEDIDO antes de bajarlo (`[pipe] pendientes=` en una corrida del banco): la cola real va en
     * <b>18-129 chunks</b>, o sea ~16 MB con la estimacion de abajo. Los 512 MB de antes eran 32x el
     * pico observado: un techo que nunca se toca no protege nada que no pueda proteger uno mas bajo.
     * <b>64 MB</b> son 4x el pico medido y siguen dando aire a una tormenta de chunks (vuelo rapido,
     * vista grande). Si se toca, el efecto es BACKPRESSURE (dejar de encolar mallas), nunca perdida
     * de datos. Perilla: {@code -Dorganellium.chunks.budgetMB}. (o_-)</p>
     */
    private static final long DEFAULT_BUDGET_BYTES =
            Math.max(8L, Long.getLong("organellium.chunks.budgetMB", 64L)) * 1024 * 1024;
    private static final long DEFAULT_ESTIMATE_BYTES = 128L * 1024;       // 128KB per chunk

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
        this(DEFAULT_BUDGET_BYTES, DEFAULT_ESTIMATE_BYTES, collector);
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
