// [DELTA] Organellium (2026-08-30) - Module: neoforge - FASE 2.8.1
package team.visceral.organellium.impl.server.duck;

import net.minecraft.server.level.ChunkMap;

/**
 * FASE 2.8.1 — duck interface ported from C2ME's
 * {@code com.ishland.c2me.base.common.scheduler.IVanillaChunkManager}.
 *
 * <p>Exposes the Cytoplasm {@link team.visceral.cytoplasm.engine.bridge.ChunkSystem}
 * orchestrator attached to a vanilla {@link ChunkMap}. In C2ME the accessor
 * returned a {@code SchedulingManager}; in Organellium we use our own
 * {@code ChunkSystem} (same purpose, different implementation) which is the
 * entry point FASE 2.1 plumbed in.</p>
 *
 * <p>The ChunkMap mixin (FASE 2.1 {@code ChunkMapSchedulingMixin}) stores the
 * {@code ChunkSystem} instance on the ChunkMap via a {@code @Mixin}-implements
 * accessor; this duck interface lets other parts of the codebase (and future
 * mixins from FASE 2.6+) retrieve that instance without reflection.</p>
 *
 * <p><b>Multiplayer-first</b>: per-server {@code ChunkSystem} orchestrator
 * is shared by all the chunk holders on a single server. Different servers
 * (singleplayer, multiplayer) instantiate independent {@code ChunkSystem}
 * instances.</p>
 */
public interface IVanillaChunkManager {

    /**
     * Returns the Cytoplasm {@code ChunkSystem} orchestrator currently
     * attached to this {@link ChunkMap}. May be {@code null} if the engine
     * bridge was not enabled at startup (e.g. {@code -Dorganellium.engine.force=false}
     * AND compat manager disabled it).
     *
     * @return the active ChunkSystem, or {@code null} if observation-only mode
     */
    Object organellium$getSchedulingManager();
}