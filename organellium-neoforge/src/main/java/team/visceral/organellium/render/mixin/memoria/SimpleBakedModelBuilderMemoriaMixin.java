// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// EL ULTIMO PASO ANTES DE QUE UN CUADRO ENTRE EN UN MODELO: aqui ya esta FINAL (los flags de
// `FaceBakery` se escribieron antes), asi que es el punto seguro para compartirlo por contenido
// (`InternerQuads`). Se enganchan las DOS bocas del builder: cara con culling y cara sin culling. (o_-)
package team.visceral.organellium.render.mixin.memoria;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.SimpleBakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import team.visceral.organellium.render.model.InternerQuads;

@Mixin(SimpleBakedModel.Builder.class)
public class SimpleBakedModelBuilderMemoriaMixin {

    @ModifyVariable(method = "addCulledFace", at = @At("HEAD"), argsOnly = true, index = 2)
    private BakedQuad organellium$internarCaraConCulling(BakedQuad quad) {
        return InternerQuads.de(quad);
    }

    @ModifyVariable(method = "addUnculledFace", at = @At("HEAD"), argsOnly = true, index = 1)
    private BakedQuad organellium$internarCaraSinCulling(BakedQuad quad) {
        return InternerQuads.de(quad);
    }
}
