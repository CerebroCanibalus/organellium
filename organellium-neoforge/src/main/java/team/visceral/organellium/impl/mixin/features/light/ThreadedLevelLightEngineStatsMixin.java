// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import net.minecraft.server.level.ThreadedLevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.light.LightUpdateStats;

/**
 * [DELTA] W4.0 sonda de luz - timer de {@code ThreadedLevelLightEngine.runUpdate} (batch
 * de hasta 1000 tareas: PRE -propagateLightSources/setLightEnabled/...- + propagacion +
 * POST). En servidor TODO el trabajo de luz pasa por ahi (mailbox "light"); el batch
 * <b>contiene</b> la propagacion, por eso el reporte lo aclara antes de sumar.</p>
 *
 * <p>Dato vanilla verificado en el extract (ThreadedLevelLightEngine.java:127-138): el
 * batch tambien puede correr en el hilo del SORTER cuando {@code lightTasks} llega a
 * 1000 - el reporte POR HILO lo revela. {@code runUpdate} es privado: se puede inyectar
 * por nombre (Mojang mappings en runtime NeoForge).</p>
 *
 * <p><b>Gate</b>: mismo que su espejo - {@code MixinPlugin.FLAG_GATED_MIXINS}, flag
 * {@code organellium.light.stats} default OFF (con OFF ninguno de los dos mixins se
 * aplica). Timer en ThreadLocal: los dos caminos (sorter/light) pueden solaparse y el
 * estado debe ser por-hilo, no por-instancia.</p>
 */
@Mixin(ThreadedLevelLightEngine.class)
public abstract class ThreadedLevelLightEngineStatsMixin {

    @Unique
    private static final ThreadLocal<long[]> organellium$batchT0 = ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "runUpdate", at = @At("HEAD"))
    private void organellium$batchBegin(CallbackInfo ci) {
        organellium$batchT0.get()[0] = System.nanoTime();
    }

    @Inject(method = "runUpdate", at = @At("RETURN"))
    private void organellium$batchEnd(CallbackInfo ci) {
        LightUpdateStats.recordBatch(organellium$batchT0.get()[0], System.nanoTime());
    }
}
