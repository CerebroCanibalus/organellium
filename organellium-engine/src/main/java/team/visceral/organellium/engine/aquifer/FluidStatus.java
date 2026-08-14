package team.visceral.organellium.engine.aquifer;

/**
 * MC {@code Aquifer.FluidStatus} — level + type of the fluid at a column.
 * {@code at(y)} returns the fluid type if {@code y < fluidLevel}, else air.
 */
// [DELTA] — F8.1-bis: estado de fluido del motor funcional.
public record FluidStatus(int fluidLevel, FluidKind fluidType) {

    public FluidKind at(int y) {
        return y < this.fluidLevel ? this.fluidType : FluidKind.AIR;
    }

    /** Only used by tests / debug — MC compares BlockStates directly. */
    public boolean hasFluidAt(int y) {
        return !at(y).isAir();
    }
}
