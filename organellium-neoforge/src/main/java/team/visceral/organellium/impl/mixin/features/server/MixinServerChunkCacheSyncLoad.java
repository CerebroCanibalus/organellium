// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 2d-refine
//
// ADR 0006 paso 2d-refine — marca el chunk que el server thread espera
// SINCronicamente. Mecanismo de C2ME (`SchedulingManager.setCurrentSyncLoad`
// desde el `managedBlock` del server thread): el chunk que BLOQUEA al server
// thread es el mas urgente, y sus vecinos (Chebyshev <= 8) suben de prioridad.
//
// `ServerChunkCache.getChunk` en el server thread hace `managedBlock` hasta que
// el chunk esta listo. Marcamos (x,z) al entrar y lo limpiamos al salir.
// Gate: motor + cyt.ownScheduling (si OFF, no toca nada).

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.scheduler.OrganelliumSchedulingOwner;

@Mixin(ServerChunkCache.class)
public abstract class MixinServerChunkCacheSyncLoad {

    @Shadow
    @Final
    private Thread mainThread;

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"))
    private void organellium$markSyncLoad(int x, int z, ChunkStatus status, boolean create,
                                          CallbackInfoReturnable<ChunkAccess> cir) {
        if (!EngineConfig.motorEnabled() || !EngineConfig.ownScheduling()) {
            return;
        }
        if (Thread.currentThread() == this.mainThread) {
            OrganelliumSchedulingOwner.getInstance().setCurrentSyncLoad(x, z);
        }
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("RETURN"))
    private void organellium$clearSyncLoad(int x, int z, ChunkStatus status, boolean create,
                                           CallbackInfoReturnable<ChunkAccess> cir) {
        if (!EngineConfig.motorEnabled() || !EngineConfig.ownScheduling()) {
            return;
        }
        if (Thread.currentThread() == this.mainThread) {
            OrganelliumSchedulingOwner.getInstance().clearCurrentSyncLoad();
        }
    }
}
