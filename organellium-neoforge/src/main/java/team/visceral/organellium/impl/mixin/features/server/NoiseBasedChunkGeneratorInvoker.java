package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * F8.3b — invokes the PRIVATE {@code NoiseBasedChunkGenerator.doFill} directly
 * (same-thread), avoiding vanilla's async {@code fillFromNoise} wrapper.
 *
 * <p>{@code fillFromNoise} runs the fill on {@code Util.backgroundExecutor()}
 * via {@code CompletableFuture.supplyAsync}; a gametest that calls
 * {@code fillFromNoise(...).join()} from the server thread deadlocks when the
 * fill itself needs the server thread (structures/beardifier). The parity
 * gametest therefore calls the doFill directly — the same thread the engine
 * filler runs on — for an apples-to-apples block comparison.</p>
 */
// [DELTA] — F8.3b: invoker del doFill vanilla (mismo-thread, sin wrapper async).
@Mixin(NoiseBasedChunkGenerator.class)
public interface NoiseBasedChunkGeneratorInvoker {

    @Invoker("doFill")
    ChunkAccess organellium$invokeDoFill(
        Blender blender, StructureManager structureManager, RandomState randomState,
        ChunkAccess chunk, int cellNoiseMinY, int cellCountY);
}
