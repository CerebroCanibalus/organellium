// [DELTA] Organellium (2026-08-30) - Module: neoforge - FASE 2.8.1
package team.visceral.organellium.impl.server.duck;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.Executor;

/**
 * FASE 2.8.1 — duck interface for {@link ChunkMap}, ported from C2ME's
 * {@code com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage}.
 *
 * <p><b>Scope</b>: this is a <i>subset</i> of the upstream C2ME interface,
 * containing only the methods FASE 2.6 threading fixes and FASE 2.3 motor
 * real need. The full upstream interface exposes ~16 accessors/invokers —
 * porting all of them in one go would create dead code paths, so we ship
 * the minimum required subset and grow it incrementally as FASE 2.6 makes
 * use of each method.</p>
 *
 * <p>Currently exposed methods (priority order):
 * <ul>
 *   <li>{@link #organellium$getMainInvokingExecutor()} — required for
 *       submitting tasks to vanilla's main thread (PhaseRouter FASE 2.2.X,
 *       FutureMixinServerChunkManager FASE 2.6.5).</li>
 *   <li>{@link #organellium$invokeGetChunkHolder(long)} — required for
 *       FASE 2.6.5 ServerChunkManager mixin (cross-holder query without
 *       going through the public ChunkHolder API).</li>
 *   <li>{@link #organellium$getPointOfInterestStorage()} — required for
 *       FASE 2.6.6 World mutation safety (POI mutations are not thread-safe
 *       and need coordination).</li>
 * </ul>
 *
 * <p>Methods NOT exposed (yet): {@code getWorld}, {@code invokeSave},
 * {@code invokeUpdateHolderMap}, {@code getGenerationContext},
 * {@code getLightingProvider} (class name differs in 1.21.1 — needs re-check
 * before adding), {@code invokeSendToPlayers}, {@code invokeOnChunkStatusChange},
 * {@code getChunkToNextSaveTimeMs}, {@code getCurrentChunkHolders},
 * {@code setChunkHolderListDirty}, {@code invokeGetUpdatedChunkNbt},
 * {@code getLevelManager}. These will be added when FASE 2.6 needs them.</p>
 *
 * <p><b>Multiplayer-first</b>: every accessor here returns the per-server
 * singleton for that field. There is one {@link ChunkMap} per
 * {@code ServerWorld}, so each server (singleplayer/multiplayer) gets its
 * own independent set of values.</p>
 */
@Mixin(ChunkMap.class)
public interface IThreadedAnvilChunkStorage {

    /**
     * Returns the main-thread executor vanilla uses for chunk-management
     * tasks (light updates, broadcast, etc.). Cytoplasm submits its async
     * completion callbacks via this executor so vanilla's state machine is
     * only mutated from the main thread.
     */
    @Accessor
    Executor organellium$getMainInvokingExecutor();

    /**
     * Inkoker for the package-private {@code ChunkMap#getChunkHolder(long)}
     * method. Used by FASE 2.6.5 {@code MixinServerChunkManager} to look up
     * ChunkHolders from Cytoplasm workers without going through the public
     * API (which forces a callback onto the main thread).
     */
    @Invoker("getChunkHolder")
    ChunkHolder organellium$invokeGetChunkHolder(long pos);

    /**
     * Returns the {@link PoiManager} for this chunk manager. POI mutations
     * from worldgen workers need to be coordinated (FASE 2.6.6 + FASE 2.10
     * compat shim for Starlight/BOP which both mutate POI during worldgen).
     */
    @Accessor
    PoiManager organellium$getPointOfInterestStorage();
}