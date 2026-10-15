// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.light.LightLayerProbe;

/**
 * [DELTA] W4.1 gate de diseno 2a - probe exacto de la cache de getLayer.
 *
 * <p>Instrumenta {@code DataLayerStorageMap.getLayer(long)}:</p>
 * <ul>
 *   <li>HEAD -> {@code recordCall()} (todas las llamadas);</li>
 *   <li>{@code @Redirect} del UNICO {@code map.get(key)} DENTRO de getLayer ->
 *       cada ejecucion = MISS real (el hit ni lo llega a llamar). El redirect es
 *       pre-JIT (bytecode) -> la tasa es exacta aunque el JIT inlinee map.get;</li>
 *   <li>{@code clearCache()} -> {@code recordClear()} (frecuencia de invalidacion).</li>
 * </ul>
 *
 * <p><b>Por que @Redirect y no leer el interior vanilla</b>: jerarquia AT > Evento >
 * Mixin; no hay evento, y el hit interno es logica privada (reflection = ultimo
 * recurso). El redirect sobre el INVOKE es el punto minimo que no toca semantica
 * (siempre llama al map.get original).</p>
 *
 * <p><b>Gate</b>: MixinPlugin con {@code organellium.light.layerProbe} (default OFF).
 * Con OFF no hay ni un adder en el camino caliente (vanilla puro).</p>
 */
@Mixin(DataLayerStorageMap.class)
public abstract class LightLayerProbeMixin {

    /**
     * OJO (leccion): getLayer NO es void -> este Mixin exige
     * {@code CallbackInfoReturnable} en el handler HEAD (un {@code CallbackInfo}
     * simple da {@code InvalidInjectionException: CallbackInfoReturnable is required},
     * medido 2026-10-08). No se usa el returnable (es solo conteo).
     */
    @Inject(method = "getLayer", at = @At("HEAD"))
    private void organellium$probeCall(long sectionKey, CallbackInfoReturnable<DataLayer> cir) {
        LightLayerProbe.recordCall();
    }

    @Redirect(method = "getLayer",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;get(J)Ljava/lang/Object;"))
    private Object organellium$probeMiss(Long2ObjectOpenHashMap<DataLayer> map, long key) {
        LightLayerProbe.recordMiss();
        return map.get(key);
    }

    @Inject(method = "clearCache", at = @At("HEAD"))
    private void organellium$probeClear(CallbackInfo ci) {
        LightLayerProbe.recordClear();
    }
}
