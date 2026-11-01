// [DELTA] (2026-10-31) - Module: neoforge
//
// EL NIVEL QUE NO EXISTE: un `WorldGenLevel` para celdas que NUNCA fueron un chunk.
//
// POR QUE HACE FALTA (A5): `ArbolesPredictor.predecir` recorre la cadena de vanilla
// (PlacedFeature -> modificadores -> feature) y consume el RNG EXACTAMENTE igual, y eso es lo unico
// que garantiza que los arboles del LOD esten donde vanilla los pondria. Pero `predecir` pide un
// `WorldGenLevel`, y una celda del LOD (producida por el kombinat, sin chunk) no tiene ninguno.
//
// LO QUE SE INVENTA Y LO QUE NO. La cadena de interfaces (`WorldGenLevel -> ServerLevelAccessor ->
// LevelAccessor -> LevelReader -> BlockAndTintGetter -> CollisionGetter/BlockGetter`) tiene 25
// metodos abstractos, pero un arbol solo toca CUATRO cosas del mundo:
//   - `getBiome(pos)`       -> el `BiomeSource` con el `Climate.Sampler` (SIN generar chunk)
//   - `getHeight(tipo,x,z)` -> la columna del ALMACEN (nuestra superficie ya escrita)
//   - `getBlockState(pos)`  -> el voxel del ALMACEN (devolver AIRE haria que los filtros de vanilla
//                              rechazaran arboles y el bosque saldria ralo)
//   - `getSeed()` / `getMinSection()` -> del nivel real
// Todo lo demas (luz, colisiones, sonido, entidades, worldborder) DELEGA en el `ServerLevel` real:
// no se inventa nada que no haga falta inventar.
//
// LO QUE NO SE TAPA: `getChunk` LANZA. Si un modificador futuro necesita un chunk, tiene que fallar
// AQUI, con nombre y apellido, en vez de devolver null y reventar tres capas mas abajo (o, peor,
// devolver un chunk vacio y colocar el arbol en el sitio equivocado sin avisar). (x_x)
package team.visceral.organellium.worldgen.features;

import java.util.List;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.ticks.LevelTickAccess;
import net.minecraft.world.phys.Vec3;

/**
 * Ver la cabecera del fichero.
 */
public final class NivelSuelto implements WorldGenLevel {

    /**
     * [DELTA] (2026-10-31) LO QUE EL NIVEL INVENTADO NO SABE Y TIENE QUE PREGUNTAR.
     *
     * <p>Son dos preguntas, y las dos las contesta el ALMACEN: a que altura esta la superficie de
     * esa columna y que bloque hay en esa posicion. Sacarlas a una interfaz deja el adaptador
     * entero probado sin juego (y sin almacen). (o_-)</p>
     */
    public interface Suelo {

        /** La altura de la superficie de esa columna, en bloques (coordenada Y del bloque). (o_-) */
        int altura(Heightmap.Types tipo, int x, int z);

        /** El bloque que hay en esa posicion. Aire si no hay dato. (o_-) */
        BlockState bloque(int x, int y, int z);
    }

    private final ServerLevel nivel;
    private final long semilla;
    private final BiomeSource biomas;
    private final Climate.Sampler muestreo;
    private final Suelo suelo;
    private final RandomSource azar;

    /** Cuantas veces alguien pidio un chunk (cada vez es un fallo de diseno: se publica). (x_x) */
    private int pedidasDeChunk;

    public NivelSuelto(ServerLevel nivel, BiomeSource biomas, Climate.Sampler muestreo, Suelo suelo) {
        this.nivel = nivel;
        this.semilla = nivel.getSeed();
        this.biomas = biomas;
        this.muestreo = muestreo;
        this.suelo = suelo;
        // Un azar PROPIO: el de la feature no puede compartirse con el del mundo (se contagiaria).
        this.azar = RandomSource.create(nivel.getSeed() ^ 0x5DEECE66DL);
    }

    // ---------------------------------------------------------------- lo inventado

    @Override
    public long getSeed() {
        return semilla;
    }

    @Override
    public Holder<Biome> getBiome(BlockPos pos) {
        return getUncachedNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
    }

    @Override
    public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
        return biomas.getNoiseBiome(qx, qy, qz, muestreo);
    }

    @Override
    public int getHeight(Heightmap.Types tipo, int x, int z) {
        return suelo.altura(tipo, x, z);
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return suelo.bloque(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        BlockState estado = getBlockState(pos);

        return estado.getFluidState().isEmpty() ? Fluids.EMPTY.defaultFluidState() : estado.getFluidState();
    }

    // ---------------------------------------------------------------- lo que NO se tapa

    @Override
    public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
        pedidasDeChunk++;
        throw new UnsupportedOperationException(
                "NivelSuelto no tiene chunks: un modificador de colocacion pidio (" + x + "," + z
                        + ") y ese contexto NO se inventa (A5)");
    }

    @Override
    public boolean hasChunk(int x, int z) {
        return false;
    }

    @Override
    public ChunkAccess getChunkForCollisions(int x, int z) {
        return null;
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    // ---------------------------------------------------------------- lo que delega

    @Override
    public ServerLevel getLevel() {
        return nivel;
    }

    @Override
    public int getMinBuildHeight() {
        return nivel.getMinBuildHeight();
    }

    @Override
    public int getHeight() {
        return nivel.getHeight();
    }

    @Override
    public int getSeaLevel() {
        return nivel.getSeaLevel();
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public DimensionType dimensionType() {
        return nivel.dimensionType();
    }

    @Override
    public RegistryAccess registryAccess() {
        return nivel.registryAccess();
    }

    @Override
    public FeatureFlagSet enabledFeatures() {
        return nivel.enabledFeatures();
    }

    @Override
    public BiomeManager getBiomeManager() {
        return nivel.getBiomeManager();
    }

    @Override
    public int getSkyDarken() {
        return 0;
    }

    @Override
    public WorldBorder getWorldBorder() {
        return nivel.getWorldBorder();
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return nivel.getLightEngine();
    }

    @Override
    public ChunkSource getChunkSource() {
        return nivel.getChunkSource();
    }

    @Override
    public RandomSource getRandom() {
        return azar;
    }

    @Override
    public LevelData getLevelData() {
        return nivel.getLevelData();
    }

    @Override
    public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
        return nivel.getCurrentDifficultyAt(pos);
    }

    @Override
    public net.minecraft.server.MinecraftServer getServer() {
        return nivel.getServer();
    }

    @Override
    public long nextSubTickCount() {
        return 0L;
    }

    @Override
    public LevelTickAccess<Block> getBlockTicks() {
        return nivel.getBlockTicks();
    }

    @Override
    public LevelTickAccess<Fluid> getFluidTicks() {
        return nivel.getFluidTicks();
    }

    @Override
    public float getShade(net.minecraft.core.Direction lado, boolean sombra) {
        return 1.0f;
    }

    @Override
    public int getBlockTint(BlockPos pos, net.minecraft.world.level.ColorResolver resolvedor) {
        return -1;
    }

    @Override
    public List<Entity> getEntities(@Nullable Entity excepto, net.minecraft.world.phys.AABB caja,
                                    Predicate<? super Entity> prueba) {
        return List.of();
    }

    @Override
    public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> tipo, AABB caja,
                                            Predicate<? super T> prueba) {
        return List.of();
    }

    @Override
    public List<? extends Player> players() {
        return List.of();
    }

    @Override
    public List<net.minecraft.world.phys.shapes.VoxelShape> getEntityCollisions(
            @Nullable Entity entidad, net.minecraft.world.phys.AABB caja) {
        return List.of();
    }

    // ---------------------------------------------------------------- ruido: no-op

    @Override
    public void playSound(@Nullable Player jugador, BlockPos pos,
                          net.minecraft.sounds.SoundEvent sonido,
                          net.minecraft.sounds.SoundSource fuente, float volumen, float tono) {
        // Un nivel inventado no suena. (o_-)
    }

    @Override
    public void addParticle(net.minecraft.core.particles.ParticleOptions particula, double x, double y,
                            double z, double dx, double dy, double dz) {
        // Ni tiene particulas. (o_-)
    }

    @Override
    public void levelEvent(@Nullable Player jugador, int tipo, BlockPos pos, int dato) {
        // Ni eventos de nivel. (o_-)
    }

    @Override
    public void gameEvent(Holder<GameEvent> evento, Vec3 pos, GameEvent.Context contexto) {
        // Ni eventos de juego. (o_-)
    }

    // ---------------------------------------------------------------- lectura simulada

    @Override
    public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> prueba) {
        return prueba.test(getBlockState(pos));
    }

    @Override
    public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> prueba) {
        return prueba.test(getFluidState(pos));
    }

    @Override
    public BlockPos getHeightmapPos(Heightmap.Types tipo, BlockPos pos) {
        return new BlockPos(pos.getX(), getHeight(tipo, pos.getX(), pos.getZ()), pos.getZ());
    }

    // ---------------------------------------------------------------- escritura: NO se escribe

    @Override
    public boolean setBlock(BlockPos pos, BlockState estado, int banderas, int limite) {
        // Los bloques del arbol NO se escriben por aqui: los devuelve la GPU como lista y los escribe
        // `ArbolesAlmacen` en el almacen. Escribirlos en el mundo real seria generar un chunk por la
        // puerta de atras. (x_x)
        return false;
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean mover) {
        return false;
    }

    @Override
    public boolean destroyBlock(BlockPos pos, boolean soltar, @Nullable Entity entidad, int limite) {
        return false;
    }

    @Override
    public boolean addFreshEntity(Entity entidad) {
        return false;
    }

    // ---------------------------------------------------------------- contabilidad

    /** [DELTA] (2026-10-31) Cuantas veces se pidio un chunk (tiene que ser CERO). (x_x) */
    public int pedidasDeChunk() {
        return pedidasDeChunk;
    }

    /** [DELTA] (2026-10-31) El `Suelo` que no sabe nada: aire y el fondo del mundo. (o_-) */
    public static Suelo sueloVacio(int minY) {
        return new Suelo() {
            @Override
            public int altura(Heightmap.Types tipo, int x, int z) {
                return minY;
            }

            @Override
            public BlockState bloque(int x, int y, int z) {
                return Blocks.AIR.defaultBlockState();
            }
        };
    }

    /** [DELTA] (2026-10-31) El chunk de una celda (para la sonda y los pedidos). (o_-) */
    public static ChunkPos chunkDe(int bloqueX, int bloqueZ) {
        return new ChunkPos(bloqueX >> 4, bloqueZ >> 4);
    }

    /** [DELTA] (2026-10-31) Sin usar: deja `LevelHeightAccessor` a mano para las pruebas. (o_-) */
    public LevelHeightAccessor alturas() {
        return nivel;
    }
}
