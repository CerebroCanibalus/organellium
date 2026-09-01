// [DELTA] Organellium (2026-08-30) - Module: neoforge - FASE 2.8.1
package team.visceral.organellium.impl.server.duck;

import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * FASE 2.8.1 — duck interface for the chunk's {@link ChunkStorage} class
 * (renamed from upstream C2ME's {@code VersionedChunkStorage} in MC 1.21.1),
 * ported from C2ME's {@code com.ishland.c2me.base.mixin.access.IVersionedChunkStorage}.
 *
 * <p>Used by FASE 2.11 (async chunk I/O rewrite, c2me-rewrites-chunkio 7 files)
 * to coordinate Cytoplasm worker completion with vanilla's async chunk
 * read/write pipeline. Without this accessor, the rewrite cannot intercept
 * the I/O worker without resorting to reflection.</p>
 *
 * <p>Multiplayer-first: each {@link ChunkStorage} instance is bound to a
 * single chunk-storage directory (one per dimension). Different dimensions
 * (overworld, nether, end) on the same server have independent instances.</p>
 */
@Mixin(ChunkStorage.class)
public interface IVersionedChunkStorage {

    /**
     * Returns the I/O worker for this chunk storage. Used by FASE 2.11 to
     * know which executor to schedule async chunk reads/writes on.
     */
    @Accessor
    IOWorker organellium$getWorker();

    /**
     * Invoker for the package-private {@code ChunkStorage#getStorageKey()}.
     * The result identifies the chunk-storage directory in a vanilla-friendly
     * way (dimension + chunk storage type) so FASE 2.11 can route async tasks
     * correctly when multiple storages are in flight.
     */
    @Invoker("getStorageKey")
    Object organellium$invokeGetStorageKey();
}