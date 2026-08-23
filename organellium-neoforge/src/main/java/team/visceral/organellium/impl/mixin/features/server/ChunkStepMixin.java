package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.OrganelliumServerHarness;
import team.visceral.organellium.impl.server.SurfaceParityDumper;

import java.util.concurrent.CompletableFuture;

/**
 * Feeds per-phase worldgen telemetry into the server harness (F7).
 *
 * <p>Hooks {@link ChunkStep#apply} — the concrete, per-chunk entry point of every
 * worldgen phase. (The alternative, {@code ChunkStatusTask.doWork}, is implemented
 * by lambdas via {@code invokedynamic} and cannot be targeted by Mixin.) Measures
 * the synchronous dispatch cost of each phase and records it into
 * {@code ServerChunkMetrics} by phase name ({@code targetStatus().getName()}).</p>
 *
 * <p>Note: {@code ChunkStep.apply} measures the synchronous dispatch (future creation),
 * not the async worker work — so the breakdown is a lower bound per phase, but the
 * relative signal (e.g. INITIALIZE_LIGHT dominating) is valid.</p>
 *
 * <p>Deliberately a no-op when the harness is disabled — zero overhead outside the
 * harness run. W0 (plan v3): observation-ONLY — the seed capture and phase
 * diversion of F8 were removed with the functional fill; this mixin survives
 * because the threading module (W2) and the verdicts (W7) need this measurement
 * base intact.</p>
 */
// [DELTA] — F7: telemetría por-fase worldgen (harness server). Rescatado en W0.
@Mixin(ChunkStep.class)
public abstract class ChunkStepMixin {
    @Shadow
    public abstract ChunkStatus targetStatus();

    @Inject(method = "apply", at = @At("HEAD"))
    private void organellium$onPhaseStart(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        OrganelliumServerHarness harness = OrganelliumServerHarness.getInstance();
        if (!harness.isEnabled()) {
            return;
        }
        // getName() devuelve "minecraft:structure_starts" (con namespace, minúsculas);
        // normalizamos a "STRUCTURE_STARTS" para coincidir con ServerChunkMetrics.vanillaChunkStatusPhases().
        String raw = this.targetStatus().getName();
        int colon = raw.indexOf(':');
        String phase = (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(java.util.Locale.ROOT);
        harness.chunkMetrics().beginPhase(phase);
    }

    @Inject(method = "apply", at = @At("RETURN"))
    private void organellium$onPhaseEnd(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                        ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        // P1 SUPERFICIE: comparador de paridad — INDEPENDIENTE del harness (flag
        // propio, fast path boolean estático). Bajo threading ON este RETURN corre
        // en el worker tras la re-invocación real: exactamente un retorno por chunk.
        if (SurfaceParityDumper.ENABLED) {
            String rawP = this.targetStatus().getName();
            int colonP = rawP.indexOf(':');
            String phaseP = (colonP >= 0 ? rawP.substring(colonP + 1) : rawP)
                    .toUpperCase(java.util.Locale.ROOT);
            SurfaceParityDumper.getInstance().onPhaseReturn(phaseP, cir.getReturnValue());
        }
        OrganelliumServerHarness harness = OrganelliumServerHarness.getInstance();
        if (!harness.isEnabled()) {
            return;
        }
        harness.chunkMetrics().endPhase();
    }
}
