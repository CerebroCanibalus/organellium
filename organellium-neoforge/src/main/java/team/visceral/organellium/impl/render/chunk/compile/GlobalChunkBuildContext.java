package team.visceral.organellium.impl.render.chunk.compile;

import net.minecraft.client.Minecraft;
import team.visceral.organellium.impl.mixin.core.render.MinecraftAccessor;
import org.jetbrains.annotations.Nullable;

public final class GlobalChunkBuildContext {
    private static ChunkBuildContext mainThreadContext;
    private static final Thread mainThread = ((MinecraftAccessor) Minecraft.getInstance()).organellium$getGameThread();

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
            return null;
        }
    }

    public static void bindMainThread(ChunkBuildContext context) {
        mainThreadContext = context;
    }

    public interface Holder {
        ChunkBuildContext organellium$getGlobalContext();
    }
}
