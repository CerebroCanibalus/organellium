// [DELTA]
package team.visceral.organellium.ribosome;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import team.visceral.organellium.impl.Organellium;

/**
 * Invalida la memo de vetas ({@link OreRuleMemo}) cuando cambian los tags
 * (datapack reload): TagMatchTest guarda TagKey por NOMBRE, asi que el
 * contenido del tag puede cambiar sin cambiar la instancia - sin este
 * blanqueo la memo quedaria stale y el terreno divergeria de vanilla.
 */
@EventBusSubscriber(modid = Organellium.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class RibosomeTagsEvent {

    private RibosomeTagsEvent() {}

    @SubscribeEvent
    public static void onTagsUpdated(TagsUpdatedEvent event) {
        OreRuleMemo.invalidate();
        OreTagTables.invalidate();
    }
}
