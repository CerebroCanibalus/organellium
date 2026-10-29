// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.structure;

import team.visceral.organellium.api.options.binding.GenericBinding;
import team.visceral.organellium.api.options.control.Control;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.apache.commons.lang3.Validate;
import team.visceral.organellium.api.options.OptionIdentifier;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public class OptionImpl<S, T> implements Option<T> {

    private final OptionStorage<S> storage;

    private final OptionBinding<S, T> binding;
    private final Control<T> control;

    private final EnumSet<OptionFlag> flags;

    private final OptionIdentifier<T> id;
    private final Component name;
    private final Component tooltip;

    /**
     * [DELTA] (2026-10-29) TOOLTIP DINAMICO. Si esta puesto, manda sobre `tooltip`.
     *
     * <p>Hacia falta para el MOTOR: Marx y Lenin no pueden compartir un solo texto, porque el
     * jugador tiene que leer lo que va a pasar SI ELIGE ESE, no las dos cosas mezcladas. Con un
     * `Component` fijo no hay forma de cambiarlo al girar el ciclado. (o_-)</p>
     */
    private final java.util.function.Supplier<Component> tooltipSupplier;

    private final OptionImpact impact;

    private T value;
    private T modifiedValue;

    private final BooleanSupplier enabled;

    private OptionImpl(OptionStorage<S> storage,
                       OptionIdentifier<T> id,
                       Component name,
                       Component tooltip,
                       java.util.function.Supplier<Component> tooltipSupplier,
                       OptionBinding<S, T> binding,
                       Function<OptionImpl<S, T>, Control<T>> control,
                       EnumSet<OptionFlag> flags,
                       OptionImpact impact,
                       BooleanSupplier enabled) {
        this.id = id;
        this.storage = storage;
        this.name = name;
        this.tooltip = tooltip;
        this.tooltipSupplier = tooltipSupplier;
        this.binding = binding;
        this.impact = impact;
        this.flags = flags;
        this.control = control.apply(this);
        this.enabled = enabled;

        this.reset();
    }

    @Override
    public OptionIdentifier<T> getId() {
        return id;
    }

    @Override
    public Component getName() {
        return this.name;
    }

    @Override
    public Component getTooltip() {
        // [DELTA] (2026-10-29) El supplier manda: es lo que permite que el motor muestre SU texto.
        if (this.tooltipSupplier != null) {
            Component dinamico = this.tooltipSupplier.get();

            if (dinamico != null) {
                return dinamico;
            }
        }
        return this.tooltip;
    }

    @Override
    public OptionImpact getImpact() {
        return this.impact;
    }

    @Override
    public Control<T> getControl() {
        return this.control;
    }

    @Override
    public T getValue() {
        return this.modifiedValue;
    }

    @Override
    public void setValue(T value) {
        this.modifiedValue = value;
    }

    @Override
    public void reset() {
        this.value = this.binding.getValue(this.storage.getData());
        this.modifiedValue = this.value;
    }

    @Override
    public OptionStorage<?> getStorage() {
        return this.storage;
    }

    @Override
    public boolean isAvailable() {
        return this.enabled.getAsBoolean();
    }

    @Override
    public boolean hasChanged() {
        return !this.value.equals(this.modifiedValue);
    }

    @Override
    public void applyChanges() {
        this.binding.setValue(this.storage.getData(), this.modifiedValue);
        this.value = this.modifiedValue;
    }

    @Override
    public Collection<OptionFlag> getFlags() {
        return this.flags;
    }

    public static <S, T> OptionImpl.Builder<S, T> createBuilder(@SuppressWarnings("unused") Class<T> type, OptionStorage<S> storage) {
        return new Builder<>(storage, type);
    }

    public static class Builder<S, T> {
        private final OptionStorage<S> storage;
        private final Class<T> type;
        private OptionIdentifier<T> id;
        private Component name;
        private Component tooltip;

    /** [DELTA] (2026-10-29) Tooltip que se recalcula en cada consulta. Manda sobre `tooltip`. */
    private java.util.function.Supplier<Component> tooltipSupplier;
        private OptionBinding<S, T> binding;
        private Function<OptionImpl<S, T>, Control<T>> control;
        private OptionImpact impact;
        private final EnumSet<OptionFlag> flags = EnumSet.noneOf(OptionFlag.class);
        private static final BooleanSupplier ALWAYS_ENABLED = () -> true;
        private static final BooleanSupplier ALWAYS_DISABLED = () -> false;
        private BooleanSupplier enabled = ALWAYS_ENABLED;

        private Builder(OptionStorage<S> storage, Class<T> type) {
            this.storage = storage;
            this.type = type;
        }

        public Builder<S, T> setId(ResourceLocation id) {
            Validate.notNull(id, "Id must not be null");

            this.id = OptionIdentifier.create(id.getNamespace(), id.getPath(), this.type);
            return this;
        }

        public Builder<S, T> setId(OptionIdentifier<T> id) {
            Validate.notNull(id, "Id must not be null");

            this.id = id;

            return this;
        }

        public Builder<S, T> setName(Component name) {
            Validate.notNull(name, "Argument must not be null");

            this.name = name;

            return this;
        }

        /**
         * [DELTA] (2026-10-29) Tooltip que se RECALCULA en cada consulta, y que manda sobre
         * {@link #setTooltip}. Se usa para que el MOTOR muestre solo el texto del valor elegido:
         * Marx y Lenin no pueden compartir un texto fijo porque el jugador tiene que leer lo que
         * pasa SI ELIGE ESE. (o_-)
         */
        public Builder<S, T> setTooltipSupplier(java.util.function.Supplier<Component> supplier) {
            this.tooltipSupplier = supplier;

            return this;
        }

        public Builder<S, T> setTooltip(Component tooltip) {
            Validate.notNull(tooltip, "Argument must not be null");

            this.tooltip = tooltip;
            return this;
        }

        public Builder<S, T> setBinding(BiConsumer<S, T> setter, Function<S, T> getter) {
            Validate.notNull(setter, "Setter must not be null");
            Validate.notNull(getter, "Getter must not be null");

            this.binding = new GenericBinding<>(setter, getter);

            return this;
        }


        public Builder<S, T> setBinding(OptionBinding<S, T> binding) {
            Validate.notNull(binding, "Argument must not be null");

            this.binding = binding;

            return this;
        }

        public Builder<S, T> setControl(Function<OptionImpl<S, T>, Control<T>> control) {
            Validate.notNull(control, "Argument must not be null");

            this.control = control;

            return this;
        }

        public Builder<S, T> setImpact(OptionImpact impact) {
            this.impact = impact;

            return this;
        }

        public Builder<S, T> setEnabledPredicate(BooleanSupplier value) {
            this.enabled = value;

            return this;
        }

        public Builder<S, T> setEnabled(boolean value) {
            setEnabledPredicate(value ? ALWAYS_ENABLED : ALWAYS_DISABLED);

            return this;
        }

        public Builder<S, T> setFlags(OptionFlag... flags) {
            Collections.addAll(this.flags, flags);

            return this;
        }

        public OptionImpl<S, T> build() {
            if (this.id == null) {
                throw new IllegalStateException("Must provide ID for option");
            } else {
                if (this.name == null) {
                    this.name = Component.translatable(this.id.getModId() + ".options." + this.id.getPath() + ".name");
                }

                if (this.tooltip == null) {
                    this.tooltip = Component.translatable(this.id.getModId() + ".options." + this.id.getPath() + ".tooltip");
                }
            }

            Validate.notNull(this.name, "Name must be specified or inferred from a specified ID");
            Validate.notNull(this.tooltip, "Tooltip must be specified or inferred from a specified ID");
            Validate.notNull(this.binding, "Option binding must be specified");
            Validate.notNull(this.control, "Control must be specified");

            OptionImpl<S, T> impl = new OptionImpl<>(this.storage, this.id, this.name, this.tooltip, this.tooltipSupplier, this.binding, this.control, this.flags, this.impact, this.enabled);
            return impl;
        }
    }
}
