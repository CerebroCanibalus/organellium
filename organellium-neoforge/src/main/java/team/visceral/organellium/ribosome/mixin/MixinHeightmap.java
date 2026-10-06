// [DELTA]
package team.visceral.organellium.ribosome.mixin;

import java.util.Set;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.ribosome.RibosomeStats;

/**
 * Instrumentacion (idea A): mide el costo REAL de primeHeightmaps - el pase
 * completo de 256 columnas que vanilla ejecuta en la primera query de
 * OCEAN_FLOOR_WG de ore (y en el prime de 4 mapas de generateFeatures).
 * Solo contadores, cero cambio de comportamiento; con el flag OFF solo lee
 * un booleano.
 */
@Mixin(Heightmap.class)
public class MixinHeightmap {

    @Unique
    private static final ThreadLocal<long[]> RIBOSOME_PRIME_T =
            ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "primeHeightmaps", at = @At("HEAD"))
    private static void ribosome$primeHead(ChunkAccess chunk, Set<Heightmap.Types> types,
            CallbackInfo ci) {
        if (RibosomeStats.ENABLED) {
            RIBOSOME_PRIME_T.get()[0] = System.nanoTime();
        }
    }

    @Inject(method = "primeHeightmaps", at = @At("RETURN"))
    private static void ribosome$primeReturn(ChunkAccess chunk, Set<Heightmap.Types> types,
            CallbackInfo ci) {
        if (!RibosomeStats.ENABLED) {
            return;
        }
        long ns = System.nanoTime() - RIBOSOME_PRIME_T.get()[0];
        RibosomeStats.PRIME_CALLS.increment();
        RibosomeStats.PRIME_NS.add(ns);
        if (types.contains(Heightmap.Types.OCEAN_FLOOR_WG)) {
            RibosomeStats.PRIME_WG_CALLS.increment();
            RibosomeStats.PRIME_WG_NS.add(ns);
        }
    }
}
