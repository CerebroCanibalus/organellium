// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.eventbus;

import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.ICancellableEvent;

/**
 * The base class which all Organellium-posted events are derived from.
 * <p></p>
 * On (Neo)Forge, this class will extend their native event class, to allow firing the event to the event bus.
 * <p></p>
 * On Fabric, it extends nothing.
 */
public abstract class OrganelliumEvent extends Event implements ICancellableEvent {
    /**
     * Subclasses must override and return true if they want the event to be canceled.
     */
    public boolean isCancelable() {
        return false;
    }

    @Override
    public boolean isCanceled() {
        return ICancellableEvent.super.isCanceled();
    }

    @Override
    public void setCanceled(boolean cancel) {
        ICancellableEvent.super.setCanceled(cancel);
    }
}
