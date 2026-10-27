// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// Implementa `ICacheAllInCell` para `CellBounds` (clase pura: no puede `@Shadow`ear).
// Flag: `organellium.fill.cellbounds` (se da de alta en MixinPlugin; sin ese Map.entry el mixin se
// DESACTIVA EN SILENCIO — landmine del proyecto).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.worldgen.cellbounds.ICacheAllInCell;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$CacheAllInCell")
public abstract class CacheAllInCellAccessorMixin implements ICacheAllInCell {

    @Shadow
    @Final
    DensityFunction noiseFiller;

    @Override
    public DensityFunction organellium$noiseFiller() {
        return this.noiseFiller;
    }
}
