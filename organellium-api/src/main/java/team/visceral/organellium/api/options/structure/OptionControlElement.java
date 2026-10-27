// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/options/structure/OptionControlElement.java
// Organellium module: api
package team.visceral.organellium.api.options.structure;

import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;

public interface OptionControlElement<T> extends Renderable, GuiEventListener, NarratableEntry {
    Option<T> getOption();
}
