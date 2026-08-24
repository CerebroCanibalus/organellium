package team.visceral.organellium.impl.server.accessors;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * W3.0: Accessor para LevelChunkSection.
 *
 * <p>Expone los campos privados {@code states} y {@code nonEmptyBlockCount}
 * para que la capa optimizada (basada en FastNoise) pueda:
 * <ul>
 *   <li>Acceder al PalettedContainer directamente (sin reflection).</li>
 *   <li>Actualizar los counts incrementales manualmente.</li>
 *   <li>Manipular el BitStorage directamente.</li>
 * </ul>
 *
 * <p>Por qué necesitamos un accessor: en MC 1.21.1, la API publica de
 * LevelChunkSection NO expone estos campos. Solo getStates() retorna
 * el PalettedContainer, pero el campo private PalettedContainer.Data data
 * dentro de PalettedContainer tampoco es accesible.
 */
@Mixin(LevelChunkSection.class)
public interface LevelChunkSectionAccessor {
    @Accessor("states")
    PalettedContainer<BlockState> organellium$getStatesField();

    @Accessor("nonEmptyBlockCount")
    short organellium$getNonEmptyBlockCount();

    @Accessor("nonEmptyBlockCount")
    void organellium$setNonEmptyBlockCount(short count);

    @Accessor("tickingBlockCount")
    short organellium$getTickingBlockCount();

    @Accessor("tickingBlockCount")
    void organellium$setTickingBlockCount(short count);

    @Accessor("tickingFluidCount")
    short organellium$getTickingFluidCount();

    @Accessor("tickingFluidCount")
    void organellium$setTickingFluidCount(short count);
}
