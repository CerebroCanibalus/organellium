// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.light;

import net.minecraft.server.level.ThreadedLevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * [DELTA] L1 + L2 (noche 2026-10-18): disciplina de drenaje del motor de luz.
 *
 * <p><b>Lo que el extract dice</b> ({@code ThreadedLevelLightEngine}, 228 lineas leidas):</p>
 * <pre>
 *   ChunkMap:525   tick() -> lightEngine.tryScheduleUpdate()      // THROTTLE: 1 vez por tick
 *   addTask():     lightTasks.add(...); if (size >= 1000) runUpdate()   // INLINE, hilo ajeno
 *   runUpdate():   min(size,1000) PRE_UPDATE -> super.runLightUpdates() (EL BFS) -> POST_UPDATE
 * </pre>
 *
 * <ul>
 *   <li><b>L2 (correccion)</b>: ese {@code runUpdate()} inline corre el <b>BFS de luz en el hilo
 *       del SORTER</b> (o sea el de worldgen) ✗, y sobre {@code lightTasks}, un
 *       {@code ObjectArrayList} NO sincronizado que el hilo {@code light} tambien toca. El
 *       {@code AtomicBoolean scheduled} solo protege el camino de {@code tryScheduleUpdate}, asi
 *       que ese camino queda sin guarda = <b>carrera real</b>. Se cambia por
 *       {@code tryScheduleUpdate()}: mismo trabajo, en el hilo que le corresponde.</li>
 *   <li><b>L1 (latencia)</b>: {@code tryScheduleUpdate} solo lo llama el tick, asi que la luz
 *       procesa <b>un lote por tick</b> y lo que sobra espera al proximo (la cola de 133 tareas
 *       medida en el ORACULO es el artefacto de ese throttle). Auto-kick al terminar cada lote:
 *       el mailbox se re-despierte solo. Es la idea de FastChunkGen (MIT) y son 2 lineas; el
 *       {@code scheduled} CAS evita recursion, y el re-despierte es ASINCRONO (postea al mailbox).</li>
 * </ul>
 *
 * <p><b>Gate</b>: {@code ?organellium.light.drain} = KILL-SWITCH (default TRUE): con
 * {@code -Dorganellium.light.drain=false} el mixin NI SE APLICA (vanilla exacto) y la linea
 * {@code [MixinGate]} lo prueba.</p>
 *
 * <p><b>Alcance esperado (honesto)</b>: esto es <b>latencia y correccion</b>, ⊘tasa. La noche midio
 * que en el pregen saturado la tasa la fija el TRABAJO de CPU (L7 saco ~22% de la residencia y la
 * tasa movio +2,6%) ⇒ no se espera un salto de tasa aca. (o^_^o)</p>
 */
@Mixin(ThreadedLevelLightEngine.class)
public abstract class LightEngineDrainMixin {

    @Shadow
    public abstract void tryScheduleUpdate();

    /**
     * L2: el auto-drenaje inline del {@code addTask} pasa a despachar por el mailbox propio.
     * (El lambda sintetico es {@code lambda$addTask$15} - verificado con javap y anotado en
     * {@code LightBatchConfig}, que reescribe los literales de ese mismo metodo.)
     */
    @Redirect(
            method = "lambda$addTask$15",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ThreadedLevelLightEngine;runUpdate()V"))
    private void organellium$noInlineRunUpdate(ThreadedLevelLightEngine self) {
        self.tryScheduleUpdate();
    }

    /** L1: al terminar un lote, si queda trabajo, re-despierte (⊘esperar al proximo tick). */
    @Inject(method = "runUpdate", at = @At("RETURN"))
    private void organellium$autoKick(CallbackInfo ci) {
        this.tryScheduleUpdate();
    }
}
