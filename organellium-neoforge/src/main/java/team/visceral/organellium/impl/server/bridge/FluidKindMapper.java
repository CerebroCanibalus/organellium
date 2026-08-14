package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import team.visceral.organellium.engine.aquifer.FluidKind;

/**
 * Bidirectional mapping between the engine's pure {@link FluidKind} and the
 * real {@link BlockState} of vanilla (F8.3a puente de paridad).
 *
 * <p>MC's {@code Aquifer.computeSubstance} returns {@code BlockState} of
 * {@code Blocks.WATER/LAVA/AIR} (or null for solid); the engine returns
 * {@code FluidKind}. This mapper converts one side into the other — the only
 * place the pure engine touches block state.</p>
 */
// [DELTA] — F8.3a: mapeador FluidKind↔BlockState del puente NeoForge.
public final class FluidKindMapper {

    private FluidKindMapper() {
    }

    /** BlockState → FluidKind (AIR for anything not water/lava). */
    public static FluidKind fromBlockState(BlockState state) {
        if (state == null) {
            return null;
        }
        if (state.is(Blocks.WATER)) {
            return FluidKind.WATER;
        }
        if (state.is(Blocks.LAVA)) {
            return FluidKind.LAVA;
        }
        return FluidKind.AIR;
    }

    /** FluidKind → BlockState. {@code null} stays null (solid). */
    public static BlockState toBlockState(FluidKind kind) {
        if (kind == null) {
            return null;
        }
        return switch (kind) {
            case WATER -> Blocks.WATER.defaultBlockState();
            case LAVA -> Blocks.LAVA.defaultBlockState();
            case AIR -> Blocks.AIR.defaultBlockState();
        };
    }

    /** Compares a vanilla {@code BlockState} with an engine {@code FluidKind}
     *  under MC semantics: both null, or equal kind (null vs AIR are distinct:
     *  null = solid, AIR = air block). */
    public static boolean matches(BlockState state, FluidKind kind) {
        return fromBlockState(state) == kind;
    }
}
