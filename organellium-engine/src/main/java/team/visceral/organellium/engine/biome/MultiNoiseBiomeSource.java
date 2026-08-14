package team.visceral.organellium.engine.biome;

/**
 * Port of MC's {@code MultiNoiseBiomeSource} (1.21.1) — resolves the biome at
 * a position from a {@link ClimateSampler}. Generic in {@code T} (the biome
 * identity — the NeoForge bridge uses a biome id or Holder).
 *
 * <p>Verified against bytecode 2026-08-12:
 * {@code getNoiseBiome(x,y,z,sampler) = parameters().findValue(sampler.sample(x,y,z))}
 * (x/y/z are quart positions).</p>
 */
// [DELTA] — F8.1: MultiNoiseBiomeSource de MC portado (sin Holder — T genérico).
public final class MultiNoiseBiomeSource<T> {

    private final ParameterList<T> parameters;

    public MultiNoiseBiomeSource(ParameterList<T> parameters) {
        this.parameters = parameters;
    }

    /** MC {@code getNoiseBiome(int,int,int,Climate.Sampler)} — quart positions. */
    public T getNoiseBiome(int x, int y, int z, ClimateSampler sampler) {
        return getNoiseBiome(sampler.sample(x, y, z));
    }

    /** MC {@code getNoiseBiome(Climate.TargetPoint)}. */
    public T getNoiseBiome(TargetPoint target) {
        return parameters.findValue(target);
    }

    public ParameterList<T> parameters() {
        return parameters;
    }
}
