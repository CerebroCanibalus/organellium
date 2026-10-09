// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
import org.apache.logging.log4j.LogManager;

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

    // ---------- LUX-1.2a: absorber del flood INTRA-chunk (flag runtime skySpread) ----------

    /** Declarados en ESTA clase (target) -> @Shadow privado SI funciona. */
    @Shadow
    private int countEmptySectionsBelowIfAtBorder(long pos) {
        throw new AssertionError("@Shadow no implementado");
    }

    @Shadow
    private void propagateFromEmptySections(long pos, Direction direction, int level,
                                            boolean increase, int emptyBelow) {
        throw new AssertionError("@Shadow no implementado");
    }

    /** Direction.values() cacheado (el clone por llamada de values() seria basura/node). */
    @Unique
    private static final Direction[] ORG_DIRS = Direction.values();

    /** Guard de recursion del re-seed de vecinos (solo el nivel primario re-sembr). */
    @Unique
    private static final ThreadLocal<Boolean> ORG_RESEEDING = ThreadLocal.withInitial(() -> false);

    /** Trazabilidad del re-seed (contador + one-shot log [LuxReseed]). */
    @Unique
    private static final java.util.concurrent.atomic.AtomicLong ORG_RESEED_CALLS =
            new java.util.concurrent.atomic.AtomicLong();
    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean ORG_RESEED_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Onda intra-chunk: (pos, entry) empujados por el seeding y por el walk propio;
     * se drena COMPLETA antes de retornar de propagateLightSources (no hay anidamiento:
     * propagateFromEmptySections solo encola a vanilla, nunca a la onda). Lazy init en
     * org$wavePush (mismo supuesto de un-hilo-por-engine que vanilla: sus colas y
     * mutablePos de instancia son igual de compartidos).
     */
    @Unique
    private LongArrayFIFOQueue org$wavePos;
    @Unique
    private LongArrayFIFOQueue org$waveEntry;
    @Unique
    private net.minecraft.core.BlockPos.MutableBlockPos org$mutable;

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
        // LUX-1.2a: absorber el flood intra-chunk dentro de ESTA llamada (runtime flag;
        // el mixin solo existe con skySeeding ON, y skySpread ON lo extiende).
        boolean spread = Boolean.getBoolean("organellium.lux.skySpread");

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
                                long entry = LightEngine.QueueEntry.increaseSkySourceInDirections(
                                        y == src, y < nZm, y < nZp, y < nXm, y < nXp);
                                if (spread) {
                                    // Onda propia: el walk intra se resuelve aqui dentro
                                    // (sin pasar por la FIFO de vanilla = G0 flood cae);
                                    // los cruces de frontera salen como enqueue vanilla.
                                    org$wavePush(blockPos, entry);
                                } else {
                                    ((LightEngine) (Object) this).enqueueIncrease(blockPos, entry);
                                }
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

        // LUX-1.2a: drenar la onda intra-chunk (seeding + cada celda mejorada) antes
        // de retornar; la FIFO de vanilla queda SOLO con los cruces de frontera y las
        // ediciones (handoff identico a vanilla: mismos entries, mismos targets).
        if (spread && org$wavePos != null && !org$wavePos.isEmpty()) {
            org$drainWave(storage, pos.x, pos.z);
        }

        // LUX-1.2b-early (B0, 2026-10-08): re-seed de vecinos = punto de fijo para los
        // edges faltantes. La seeding original corre con nvl(vecino, empty) =
        // NEGATIVE_INFINITY cuando el vecino aun no existe -> NO emite flags hacia el y
        // nadie los re-emite (raiz del wobble: franja y=64-79 estable-corta, medido en
        // detalle: 1071 celdas en 3 chunks, 100% banda de superficie). Al llegar C,
        // re-sembrar sus vecinos EXISTENTES (idempotente, misma semantica) cubre todo
        // par (X,Y): el que llego despues recalcula sus flags con el barrio completo.
        // Guard ThreadLocal: solo el nivel primario re-sembr (los re-seeds NO
        // re-sembran -> exactamente 1 nivel, sin recursion). Un vecino no-Enabled no
        // hace nada (getDataLayerToWrite -> null -> todas las secciones continue).
        if (Boolean.getBoolean("organellium.lux.reseedNeighbors") && !ORG_RESEEDING.get()) {
            ORG_RESEEDING.set(true);
            try {
                int[][] deltas = {{pos.x + 1, pos.z}, {pos.x - 1, pos.z},
                        {pos.x, pos.z + 1}, {pos.x, pos.z - 1}};
                int reseeded = 0;
                for (int[] d : deltas) {
                    if (organellium$fetch(d[0], d[1], empty) != empty) {
                        propagateLightSources(new ChunkPos(d[0], d[1]));
                        reseeded++;
                    }
                }
                // Trazabilidad (leccion de los 23 flags): sin esto, "el re-seed no
                // ayudo" y "el flag nunca llego" son indistinguibles.
                ORG_RESEED_CALLS.addAndGet(reseeded);
                if (ORG_RESEED_LOGGED.compareAndSet(false, true)) {
                    LogManager.getLogger("Organellium/LightStats")
                            .info("[LuxReseed] activo en primera seed (vecinos re-sembrados"
                                    + " en esta: {}, total acumulado: {})",
                                    reseeded, ORG_RESEED_CALLS.get());
                }
            } finally {
                ORG_RESEEDING.set(false);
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

    @Unique
    private void org$wavePush(long target, long entry) {
        if (org$wavePos == null) {
            org$wavePos = new LongArrayFIFOQueue();
            org$waveEntry = new LongArrayFIFOQueue();
        }
        org$wavePos.enqueue(target);
        org$waveEntry.enqueue(entry);
    }

    /**
     * Drenaje de la onda - espejo fiel del drain vanilla ({@code propagateIncreases}):
     * lee el nivel ACTUAL del storage y solo camina si {@code level == fromLevel}
     * (las entradas obsoletas se descartan igual). La rama isIncreaseFromEmission se
     * omite porque ninguna de nuestras entradas lleva el bit2048 (solo lo ponen los
     * bloques emisores via checkNode, camino que sigue siendo vanilla).
     */
    @Unique
    private void org$drainWave(LayerLightSectionStorage storage, int chunkX, int chunkZ) {
        while (!org$wavePos.isEmpty()) {
            long p = org$wavePos.dequeueLong();
            long e = org$waveEntry.dequeueLong();
            int level = storage.getStoredLevel(p);
            int from = LightEngine.QueueEntry.getFromLevel(e);
            if (level == from) {
                org$processIncrease(p, e, level, storage, chunkX, chunkZ);
            }
        }
    }

    /**
     * Espejo fiel de {@code SkyLightEngine.propagateIncrease} con el corte intra/inter:
     * misma semantica (prefiltro level-1, opacidad del objetivo max(1,lightBlock),
     * shapeOccludes, setStoredLevel, cand&gt;1 -> entry, propagateFromEmptySections
     * SIEMPRE tras mejorar) salvo el destino del nuevo entry: dentro de nuestro chunk
     * -> onda propia (absorbida); fuera -> FIFO de vanilla (handoff identico).
     *
     * <p>Las piezas feas van por los caminos vanilla EXACTOS: los privados declarados
     * en el target via @Shadow (countEmptySectionsBelowIfAtBorder,
     * propagateFromEmptySections) y los protected de LightEngine via AT + cast
     * (getState/getOpacity/shapeOccludes/isEmptyShape) - paridad por construccion.</p>
     */
    @Unique
    private void org$processIncrease(long p, long entry, int level,
                                     LayerLightSectionStorage storage, int chunkX, int chunkZ) {
        LightEngine self = (LightEngine) (Object) this;
        if (org$mutable == null) {
            org$mutable = new net.minecraft.core.BlockPos.MutableBlockPos();
        }
        BlockState selfState = null;
        int emptyBelow = countEmptySectionsBelowIfAtBorder(p);

        for (Direction direction : ORG_DIRS) {
            if (!LightEngine.QueueEntry.shouldPropagateInDirection(entry, direction)) {
                continue;
            }
            long target = net.minecraft.core.BlockPos.offset(p, direction);
            if (!storage.storingLightForSection(SectionPos.blockToSection(target))) {
                continue;
            }
            int targetCur = storage.getStoredLevel(target);
            int pre = level - 1;
            if (pre <= targetCur) {
                continue;
            }
            org$mutable.set(target);
            BlockState targetState = self.getState(org$mutable);
            int cand = level - self.getOpacity(targetState, org$mutable);
            if (cand <= targetCur) {
                continue;
            }
            if (selfState == null) {
                selfState = LightEngine.QueueEntry.isFromEmptyShape(entry)
                        ? Blocks.AIR.defaultBlockState()
                        : self.getState(org$mutable.set(p));
            }
            if (self.shapeOccludes(p, selfState, target, targetState, direction)) {
                continue;
            }
            storage.setStoredLevel(target, cand);
            if (cand > 1) {
                long newEntry = LightEngine.QueueEntry.increaseSkipOneDirection(
                        cand, LightEngine.isEmptyShape(targetState), direction.getOpposite());
                if (org$inChunk(target, chunkX, chunkZ)) {
                    org$wavePush(target, newEntry);
                } else {
                    self.enqueueIncrease(target, newEntry);
                }
            }
            propagateFromEmptySections(target, direction, cand, true, emptyBelow);
        }
    }

    /** El target cae en NUESTRO chunk (columna completa: X/Z definen el chunk). */
    @Unique
    private static boolean org$inChunk(long target, int chunkX, int chunkZ) {
        return (net.minecraft.core.BlockPos.getX(target) >> 4) == chunkX
                && (net.minecraft.core.BlockPos.getZ(target) >> 4) == chunkZ;
    }
}
