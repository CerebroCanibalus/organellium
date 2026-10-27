// [DELTA] L4 (2026-10-19): cancela el computo del lightmap de VANILLA y pone el NUESTRO.
// Ver docs/plans/luz-vigente.md (C2b y seccion 3.6).
//
// ⚠ ESTE ARCHIVO SE MOVIO EN C2b (2026-10-19): estaba en `render/mixin/` -- la RAIZ del paquete del
// config `render`. Y las reglas de `MixinConfig.RENDER_RULES` son PREFIJOS DE PAQUETE: un nombre SIN
// PUNTOS (una clase directamente en la raiz) NO matchea ninguna regla => `getEffectiveOptionForMixin`
// devuelve null => el mixin se DESCARTA con:
//     No rules matched mixin 'LightTextureMixin', treating as foreign and disabling!
// (medido en el log). O sea: el lightmap propio estaba escrito, compilado... y NO CORRIA. Es el peor
// sintoma posible, porque "la feature no hace nada" no se parece a un error y no se busca. En
// `lighting/` si matchea: la regla `lighting` ya existe para EntityShadingMixin.
//
// POR QUE UN MIXIN (jerarquia del proyecto: AT > Evento > Mixin > Reflection):
//   No hay AT ni evento que sirva: lo que hay que hacer es SUSTITUIR el cuerpo de un metodo de vanilla
//   (`LightTexture.updateLightTexture`). Un mixin es la herramienta correcta para eso.
//
// POR QUE CANCELAR Y NO ESCRIBIR DESPUES:
//   1) DERECHO: si somos duenos del lightmap, no tiene sentido dejar que vanilla calcule su tabla para
//      tirarla a la basura en el mismo frame.
//   2) Y ERA UN CRASH MEDIDO: escribir despues obliga a SUBIR LA TEXTURA DOS VECES por frame (la de
//      vanilla y la nuestra). La segunda subida reusa memoria nativa que la primera ya libero =>
//      EXCEPTION_ACCESS_VIOLATION en `MemoryUtil.strlen64NT1`. (Ese crash resulto ser OTRA cosa -- el
//      terminador NUL del resolutor de includes, ver F0 -- pero el argumento de fondo sigue: una
//      subida, no dos.)
package team.visceral.organellium.render.mixin.lighting;

import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import team.visceral.organellium.render.lighting.OrganelliumLightmap;

@Mixin(LightTexture.class)
public abstract class LightTextureMixin {

    /**
     * El descriptor incluye la firma {@code (F)V} a proposito: con `defaultRequire: 1`, un nombre que
     * no matchee exactamente es un crash al arrancar. La firma explicita lo hace fallar RUIDOSO y claro
     * en vez de silencioso.
     */
    @Inject(method = "updateLightTexture(F)V", at = @At("HEAD"), cancellable = true)
    private void organellium$ownLightmap(float partialTick, CallbackInfo ci) {
        if (OrganelliumLightmap.ENABLED) {
            OrganelliumLightmap.apply((LightTexture) (Object) this, partialTick);
            ci.cancel();
        }
    }
}
