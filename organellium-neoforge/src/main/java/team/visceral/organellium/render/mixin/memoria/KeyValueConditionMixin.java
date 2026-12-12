// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LOS PREDICADOS MULTIPART SE INTERNAN POR CONTENIDO (ver `InternerPredicados`).
//
// Dos enganches:
//  1. `getBlockStatePredicate` (hoja `prop=valor`): el lambda de vanilla se cambia por el internado.
//  2. `Predicate.negate()` en `getPredicate` (la rama `!prop=valor`): la negacion tambien se interna,
//     o cada aparicion de `!` dejaria su propia lambda.
//
// Es exactamente la misma semantica: el test del internado es la expresion del lambda de vanilla.
// Con el flag apagado (`organellium.memoria.internar.predicados=false`) el mixin devuelve lo mismo
// que vanilla.
//
// Vive en `memoria/` y no en `model/` porque `model/` es camino GL (se apaga con Vulkan) y esto es
// dedup de heap, independiente del backend. (o_-)
package team.visceral.organellium.render.mixin.memoria;

import java.util.function.Predicate;

import net.minecraft.client.renderer.block.model.multipart.KeyValueCondition;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.render.model.InternerPredicados;

@Mixin(KeyValueCondition.class)
public class KeyValueConditionMixin {

    @Inject(method = "getBlockStatePredicate", at = @At("RETURN"), cancellable = true)
    private void organellium$internarPredicado(StateDefinition<Block, BlockState> definicion,
                                               Property<?> propiedad, String valor,
                                               CallbackInfoReturnable<Predicate<BlockState>> cir) {
        Predicate<BlockState> internado = InternerPredicados.igual(propiedad, valor);
        if (internado != null) {
            cir.setReturnValue(internado);
        }
    }

    @Redirect(method = "getPredicate",
            at = @At(value = "INVOKE", target = "Ljava/util/function/Predicate;negate()Ljava/util/function/Predicate;"))
    private Predicate<BlockState> organellium$internarNegacion(Predicate<BlockState> original) {
        return InternerPredicados.negado(original);
    }
}
