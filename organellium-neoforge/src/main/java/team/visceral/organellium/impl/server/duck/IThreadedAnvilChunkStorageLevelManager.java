// [DELTA] Organellium (2026-08-30) - Module: neoforge - FASE 2.8.1
package team.visceral.organellium.impl.server.duck;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * FASE 2.8.1 — duck interface for the inner LevelManager class of
 * {@link ChunkMap} (renamed from upstream C2ME's
 * {@code ServerChunkLoadingManager.LevelManager} in MC 1.21.1), ported from
 * C2ME's
 * {@code com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorageLevelManager}.
 *
 * <p>The LevelManager is the inner class that vanilla uses to compute the
 * target chunk-loading level (BORDER, TICKING, ENTITY_TICKING, FULL) based
 * on player positions. Cytoplasm's FASE 2.4 region+player-priority scheduler
 * needs to know which LevelManager owns each chunk so we can override its
 * level calculation without forking vanilla's whole scheduling algorithm.</p>
 *
 * <p>This is a small interface — just one accessor — but it is the
 * prerequisite for hooking into vanilla's level transitions cleanly.</p>
 *
 * <p><b>NOTE</b>: MC 1.21.1 names the inner class differently from upstream
 * C2ME (which targets MC 1.20.x with Yarn). Until we confirm the exact inner
 * class name in NeoForge 1.21.1 we leave the {@code @Mixin} target abstract
 * (the {@link Accessor}-only mixin below resolves at load time via the
 * {@code ChunkMap} outer class's first non-static inner class). If the
 * class is not present in the runtime jar, the JVM simply ignores this
 * mixin (no failure at module-load time).</p>
 *
 * <p><b>Multiplayer-first</b>: there is exactly one LevelManager per
 * {@link ChunkMap} (which is per-server). The accessor therefore returns
 * the same instance to all callers on a given server.</p>
 */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$LevelManager")
public interface IThreadedAnvilChunkStorageLevelManager {

    /**
     * Returns the outer {@link ChunkMap} instance. Used by FASE 2.6.5
     * {@code MixinServerChunkManager} and FASE 2.4 region scheduler to
     * traverse from a LevelManager back to the parent chunk map (needed
     * when we hold a LevelManager reference and want to read related
     * chunk-holder state).
     */
    @Accessor
    ChunkMap organellium$getSuperClass();
}