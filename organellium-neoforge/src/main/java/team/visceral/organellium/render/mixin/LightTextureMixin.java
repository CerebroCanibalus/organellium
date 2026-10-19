// [DELTA] L4 (2026-10-19): cancela el computo del lightmap de VANILLA y pone el NUESTRO.
// Ver docs/plans/luz-fases.md (L4).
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
//      EXCEPTION_ACCESS_VIOLATION en `MemoryUtil.strlen64NT1` (LWJGL leyendo una cadena con puntero
//      colgante). Reproducido DOS veces con la MISMA firma en el "Render thread":
//        # J c1 org.lwjgl.system.MemoryUtil.strlen64NT1(JI)I
//      Con el computo de vanilla cancelado queda UNA sola subida y el crash desaparece por construccion.
package team.visceral.organellium.render.mixin;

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
