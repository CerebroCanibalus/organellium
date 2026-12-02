// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.mixin.lighting;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.lighting.OrganelliumField;

/**
 * [DELTA] 2026-10-19: EL CAMBIO DE BLOQUE EN EL CLIENTE (el hook que faltaba para la latencia).
 *
 * <p><b>EL PROBLEMA (medido, no supuesto)</b>: el General reporto que al colocar o romper un bloque
 * la luz tarda <b>un segundo</b> en aparecer. La causa NO era el horneado (que es amortizado y esta
 * bien) sino que <b>NUNCA SE ENTERABA DEL CAMBIO</b>: el camino que lo detectaba eran los eventos de
 * bloque de NeoForge ({@code BlockEvent.BreakEvent} y {@code BlockEvent.EntityPlaceEvent}), y esos
 * se disparan <b>EN EL SERVIDOR</b>, no en el cliente. Comprobado en las fuentes de NeoForge
 * 21.1.250 ({@code neoforge-21.1.250-sources.jar}):
 * <ul>
 *   <li>{@code CommonHooks.fireBlockBreak(Level, GameType, ServerPlayer, BlockPos, BlockState)}: el
 *       jugador es un <b>ServerPlayer</b> =&gt; es el camino del servidor;</li>
 *   <li>{@code CommonHooks.onBlockPlace(Player, BlockSnapshot, Direction)}: se llama desde el
 *       camino del servidor.</li>
 * </ul>
 * Y como el subscriber de esos eventos es {@code value = Dist.CLIENT}, <b>en el cliente no se
 * disparaban NUNCA</b>: el codigo era CODIGO MUERTO. El unico camino real era el barrido de
 * seguridad (4 secciones por frame sobre 256 =&gt; ~2 s).
 *
 * <p><b>POR QUE UN MIXIN Y NO UN EVENTO</b> (jerarquia del proyecto: AT &gt; Evento &gt; Mixin):
 * NeoForge <b>no tiene</b> ningun evento de cliente para "cambio de bloque". El cambio llega al
 * cliente como un paquete ({@code ClientboundBlockUpdatePacket} / {@code
 * ClientboundSectionBlocksUpdatePacket}) y se aplica con
 * {@code ClientLevel.setServerVerifiedBlockState(pos, state, 19)}. Ahi se engancha este mixin: es el
 * punto UNICO por el que el cliente escribe un bloque verificado por el servidor.
 *
 * <p><b>POR QUE ESE PUNTO Y NO OTRO</b>:
 * <ul>
 *   <li>corre en el <b>hilo principal</b> (los paquetes se reprograman con
 *       {@code PacketUtils.ensureRunningOnSameThread} antes de aplicarse) =&gt; la cola de cambios
 *       no se toca desde el hilo de red;</li>
 *   <li>cubre <b>TODO</b> lo que el servidor cambia (roturas, colocaciones, explosiones, pistones,
 *       fluidos), no solo lo que el jugador hace;</li>
 *   <li>NO se dispara con la carga de chunks (esa va por otro camino) =&gt; no hay spam: el barrido
 *       sigue siendo la red de seguridad para eso.</li>
 * </ul>
 *
 * <p><b>LO QUE HACE</b>: solo anota el bloque en la cola de cambios pendientes
 * ({@link OrganelliumField#noteBlockChange}). El trabajo de verdad (refrescar la grilla de
 * ocupacion, reescribir los emisores de la seccion y marcar la seccion como sucia) lo hace
 * {@code OrganelliumField.applyPendingBlockChanges}, en el tick de la grilla, ANTES de subirla a la
 * GPU =&gt; el cambio se ve en el frame siguiente (o en el mismo), no en un segundo.
 *
 * <p><b>NOTA DE JERARQUIA</b>: este mixin es un hook de <b>notificacion</b> (no reescribe nada del
 * camino de vanilla): no cambia el comportamiento del juego, solo avisa. Por eso va en el dominio
 * `render` (cliente) y no toca el servidor.
 */
@Mixin(ClientLevel.class)
public class MixinClientLevelBlockChange {

    /**
     * El cliente aplico un bloque verificado por el servidor =&gt; la luz del campo tiene que
     * enterarse YA (si no, espera al barrido: ~2 s).
     */
    @Inject(method = "setServerVerifiedBlockState", at = @At("HEAD"))
    private void organellium$blockChanged(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
        // [DELTA] LUMINA PERF (2026-12-02): en HEAD el estado VIEJO todavia esta en el mundo, asi que
        // aqui se puede comparar. El fuego envejece y la lava cambia de nivel sin cambiar de luz:
        // esos cambios ya no marcan 27 secciones sucias (medido: eran el 68 % del frame de tarjeta). (o_-)
        OrganelliumField.noteBlockChange((ClientLevel) (Object) this, pos, state);
    }
}
