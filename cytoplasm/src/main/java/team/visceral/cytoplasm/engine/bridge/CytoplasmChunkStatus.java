// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import team.visceral.cytoplasm.scheduler.async.AsyncStatus;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;

/**
 * FASE 2.2 — Cytoplasm's per-phase chunk status wrapper (zero MC deps).
 *
 * <p>Extends {@link AsyncStatus} with phase-level metadata so the Cytoplasm
 * scheduler can route phase work to the appropriate executor lane (BUILD/IO/
 * GPU/GENERAL). Concrete implementations live in {@code organellium-neoforge}
 * (e.g. {@code VanillaBiomesStatus}, {@code VanillaNoiseStatus}) and wrap the
 * corresponding vanilla {@code ChunkStatus.apply} body — vanilla continues to
 * execute the phase logic; Cytoplasm coordinates the upgrade.</p>
 *
 * <p><b>Why a wrapper (not a rewrite) of vanilla ChunkStatus</b>: vanilla's
 * {@code ChunkStatus} is the public API for chunk generation; rewriting it is
 * invasive and high-risk (C2ME's {@code NewChunkStatus} is ~1.5MB of ported
 * code, and FASE 0 archived the F8 big-bang attempt for the same reason).
 * Wrapping is observation-friendly (FASE 2.1 already does it for ordering)
 * and lets us activate GPU/IO routing one phase at a time without breaking
 * any other phase.</p>
 *
 * <p><b>Multiplayer-first</b>: each phase's upgrade can be scheduled via
 * {@link team.visceral.cytoplasm.scheduler.async.AsyncScheduler#scheduleUpgrade},
 * which uses lane-aware executors. BIOMES and NOISE can be routed to the GPU
 * lane (FASE 1.D's {@code GpuBiomeNoiseStatus}); SURFACE/CARVERS to the IO lane;
 * the rest stay on BUILD. Server-thread parallelism is bounded per player
 * (cross-holder deps via {@code attachDependency}) so a single bot flood
 * cannot starve the whole server.</p>
 *
 * <p><b>Pure logic, zero Minecraft dependency</b>: lives in Cytoplasm so the
 * phase registry and AsyncStatus contract can be unit-tested without booting
 * a Minecraft client/server. The vanilla-side adapter (per-phase impl
 * classes) lives in {@code organellium-neoforge}.</p>
 *
 * @param <Ctx> the context type passed to {@link AsyncStatus#upgrade} — for
 *              vanilla implementations, this is typically {@code ChunkAccess}
 *              (MC-dependent); for tests it can be any marker type.
 */
public interface CytoplasmChunkStatus<Ctx> extends AsyncStatus<Ctx> {

    /**
     * Canonical phase name (e.g. {@code "BIOMES"}, {@code "NOISE"}, {@code "SURFACE"},
     * {@code "CARVERS"}, {@code "FEATURES"}, {@code "INITIALIZE_LIGHT"},
     * {@code "LIGHT"}). Used for logging and {@link ChunkSystem#orderChunks}
     * telemetry. Implementation should always return the same value.
     */
    String name();

    /**
     * Vanilla {@code ChunkStatus.getIndex()} value this phase wraps. Lets
     * Cytoplasm correlate its phase ordering with vanilla's existing priority
     * buckets. Returns the ordinal of the wrapped vanilla status.
     */
    int vanillaPriority();

    /**
     * The {@link AsyncTask.Lane} this phase prefers. Scheduler routes the
     * {@code upgrade()} work to the corresponding lane's executor. Multiple
     * phases may share the same lane (e.g. NOISE + BIOMES both go to GPU).
     */
    AsyncTask.Lane preferredLane();

    /**
     * Returns {@code true} when this phase can be parallelized across multiple
     * chunks without violating per-chunk state invariants. Used by the
     * scheduler to decide whether to allow region batching. Vanilla's NOISE
     * and BIOMES phases are inherently per-chunk and embarrassingly parallel;
     * CARVERS and FEATURES depend on neighbour chunks so they need cross-holder
     * deps before they can run.
     */
    default boolean isParallelizable() {
        // Default: conservative. Override for BIOMES, NOISE, SURFACE.
        return false;
    }

    /**
     * Returns the set of vanilla {@code ChunkStatus} names this phase
     * depends on (must complete before this phase runs). Empty by default;
     * SURFACE depends on NOISE + BIOMES, CARVERS depends on SURFACE, etc.
     * Cytoplasm uses these to wire {@code attachDependency} automatically.
     */
    default java.util.Set<String> dependsOn() {
        return java.util.Set.of();
    }
}