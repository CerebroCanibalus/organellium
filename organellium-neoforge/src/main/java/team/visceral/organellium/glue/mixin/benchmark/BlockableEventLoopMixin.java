// [DELTA] Lenin F0.2 - sonda de atascos del hilo server (2026-10-16).
package team.visceral.organellium.glue.mixin.benchmark;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ChunkJamProbe;

import java.util.function.BooleanSupplier;

/**
 * El embudo UNICO del bloqueo del hilo server.
 *
 * <p>Todo el bloqueo del hilo server pasa por {@code BlockableEventLoop.managedBlock}:
 *
 * <pre>
 *   public void managedBlock(BooleanSupplier cond) {
 *       this.blockingCount++;
 *       try { while (!cond.getAsBoolean()) { if (!this.pollTask()) this.waitForTasks(); } }
 *       finally { this.blockingCount--; }
 *   }
 *   public void waitForTasks() { Thread.yield(); LockSupport.parkNanos("waiting for tasks", 100000L); }
 * </pre>
 *
 * <p><b>No</b> es un artefacto de polling: {@code tell()} hace {@code unpark} al encolar una
 * tarea, y la finalizacion de un chunk SI encola una ({@code ChunkMap:683}). Lo que se mide es
 * <b>dependencia genuina</b> -- la hipotesis del "piso de 100us" fue refutada leyendo el codigo.
 *
 * <p><b>Concurrencia</b>: el probe solo lo toca el hilo server. Pero OJO: los loops de tareas
 * tambien existen en el cliente ({@code Minecraft} lo es). El probe no sincroniza, asi que la
 * sonda se arma SOLO en el harness del server dedicado; en el cliente los contadores serian
 * sucios pero no rompen nada (no hay lectura).
 *
 * <p><b>Costo</b>: cero cuando el flag esta apagado -- {@code ChunkJamProbe.enter()/exit()}
 * empiezan con un `if (!ENABLED) return;` y {@code ENABLED} es `static final`, asi que el JIT
 * lo pliega tras inlinear.
 */
@Mixin(BlockableEventLoop.class)
public abstract class BlockableEventLoopMixin {

    @Inject(method = "managedBlock", at = @At("HEAD"), require = 1)
    private void organellium$chunkJamEnter(BooleanSupplier condition, CallbackInfo ci) {
        ChunkJamProbe.enter();
    }

    @Inject(method = "managedBlock", at = @At("RETURN"), require = 1)
    private void organellium$chunkJamExit(BooleanSupplier condition, CallbackInfo ci) {
        ChunkJamProbe.exit();
    }

    /**
     * TERCER punto: la ejecucion de UNA tarea del loop.
     *
     * <p>Hace falta porque {@code MinecraftServer.waitUntilNextTick()} es un <b>HIBRIDO</b>:
     * <pre>
     *   runAllTasks();                            // drena la cola (TRABAJO)
     *   managedBlock(() -&gt; !haveTime());          // espera al reloj (OCIOSO)
     * </pre>
     * Medido 2026-10-17: ese bloque se llevaba el <b>96.4%</b> del bloqueo (16269ms de 16880ms).
     * Sin cronometrar las tareas NO se puede decir si eso es un atasco o el server esperando
     * el siguiente tick -- dos conclusiones opuestas con el mismo numero.
     *
     * <p>{@code ocioso = managedBlock_total - doRunTask_total}.
     */
    @Inject(method = "doRunTask", at = @At("HEAD"), require = 1)
    private void organellium$chunkJamTaskEnter(Runnable task, CallbackInfo ci) {
        ChunkJamProbe.taskEnter();
    }

    @Inject(method = "doRunTask", at = @At("RETURN"), require = 1)
    private void organellium$chunkJamTaskExit(Runnable task, CallbackInfo ci) {
        ChunkJamProbe.taskExit();
    }
}
