package team.visceral.organellium.impl.server.fastnoise;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * W3.10: Acceso a métodos protected de {@link NoiseChunk} via Mixin {@link Invoker}.
 *
 * <p>Los métodos {@code cellWidth()}, {@code cellHeight()} y {@code getInterpolatedState()}
 * son {@code protected} en MC 1.21.1 Mojang, pero el AT solo aplica a miembros
 * {@code private}/{@code package-private}. Usamos {@code @Invoker} (no {@code @Shadow})
 * para invocarlos desde cualquier package.
 *
 * <p>Equivalentes yarn (FastNoise 1.21.1):
 * <ul>
 *   <li>ChunkNoiseSampler.getHorizontalCellBlockCount() = NoiseChunk.cellWidth()</li>
 *   <li>ChunkNoiseSampler.getVerticalCellBlockCount() = NoiseChunk.cellHeight()</li>
 *   <li>ChunkNoiseSampler.sampleBlockState() = NoiseChunk.getInterpolatedState()</li>
 * </ul>
 */
@Mixin(NoiseChunk.class)
public interface NoiseChunkAccessor {

    @Invoker("cellWidth")
    int organellium$cellWidth();

    @Invoker("cellHeight")
    int organellium$cellHeight();

    @Invoker("getInterpolatedState")
    BlockState organellium$getInterpolatedState();
}
