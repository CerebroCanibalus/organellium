// [DELTA] Lenin F0.3 - sonda de mailboxes (2026-10-17).
package team.visceral.organellium.glue.mixin.benchmark;

import net.minecraft.util.thread.ProcessorMailbox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.glue.ChunkJamProbe;

/**
 * El punto donde una tarea de worldgen <b>ENTRA a la cola</b>.
 *
 * <p>{@code ProcessorMailbox} es el mailbox por hilo: {@code tell(T)} encola (dentro de una
 * {@code StrictQueue}, o sea una cola de PRIORIDAD) y {@code pollTask()} ejecuta. Lo que se mide
 * aca es <b>como estaba la cola en el momento de encolar</b>, que distingue dos mundos:
 *
 * <table>
 *   <tr><td>cola vacia casi siempre</td><td>los workers estan <b>HAMBRIENTOS</b> -&gt; el cuello
 *       esta aguas ARRIBA (dependencias/demanda), no en su velocidad</td></tr>
 *   <tr><td>cola llena</td><td>los workers estan <b>SATURADOS</b> -&gt; el cuello es capacidad</td></tr>
 * </table>
 *
 * <p><b>NO</b> se mide tiempo de espera a proposito: la cola es de PRIORIDAD, asi que la tarea
 * que se ejecuta no es la que se acaba de encolar. Envolver la tarea con un timestamp daria una
 * correlacion falsa. La ocupacion, en cambio, es honesta.
 *
 * <p>Hay VARIOS mailboxes (el server, el motor de luz, los de worldgen); el {@code name()} los
 * separa en el reporte, asi se ve cual esta hambriento.
 */
@Mixin(ProcessorMailbox.class)
public abstract class ProcessorMailboxMixin {

    @Shadow
    public abstract int size();

    @Shadow
    public abstract String name();

    @Inject(method = "tell", at = @At("HEAD"), require = 1)
    private void organellium$chunkJamTell(Object task, CallbackInfo ci) {
        ChunkJamProbe.mailboxTell(this.name(), this.size());
    }

    /**
     * El lado CONSUMIDOR: cuantas veces se intento sacar una tarea, cuantas veces habia una, y
     * cuanto duro. {@code workNanos/wall} = cuantos nucleos estuvieron realmente ocupados.
     *
     * <p>OJO: estos corren en los WORKER threads. Por eso el acumulador del probe es compartido
     * (mapa concurrente) y NO el ThreadLocal del hilo server.
     */
    @Inject(method = "pollTask", at = @At("HEAD"), require = 1)
    private void organellium$chunkJamPollEnter(CallbackInfoReturnable<Boolean> cir) {
        ChunkJamProbe.mailboxPollEnter();
    }

    @Inject(method = "pollTask", at = @At("RETURN"), require = 1)
    private void organellium$chunkJamPollExit(CallbackInfoReturnable<Boolean> cir) {
        ChunkJamProbe.mailboxPollExit(this.name(), cir.getReturnValueZ());
    }
}
