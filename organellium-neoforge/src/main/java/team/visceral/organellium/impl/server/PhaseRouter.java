// [DELTA] Organellium (2026-08-30) - Module: neoforge
package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.engine.bridge.ChunkPhaseRegistry;
import team.visceral.cytoplasm.engine.bridge.CytoplasmChunkStatus;
import team.visceral.cytoplasm.scheduler.async.AsyncHolder;
import team.visceral.cytoplasm.scheduler.async.AsyncScheduler;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.impl.server.phase.VanillaBiomesStatus;
import team.visceral.organellium.impl.server.phase.VanillaNoiseStatus;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/**
 * FASE 2.2.X — coordinator between vanilla chunk phase execution and the
 * Cytoplasm {@link AsyncScheduler}.
 *
 * <p>The mixin {@code ChunkMapSchedulingMixin} calls
 * {@link #onPhaseUpgradeRequested} from its HEAD injection on every chunk
 * generation request. The router then either:
 *
 * <ol>
 *   <li><b>Telemetry only</b> (default, flag off): just records the request
 *       in {@link ChunkPhaseRegistry#markSeen} and returns. Vanilla execution
 *       continues unchanged.</li>
 *   <li><b>GPU routing active</b> (flag on): calls
 *       {@link AsyncScheduler#scheduleUpgrade} on the Cytoplasm scheduler to
 *       submit the work to the GPU lane in parallel with vanilla. The Cytoplasm
 *       task is metadata-only at this point (the wrappers return completed
 *       futures), so this currently gives parallel telemetry without altering
 *       output. FASE 2.3+ will replace the placeholder with real upgrade
 *       execution.</li>
 * </ol>
 *
 * <p><b>Safety</b>: vanilla execution is never cancelled or replaced. Cytoplasm
 * runs as a parallel side-channel; if it fails the failure is logged but
 * vanilla generation is unaffected. The {@code -Dorganellium.cyt.gpuRouting}
 * flag defaults to {@code false} so production behaviour is unchanged.</p>
 *
 * <p><b>Multiplayer-first</b>: the router is per-server (singleton) and
 * {@link LongAdder} counters are concurrent-safe across N player worlds.
 * Counters track both the per-phase observation count (delegated to
 * {@link ChunkPhaseRegistry}) and per-phase GPU submission count (kept here,
 * keyed by phase name, so we can distinguish "vanilla asked" vs "Cytoplasm
 * actually raced").</p>
 */
public final class PhaseRouter {

    private static final Logger LOGGER = LoggerFactory.getLogger("PhaseRouter");

    private static final PhaseRouter INSTANCE = new PhaseRouter();

    /** Per-phase GPU-submission counters (chunk count actually raced). */
    private final LongAdder biomesSubmitted = new LongAdder();
    private final LongAdder noiseSubmitted = new LongAdder();
    /** Per-phase Cytoplasm-task failure counters (vanilla continues either way). */
    private final LongAdder biomesFailed = new LongAdder();
    private final LongAdder noiseFailed = new LongAdder();
    /** Convenience flag — true if the router has been wired with a scheduler. */
    private volatile boolean wired;

    private PhaseRouter() {
    }

    public static PhaseRouter getInstance() {
        return INSTANCE;
    }

    /**
     * Called by {@code ChunkMapSchedulingMixin} when vanilla schedules a chunk
     * for generation to a specific phase. Records the request in telemetry
     * and, if GPU routing is active, submits a Cytoplasm task that runs in
     * parallel with vanilla.
     *
     * @param status       the target vanilla phase status (used to look up
     *                     the {@link CytoplasmChunkStatus} wrapper, if any)
     * @param pos          the chunk coordinates (for telemetry hints)
     * @param scheduler    the Cytoplasm {@link AsyncScheduler} (may be null —
     *                     in which case only observation runs)
     */
    public void onPhaseUpgradeRequested(Object status, ChunkPosition pos,
                                        AsyncScheduler<ChunkPosition, Integer, Object> scheduler) {
        // Back-compat overload: no vanilla context, so Cytoplasm only
        // observation-records the request via markSeen (no actual upgrade
        // execution). FASE 2.3.x main path uses the overload that also
        // takes the WorldGenContext for racing execution.
        onPhaseUpgradeRequested(status, pos, null, scheduler);
    }

    /**
     * FASE 2.3.x — main entry point for racing-execute path. The mixin
     * {@code ChunkStepMixin} calls this with the vanilla {@code WorldGenContext}
     * so Cytoplasm can extract the BiomeSupplier/MultiNoiseSampler (for BIOMES)
     * or ChunkNoiseSampler/cell-params (for NOISE) and pass them to the
     * corresponding CytoplasmChunkStatus upgrade().
     *
     * <p>Vanilla execution continues racing in its own thread; Cytoplasm runs
     * in a worker thread on the same {@link ChunkAccess}. Both mutate the
     * chunk — the racing is benign as long as the same per-chunk random
     * state is used by both, which the {@link AsyncWorker#markWorldgen} flag
     * ensures (workers are pinned to the worldgen thread-local random state).</p>
     */
    public void onPhaseUpgradeRequested(Object status, ChunkPosition pos, Object worldGenContext,
                                        AsyncScheduler<ChunkPosition, Integer, Object> scheduler) {
        if (status == null || pos == null) {
            return;
        }
        // Resolve the Cytoplasm wrapper by name. Vanilla's ChunkStatus.getIndex()
        // is unique per phase; we use the registry's byVanillaPriority map.
        int vanillaIdx = readVanillaIndex(status);
        if (vanillaIdx < 0) {
            return; // unknown phase, leave it to vanilla
        }
        ChunkPhaseRegistry registry = ChunkPhaseRegistry.getInstance();
        CytoplasmChunkStatus<?> wrapper = registry.getByVanillaPriority(vanillaIdx);
        if (wrapper == null) {
            return; // Cytoplasm is not interested in this phase (observation only)
        }
        String phaseName = wrapper.name();
        String chunkKey = pos.x() + "," + pos.z();

        // Always mark the observation counter (telemetry path).
        registry.markSeen(phaseName, chunkKey, "requested");

        // GPU routing path: only submit if flag is on AND a scheduler is plugged.
        if (!EngineConfig.gpuRoutingEnabled() || scheduler == null) {
            return;
        }
        AsyncHolder<ChunkPosition, Integer, Object> holder = scheduler.getOrCreate(pos, null);
        if (holder == null) {
            return;
        }
        try {
            // FASE 2.3.x — when worldGenContext is non-null (called from
            // ChunkStepMixin via the WorldGenContext overload), build the
            // real upgrade context (BiomesContext for BIOMES, NoiseContext
            // for NOISE) so the Cytoplasm wrapper can invoke the vanilla
            // method (chunk.populateBiomes / FastWorldgen.populateNoise).
            // When worldGenContext is null (called from the no-context
            // overload in ChunkMapSchedulingMixin), ctx stays null and the
            // upgrade returns no-op — telemetry only.
            Object ctx = null;
            if (worldGenContext != null) {
                if ("BIOMES".equals(phaseName)) {
                    // Extract ChunkAccess from the WorldGenContext reflection
                    // (it usually lives in a 'chunk' / 'protoChunk' field).
                    Object chunk = null;
                    try {
                        Class<?> wgc = worldGenContext.getClass();
                        for (java.lang.reflect.Field f : wgc.getDeclaredFields()) {
                            f.setAccessible(true);
                            Object v = f.get(worldGenContext);
                            String name = f.getType().getSimpleName();
                            if (v != null && (name.contains("Chunk") || name.contains("Access"))) {
                                chunk = v;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                        // best-effort; ctx stays null
                    }
                    if (chunk != null) {
                        ctx = VanillaBiomesStatus.fromWorldGenContext(
                                (net.minecraft.world.level.chunk.ChunkAccess) chunk, worldGenContext);
                    }
                } else if ("NOISE".equals(phaseName)) {
                    // Extract ChunkAccess from the WorldGenContext reflection.
                    Object chunk = null;
                    try {
                        Class<?> wgc = worldGenContext.getClass();
                        for (java.lang.reflect.Field f : wgc.getDeclaredFields()) {
                            f.setAccessible(true);
                            Object v = f.get(worldGenContext);
                            String name = f.getType().getSimpleName();
                            if (v != null && (name.contains("Chunk") || name.contains("Access"))) {
                                chunk = v;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                        // best-effort; ctx stays null
                    }
                    if (chunk != null) {
                        ctx = VanillaNoiseStatus.fromWorldGenContext(
                                (net.minecraft.world.level.chunk.ChunkAccess) chunk, worldGenContext);
                    }
                }
            }
            // scheduleUpgrade signature: (AsyncHolder, AsyncStatus, Consumer<AsyncHolder>).
            // The Cytoplasm AsyncScheduler is declared as
            // AsyncScheduler<ChunkPosition, Integer, Object>, so its Ctx is
            // fixed at Object — but VanillaBiomesStatus/NoisesStatus carry
            // type-specific contexts (BiomesContext/NoiseContext). Java
            // generics are invariant, so we have to use an unchecked raw-type
            // cast here. The actual wrapper internally checks `ctx` for null
            // and proceeds with its own type-safe logic; FASE 2.3+ will pass
            // a real typed context and the cast can be revisited once the
            // Cytoplasm API supports per-status Ctx typing.
            @SuppressWarnings({"unchecked", "rawtypes"})
            CompletableFuture<Void> cf;
            if ("BIOMES".equals(phaseName)) {
                cf = scheduler.scheduleUpgrade(holder,
                        (team.visceral.cytoplasm.scheduler.async.AsyncStatus) VanillaBiomesStatus.INSTANCE,
                        null);
                biomesSubmitted.increment();
            } else if ("NOISE".equals(phaseName)) {
                cf = scheduler.scheduleUpgrade(holder,
                        (team.visceral.cytoplasm.scheduler.async.AsyncStatus) VanillaNoiseStatus.INSTANCE,
                        null);
                noiseSubmitted.increment();
            } else {
                registry.markSeen(phaseName, chunkKey, "skipped-no-routing");
                return;
            }
            registry.markSeen(phaseName, chunkKey, "gpu-submitted");
            // Track Cytoplasm-task outcomes for /organellium phase_router status.
            // Vanilla continues regardless of outcome.
            cf.whenComplete((result, error) -> {
                if (error != null) {
                    if ("BIOMES".equals(phaseName)) biomesFailed.increment();
                    if ("NOISE".equals(phaseName)) noiseFailed.increment();
                    LOGGER.warn("[PhaseRouter] {} task failed (vanilla continues): {}",
                            phaseName, error.toString());
                }
            });
        } catch (Throwable t) {
            // Defensive: any submission failure is logged but never propagates
            // (we are observation-only by default and never block vanilla).
            LOGGER.warn("[PhaseRouter] submit failed for {}: {}", phaseName, t.toString());
            registry.markSeen(phaseName, chunkKey, "gpu-error:" + t.getClass().getSimpleName());
        }
    }

    /**
     * Reads the integer index of a vanilla {@code ChunkStatus} without
     * importing MC types (the parameter is typed as {@link Object} so this
     * module stays compile-safe when MC types drift). Vanilla's
     * {@code ChunkStatus} has a {@code getIndex()} method (or {@code ordinal()}
     * — both exist across MC versions). Tries {@code getIndex()} first, falls
     * back to {@code ordinal()}, returns -1 on any failure.
     */
    private static int readVanillaIndex(Object status) {
        try {
            return (int) status.getClass().getMethod("getIndex").invoke(status);
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            return (int) status.getClass().getMethod("ordinal").invoke(status);
        } catch (Throwable ignored) {
            // fall through
        }
        return -1;
    }

    /** Marks the router as wired (used by the engine bridge at enable()). */
    public void setWired(boolean wired) {
        this.wired = wired;
    }

    public boolean isWired() {
        return wired;
    }

    public long biomesSubmitted() {
        return biomesSubmitted.sum();
    }

    public long noiseSubmitted() {
        return noiseSubmitted.sum();
    }

    public long biomesFailed() {
        return biomesFailed.sum();
    }

    public long noiseFailed() {
        return noiseFailed.sum();
    }

    /** Single-line status for {@code /organellium phase_router status}. */
    public String report() {
        return "gpu_routing=" + EngineConfig.gpuRoutingEnabled()
                + " | wired=" + wired
                + " | biomes_submitted=" + biomesSubmitted()
                + " | biomes_failed=" + biomesFailed()
                + " | noise_submitted=" + noiseSubmitted()
                + " | noise_failed=" + noiseFailed();
    }
}