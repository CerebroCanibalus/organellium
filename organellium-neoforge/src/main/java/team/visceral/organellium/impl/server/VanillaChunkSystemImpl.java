// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import team.visceral.cytoplasm.engine.bridge.ChunkPriority;
import team.visceral.cytoplasm.engine.bridge.ChunkSystem;
import team.visceral.cytoplasm.engine.bridge.DefaultChunkSystem;
import team.visceral.organellium.engine.scheduler.ChunkPosition;

import java.util.List;
import java.util.Set;

/**
 * FASE 2.1 — vanilla-side adapter that wraps Cytoplasm's {@link ChunkSystem}
 * for chunk-position keys. This is the {@code VanillaChunkSystemImpl} mentioned
 * in the FASE 2 plan: it binds the generic Cytoplasm interface to the concrete
 * {@link ChunkPosition} type used by Organellium's engine.
 *
 * <p>FASE 2.1 (observation-only): this implementation does NOT replace vanilla
 * chunk execution. The mixin
 * {@code ChunkMapSchedulingMixin} calls {@link #orderChunks} from its {@code HEAD}
 * injection so the bridge can record what order Cytoplasm would choose. Vanilla
 * still executes chunks in its own order; the recorded order is used for
 * telemetry and FASE 2.2+ will actively use it.</p>
 *
 * <p>FASE 2.2+ (active mode): a {@link #setActive(boolean)} flip + region-partitioning
 * override will let Cytoplasm drive the actual scheduling order. The current
 * implementation already exposes the surface area for that flip; only the
 * override logic is deferred.</p>
 *
 * <p>Multiplayer-first: thin wrapper over {@link DefaultChunkSystem} with
 * vanilla {@link ChunkPosition} typing. All thread-safety inherits from the
 * Cytoplasm default (concurrent maps + atomic counters).</p>
 */
public final class VanillaChunkSystemImpl
        extends DefaultChunkSystem<ChunkPosition>
        implements ChunkSystem<ChunkPosition> {

    /** Vanilla chunk priority mapping: numeric → Cytoplasm enum. */
    public static ChunkPriority mapVanillaPriority(int vanillaPriority) {
        // Vanilla ChunkMap uses levels like 0..8 for distance-based priority
        // (closer = higher). We map heuristically:
        //   0..2  -> URGENT (player is right here)
        //   3..4  -> HIGH (in render distance)
        //   5..6  -> NORMAL (in view distance but not rendered)
        //   7+    -> LOW (background)
        if (vanillaPriority <= 2) {
            return ChunkPriority.URGENT;
        }
        if (vanillaPriority <= 4) {
            return ChunkPriority.HIGH;
        }
        if (vanillaPriority <= 6) {
            return ChunkPriority.NORMAL;
        }
        return ChunkPriority.LOW;
    }

    /** Inverse mapping for telemetry: enum → vanilla range description. */
    public static String describePriority(ChunkPriority p) {
        return switch (p) {
            case URGENT  -> "vanilla[0..2] (player here)";
            case HIGH    -> "vanilla[3..4] (render distance)";
            case NORMAL  -> "vanilla[5..6] (view distance)";
            case LOW     -> "vanilla[7+] (background)";
        };
    }

    /**
     * Constructs an observation-only adapter. FASE 2.2 will switch this to
     * active via {@link #setActive(boolean)} once region partitioning is wired.
     */
    public VanillaChunkSystemImpl() {
        super();
    }

    /** Override hook called by {@code ChunkMapSchedulingMixin} with the actual
     * vanilla priority level (0..8+). We map to Cytoplasm enum and forward. */
    public List<ChunkPosition> orderFromVanillaPriority(Set<ChunkPosition> candidates, int vanillaPriority, int maxBatch) {
        return orderChunks(candidates, mapVanillaPriority(vanillaPriority), maxBatch);
    }

    /** Records a vanilla chunk's start time (mapped from nanos). */
    public void recordBeforeSchedule(ChunkPosition pos, int vanillaPriority, long timestampNanos) {
        onBeforeSchedule(pos, mapVanillaPriority(vanillaPriority), timestampNanos);
    }

    /** Records a vanilla chunk's completion. */
    public void recordChunkComplete(ChunkPosition pos, int vanillaPriority, long elapsedNanos, boolean succeeded) {
        onChunkComplete(pos, mapVanillaPriority(vanillaPriority), elapsedNanos, succeeded);
    }

    /** Convenience: returns the active flag (observation-only by default). */
    public boolean isObservationMode() {
        return !isActive();
    }
}
