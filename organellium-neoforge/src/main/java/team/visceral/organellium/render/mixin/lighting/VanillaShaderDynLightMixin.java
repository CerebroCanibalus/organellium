// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.mixin.lighting;

import com.mojang.blaze3d.shaders.Uniform;
import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.chunk.DynLightState;

/**
 * [DELTA] L2c (2026-10-19): luz dinamica/coloreada para los shaders de <b>vanilla</b> que
 * overrideamos (entidad, y los que se sumen: sombra, particula).
 *
 * <p><b>Por que un mixin y no un evento</b>: los core shaders de vanilla declaran sus uniformes en su
 * {@code .json} y los setea el propio vanilla; los NUESTROS no los conoce nadie. La unica costura
 * donde se pueden subir antes de cada dibujo es {@code ShaderInstance#apply}, que es el metodo que
 * se llama justo antes de usar el programa.</p>
 *
 * <p><b>Identificacion sin nombre</b>: no hace falta saber QUE shader es. {@code getUniform(name)}
 * devuelve un uniform DUMMY cuando el programa no declara ese nombre (o cuando el compilador GLSL lo
 * elimino por no usarlo), y setear el DUMMY es un no-op. Asi el mixin sirve para cualquier shader que
 * declare los uniformes y es inofensivo en los que no. Se evita un lookup de nombre por dibujo.</p>
 *
 * <p><b>Costo</b>: con {@code DynLightState} apagado (sin fuente en la mano) sale por el primer
 * {@code if} ⇒ cero trabajo por dibujo y look vanilla exacto.</p>
 *
 * <p>Gate: el dominio {@code render} ya aplica mixins (fix de {@code RENDER_RULES}), y el paquete
 * {@code lighting} es el que se agrego justamente para esto. (o^_^o)</p>
 */
@Mixin(ShaderInstance.class)
public abstract class VanillaShaderDynLightMixin {

    @Inject(method = "apply", at = @At("TAIL"))
    private void organellium$dynLightUniforms(CallbackInfo ci) {
        if (!DynLightState.isActive()) {
            return;
        }
        ShaderInstance self = (ShaderInstance) (Object) this;
        float[] d = DynLightState.data();
        Uniform pos = self.getUniform("u_DynLight");
        if (pos != null) {
            pos.set(d[0], d[1], d[2], d[3]);
        }
        Uniform radius = self.getUniform("u_DynLightRadius");
        if (radius != null) {
            radius.set(DynLightState.radius());
        }
        Uniform color = self.getUniform("u_DynLightColor");
        if (color != null) {
            color.set(d[4], d[5], d[6], 1.0f);
        }
    }
}
