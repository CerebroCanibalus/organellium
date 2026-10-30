// [DELTA] Organellium (2026-10-20) - Module: neoforge - REGISTRO de la espera del server thread.
//
// QUE HACE:
//   Marca el intervalo del server thread dentro de `ServerChunkCache.getChunk(...)`. Cuando el
//   chunk no esta listo, ese metodo se QUEDA en `MainThreadExecutor.managedBlock`
//   (ServerChunkCache.java:159) => el server thread esta bloqueado esperando al pipeline de
//   chunks. Con el intervalo medido, el watchdog puede decir "el server thread espera el chunk
//   (x,z) desde hace N ms" SIN jstack.
//
// POR QUE ESTE PUNTO y no otro:
//   `managedBlock` es el punto de espera REAL (el park de 100 us esta en
//   BlockableEventLoop.waitForTasks:141). Marcar el `getChunk` entero cubre el caso completo
//   (pedir -> esperar -> recibir) y de paso mide la ESPERA, que es lo que siente el jugador.
//
// OJO (el deadlock de arranque, medido):
//   El unico bombeo del despacho de generacion es `MainThreadExecutor.pollTask` ->
//   `runDistanceManagerUpdates` -> `chunkMap.runGenerationTasks` (ServerChunkCache.java:563).
//   O sea: el despacho tiene que poder correr CON EL SERVER THREAD BLOQUEADO. Si algún dia se
//   mueve al tick loop, el arranque se cuelga en `MinecraftServer.setInitialSpawn` con todos
//   los ejecutores ociosos (build/_jstack_f3.txt). Este mixin NO cambia ese bombeo: solo mira.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.GetChunkAtribucion;
import team.visceral.organellium.worldgen.ServerChunkWaitState;
import team.visceral.organellium.worldgen.ServerStallWatchdog;

@Mixin(ServerChunkCache.class)
public abstract class MixinServerChunkCacheWait {

    @Shadow
    @Final
    public ServerLevel level;

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"))
    private void organellium$waitEnter(int x, int z, ChunkStatus status, boolean create,
                                       CallbackInfoReturnable<ChunkAccess> cir) {
        // [DELTA] (2026-10-30) ATRIBUCION POR SITIO. Apagada por defecto (`organellium.probe.getchunk`).
        // Con la bandera apagada esto es UNA lectura de `static final boolean`; con ella encendida
        // mira el stack 1 de cada 4096 llamadas. Existe porque el contador total decia 14 M de
        // llamadas y no decia quien las hacia. (x_x)
        if (GetChunkAtribucion.ON) {
            GetChunkAtribucion.registrar();
        }

        ServerChunkWaitState.getInstance().enter(x, z, status, this.level.getServer());
        // El watchdog arranca perezoso: el hilo solo existe si hay un server que esperar.
        if (ServerStallWatchdog.enabled()) {
            ServerStallWatchdog.getInstance().ensureStarted();
        }
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("RETURN"))
    private void organellium$waitExit(int x, int z, ChunkStatus status, boolean create,
                                      CallbackInfoReturnable<ChunkAccess> cir) {
        ServerChunkWaitState.getInstance().exit();
    }
}
