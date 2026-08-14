package team.visceral.organellium.engine.aquifer;

/**
 * Desacoplamiento del engine: MC {@code Aquifer} usa {@code BlockState} de
 * bloques ({@code Blocks.WATER/LAVA/AIR}). El engine es lógica pura (cero MC),
 * así que los fluidos se representan con este enum; el puente NeoForge
 * ({@code impl/server/}) mapeará cada valor a {@code Blocks.*}.
 */
// [DELTA] — F8.1-bis: tipo de fluido del motor funcional (sustituye BlockState).
public enum FluidKind {
    AIR,
    WATER,
    LAVA;

    public boolean isAir() {
        return this == AIR;
    }

    public boolean isLava() {
        return this == LAVA;
    }

    public boolean isWater() {
        return this == WATER;
    }
}
