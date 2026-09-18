// [DELTA] Organellium (2026-09-18) - Module: cytoplasm
// ADR 0006 — GPU lane backend abstraction for the heterogeneous scheduler.
package team.visceral.cytoplasm.scheduler.lane;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * ADR 0006 — abstraccion del backend GPU para el scheduler heterogeneo.
 *
 * <p>Cytoplasm NO conoce OpenCL/CUDA/Vulkan. El host (e.g.
 * {@code OrganelliumGpuBatchDispatcher}) implementa esta interfaz, acumula
 * requests del mismo kernel, despacha el lote al device y completa el future
 * cuando el lote resuelve.</p>
 *
 * <p><b>Contrato</b>: {@link #submit} NO debe bloquear — devuelve el future
 * inmediatamente. El {@link LaneScheduler} nunca bloquea un worker CPU
 * esperando este future; despacha los dependientes desde el callback de
 * completado.</p>
 */
public interface GpuLane {

    /** True si hay un device GPU usable y el kill switch no esta activo. */
    boolean isAvailable();

    /**
     * Encola un step en la lane GPU.
     *
     * @param key      identidad del step (batching / de-duplicacion)
     * @param priority mayor = mas urgente (el backend puede reordenar)
     * @param gpuWork  supplier que realmente encola en el device y devuelve su
     *                 future. Puede lanzar sincronicamente para senalar
     *                 "GPU no usable para este trabajo" (el scheduler cae a CPU).
     * @return future que el backend completa cuando el lote GPU resuelve.
     */
    CompletableFuture<Void> submit(Object key, int priority, Supplier<CompletableFuture<Void>> gpuWork);
}
