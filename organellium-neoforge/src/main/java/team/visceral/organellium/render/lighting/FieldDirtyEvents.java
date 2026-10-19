// [DELTA] C3 (2026-10-19): LOS EVENTOS DE BLOQUE -> el campo se re-hornea al instante.
//
// POR QUE EXISTE: el horneado es "por cambio" (C3) y el cambio se detecta comparando el contenido de
// cada seccion en el barrido de la grilla (VoxelOccupancyBuffer / SectionEmitters). Ese barrido es
// AMORTIZADO (~1 s para dar una vuelta completa), asi que SIN esto poner una antorcha tarda ~1 s en
// iluminar. Con los eventos, el caso COMUN (el jugador coloca o rompe un bloque) se hornea en el frame
// siguiente, y el barrido queda como red de seguridad para lo que NO pasa por estos eventos
// (explosiones, pistones, crecimiento, fluidos).
//
// POR QUE ESTOS DOS Y NO UN MIXIN DE setBlock (jerarquia AT > Evento > Mixin): son eventos oficiales,
// cubren las acciones del jugador y de las entidades, y NO son ruidosos. `NeighborNotifyEvent` seria
// mas general pero se dispara por cualquier actualizacion de vecinos (redstone, agua, cultivos): marcar
// sucio ahi forzaria horneados constantes, y el horneado "por cambio" perderia todo su sentido.
//
// POR QUE NO SE MARCA ACA Y SE ENCOLA: estos eventos se disparan ANTES del cambio => marcar en el acto
// hornearia el estado VIEJO. La cola se drena en el tick del render siguiente, cuando el mundo ya
// cambio. (Ver OrganelliumField.noteBlockChange.)
package team.visceral.organellium.render.lighting;

import net.minecraft.core.BlockPos;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.BlockEvent;
import team.visceral.organellium.Organellium;

@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class FieldDirtyEvents {

    private FieldDirtyEvents() {
    }

    /** Se rompio un bloque: cambia la luz Y las sombras del campo. */
    @SubscribeEvent
    public static void onBreak(BlockEvent.BreakEvent event) {
        note(event.getPos());
    }

    /** Se coloco un bloque (jugador o entidad). `EntityMultiPlaceEvent` hereda de este. */
    @SubscribeEvent
    public static void onPlace(BlockEvent.EntityPlaceEvent event) {
        note(event.getPos());
    }

    private static void note(BlockPos pos) {
        if (pos == null) {
            return;
        }
        OrganelliumField.noteBlockChange(pos.getX(), pos.getY(), pos.getZ());
    }
}
