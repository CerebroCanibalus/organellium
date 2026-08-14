package team.visceral.organellium.engine.router;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code NoiseRouter} record (1.21.1) — the 15 density
 * functions that drive overworld worldgen. INNOVACIÓN F8.1-bis: sin CODEC
 * (el engine no serializa; la persistencia la maneja el puente NeoForge).
 * El router real del overworld (composición de los 15 DFs) es
 * {@code NoiseRouterData} de vanilla — NO se porta; el puente NeoForge lo
 * provee desde {@code RandomState}.
 */
// [DELTA] — F8.1-bis: router de ruido del motor funcional.
public record NoiseRouter(
    DensityFunction barrierNoise,
    DensityFunction fluidLevelFloodednessNoise,
    DensityFunction fluidLevelSpreadNoise,
    DensityFunction lavaNoise,
    DensityFunction temperature,
    DensityFunction vegetation,
    DensityFunction continents,
    DensityFunction erosion,
    DensityFunction depth,
    DensityFunction ridges,
    DensityFunction initialDensityWithoutJaggedness,
    DensityFunction finalDensity,
    DensityFunction veinToggle,
    DensityFunction veinRidged,
    DensityFunction veinGap
) {

    public NoiseRouter mapAll(DensityFunction.Visitor visitor) {
        return new NoiseRouter(
            this.barrierNoise.mapAll(visitor),
            this.fluidLevelFloodednessNoise.mapAll(visitor),
            this.fluidLevelSpreadNoise.mapAll(visitor),
            this.lavaNoise.mapAll(visitor),
            this.temperature.mapAll(visitor),
            this.vegetation.mapAll(visitor),
            this.continents.mapAll(visitor),
            this.erosion.mapAll(visitor),
            this.depth.mapAll(visitor),
            this.ridges.mapAll(visitor),
            this.initialDensityWithoutJaggedness.mapAll(visitor),
            this.finalDensity.mapAll(visitor),
            this.veinToggle.mapAll(visitor),
            this.veinRidged.mapAll(visitor),
            this.veinGap.mapAll(visitor)
        );
    }
}
