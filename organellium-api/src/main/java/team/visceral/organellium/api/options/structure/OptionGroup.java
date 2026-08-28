// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.structure;

import com.google.common.collect.ImmutableList;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.api.OptionGroupConstructionEvent;
import team.visceral.organellium.api.OrganelliumConstants;
import team.visceral.organellium.api.options.OptionIdentifier;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

public class OptionGroup {
    private static final Logger LOGGER = LoggerFactory.getLogger(OrganelliumConstants.MODNAME);

    private final ImmutableList<Option<?>> options;

    public final OptionIdentifier<Void> id;
    private OptionGroup(OptionIdentifier<Void> id, ImmutableList<Option<?>> options) {
        this.id = id;
        this.options = options;
    }

    public OptionIdentifier<Void> getId() {
        return id;
    }

    public static Builder createBuilder() {
        return new Builder();
    }

    public ImmutableList<Option<?>> getOptions() {
        return this.options;
    }

    public static class Builder {
        private final List<Option<?>> options = new ArrayList<>();

        private OptionIdentifier<Void> id;

        public Builder setId(ResourceLocation id) {
            this.id = OptionIdentifier.create(id);
            return this;
        }

        public Builder setId(OptionIdentifier<Void> id) {
            this.id = id;

            return this;
        }

        public Builder add(Option<?> option) {
            this.options.add(option);

            return this;
        }

        public Builder addConditionally(boolean shouldAdd, Supplier<Option<?>> option) {
            if (shouldAdd) {
                add(option.get());
            }

            return this;
        }

        public OptionGroup build() {
            if (this.options.isEmpty()) {
                LOGGER.warn("OptionGroup must contain at least one option. ignoring empty group...");
            }

            if (this.id == null) {
                throw new IllegalStateException("Must provide ID for OptionGroup");
            }

            OptionGroupConstructionEvent.BUS.post(new OptionGroupConstructionEvent(this.id, this.options));

            return new OptionGroup(this.id, ImmutableList.copyOf(this.options));
        }
    }
}
