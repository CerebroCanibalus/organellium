// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/options/structure/OptionBinding.java
// Organellium module: api
package team.visceral.organellium.api.options.structure;

public interface OptionBinding<S, T> {
    void setValue(S storage, T value);

    T getValue(S storage);
}
