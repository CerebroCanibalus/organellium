// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.light.LightProvenance;

/**
 * [DELTA] LUX-1.G0 - contadores de procedencia en el PUNTO UNICO donde la luz
 * entra a las colas: {@code LightEngine.enqueueIncrease/enqueueDecrease} (declarados
 * en la base = TODOS los caminos, sky + block, sin importar el owner del
 * INVOKEVIRTUAL de cada call site).
 *
 * <p>El atributo lo da el ThreadLocal de contexto que pone
 * {@code LightProvenanceContextMixin} en cada callee de SkyLightEngine; sin contexto
 * sky activo = CTX_NONE (block engine u otros).</p>
 *
 * <p><b>Kill switch</b>: MixinPlugin con {@code organellium.lux.skyProbe} (OFF = no
 * aplicado). La salida es la linea {@code PROVENANCE} del reporte [LightStats].</p>
 */
@Mixin(LightEngine.class)
public abstract class LightProvenanceCountMixin {

    @Inject(method = "enqueueIncrease", at = @At("HEAD"))
    private void organellium$countIncrease(long pos, long entry, CallbackInfo ci) {
        LightProvenance.recordIncrease();
    }

    @Inject(method = "enqueueDecrease", at = @At("HEAD"))
    private void organellium$countDecrease(long pos, long entry, CallbackInfo ci) {
        LightProvenance.recordDecrease();
    }
}
