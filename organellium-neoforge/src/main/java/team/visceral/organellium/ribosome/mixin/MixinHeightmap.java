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
 * Instrumentacion (idea A): mide el costo REAL de primeHeightmaps.
 *
 * <p><b>Idea B (fastprime con skip de secciones) REFUTADA y removida</b>:
 * medido 1785 vs 1882 ms vanilla = -5.4% = RUIDO (las zonas de stats swingean
 * +-10% entre corridas). Premisa erronea: vanilla NUNCA hace full-column scan
 * - {@code j = getHighestSectionPosition()+16} ancla el inicio en la seccion
 * mas alta y el loop corta en el PRIMER opaco por columna => el recorrido ya
 * es minimo (~10-16 bloques/columna) y no hay secciones de aire que saltear.
 * El prime de 0.45 ms/chunk es intrinseco (4K getBlockState x 3.3 primes/chunk).
 * Paridad de la variante: 11.6% vs piso 10.2-10.6 (no probable al 100%) -
 * segundo strike. Ver ADR 0010.
 *
 * <p>Solo contadores; con el flag OFF solo lee un booleano.
 */
@Mixin(Heightmap.class)
public abstract class MixinHeightmap {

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
