package team.visceral.organellium.impl.render.indirect;

import org.jetbrains.annotations.Nullable;

/**
 * Feature flags for the experimental indirect-draw renderer.
 *
 * <p>Indirect draw is opt-in and disabled by default. When enabled, the renderer tries to issue a single
 * {@code glMultiDrawElementsIndirect} call per terrain pass. If any incompatibility is detected at runtime,
 * it falls back to the legacy multi-draw path.</p>
 */
public final class IndirectDrawConfig {
    private static final boolean ENABLED = Boolean.getBoolean("organellium.render.indirect_draw");
    private static final boolean METRICS = Boolean.getBoolean("organellium.render.indirect_draw.metrics");
    private static final boolean DEBUG = Boolean.getBoolean("organellium.render.indirect_draw.debug");
    private static final int INITIAL_COMMAND_BUFFER_CAPACITY = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.initialCapacity", "65536"));
    private static final int GLOBAL_VERTEX_BUFFER_MB = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.vertexBufferMb", "256"));
    private static final int GLOBAL_INDEX_BUFFER_MB = Integer.parseInt(
            System.getProperty("organellium.render.indirect_draw.indexBufferMb", "64"));

    private static volatile @Nullable IndirectDrawFallbackReason fallbackReason;

    private IndirectDrawConfig() {
    }

    public static boolean enabled() {
        return ENABLED && fallbackReason == null;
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
        DRIVER_ERROR
    }
}
