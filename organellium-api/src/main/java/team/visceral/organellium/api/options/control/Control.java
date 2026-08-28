// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.control;

import team.visceral.organellium.api.options.structure.Option;
import team.visceral.organellium.api.options.structure.OptionControlElement;
import team.visceral.organellium.api.math.Dim2i;

public interface Control<T> {
    Option<T> getOption();

    OptionControlElement<T> createElement(Dim2i dim);

    int getMaxWidth();
}
