// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api;

import team.visceral.organellium.api.options.structure.Option;
import team.visceral.organellium.api.eventbus.OrganelliumEvent;
import team.visceral.organellium.api.eventbus.EventHandlerRegistrar;
import team.visceral.organellium.api.options.OptionIdentifier;

import java.util.List;

/**
 * Fired when an option group is created, to allow replacing options in that group if desired. (Can be used,
 * for instance, to extend the VSync or fullscreen options.)
 */
public class OptionGroupConstructionEvent extends OrganelliumEvent {
    public static final EventHandlerRegistrar<OptionGroupConstructionEvent> BUS = new EventHandlerRegistrar<>();

    private final OptionIdentifier<Void> id;
    private final List<Option<?>> options;

    public OptionGroupConstructionEvent(OptionIdentifier<Void> id, List<Option<?>> options) {
        this.id = id;
        this.options = options;
    }

    public List<Option<?>> getOptions() {
        return this.options;
    }

    public OptionIdentifier<Void> getId() {
        return this.id;
    }
}
