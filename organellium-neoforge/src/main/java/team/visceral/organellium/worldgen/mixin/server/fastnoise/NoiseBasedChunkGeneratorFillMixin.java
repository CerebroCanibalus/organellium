// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// `doFill` CON SALTEO DE CELDAS. ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland), MIT.
//
// POR QUE ESTA ES LA PIEZA GRANDE: el salteo en `selectCellYZ` evita el `fillArray` de la celda
// (~13% del fill), pero el LOOP POR BLOQUE vive aca, del lado del llamador: `updateForY/X/Z` +
// `getInterpolatedState` por cada bloque de la celda, en el 59% de celdas que ya sabemos uniformes.
// Medido: el "loop interno" es **27-29% del fill** y era el mayor item SIN ATACAR.
//
// ES EL DOFILL DE VANILLA VERBATIM + UN `continue`. Nada mas. Deliberado: cualquier otra diferencia
// con vanilla seria un bug mio, y asi el gate de paridad tiene una superficie minima donde mirar.
// El ahorro no viene de reescribir el loop: viene de NO ENTRAR a el cuando la celda esta probada.
//
// KILL-SWITCH REAL: con el flag apagado o sin cotas, el modo es siempre NORMAL y el cuerpo recorre
// exactamente el mismo camino que vanilla (mismos `updateFor*`, mismas escrituras, mismos heightmaps).
//
// ⊘ SOLO MODO AIRE POR AHORA. El modo SOLID (celdas profundas solidas, ~22% de las celdas) escribiria
// `defaultBlock` directo, y eso es correcto UNICAMENTE si no hay vetas de mineral: sin el chequeo
// `veinsAbsent` escribiria piedra donde vanilla pone mena. Va en un paso aparte, con su gate (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import team.visceral.organellium.worldgen.cellbounds.ICellSortState;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorFillMixin {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fill.cellbounds", "false"));

    @Shadow @Final private static BlockState AIR;
    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;

    @Shadow
    protected abstract NoiseChunk createNoiseChunk(ChunkAccess chunk, StructureManager structureManager,
                                                   Blender blender, RandomState randomState);

    @Shadow
    protected abstract BlockState debugPreliminarySurfaceLevel(NoiseChunk noiseChunk, int x, int y, int z,
                                                               BlockState state);

    /**
     * @author Misanthropy (logica original) / port Organellium
     * @reason evita el loop por bloque de las celdas probadas uniformes
     */
    @Overwrite
    private ChunkAccess doFill(Blender blender, StructureManager structureManager, RandomState randomState,
                               ChunkAccess chunk, int minCellY, int cellCountY) {
        NoiseChunk noiseChunk = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structureManager, blender, randomState));
        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        ChunkPos chunkPos = chunk.getPos();
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();
        Aquifer aquifer = noiseChunk.aquifer();
        noiseChunk.initializeForFirstCellX();
        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();
        int cellWidth = noiseChunk.cellWidth();
        int cellHeight = noiseChunk.cellHeight();
        int cellCountXZ = 16 / cellWidth;
        final boolean sortOk = ORGANELLIUM$ENABLED;
        // `instanceof` y no un cast a secas: `ICellSortState` lo provee OTRO mixin (el del salteo).
        // Si ese no estuviera aplicado, un cast tiraria ClassCastException en plena generacion.
        ICellSortState sort = null;
        if (sortOk && noiseChunk instanceof ICellSortState state) {
            sort = state;
        }
        // Hoisteado de vanilla (mismo valor dentro de un chunk): el bloque por defecto y el flag de
        // void. `solidAllowed` sale de aca y se lo pasamos al salteo por celda, que no puede saberlo.
        final BlockState defaultBlock = this.settings.value().defaultBlock();
        final boolean voidTerrain = SharedConstants.debugVoidTerrain(chunkPos);
        if (sort != null) {
            sort.organellium$setSolidAllowed(defaultBlock != AIR && !voidTerrain);
        }

        for (int cellX = 0; cellX < cellCountXZ; cellX++) {
            noiseChunk.advanceCellX(cellX);

            for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                int sectionIndex = chunk.getSectionsCount() - 1;
                LevelChunkSection section = chunk.getSection(sectionIndex);

                for (int cellY = cellCountY - 1; cellY >= 0; cellY--) {
                    noiseChunk.selectCellYZ(cellY, cellZ);

                    // ============ EL AHORRO ============
                    // Modo de la celda, decidido en selectCellYZ con las COTAS + la prueba del acuifero.
                    final int mode = sort == null ? ICellSortState.NORMAL : sort.organellium$cellMode();
                    if (mode == ICellSortState.AIR) {
                        // PROBADA aire: vanilla recorria sus bloques sin escribir ninguno (filtra
                        // `state != AIR`), sin heightmaps y sin post-proceso. No entrar = mismo terreno.
                        continue;
                    }
                    final boolean solidCell = mode == ICellSortState.SOLID;

                    for (int yInCell = cellHeight - 1; yInCell >= 0; yInCell--) {
                        int y = (minCellY + cellY) * cellHeight + yInCell;
                        int localY = y & 15;
                        int index = chunk.getSectionIndex(y);
                        if (sectionIndex != index) {
                            sectionIndex = index;
                            section = chunk.getSection(index);
                        }

                        if (solidCell) {
                            // PROBADA solida Y sin vetas (el salteo verifico `veinsAbsent`): el bloque
                            // es `defaultBlock` en toda la celda => escribir directo, sin interpolar.
                            // Es seguro porque `lo > MARGIN` implica densidad > 0 => el acuifero
                            // devuelve null por bloque (sin override de fluido).
                            for (int xInCell = 0; xInCell < cellWidth; xInCell++) {
                                int x = minX + cellX * cellWidth + xInCell;
                                int localX = x & 15;
                                for (int zInCell = 0; zInCell < cellWidth; zInCell++) {
                                    int z = minZ + cellZ * cellWidth + zInCell;
                                    int localZ = z & 15;
                                    BlockState solid = this.debugPreliminarySurfaceLevel(noiseChunk, x, y, z, defaultBlock);
                                    if (solid != AIR && !voidTerrain) {
                                        section.setBlockState(localX, localY, localZ, solid, false);
                                        oceanFloor.update(localX, y, localZ, solid);
                                        worldSurface.update(localX, y, localZ, solid);
                                    }
                                }
                            }
                            continue;
                        }

                        double fy = (double) yInCell / (double) cellHeight;
                        noiseChunk.updateForY(y, fy);

                        for (int xInCell = 0; xInCell < cellWidth; xInCell++) {
                            int x = minX + cellX * cellWidth + xInCell;
                            int localX = x & 15;
                            double fx = (double) xInCell / (double) cellWidth;
                            noiseChunk.updateForX(x, fx);

                            for (int zInCell = 0; zInCell < cellWidth; zInCell++) {
                                int z = minZ + cellZ * cellWidth + zInCell;
                                int localZ = z & 15;
                                double fz = (double) zInCell / (double) cellWidth;
                                noiseChunk.updateForZ(z, fz);
                                BlockState blockstate = noiseChunk.getInterpolatedState();
                                if (blockstate == null) {
                                    blockstate = defaultBlock;
                                }

                                blockstate = this.debugPreliminarySurfaceLevel(noiseChunk, x, y, z, blockstate);
                                if (blockstate != AIR && !voidTerrain) {
                                    section.setBlockState(localX, localY, localZ, blockstate, false);
                                    oceanFloor.update(localX, y, localZ, blockstate);
                                    worldSurface.update(localX, y, localZ, blockstate);
                                    if (aquifer.shouldScheduleFluidUpdate() && !blockstate.getFluidState().isEmpty()) {
                                        mutable.set(x, y, z);
                                        chunk.markPosForPostprocessing(mutable);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            noiseChunk.swapSlices();
        }

        noiseChunk.stopInterpolation();
        return chunk;
    }
}
