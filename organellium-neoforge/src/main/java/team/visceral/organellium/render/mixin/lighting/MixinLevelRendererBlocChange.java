// [DELTA] Organellium (2026-12-03) - Module: neoforge
package team.visceral.organellium.render.mixin.lighting;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.lighting.OrganelliumField;

/**
 * [DELTA] LUMINA PERF (2026-12-03) **EL CAMBIO DE BLOQUE CON SU ESTADO VIEJO->NUEVO REAL.**
 *
 * <p><b>EL BUG (medido, sesion 15:29, con el instrumento {@code [filtro-luz]}):</b> el General
 * reporto "solo la lava es inmediata cuando la pongo; antorchas y linternas tardan". El unico hook
 * que teniamos era {@link MixinClientLevelBlockChange}, enganchado a
 * {@code ClientLevel.setServerVerifiedBlockState}. Pero para los bloques que pone el PROPIO jugador
 * el cliente ya aplico la PREDICCION antes de que llegue la confirmacion, asi que en el HEAD de
 * {@code setServerVerifiedBlockState} el {@code getBlockState(pos)} ya devuelve el bloque NUEVO
 * =&gt; {@code viejo == nuevo} =&gt; {@code laLuzNoCambia} lo daba por "la luz no cambia" y lo
 * DESCARTABA. La luz solo aparecia cuando el barrido lento volvia a pasar (segundos). La lava, el
 * fuego y la amatista crecen en el SERVIDOR (sin prediccion), llegan como {@code air -&gt; lava} y
 * SI se ven al instante. De ahi el "solo la lava".</p>
 *
 * <p><b>EL ARREGLO:</b> engancharse a {@code LevelRenderer.setBlockDirty(pos, oldState, newState)},
 * que es el punto de render por el que pasa TODO cambio de bloque del cliente (prediccion incluida)
 * y que trae el par VIEJO-&gt;NUEVO de verdad, sin adivinar con {@code getBlockState}. La carga de
 * chunks NO pasa por aqui (usa {@code setBlocksDirty}, la version por rango) =&gt; no hay spam. Se
 * mantiene el hook de {@code setServerVerifiedBlockState} como red de seguridad para los cambios que
 * llegan sin prediccion. El trabajo real (grilla + emisores + marcar la seccion) lo sigue haciendo
 * {@code OrganelliumField.applyPendingBlockChanges} en el tick de la grilla, antes de subirla a la
 * GPU. (^o^)</p>
 */
@Mixin(LevelRenderer.class)
public class MixinLevelRendererBlocChange {

    /**
     * {@code Level.setBlock} -&gt; {@code markAndNotifyBlock} -&gt; aqui, DESPUES de aplicar el estado,
     * con el viejo y el nuevo explicitos. Es el mismo punto que ya usa el vendor
     * ({@code net.vulkanmod.mixin.chunk.LevelRendererMixin}) para el ambito "cambio de bloques", asi
     * que existe y no hay que adivinar la firma.
     */
    @Inject(method = "setBlockDirty(Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/level/block/state/BlockState;)V", at = @At("HEAD"))
    private void organellium$lightBlockChanged(BlockPos pos, BlockState oldState, BlockState newState,
                                               CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || pos == null || oldState == null || newState == null) {
            return;
        }
        OrganelliumField.noteBlockChangeEstados(mc.level, pos, oldState, newState);
    }
}
