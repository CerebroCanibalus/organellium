// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.compile;

import net.minecraft.client.Minecraft;
import team.visceral.organellium.impl.mixin.core.render.MinecraftAccessor;
import org.jetbrains.annotations.Nullable;

public final class GlobalChunkBuildContext {
    private static ChunkBuildContext mainThreadContext;
    private static final Thread mainThread = ((MinecraftAccessor) Minecraft.getInstance()).organellium$getGameThread();

    /**
     * Fallback context for threads that are neither the main thread nor implement {@link Holder}.
     * Used by Cauce async build workers to make their per-task {@link ChunkBuildContext} visible
     * to code (such as fluid rendering) that relies on this global accessor.
     */
    private static final ThreadLocal<ChunkBuildContext> threadLocalContext = new ThreadLocal<>();

    private GlobalChunkBuildContext() {}

    public static void setMainThread() {
        if(mainThread != Thread.currentThread()) {
            throw new IllegalStateException("Global chunk build context captured wrong thread");
        }
    }

    @Nullable
    public static ChunkBuildContext get() {
        var thread = Thread.currentThread();
        // Main thread first, because it's the most common case
        if(thread == mainThread) {
            return mainThreadContext;
        } else if(thread instanceof Holder holder) {
            return holder.organellium$getGlobalContext();
        } else {
            return threadLocalContext.get();
        }
    }

    public static void bindMainThread(ChunkBuildContext context) {
        mainThreadContext = context;
    }

    /**
     * Binds a {@link ChunkBuildContext} to the current thread via a {@link ThreadLocal}.
     * This is the preferred way for non-{@link Holder} worker threads (e.g. Cauce lanes)
     * to expose their build context to {@link #get()}.
     */
    public static void bindThread(ChunkBuildContext context) {
        threadLocalContext.set(context);
    }

    /**
     * Removes the {@link ThreadLocal} build context for the current thread.
     */
    public static void unbindThread() {
        threadLocalContext.remove();
    }

    public interface Holder {
        ChunkBuildContext organellium$getGlobalContext();
    }
}
