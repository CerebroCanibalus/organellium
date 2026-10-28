// [DELTA] (2026-10-27) CARVERS/G1 - APLICADOR: el ultimo tramo, en CPU y en orden.
//
// La GPU ya produce la lista ORDENADA de posiciones (CarveGpu), y el oraculo (CarveGraph) prueba
// que es la misma que produce vanilla. Este fichero es el tramo que NO se puede paralelizar:
// recorrer esa lista en orden, consultar/marcar la mascara de tallado y escribir el bloque con el
// predicado + el acuifero. Es espejo del cuerpo interno de WorldCarver.carveEllipsoid (L93-123) y
// de WorldCarver.carveBlock (L131-174) + getCarveState (L176-190).
//
// Por que vive en Java y no en el kernel: `carveBlock` lee el bloque ACTUAL (que cambia con cada
// escritura), consulta el acuifero y puede tocar el material superior. Es estado compartido con
// orden; la GPU no puede decidirlo sin duplicar el mundo.
//
// Modo debug de carvers NO se reproduce (no existe en produccion: `debugSettings.isDebugMode()`).
// (o_O)
package team.visceral.organellium.worldgen.carver;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.biome.Biome;
import org.apache.commons.lang3.mutable.MutableBoolean;

public final class CarveApply {

    private CarveApply() {
    }

    /**
     * Aplica las posiciones EN ORDEN (mismo contrato que la mascara de vanilla). Devuelve true si
     * se tallo algo (equivalente al `flag` de carveEllipsoid). (o_-)
     */
    public static boolean aplicar(long[] posiciones, CaveCarverConfiguration cfg, CarvingContext ctx,
                                  ChunkAccess chunk, Function<BlockPos, Holder<Biome>> biomas,
                                  Aquifer acuifero, CarvingMask mascara) {
        boolean flag = false;
        MutableBoolean mutado = new MutableBoolean(false);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos abajo = new BlockPos.MutableBlockPos();
        for (long empaquetada : posiciones) {
            int x = BlockPos.getX(empaquetada);
            int y = BlockPos.getY(empaquetada);
            int z = BlockPos.getZ(empaquetada);
            int lx = x & 15;
            int lz = z & 15;
            if (mascara.get(lx, y, lz)) {
                continue; // ya tallado por otro carver/elipsoide: vanilla lo salta igual (mu_mu)
            }
            mascara.set(lx, y, lz);
            pos.set(x, y, z);
            flag |= carveBlock(cfg, ctx, chunk, biomas, pos, abajo, acuifero, mutado);
        }
        return flag;
    }

    /** WorldCarver.carveBlock (L131-174), sin la rama de debug. (o_O) */
    private static boolean carveBlock(CaveCarverConfiguration cfg, CarvingContext ctx, ChunkAccess chunk,
                                      Function<BlockPos, Holder<Biome>> biomas,
                                      BlockPos.MutableBlockPos pos, BlockPos.MutableBlockPos abajo,
                                      Aquifer acuifero, MutableBoolean mutado) {
        BlockState estado = chunk.getBlockState(pos);
        if (estado.is(Blocks.GRASS_BLOCK) || estado.is(Blocks.MYCELIUM)) {
            mutado.setTrue();
        }
        if (!estado.is(cfg.replaceable)) {
            return false;
        }
        BlockState nuevo = getCarveState(cfg, ctx, pos, acuifero);
        if (nuevo == null) {
            return false;
        }
        chunk.setBlockState(pos, nuevo, false);
        if (acuifero.shouldScheduleFluidUpdate() && !nuevo.getFluidState().isEmpty()) {
            chunk.markPosForPostprocessing(pos);
        }
        if (mutado.isTrue()) {
            abajo.setWithOffset(pos, Direction.DOWN);
            if (chunk.getBlockState(abajo).is(Blocks.DIRT)) {
                ctx.topMaterial(biomas, chunk, abajo, !nuevo.getFluidState().isEmpty()).ifPresent(bs -> {
                    chunk.setBlockState(abajo, bs, false);
                    if (!bs.getFluidState().isEmpty()) {
                        chunk.markPosForPostprocessing(abajo);
                    }
                });
            }
        }
        return true;
    }

    /** WorldCarver.getCarveState (L176-190): lava por debajo del nivel, si no el acuifero. (mu_mu) */
    private static BlockState getCarveState(CaveCarverConfiguration cfg, CarvingContext ctx,
                                            BlockPos.MutableBlockPos pos, Aquifer acuifero) {
        if (pos.getY() <= cfg.lavaLevel.resolveY(ctx)) {
            return Blocks.LAVA.defaultBlockState(); // == createLegacyBlock (nivel 0) (mu_mu)
        }
        return acuifero.computeSubstance(
                new DensityFunction.SinglePointContext(pos.getX(), pos.getY(), pos.getZ()), 0.0);
    }
}