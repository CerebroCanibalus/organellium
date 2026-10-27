// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api;

import team.visceral.organellium.api.eventbus.OrganelliumEvent;
import team.visceral.organellium.api.eventbus.EventHandlerRegistrar;
import team.visceral.organellium.api.render.chunk.SectionInfoBuilder;

/**
 * This event is fired to allow some control over the chunk render data before it is finalized.
 */
public class ChunkDataBuiltEvent extends OrganelliumEvent {
    public static final EventHandlerRegistrar<ChunkDataBuiltEvent> BUS = new EventHandlerRegistrar<>();
    private final SectionInfoBuilder dataBuilder;

    public ChunkDataBuiltEvent(SectionInfoBuilder dataBuilder) {
        this.dataBuilder = dataBuilder;
    }

    public SectionInfoBuilder getDataBuilder() {
        return this.dataBuilder;
    }
}
