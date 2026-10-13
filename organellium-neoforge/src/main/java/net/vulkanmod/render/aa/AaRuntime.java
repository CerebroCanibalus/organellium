// [DELTA] Organellium (2026-10-13): aplicacion del nivel de AA que necesita estado de
// DEVICE (MSAA: swapchain + framebuffers con samples=N + variantes de pipeline). No se
// puede cambiar en vivo; se aplica al recargar recursos (F3+T) sin reiniciar el mundo.
package net.vulkanmod.render.aa;

public final class AaRuntime {

    private AaRuntime() {
    }

    /** Re-lee el nivel del menu y recrea el estado de device afectado (MSAA). */
    public static void applyOnReload() {
        GaussianAA.reloadConfigLevel();
        try {
            net.vulkanmod.vulkan.framebuffer.SwapChain swapChain = net.vulkanmod.vulkan.Vulkan.getSwapChain();
            if (swapChain != null) {
                swapChain.setSamples(GaussianAASampleLocations.msaaSamples());
            }
        } catch (Throwable ignored) {
            // sin swapchain (aun no inicializado) -> queda para el proximo arranque.
        }
        net.vulkanmod.vulkan.Renderer.scheduleSwapChainUpdate();
    }
}
