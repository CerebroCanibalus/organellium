// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.gpu;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/**
 * FASE 1.D — abstract capability detector for the GPU path.
 *
 * <p>Cytoplasm's {@code AsyncStatus} implementations can ask the host
 * environment which execution path to take without coupling to a specific
 * GPU runtime (OpenCL, CUDA, WebGPU, Vulkan compute, etc.). The host
 * (e.g. {@code OrganelliumGpuCapability}) provides an implementation that
 * detects vendor-specific capabilities at class load.</p>
 *
 * <p>Default behaviour: every {@link #upgradeWithFallback(Supplier, Supplier)}
 * call tries the GPU supplier first. If it throws or fails asynchronously,
 * the CPU fallback runs and the resulting future completes normally. The
 * caller never has to handle the GPU/CPU split explicitly.</p>
 *
 * <p>This is intentionally a plain interface — implementations decide
 * how to detect (one-shot at class load, periodic probe, etc.) and how to
 * fall back (logged warning, silent retry, escalate to error).</p>
 */
public interface GpuCapability {

    /**
     * True when a compatible GPU runtime is available and the kill switch
     * is not engaged. Implementations may cache the result.
     */
    boolean isGpuAvailable();

    /**
     * Runs the GPU path first; if it fails synchronously or asynchronously,
     * runs the CPU fallback. The returned future completes normally with
     * either result. If both fail, the GPU error takes priority.
     *
     * <p>Both suppliers return a {@link CompletableFuture} so the GPU and
     * CPU work can each be asynchronous (the GPU dispatch is naturally
     * async — the dispatcher thread completes the future when the batch
     * resolves).</p>
     *
     * @param gpuTask supplier that, when invoked, submits the work to the
     *                GPU and returns its future. May throw synchronously
     *                to signal "GPU not usable for this work".
     * @param cpuTask supplier that performs the work on CPU. Should be
     *                fast — callers can rely on this path being the
     *                "W3.10 FastNoise" baseline or better.
     */
    default CompletableFuture<Void> upgradeWithFallback(
            Supplier<CompletableFuture<Void>> gpuTask,
            Supplier<CompletableFuture<Void>> cpuTask) {
        if (!isGpuAvailable()) {
            return cpuTask.get();
        }
        CompletableFuture<Void> gpu;
        try {
            gpu = gpuTask.get();
        } catch (Throwable t) {
            return cpuTask.get();
        }
        if (gpu == null) {
            return cpuTask.get();
        }
        // GPU path: chain asynchronously so the calling thread is not blocked.
        CompletableFuture<Void> result = new CompletableFuture<>();
        gpu.whenComplete((value, gpuError) -> {
            if (gpuError == null) {
                result.complete(null);
                return;
            }
            // GPU failed — try CPU fallback.
            Throwable gpuCause = gpuError instanceof CompletionException ce && ce.getCause() != null
                    ? ce.getCause()
                    : gpuError;
            try {
                CompletableFuture<Void> cpu = cpuTask.get();
                cpu.whenComplete((cv, cpuError) -> {
                    if (cpuError == null) {
                        result.complete(null);
                    } else {
                        // Both failed — propagate a wrapped error that mentions both.
                        result.completeExceptionally(new RuntimeException(
                                "GPU failed (" + gpuCause + "); CPU fallback also failed",
                                gpuCause));
                    }
                });
            } catch (Throwable cpuSyncError) {
                result.completeExceptionally(new RuntimeException(
                        "GPU failed (" + gpuCause + "); CPU supplier threw synchronously",
                        gpuCause));
            }
        });
        return result;
    }
}