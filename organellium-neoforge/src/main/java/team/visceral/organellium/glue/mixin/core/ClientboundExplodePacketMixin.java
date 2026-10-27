// [DELTA]
package team.visceral.organellium.glue.mixin.core;

import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.lighting.TransientLightSources;

/**
 * [DELTA] LUMINA (2026-10-21): LAS EXPLOSIONES ILUMINAN (el General lo pidio por lore).
 *
 * <p><b>POR QUE UN MIXIN Y NO UN EVENTO</b>: la explosion la calcula el SERVIDOR y el cliente la
 * recibe en un paquete. En el cliente no hay evento de NeoForge para eso (el
 * {@code ExplosionEvent.Detonate} es del servidor) =&gt; el hook es el paquete mismo.</p>
 *
 * <p><b>POR QUE ESTA EN EL DOMINIO "glue" Y NO EN "render"</b>: el filtro de "camino GL" del
 * {@code MixinPlugin} descarta TODO lo que cuelgue de {@code render/} cuando el backend es Vulkan
 * (que es el canonico) =&gt; un mixin de la explosion ahi NO se aplicaria. El dominio "glue" no
 * esta en la lista de prefijos descartados =&gt; aplica con los dos backends.</p>
 *
 * <p><b>LA REGLA "core"</b>: ya existe en {@code MixinConfig.GLUE_RULES}, asi que este mixin no
 * necesita tocar la configuracion (sin la regla, Mixin lo descarta con "No rules matched").</p>
 */
@Mixin(ClientboundExplodePacket.class)
public class ClientboundExplodePacketMixin {

    @Inject(method = "handle", at = @At("HEAD"))
    private void organellium_onExplosion(ClientGamePacketListener listener, CallbackInfo ci) {
        // El cast va por Object: el target es la clase de vanilla, no la del mixin.
        ClientboundExplodePacket self = (ClientboundExplodePacket) (Object) this;
        TransientLightSources.explosion(self.getX(), self.getY(), self.getZ(), self.getPower());
    }
}
