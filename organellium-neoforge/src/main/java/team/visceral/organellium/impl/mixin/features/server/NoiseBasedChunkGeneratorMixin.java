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
import team.visceral.organellium.impl.server.OrganelliumEngineBridge;
import team.visceral.organellium.impl.server.bridge.EngineChunkFiller;
import team.visceral.organellium.impl.server.bridge.NoiseChunkCapture;

import java.util.concurrent.CompletableFuture;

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
 *
 * <p><b>F8.4.C — Parallel NOISE (2026-08-20)</b>:
 * {@code -Dorganellium.engine.fill=true -Dorganellium.engine.noiseParallel=true}
 * submits {@link EngineChunkFiller#fill()} to the worker pool instead of
 * running it on the server thread. This avoids the deadlock from
 * {@code step.apply()} because the engine fill is pure code — no MC
 * dispatcher needed. Vanilla's subsequent {@code .handle(...)} runs on the
 * worker thread and updates the holder through its thread-safe atomics.</p>
 */
// [DELTA] — F8.3a/b + F8.4.C: captura del NoiseChunk real + desvío OPT-IN + parallel.
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger("NoiseBasedChunkGeneratorMixin");
    private static int fillCount;

    /**
     * F8.4.C — intercept {@code fillFromNoise} (the async entry point that
     * returns {@code CompletableFuture<ChunkAccess>}) to run the engine fill
     * on the worker pool. This avoids the deadlock because:
     * <ul>
     *   <li>Vanilla's {@code fillFromNoise} wraps {@code doFill} in
     *       {@code CompletableFuture.supplyAsync(executor)}, using the
     *       main dispatcher — deadlocks on worker threads.</li>
     *   <li>Our {@link EngineChunkFiller#fill()} is pure code — no MC
     *       dispatcher, no shared mutable state. Safe for any thread.</li>
     * </ul>
     *
     * <p>When {@code noiseParallel=false}, this is a no-op and vanilla's
     * normal path (including the {@code doFill} intercept below) handles it.</p>
     */
    @Inject(method = "fillFromNoise", at = @At("HEAD"), cancellable = true)
    private void organellium$parallelNoiseFill(
        Blender blender, RandomState randomState, StructureManager structureManager,
        ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!EngineConfig.fillEnabled() || !EngineConfig.enabled()) {
            return;
        }
        if (!EngineConfig.noiseParallelEnabled()) {
            return; // not parallel — let doFill intercept handle it synchronously
        }
        OrganelliumEngineBridge bridge = OrganelliumEngineBridge.getInstance();
        if (!bridge.isEnabled() || !bridge.areWorkersStarted()) {
            return;
        }

        // Capture for parity bridge
        NoiseChunkCapture.hold(randomState, chunk);

        NoiseGeneratorSettings settings = ((NoiseBasedChunkGenerator) (Object) this).generatorSettings().value();
        long seed = NoiseChunkCapture.worldSeed();
        PositionalRandomFactory aquiferRandom =
            new XoroshiroRandomSource(seed).forkPositional()
                .fromHashOf("aquifer")
                .forkPositional();

        // Submit to worker pool — EngineChunkFiller.fill() is pure code, no dispatcher
        cir.setReturnValue(bridge.executeNoisePhaseAsync(
            null, null, null, chunk, randomState, settings, aquiferRandom));
    }

    @Inject(method = "doFill",
            at = @At("HEAD"),
            cancellable = true)
    private void organellium$fillOrCapture(
        Blender blender, StructureManager structureManager, RandomState randomState,
        ChunkAccess chunk, int cellNoiseMinY, int cellCountY, CallbackInfoReturnable<ChunkAccess> cir) {
        // Always observe (parity bridge needs the RandomState + chunk).
        NoiseChunkCapture.hold(randomState, chunk);

        // If parallel is active, fillFromNoise already handled it — skip doFill.
        if (EngineConfig.noiseParallelEnabled()
                && OrganelliumEngineBridge.getInstance().isEnabled()
                && OrganelliumEngineBridge.getInstance().areWorkersStarted()) {
            // The fill was already submitted to the worker pool by fillFromNoise.
            // We should NOT be here because fillFromNoise's cancellable inject
            // should have short-circuited. But just in case: let vanilla proceed
            // and it will produce the same result (no corruption, just slower).
            return;
        }

        // OPT-IN engine fill: replace vanilla's block generation entirely.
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
