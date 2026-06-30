package team.visceral.organellium.api.options.structure;

public interface OptionStorage<T> {
    T getData();

    void save();
}
