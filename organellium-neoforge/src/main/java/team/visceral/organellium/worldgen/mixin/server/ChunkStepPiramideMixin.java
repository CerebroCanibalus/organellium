// [DELTA] (2026-10-28) - Module: neoforge
//
// EL CANDADO DE LA CASCADA: intercepta `ChunkStep.Builder.addRequirement(ChunkStatus, int)` y
// REBAJA el estado de `STRUCTURE_STARTS @ 8` a `EMPTY @ 8`.
//
// POR QUE NO SE ELIMINA (medido, ver PiramideSS8): `directDependencies()` es la geometria de
// `WorldGenRegion` (su `size()` es el radio permitido). Eliminar el requisito colapsa el radio a 0
// y todo acceso a un vecino lanza un `CrashReport` con consulta WMI (~3 s). Rebajar el estado
// conserva el radio y quita el computo.
//
// `addRequirement` devuelve `this` (`ChunkStep.java:71`, `return this` en :86), asi que se puede
// sustituir la llamada por otra al mismo builder con el estado rebajado.
//
// OJO CON EL ARRANQUE: `ChunkPyramid.GENERATION_PYRAMID` es un `static final` que se construye al
// cargar la clase, MUY temprano. Un `@Inject` en HEAD llega a tiempo porque el mixin se aplica antes
// de `clinit`; la bandera se lee UNA vez y no se puede cambiar en caliente (cambiarla a mitad de
// vuelo dejaria la piramide en dos mitades incoherentes). (x_x)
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
    private void organellium$rebajarSS8(ChunkStatus status, int radio,
                                        CallbackInfoReturnable<ChunkStep.Builder> cir) {
        if (!PiramideSS8.rebajar(status, radio)) {
            return;
        }
        // MISMO RADIO (la geometria de la region no se toca), ESTADO rebajado a EMPTY: el vecino
        // tiene que existir, no haber calculado sus estructuras. (mu_mu)
        ChunkStep.Builder yo = (ChunkStep.Builder) (Object) this;
        yo.addRequirement(ChunkStatus.EMPTY, radio);
        cir.setReturnValue(yo);
    }
}