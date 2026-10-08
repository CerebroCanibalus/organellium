// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightEngine;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * [DELTA] LUX-1.1 (ADR 0013) - seeding de cielo columnar: sobreescribe
 * {@code SkyLightEngine.propagateLightSources} con MISMA semantica y MISMO orden de
 * escrituras/enqueues que vanilla, pero con primitivas baratas:
 * <ol>
 *   <li><b>heightmaps precargados</b>: vanilla relee {@code getLowestSourceY} de self y
 *       los 4 vecinos POR SECCION (5 x 16x16 x secciones); aqui se re-fetchan las
 *       refs por seccion (igual que vanilla, tolera unload) pero los 256 valores solo
 *       se recalculan si la ref CAMBIO (casi nunca) -> ~-90% de lecturas de heightmap;</li>
 *   <li><b>escritura directa al nibble</b>: por columna se hornean cell base/shift
 *       (indice = relY*128 + base, nibble fijo por paridad de rx) y se escribe el byte
 *       con mascara - equivalente byte a byte de {@code DataLayer.set} (misma formula
 *       getIndex/getByteIndex/getNibbleIndex); el {@code getData()} se hace SOLO en la
 *       primera escritura real (mismo timing de materializacion que vanilla: si ninguna
 *       columna escribe, el DataLayer sigue homogeneo).</li>
 * </ol>
 *
 * <p><b>Paridad obligatoria</b>: orden de recorrido identico a vanilla (seccion desc ->
 * rz -> rx -> y desc) porque el FIFO de enqueues determina el orden del BFS posterior;
 * con el orden y los valores identicos la luz final es IDENTICA (gate LUX-0
 * {@code organellium.light.parity} &lt;= control). Win proyectado ~1% wall (ADR 0013:
 * riesgo NEUTRAL documentado - leccion de micros). Validacion: [MixinGate] + gametests
 * 27/27 + corrida de paridad.</p>
 *
 * <p><b>Kill switch</b>: {@code -Dorganellium.lux.skySeeding=true} (default OFF);
 * gate en {@code MixinPlugin.FLAG_GATED_MIXINS} -> con OFF vanilla puro sin reescribir
 * el bytecode.</p>
 */
@Mixin(SkyLightEngine.class)
public abstract class SkyLightSeedingMixin {

    // OJO: NO @Shadow de storage - el campo vive en la SUPERCLASE LightEngine y
    // @Shadow NO busca en superclases ni para campos ni para metodos (medido
    // 2026-10-08). El campo ya es public via AT (desde L1) -> acceso via (Object) cast.

    @Shadow
    @Final
    private ChunkSkyLightSources emptyChunkSources;

    @Shadow
    private ChunkSkyLightSources getChunkSources(int x, int z) {
        throw new AssertionError("@Shadow no implementado");
    }

    // OJO: NO @Shadow de enqueueIncrease - el metodo vive en la SUPERCLASE LightEngine
    // y @Shadow de metodos no busca en superclases (medido 2026-10-08: InvalidMixinException
    // 'not located in the target class'). Solucion: AT public en LightEngine.enqueueIncrease
    // + invocacion via (Object) cast al target (patron de la casa).

    /**
     * @author Organellium
     * @reason LUX-1.1: seeding columnar con heightmaps precargados y escritura de
     *         nibbles horneada; semantica, valores y ORDEN identicos a vanilla.
     */
    @Overwrite
    public void propagateLightSources(ChunkPos pos) {
        long zeroNode = SectionPos.getZeroNode(pos.x, pos.z);
        LayerLightSectionStorage storage = ((LightEngine) (Object) this).storage;
        storage.setLightEnabled(zeroNode, true);

        ChunkSkyLightSources empty = emptyChunkSources;
        SkyLightSectionStorage skyStorage = (SkyLightSectionStorage) storage;
        int topSection = skyStorage.getTopSectionY(zeroNode);
        int bottomSection = skyStorage.getBottomSectionY();
        int baseX = SectionPos.sectionToBlockCoord(pos.x);
        int baseZ = SectionPos.sectionToBlockCoord(pos.z);

        // Caches de heightmap (vanilla: re-leidos por seccion; aqui: solo si la ref
        // del chunk cambio - mismo semantica de re-fetch, menos lecturas).
        int[] srcSelf = new int[256];
        int[] srcZm = new int[256];
        int[] srcZp = new int[256];
        int[] srcXm = new int[256];
        int[] srcXp = new int[256];
        ChunkSkyLightSources refSelf = null;
        ChunkSkyLightSources refZm = null;
        ChunkSkyLightSources refZp = null;
        ChunkSkyLightSources refXm = null;
        ChunkSkyLightSources refXp = null;

        for (int sectionY = topSection - 1; sectionY >= bottomSection; sectionY--) {
            long sectionKey = SectionPos.asLong(pos.x, sectionY, pos.z);
            DataLayer dl = storage.getDataLayerToWrite(sectionKey);
            if (dl == null) {
                continue;
            }

            ChunkSkyLightSources s0 = organellium$fetch(pos.x, pos.z, empty);
            ChunkSkyLightSources sZm = organellium$fetch(pos.x, pos.z - 1, empty);
            ChunkSkyLightSources sZp = organellium$fetch(pos.x, pos.z + 1, empty);
            ChunkSkyLightSources sXm = organellium$fetch(pos.x - 1, pos.z, empty);
            ChunkSkyLightSources sXp = organellium$fetch(pos.x + 1, pos.z, empty);
            if (s0 != refSelf) {
                refSelf = s0;
                organellium$fill(srcSelf, s0);
            }
            if (sZm != refZm) {
                refZm = sZm;
                organellium$fill(srcZm, sZm);
            }
            if (sZp != refZp) {
                refZp = sZp;
                organellium$fill(srcZp, sZp);
            }
            if (sXm != refXm) {
                refXm = sXm;
                organellium$fill(srcXm, sXm);
            }
            if (sXp != refXp) {
                refXp = sXp;
                organellium$fill(srcXp, sXp);
            }

            byte[] raw = null; // lazy: se materializa en la PRIMERA escritura (timing vanilla)
            int yBase = SectionPos.sectionToBlockCoord(sectionY);
            int yTop = yBase + 15;
            int zmRow = 15 << 4; // fila 15 del chunk vecino z-1 (borde rz==0)
            boolean anyBelow = false;

            for (int rz = 0; rz < 16; rz++) {
                int rowZ = rz << 4;
                for (int rx = 0; rx < 16; rx++) {
                    int src = srcSelf[rowZ + rx];
                    if (src <= yTop) {
                        int nZm = rz == 0 ? srcZm[zmRow + rx] : srcSelf[rowZ - 16 + rx];
                        int nZp = rz == 15 ? srcZp[rx] : srcSelf[rowZ + 16 + rx];
                        int nXm = rx == 0 ? srcXm[rowZ + 15] : srcSelf[rowZ + rx - 1];
                        int nXp = rx == 15 ? srcXp[rowZ] : srcSelf[rowZ + rx + 1];
                        int nMax = Math.max(Math.max(nZm, nZp), Math.max(nXm, nXp));

                        int cell = rowZ + rx;
                        int byteBase = cell >> 1;
                        int shift = (cell & 1) << 2;
                        int keepMask = ~(0xF << shift);
                        int fillValue = 15 << shift;

                        int yLow = Math.max(yBase, src);
                        for (int y = yTop; y >= yLow; y--) {
                            int relY = SectionPos.sectionRelative(y);
                            if (raw == null) {
                                raw = dl.getData();
                            }
                            // Equivalente byte a byte de DataLayer.set(rx, relY, rz, 15).
                            int bi = byteBase + (relY << 7);
                            raw[bi] = (byte) ((raw[bi] & keepMask) | fillValue);

                            if (y == src || y < nMax) {
                                long blockPos = net.minecraft.core.BlockPos.asLong(
                                        baseX + rx, y, baseZ + rz);
                                ((LightEngine) (Object) this).enqueueIncrease(blockPos,
                                        LightEngine.QueueEntry.increaseSkySourceInDirections(
                                                y == src, y < nZm, y < nZp, y < nXm, y < nXp));
                            }
                        }
                        if (src < yBase) {
                            anyBelow = true;
                        }
                    }
                }
            }
            if (!anyBelow) {
                break;
            }
        }
    }

    /** nvl(getChunkSources(x,z), empty) con la semantica nullable de vanilla. */
    @Unique
    private ChunkSkyLightSources organellium$fetch(int x, int z, ChunkSkyLightSources empty) {
        ChunkSkyLightSources src = this.getChunkSources(x, z);
        return src != null ? src : empty;
    }

    @Unique
    private static void organellium$fill(int[] out, ChunkSkyLightSources src) {
        for (int rz = 0; rz < 16; rz++) {
            int row = rz << 4;
            for (int rx = 0; rx < 16; rx++) {
                out[row + rx] = src.getLowestSourceY(rx, rz);
            }
        }
    }
}
