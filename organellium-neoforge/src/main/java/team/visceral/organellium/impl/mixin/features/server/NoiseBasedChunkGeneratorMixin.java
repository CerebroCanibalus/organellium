package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.bridge.NoiseChunkCapture;

/**
 * Captures the REAL vanilla {@link NoiseChunk} (with its {@code RandomState}
 * and chunk) at the moment worldgen creates it inside
 * {@link NoiseBasedChunkGenerator#doFill}. The parity gametest (F8.3a) uses it
 * to compare the engine's pure aquifer against vanilla's, block by block.
 *
 * <p>Observación pura — cero riesgo (consistente con la Fase 1): no modifica
 * la ejecución de vanilla; solo guarda una referencia para el puente de
 * paridad. El {@code RandomState} que vanilla usa en {@code doFill} es el
 * mismo que alimentará el engine router adapter, garantizando paridad de seed.</p>
 */
// [DELTA] — F8.3a: captura del NoiseChunk real de vanilla para paridad.
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {

    @Inject(method = "doFill",
            at = @At("HEAD"),
            cancellable = false)
    private void organellium$captureBeforeFill(
        Blender blender, StructureManager structureManager, RandomState randomState,
        ChunkAccess chunk, int p1, int p2, CallbackInfoReturnable<ChunkAccess> cir) {
        // We only hold the RandomState + chunk here; the NoiseChunk itself is
        // created lazily inside doFill, so the actual capture happens in the
        // createNoiseChunk RETURN injection below (called via getOrCreateNoiseChunk).
        NoiseChunkCapture.hold(randomState, chunk);
    }

    @Inject(method = "createNoiseChunk",
            at = @At("RETURN"),
            cancellable = false)
    private void organellium$captureNoiseChunk(
        ChunkAccess chunk, StructureManager structureManager, Blender blender,
        RandomState randomState, CallbackInfoReturnable<NoiseChunk> cir) {
        NoiseChunkCapture.set(chunk, randomState, cir.getReturnValue());
    }
}
