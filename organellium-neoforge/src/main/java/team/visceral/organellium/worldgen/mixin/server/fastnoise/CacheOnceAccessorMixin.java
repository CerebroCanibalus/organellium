// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// Implementa `ICacheOnce` para `CellBounds`. Flag: `organellium.fill.cellbounds`.
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.worldgen.cellbounds.ICacheOnce;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$CacheOnce")
public abstract class CacheOnceAccessorMixin implements ICacheOnce {

    @Shadow
    @Final
    private DensityFunction function;

    @Override
    public DensityFunction organellium$function() {
        return this.function;
    }
}
