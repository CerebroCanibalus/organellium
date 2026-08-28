// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.accessors;

import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * W3.0: Accessor para PalettedContainer.Data interno.
 *
 * <p>El campo privado {@code data} de PalettedContainer es el corazón de la
 * optimización estilo FastNoise: contiene Configuration (bits), BitStorage
 * (long[]) y Palette (HashMap-like). Acceder directamente nos permite:
 * <ul>
 *   <li>Leer/escribir el {@code long[]} storage sin pasar por BitStorage.set()</li>
 *   <li>Reemplazar el data entero con uno optimizado (BlockCountingPalettedContainer)</li>
 * </ul>
 *
 * <p>Nota: Data es un {@code record} en 1.21.1 (PalettedContainer.Data<T>),
 * no una clase con getters. Necesitamos @Mutable para poder hacer setData()
 * y reemplazar el Data entero.
 */
@Mixin(PalettedContainer.class)
public interface PalettedContainerDataAccessor<T> {
    @Accessor("data")
    @Mutable
    PalettedContainer.Data<T> organellium$getData();

    @Accessor("data")
    @Mutable
    void organellium$setData(PalettedContainer.Data<T> data);
}
