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

        // [DELTA 2026-10-14] FIX del NPE al cambiar de nivel de AA en vivo: el setSamples
        // de arriba cambia el sampleCount del FB principal y freeMsaaImages() deja
        // getMsaaColor() en null; los RenderPass CACHES conservan el conteo viejo y
        // bindearian esa imagen null => NPE en RenderPass.fillColorAttachment (crash
        // 2026-10-14_14.29.22). Invalidar YA (entre frames: boundRenderPass se limpia
        // por frame, Renderer:427, asi que cambiar la identidad es seguro).
        try {
            net.vulkanmod.vulkan.Renderer renderer = net.vulkanmod.vulkan.Renderer.getInstance();
            if (renderer != null
                    && renderer.getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass mainPass) {
                mainPass.invalidateRenderPasses();
            }
        } catch (Throwable ignored) {
            // sin renderer aun -> los passes se construyen en el proximo arranque.
        }

        net.vulkanmod.vulkan.Renderer.scheduleSwapChainUpdate();
    }
}
