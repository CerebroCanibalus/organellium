// [DELTA] Organellium (2026-08-30) - Module: neoforge - FASE 2.8.1
package team.visceral.organellium.impl.server.duck;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * FASE 2.8.1 — duck interface ported from C2ME's
 * {@code com.ishland.c2me.base.common.theinterface.IFastChunkHolder}.
 *
 * <p>Exposes a fast path to obtain a fully-loaded {@link LevelChunk} from a
 * {@link ChunkHolder}, bypassing the standard async resolution that vanilla
 * uses (which waits on {@code CompletableFuture} even after the chunk is
 * ready). Cytoplasm's async scheduler can call this when it needs the chunk
 * immediately for state-machine transitions on a the chunk holder.</p>
 *
 * <p>Ported prefix from {@code c2me$} to {@code organellium$}; signature is
 * otherwise identical to the C2ME upstream interface so C2ME patterns stay
 * recognisable to reviewers familiar with the upstream codebase.</p>
 *
 * <p>Multiplayer-first: the fast path reads the cached chunk field without
 * sync, which is safe because {@link ChunkHolder} already publishes the chunk
 * via its own volatile field; this accessor just exposes that field
 * publicly for Cytoplasm consumers.</p>
 */
public interface IFastChunkHolder {

    /**
     * Returns the immediately-loaded {@link LevelChunk} attached to this
     * holder, or {@code null} if the chunk has not reached FULL status yet.
     * Vanilla's {@code ChunkHolder#getOrAwaitFullChunk} blocks on a
     * {@code CompletableFuture} which serialises callers — the fast path is
     * intended for cases where the caller already knows the chunk is ready
     * and just needs a synchronous handle to it.
     */
    LevelChunk organellium$immediateWorldChunk();
}