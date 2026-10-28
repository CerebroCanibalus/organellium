// [DELTA] (2026-10-28) - Module: neoforge
//
// EL CANDADO DE LA CASCADA: intercepta `ChunkStep.Builder.addRequirement(ChunkStatus, int)`.
//
// `addRequirement` devuelve `this` (verificado: `ChunkStep.java:71`, `return this` en :86), asi que
// saltarselo es devolver el builder TAL CUAL: el requisito no se anade y la dependencia queda solo
// la del padre, que es la correcta minima ("tu propio chunk").
//
// OJO CON EL ARRANQUE: `ChunkPyramid.GENERATION_PYRAMID` es un `static final` que se construye al
// cargar la clase, MUY temprano. Un `@Inject` en HEAD llega a tiempo porque el mixin se aplica antes
// de `clinit`; pero la bandera se lee UNA vez y no se puede cambiar en caliente. Es a proposito:
// cambiarla a mitad de vuelo dejaria la piramide en dos mitades incoherentes. (x_x)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.piramide.PiramideSS8;

@Mixin(ChunkStep.Builder.class)
public abstract class ChunkStepPiramideMixin {

    @Inject(method = "addRequirement", at = @At("HEAD"), cancellable = true)
    private void organellium$saltarSS8(ChunkStatus status, int radio,
                                       CallbackInfoReturnable<ChunkStep.Builder> cir) {
        if (PiramideSS8.saltar(status, radio)) {
            cir.setReturnValue((ChunkStep.Builder) (Object) this);
        }
    }
}