package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.CompletableFuture;

/**
 * Exposes the ORIGINAL {@link ChunkStep#apply} so the engine worker pool (F8,
 * fase 2) can execute a phase off the server thread WITHOUT re-entering the
 * {@link ChunkStepEngineMixin} inject (which would recurse).
 *
 * <p>Used by {@code OrganelliumEngineBridge.executePhaseAsync}: the worker
 * calls {@code invokeApply} on the SAME {@code ChunkStep} instance vanilla
 * was about to execute — vanilla's own {@code .handle(...)} on the returned
 * future still runs (on the worker thread) and updates the holder via its
 * thread-safe atomics.</p>
 */
// [DELTA] — F8: invoker para ejecutar fases vanilla en el pool del engine.
@Mixin(ChunkStep.class)
public interface ChunkStepEngineInvoker {

    @Invoker("apply")
    CompletableFuture<ChunkAccess> organellium$invokeApply(WorldGenContext context,
                                                           StaticCache2D<GenerationChunkHolder> region,
                                                           ChunkAccess chunk);
}
