// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// EL CRONOMETRO DEL CLIENTE SABE RECUPERAR EL PARTIAL TICK: tras el tick del cliente se suma el
// tiempo real que paso desde el ultimo `advanceTime` (sin pasar de 1) y se corre `lastMs`, igual
// que haria el siguiente `advanceTime` pero sin esperar al frame siguiente. `getGameTimeDeltaPartialTick`
// se limita a 1 mientras la cadencia manda (el residuo puede pasarse de 1 en un tick retenido).
// Metodo y nombre son nuestros (`ritmo$recuperar`); la idea viene de smooth_singleplayer. (o_-)
package team.visceral.organellium.render.mixin.ritmo;

import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.glue.ritmo.Ritmo;
import team.visceral.organellium.render.ritmo.ITimerRitmo;

@Mixin(DeltaTracker.Timer.class)
public abstract class DeltaTrackerTimerRitmoMixin implements ITimerRitmo {

    @Shadow private float deltaTickResidual;
    @Shadow private long lastMs;
    @Shadow @Final private float msPerTick;
    @Shadow @Final private FloatUnaryOperator targetMsptProvider;
    @Shadow private boolean paused;
    @Shadow private boolean frozen;

    @Override
    public void ritmo$recuperar(long tiempo) {
        if (this.paused || this.frozen) {
            return;
        }
        float transcurrido = (float) (tiempo - this.lastMs) / this.targetMsptProvider.apply(this.msPerTick);
        this.deltaTickResidual = Math.min(1.0F, this.deltaTickResidual + transcurrido);
        this.lastMs = tiempo;
    }

    @Inject(method = "getGameTimeDeltaPartialTick", at = @At("RETURN"), cancellable = true)
    private void ritmo$limitarPartial(boolean p_348526_, CallbackInfoReturnable<Float> cir) {
        if (Ritmo.cadenciaActiva() && cir.getReturnValueF() > 1.0F) {
            cir.setReturnValue(1.0F);
        }
    }
}
