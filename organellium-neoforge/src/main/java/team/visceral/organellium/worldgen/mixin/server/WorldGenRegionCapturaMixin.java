// [DELTA] (2026-10-28) - Module: neoforge
//
// A0 DEL PLAN: CAPTURAR lo que un arbol escribe, en vez de escribirlo.
//
// Si hay una captura abierta en el hilo (`ConjuntoBloques.actual() != null`), `setBlock` NO toca el
// mundo: anota (posicion, clave, estado) y devuelve `true` (como si hubiera escrito). Si no hay
// captura, el camino es vanilla exacto, linea por linea.
//
// OJO: esto NO es el producto final. En el punto C del plan los bloques vuelven por el resolutor, NO
// se salta `setBlock` (saltarselo se midio en su dia como +35 % peor). La captura existe para probar
// el CONTRATO: que un arbol es funcion pura + conjunto de bloques. Sin esa prueba, portar el placer a
// GPU seria optimizar algo que no se sabe si es cierto.
//
// Kill switch: la captura solo se activa si alguien llama `ConjuntoBloques.abrir()`. Con nadie
// capturando, este mixin no hace nada (una lectura de ThreadLocal por escritura). (o_-)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.ConjuntoBloques;

@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionCapturaMixin {

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"), cancellable = true)
    private void organellium$capturar(BlockPos pos, BlockState estado, int flags, int recursion,
                                      CallbackInfoReturnable<Boolean> cir) {
        ConjuntoBloques captura = ConjuntoBloques.actual();
        if (captura == null) {
            return; // camino vanilla exacto
        }
        captura.ofrecer(pos, estado);
        cir.setReturnValue(Boolean.TRUE);
    }
}