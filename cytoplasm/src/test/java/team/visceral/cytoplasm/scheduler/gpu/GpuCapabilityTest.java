// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.gpu;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("GpuCapability")
class GpuCapabilityTest {

    @Test
    @DisplayName("when GPU is unavailable, CPU fallback is used directly")
    void cpuOnlyPath() throws Exception {
        GpuCapability cap = () -> false;
        AtomicInteger gpuCalls = new AtomicInteger();
        AtomicInteger cpuCalls = new AtomicInteger();

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> { gpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); },
                () -> { cpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); });

        result.get(2, TimeUnit.SECONDS);
        assertEquals(0, gpuCalls.get(), "GPU path must not be tried when unavailable");
        assertEquals(1, cpuCalls.get(), "CPU path must run once");
    }

    @Test
    @DisplayName("when GPU is available and succeeds, CPU is not called")
    void gpuSuccessPath() throws Exception {
        GpuCapability cap = () -> true;
        AtomicInteger gpuCalls = new AtomicInteger();
        AtomicInteger cpuCalls = new AtomicInteger();

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> { gpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); },
                () -> { cpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); });

        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, gpuCalls.get());
        assertEquals(0, cpuCalls.get(), "CPU must not run when GPU succeeds");
    }

    @Test
    @DisplayName("when GPU returns a failing future, CPU fallback runs")
    void gpuFailsFutureFallback() throws Exception {
        GpuCapability cap = () -> true;
        AtomicInteger cpuCalls = new AtomicInteger();

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> CompletableFuture.failedFuture(new RuntimeException("gpu driver hung")),
                () -> { cpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); });

        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, cpuCalls.get(), "CPU must run when GPU future fails");
    }

    @Test
    @DisplayName("when GPU supplier throws synchronously, CPU fallback runs")
    void gpuThrowsSyncFallback() throws Exception {
        GpuCapability cap = () -> true;
        AtomicInteger cpuCalls = new AtomicInteger();

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> { throw new IllegalStateException("GPU not initialised"); },
                () -> { cpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); });

        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, cpuCalls.get(), "CPU must run when GPU supplier throws");
    }

    @Test
    @DisplayName("when both GPU and CPU fail, the original GPU error is preserved")
    void bothFailPropagatesGpuError() {
        GpuCapability cap = () -> true;
        RuntimeException gpuErr = new RuntimeException("gpu driver crashed");
        RuntimeException cpuErr = new RuntimeException("cpu OOM");

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> CompletableFuture.failedFuture(gpuErr),
                () -> CompletableFuture.failedFuture(cpuErr));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> result.get(2, TimeUnit.SECONDS));
        assertNotNull(ex.getCause());
        // The exception should mention both failures.
        assertTrue(ex.getCause().getMessage().contains("GPU"),
                "error must mention GPU failure, got: " + ex.getCause().getMessage());
    }

    @Test
    @DisplayName("null GPU return is treated as failure and triggers fallback")
    void gpuReturnsNull() throws Exception {
        GpuCapability cap = () -> true;
        AtomicInteger cpuCalls = new AtomicInteger();

        CompletableFuture<Void> result = cap.upgradeWithFallback(
                () -> null,
                () -> { cpuCalls.incrementAndGet(); return CompletableFuture.completedFuture(null); });

        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, cpuCalls.get());
    }

    @Test
    @DisplayName("isGpuAvailable reflects capability state")
    void availabilityCheck() {
        GpuCapability yes = () -> true;
        GpuCapability no = () -> false;
        assertTrue(yes.isGpuAvailable());
        assertFalse(no.isGpuAvailable());
    }
}