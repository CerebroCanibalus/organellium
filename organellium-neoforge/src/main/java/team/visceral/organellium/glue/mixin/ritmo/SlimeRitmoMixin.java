// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// SQUISH DE SLIME/MAGMA INTERPOLADO: vanilla pone `oSquish = squish` en el MISMO tick que mueve
// `squish`, asi que el renderizador interpola entre dos valores iguales y el salto se ve de golpe.
// Aqui se guarda el valor ANTERIOR al empezar el tick y se deja que vanilla actualice `squish`;
// el render interpola old->new. Con animacion apagada se hace el vanilla exacto. (o_-)
package team.visceral.organellium.glue.mixin.ritmo;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.world.entity.monster.Slime;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ritmo.Ritmo;

@Mixin(Slime.class)
public abstract class SlimeRitmoMixin {

    @Shadow public float squish;
    @Shadow public float oSquish;

    @Inject(method = "tick", at = @At("HEAD"))
    private void ritmo$guardarSquishAnterior(CallbackInfo ci) {
        if (Ritmo.animacionActiva()) {
            this.oSquish = this.squish;
        }
    }

    @WrapWithCondition(method = "tick",
            at = @At(value = "FIELD",
                    target = "Lnet/minecraft/world/entity/monster/Slime;oSquish:F",
                    opcode = Opcodes.PUTFIELD))
    private boolean ritmo$noPisarElAnterior(Slime instancia, float valor) {
        return !Ritmo.animacionActiva();
    }
}
