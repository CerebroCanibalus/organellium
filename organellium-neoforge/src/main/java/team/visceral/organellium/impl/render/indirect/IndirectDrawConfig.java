package team.visceral.organellium.impl.render.indirect;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;

import java.util.concurrent.atomic.AtomicBoolean;

// [DELTA] — Módulo IndirectDraw: feature flags del renderer indirecto.
/**
 * Feature flags for the experimental indirect-draw renderer.
 *
 * <p>Indirect draw is opt-in and disabled by default. When enabled, the renderer tries to issue a single
 * {@code glMultiDrawElementsIndirect} call per terrain pass. If any incompatibility is detected at runtime,
 * it falls back to the legacy multi-draw path.</p>
 */
public final class IndirectDrawConfig {
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("organellium.render.indirect_draw", "true"));
    private static final boolean METRICS = Boolean.getBoolean("organellium.render.indirect_draw.metrics");
    private static final boolean DEBUG = Boolean.getBoolean("organellium.render.indirect_draw.debug");
    private static final int INITIAL_COMMAND_BUFFER_CAPACITY = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.initialCapacity", "65536"));
    private static final int GLOBAL_VERTEX_BUFFER_MB = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.vertexBufferMb", "256"));
    private static final int GLOBAL_INDEX_BUFFER_MB = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.indexBufferMb", "64"));

    private static volatile @Nullable IndirectDrawFallbackReason fallbackReason;
    private static final AtomicBoolean hardwareChecked = new AtomicBoolean(false);
    /** Runtime override set via /organellium module indirect_draw enable|disable */
    private static volatile @Nullable Boolean runtimeOverride;

    private IndirectDrawConfig() {
    }

    /**
     * Returns {@code true} if the indirect-draw renderer should be used this frame.
     * Checks hardware support the first time it is called (once GL is available).
     *
     * <p>Runtime override (via {@code /organellium module indirect_draw enable|disable})
     * takes the highest priority — even over the system property — so the command works
     * at runtime regardless of the initial property.</p>
     */
    public static boolean enabled() {
        // Runtime override takes highest priority (allows command toggling)
        if (runtimeOverride != null) {
            return runtimeOverride;
        }
        if (!ENABLED) {
            return false;
        }
        if (fallbackReason != null) {
            return false;
        }
        checkHardwareSupport();
        return fallbackReason == null;
    }

    /**
     * Override at runtime via command. Pass {@code null} to clear the override
     * (revert to hardware-based detection).
     */
    public static void setRuntimeEnabled(@Nullable Boolean enabled) {
        runtimeOverride = enabled;
        if (enabled != null) {
            clearFallbackReason();
        }
    }

    /**
     * Performs a one-shot hardware capability check for:
     * - GL 4.3 / ARB_multi_draw_indirect (always required)
     * - ARB_shader_draw_parameters (required for gl_BaseInstanceARB in shader decode)
     * Called lazily from {@link #enabled()} so it works even when module init runs before
     * the GL context is created.
     */
    private static void checkHardwareSupport() {
        if (hardwareChecked.getAndSet(true)) {
            return;
        }

        try {
            GLCapabilities caps = GL.getCapabilities();

            if (caps == null) {
                // GL not available yet — reset the flag so we retry next frame
                hardwareChecked.set(false);
                return;
            }

            boolean hasIndirect = caps.GL_ARB_multi_draw_indirect || caps.OpenGL43;
            boolean hasDrawParams = caps.GL_ARB_shader_draw_parameters;

            if (!hasIndirect) {
                fallbackReason = IndirectDrawFallbackReason.DRIVER_ERROR;
                var logger = org.apache.logging.log4j.LogManager.getLogger("IndirectDraw");
                logger.warn("Indirect draw is not supported by this GPU/driver (requires OpenGL 4.3 or ARB_multi_draw_indirect). " +
                        "Falling back to legacy multi-draw path.");
            } else if (!hasDrawParams) {
                fallbackReason = IndirectDrawFallbackReason.DRIVER_ERROR;
                var logger = org.apache.logging.log4j.LogManager.getLogger("IndirectDraw");
                logger.warn("Indirect draw requires ARB_shader_draw_parameters for gl_BaseInstanceARB support. " +
                        "This GPU/driver does not support it. Falling back to legacy multi-draw path.");
            }
        } catch (Exception e) {
            // GL not initialized yet — retry next frame
            hardwareChecked.set(false);
        }
    }

    public static boolean metricsEnabled() {
        return METRICS;
    }

    public static boolean debug() {
        return DEBUG;
    }

    public static int initialCommandBufferCapacity() {
        return INITIAL_COMMAND_BUFFER_CAPACITY;
    }

    public static int globalVertexBufferSize() {
        return GLOBAL_VERTEX_BUFFER_MB * 1024 * 1024;
    }

    public static int globalIndexBufferSize() {
        return GLOBAL_INDEX_BUFFER_MB * 1024 * 1024;
    }

    public static boolean isAvailable() {
        return ENABLED;
    }

    public static @Nullable IndirectDrawFallbackReason getFallbackReason() {
        return fallbackReason;
    }

    public static void setFallbackReason(IndirectDrawFallbackReason reason) {
        IndirectDrawConfig.fallbackReason = reason;
    }

    public static void clearFallbackReason() {
        IndirectDrawConfig.fallbackReason = null;
    }

    public enum IndirectDrawFallbackReason {
        DISABLED_BY_PROPERTY,
        GEOMETRY_INJECTION,
        SHADER_INJECTION,
        DRIVER_ERROR,
        HARDWARE_UNSUPPORTED
    }
}
