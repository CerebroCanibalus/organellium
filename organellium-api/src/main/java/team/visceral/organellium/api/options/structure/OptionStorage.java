// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/options/structure/OptionStorage.java
// Organellium module: api
package team.visceral.organellium.api.options.structure;

public interface OptionStorage<T> {
    T getData();

    void save();
}
