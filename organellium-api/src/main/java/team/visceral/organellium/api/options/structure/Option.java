// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.structure;

import team.visceral.organellium.api.options.control.Control;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.api.options.OptionIdentifier;

import java.util.Collection;

public interface Option<T> {
    OptionIdentifier<T> getId();

    Component getName();

    Component getTooltip();

    OptionImpact getImpact();

    Control<T> getControl();

    T getValue();

    void setValue(T value);

    void reset();

    OptionStorage<?> getStorage();

    boolean isAvailable();

    boolean hasChanged();

    void applyChanges();

    Collection<OptionFlag> getFlags();
}
