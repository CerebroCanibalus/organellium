// [DELTA]
package team.visceral.organellium.worldgen.engine;

import net.minecraft.world.level.block.state.BlockState;
import team.visceral.organellium.worldgen.api.BlockStateRef;

/**
 * Implementacion de BlockStateRef que delega a vanilla.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaBlockStateRef implements BlockStateRef {

    private final BlockState state;

    public VanillaBlockStateRef(BlockState state) {
        this.state = state;
    }

    @Override
    public boolean isAir() {
        return state.isAir();
    }

    @Override
    public boolean hasFluid() {
        return !state.getFluidState().isEmpty();
    }

    @Override
    public boolean isStone() {
        return !isAir() && !hasFluid();
    }

    @Override
    public int getId() {
        return System.identityHashCode(state);
    }
}
