// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.B
//
// Mixin GenerationChunkHolder (Mojang = C2ME's ChunkHolder) to inject
// a per-chunk StampedLock.
//
// Pattern:
// - C2ME mixes ChunkHolder to add ReentrantLock + lock()/unlock() pattern.
// - We use StampedLock (Java 21) which has optimistic read mode (CAS-only,
//   no lock) and pessimistic write mode. Optimistic reads are CPU-cheap,
//   writes atomic. Better fit than ReentrantLock for the read-heavy
//   vanilla worldgen path.
//
// Lock acquisition semantics in Cytoplasm workers:
// - Worker enters worker pool (PriorityExecutorPool.BUILD lane).
// - Worker calls ChunkHolder.organellium$acquireWriteLock() BEFORE touching
//   the chunk's blocks/palette/tick state.
// - Different chunks = different locks = no blocking.
// - Same chunk = serialized (but that's correctness, not a perf bug).

package team.visceral.organellium.impl.mixin.features.worldgen_threading;

import net.minecraft.server.level.GenerationChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import team.visceral.organellium.impl.server.duck.IChunkLock;

import java.util.concurrent.locks.StampedLock;

@Mixin(GenerationChunkHolder.class)
public abstract class MixinGenerationChunkHolder implements IChunkLock {

    /**
     * Per-chunk StampedLock. Used to serialise Cytoplasm worker mutations
     * on this chunk holder. Different chunks have different lock instances
     * (so workers on different chunks do NOT block each other).
     */
    @Unique
    private final StampedLock organellium$lock = new StampedLock();

    @Override
    public long organellium$acquireWriteLock() {
        return organellium$lock.writeLock();
    }

    @Override
    public void organellium$releaseWriteLock(long stamp) {
        organellium$lock.unlockWrite(stamp);
    }

    @Override
    public long organellium$tryAcquireWriteLock() {
        return organellium$lock.tryWriteLock();
    }

    @Override
    public long organellium$tryOptimisticRead() {
        return organellium$lock.tryOptimisticRead();
    }

    @Override
    public boolean organellium$validateOptimisticRead(long stamp) {
        return organellium$lock.validate(stamp);
    }
}
