// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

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
import team.visceral.cytoplasm.scheduler.observer.VanillaPhaseObserver;
import team.visceral.organellium.worldgen.OrganelliumServerHarness;
import team.visceral.organellium.worldgen.PhaseRouter;
import team.visceral.organellium.worldgen.SurfaceParityDumper;
import team.visceral.organellium.worldgen.phase.VanillaBiomesStatus;
import team.visceral.organellium.worldgen.phase.VanillaNoiseStatus;
import team.visceral.organellium.engine.scheduler.ChunkPosition;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Feeds per-phase worldgen telemetry into the server harness (F7) and the
 * Cytoplasm {@link VanillaPhaseObserver} (FASE 1.F.5.x).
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
 *
 * <p><b>FASE 1.F.5.x (observation-only)</b>: when {@link VanillaPhaseObserver}
 * is enabled (independent of the harness), this mixin also feeds the Cytoplasm
 * observer with the per-phase elapsed nanoseconds via
 * {@code CompletableFuture.whenComplete}. The Cytoplasm observer is itself
 * observation-only — it never executes a phase itself, never drives vanilla
 * execution, never alters vanilla output. Vanilla remains the single source of
 * truth. This is the closure of FASE 1: Cytoplasm is observably plugged into
 * the real worldgen pipeline without changing any vanilla output.</p>
 *
 * <p><b>FASE 2.3.x (active motor real active)</b>: when the Cytoplasm
 * {@code -Dorganellium.cyt.gpuRouting=true} flag is active and the current
 * phase is BIOMES or NOISE, this mixin captures the vanilla context and submits
 * a parallel Cytoplasm task that re-runs the phase on a worker thread. The
 * vanilla execution is racing the Cytoplasm task; the first to complete wins
 * (Cytoplasm's result is telemetry-only by default — vanilla remains source of
 * truth). The {@link VanillaBiomesStatus#upgrade} and
 * {@link VanillaNoiseStatus#upgrade} already contain reflection-based
 * invocation paths that mirror vanilla's
 * {@code chunk.populateBiomes(...)} and {@code FastWorldgen.populateNoise(...)}
 * respectively, so Cytoplasm's racing execution is a faithful re-implementation
 * of vanilla's logic on a different thread.</p>
 */
@Mixin(ChunkStep.class)
public abstract class ChunkStepMixin {
    @Shadow
    public abstract ChunkStatus targetStatus();

    @Inject(method = "apply", at = @At("HEAD"))
    private void organellium$onPhaseStart(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        String raw = this.targetStatus().getName();
        int colon = raw.indexOf(':');
        String phase = (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(Locale.ROOT);

        // FASE 2.8.E / 2.9.B — context capture moved to ChunkStepOffloadMixin's
        // schedulerDriven path (same injection point, keyed by (chunk, phase)).
        // Keeping it here would race with the setReturnValue of that mixin when
        // injection order puts it first (a cancelled HEAD skips later HEAD
        // injectors), so this mixin stays telemetry-only.

        // Diseccionador del pregen (FASE D): count+total por fase, sin el problema de
        // p50/ThreadLocal anidado de ServerChunkMetrics. No-op si el pregen no corre.
        team.visceral.organellium.worldgen.PregenPhaseStats.getInstance().begin();

        // E2 (mecanismo B): gap inter-fase - el BEGIN solo LEE el ancla del END
        // anterior y acumula la espera (no escribe). No-op fuera del pregen.
        team.visceral.organellium.worldgen.PhaseGapStats.getInstance()
                .onPhaseBegin(chunk.getPos().x, chunk.getPos().z, phase);

        OrganelliumServerHarness harness = OrganelliumServerHarness.getInstance();
        if (!harness.isEnabled()) {
            return;
        }
        harness.chunkMetrics().beginPhase(phase);

        // FASE 2.3.x — for BIOMES+NOISE phases, capture the vanilla context and
        // forward it to PhaseRouter so Cytoplasm can racing-execute the phase
        // when cyt.gpuRouting=true. The context passed here is the
        // WorldGenContext — it contains the ChunkGenerator instance, the
        // MultiNoiseSampler setup, and other per-chunk state needed for the
        // Cytoplasm wrapper to invoke the corresponding vanilla method.
        if ("BIOMES".equals(phase) || "NOISE".equals(phase)) {
            ChunkPosition pos = chunk.getPos() == null
                    ? null
                    : new ChunkPosition(chunk.getPos().x, chunk.getPos().z);
            if (pos != null) {
                PhaseRouter.getInstance().onPhaseUpgradeRequested(
                        targetStatus(), pos, context,
                        team.visceral.organellium.worldgen.OrganelliumEngineBridge
                                .getInstance().asyncScheduler());
            }
        }
    }

    @Inject(method = "apply", at = @At("RETURN"))
    private void organellium$onPhaseEnd(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                        ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        String raw = this.targetStatus().getName();
        int colon = raw.indexOf(':');
        String phase = (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(Locale.ROOT);

        // CONTADOR DE CH/s: una completion por (chunk, status). Este RETURN corre
        // exactamente una vez por completion (la invocacion externa de una fase offloadeada
        // NO pasa por aca -- ver cabecera de WorldgenRate). Es el instrumento que faltaba
        // para poder hablar de "ch/s en movimiento".
        team.visceral.organellium.worldgen.WorldgenRate.count(this.targetStatus().getIndex());

        // Diseccionador del pregen (FASE D): cierra la fase abierta en HEAD.
        team.visceral.organellium.worldgen.PregenPhaseStats.getInstance().end(phase);

        // E2 (mecanismo B): el END escribe el ancla de tiempo del salto siguiente.
        team.visceral.organellium.worldgen.PhaseGapStats.getInstance()
                .onPhaseEnd(chunk.getPos().x, chunk.getPos().z, phase);

        // P1 SUPERFICIE: comparador de paridad — INDEPENDIENTE del harness (flag
        // propio, fast path boolean estático). Bajo threading ON este RETURN corre
        // en el worker tras la re-invocación real: exactamente un retorno por chunk.
        if (SurfaceParityDumper.ENABLED) {
            SurfaceParityDumper.getInstance().onPhaseReturn(phase, cir.getReturnValue());
        }
        OrganelliumServerHarness harness = OrganelliumServerHarness.getInstance();
        if (harness.isEnabled()) {
            harness.chunkMetrics().endPhase();
        }

        // FASE 1.F.5.x — feed Cytoplasm VanillaPhaseObserver INDEPENDENTLY of
        // the harness. Single volatile-read when the observer is disabled
        // (zero overhead outside observer runs). The observer is
        // observation-only: it never executes a phase, never alters vanilla
        // output. Vanilla continues to be the source of truth.
        if (VanillaPhaseObserver.getInstance().isEnabled()) {
            long startNanos = System.nanoTime();
            CompletableFuture<ChunkAccess> result = cir.getReturnValue();
            if (result == null) {
                // synchronous failure path — record the dispatch cost only.
                VanillaPhaseObserver.getInstance().recordNanos(phase, System.nanoTime() - startNanos);
                return;
            }
            // whenComplete runs in the worker thread once the async phase
            // completes (or fails). We capture the FULL phase elapsed time —
            // dispatch + async execution — not just dispatch cost.
            final String phaseFinal = phase;
            result.whenComplete((chunkResult, throwable) -> {
                long elapsed = System.nanoTime() - startNanos;
                VanillaPhaseObserver.getInstance().recordNanos(phaseFinal, elapsed);
            });
        }
    }
}
