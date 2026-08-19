package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.bridge.EngineChunkFiller;
import team.visceral.organellium.impl.server.bridge.NoiseChunkCapture;

/**
 * F8.3a+b — captures the REAL vanilla {@link NoiseChunk} (with its
 * {@code RandomState} and chunk) at the moment worldgen creates it inside
 * {@link NoiseBasedChunkGenerator#doFill}, and — when the engine fill is
 * OPT-IN enabled — diverts the vanilla doFill to the pure engine worldgen
 * ({@link EngineChunkFiller}).
 *
 * <p><b>Observación pura (F8.3a)</b>: capture-only, zero risk; the parity
 * gametest compares the engine's pure aquifer against vanilla's.</p>
 *
 * <p><b>Desvío OPT-IN (F8.3b)</b>: {@code -Dorganellium.engine.fill=true}
 * replaces vanilla's block fill with the engine's (same algorithm, pure
 * motor). Default FALSE — parity must be validated first.</p>
 */
// [DELTA] — F8.3a/b: captura del NoiseChunk real + desvío OPT-IN del doFill.
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger("NoiseBasedChunkGeneratorMixin");
    private static int fillCount;

    @Inject(method = "doFill",
            at = @At("HEAD"),
            cancellable = true)
    private void organellium$fillOrCapture(
        Blender blender, StructureManager structureManager, RandomState randomState,
        ChunkAccess chunk, int cellNoiseMinY, int cellCountY, CallbackInfoReturnable<ChunkAccess> cir) {
        // Always observe (parity bridge needs the RandomState + chunk).
        NoiseChunkCapture.hold(randomState, chunk);

        // OPT-IN engine fill: replace vanilla's block generation entirely.
        // The aquifer RNG replicates MC's exact chain:
        //   settings.getRandomSource().newInstance(seed).forkPositional()
        //     .fromHashOf("aquifer").forkPositional()
        // The engine's XoroshiroRandomSource(seed) = newInstance(seed), and
        // forkPositional/fromHashOf are exact ports. The seed was captured
        // from WorldGenContext.level() by ChunkStepMixin (same practice as
        // C2ME — derive from the vanilla context).
        if (EngineConfig.fillEnabled() && EngineConfig.enabled()) {
            NoiseGeneratorSettings settings = ((NoiseBasedChunkGenerator) (Object) this).generatorSettings().value();
            long seed = NoiseChunkCapture.worldSeed();
            PositionalRandomFactory aquiferRandom =
                new XoroshiroRandomSource(seed).forkPositional()
                    .fromHashOf("aquifer")
                    .forkPositional();
            EngineChunkFiller.fill(chunk, randomState, settings, aquiferRandom);
            // Confirmación del desvío: log cada 200 fills (no spamear).
            if ((++fillCount % 200) == 1) {
                LOGGER.info("[EngineFill] doFill desviado al engine (chunk {}, fills totales {})",
                    chunk.getPos(), fillCount);
                EngineChunkFiller.logTimingAndReset();
            }
            cir.setReturnValue(chunk);
        }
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
