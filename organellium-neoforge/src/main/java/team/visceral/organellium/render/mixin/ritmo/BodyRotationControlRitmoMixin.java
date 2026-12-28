// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// CUERPO DE LOS MOBS SUAVE: vanilla solo arrastra el cuerpo cuando la cabeza se pasa de 15 grados
// (saltos escalonados). Aqui se llama `rotateBodyIfNecessary` en CADA `clientTick` (mismo contrato
// que `Mth.rotateIfNecessary`, sin esperar el umbral) y la vuelta hacia el frente usa una curva
// smoothstep en vez de la rampa lineal. Si el mob esta quieto, su yRot sigue al cuerpo para que
// al echar a andar no salte. Con animacion apagada es vanilla exacto. (o_-)
package team.visceral.organellium.render.mixin.ritmo;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.control.BodyRotationControl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ritmo.Ritmo;

@Mixin(BodyRotationControl.class)
public abstract class BodyRotationControlRitmoMixin {

    @Shadow @Final private Mob mob;

    @Inject(method = "clientTick", at = @At("TAIL"))
    private void ritmo$cuerpoCadaTick(CallbackInfo ci) {
        if (!Ritmo.animacionActiva()) {
            return;
        }
        if (this.mob.getFirstPassenger() instanceof Mob) {
            return;
        }
        this.mob.yBodyRot = Mth.rotateIfNecessary(
                this.mob.yBodyRot, this.mob.yHeadRot, (float) this.mob.getMaxHeadYRot());
        double dx = this.mob.getX() - this.mob.xo;
        double dz = this.mob.getZ() - this.mob.zo;
        if (dx * dx + dz * dz <= 2.5000003E-7F && !this.mob.isVehicle() && !this.mob.isPassenger()) {
            this.mob.setYRot(this.mob.yBodyRot);
        }
    }

    @ModifyExpressionValue(method = "rotateHeadTowardsFront",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;clamp(FFF)F"))
    private float ritmo$curvaSuave(float progreso) {
        if (!Ritmo.animacionActiva()) {
            return progreso;
        }
        return progreso * progreso * (3.0F - 2.0F * progreso);
    }
}
