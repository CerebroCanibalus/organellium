// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.light.LightUpdateStats;

/**
 * [DELTA] W4.0 sonda de luz - timer de {@code LightEngine.runLightUpdates} (el BFS real:
 * checkNode + colas increase/decrease + storage.swapSectionMap).
 *
 * <p><b>Por que un mixin y no un evento</b>: NeoForge no expone evento de actualizaciones
 * de luz; la jerarquia es AT > Evento > Mixin y aca solo queda Mixin (ademas es
 * diagnostico, no comportamiento). Ver {@link LightUpdateStats} para el contexto completo
 * (el harness de pregen NO ve el hilo "light": este timer es la unica ventana al trabajo
 * real).</p>
 *
 * <p><b>Gate</b>: {@code MixinPlugin.FLAG_GATED_MIXINS} - con
 * {@code -Dorganellium.light.stats} ausente (default) el mixin NO se aplica y el baseline
 * es vanilla puro. Timer en ThreadLocal (runLightUpdates puede correr en el hilo "light"
 * del servidor y en el hilo Render del cliente; nunca comparte estado).</p>
 *
 * <p>Espejo: {@link ThreadedLevelLightEngineStatsMixin} mide el batch que lo contiene en
 * servidor. Semantica intacta: solo observa, jamas cancela ni modifica el retorno.</p>
 */
@Mixin(LightEngine.class)
public abstract class LightEngineStatsMixin {

    @Unique
    private static final ThreadLocal<long[]> organellium$statT0 = ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "runLightUpdates", at = @At("HEAD"))
    private void organellium$statsBegin(CallbackInfoReturnable<Integer> cir) {
        organellium$statT0.get()[0] = System.nanoTime();
    }

    @Inject(method = "runLightUpdates", at = @At("RETURN"))
    private void organellium$statsEnd(CallbackInfoReturnable<Integer> cir) {
        long start = organellium$statT0.get()[0];
        long end = System.nanoTime();
        Integer ret = cir.getReturnValue();
        int nodes = ret == null ? 0 : ret.intValue();
        // Instancia runtime real (el mixin se inyecta en LightEngine, base de sky/block).
        // Regla del proyecto: jamas castear A una clase-mixin; via Object a la clase target.
        Object self = this;
        int kind;
        if (self instanceof SkyLightEngine) {
            kind = LightUpdateStats.KIND_SKY;
        } else if (self instanceof BlockLightEngine) {
            kind = LightUpdateStats.KIND_BLOCK;
        } else {
            kind = LightUpdateStats.KIND_OTHER;
        }
        LightUpdateStats.recordPropagation(kind, start, end, nodes);
    }
}
