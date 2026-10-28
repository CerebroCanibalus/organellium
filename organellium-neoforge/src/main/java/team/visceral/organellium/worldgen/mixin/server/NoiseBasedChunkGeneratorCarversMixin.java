// [DELTA] (2026-10-28) CARVERS/G1 - ENGANCHE: applyCarvers con la geometria de cuevas en GPU.
//
// NO es @Overwrite: es un @Inject a HEAD cancelable. Con la bandera apagada, sin GPU, o con
// cualquier cosa que no sepamos reproducir (canyon, configs mezcladas), el metodo NO se cancela y
// vanilla corre EXACTAMENTE igual que siempre. Ese es el kill-switch real.
//
// Politica de esta primera version (deliberada y MEDIBLE):
//   - solo `CaveWorldCarver` (las cuevas). Si en el vecindario de 289 aparece un carver que no
//     sabemos caminar (canyon), el chunk entero cae a vanilla y se cuenta la caida.
//   - todas las cuevas del chunk tienen que compartir configuracion (si no, fallback).
// La primera corrida dira que fraccion de chunks califica; con ese numero se decide si merece la
// pena portar `CanyonWorldCarver` (que es la misma caminata con otro skip). (o_O)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.server.level.WorldGenRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.carver.CarveApply;
import team.visceral.organellium.worldgen.carver.CarveGpu;
import team.visceral.organellium.worldgen.carver.CarveGraph;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorCarversMixin {

    /** createNoiseChunk SI es privado del target: @Shadow normal. (o_-) */
    @Shadow
    protected abstract NoiseChunk createNoiseChunk(ChunkAccess chunk, StructureManager structures,
                                                   Blender blender, RandomState randomState);

    @Inject(method = "applyCarvers", at = @At("HEAD"), cancellable = true)
    private void organellium$applyCarversGpu(WorldGenRegion region, long seed, RandomState randomState,
                                             BiomeManager biomeManager, StructureManager structures,
                                             ChunkAccess chunk, GenerationStep.Carving step,
                                             CallbackInfo ci) {
        if (!CarveGpu.encendido()) {
            return; // cero efectos: vanilla sigue su camino (kill switch)
        }
        boolean hecho;
        try {
            hecho = this.organellium$carversGpu(region, seed, randomState, biomeManager, structures,
                    chunk, step);
        } catch (Throwable t) {
            CarveGpu.CAIDAS.incrementAndGet();
            hecho = false;
        }
        if (hecho) {
            ci.cancel(); // la geometria y la aplicacion ya estan hechas
        }
    }

    /** true si este chunk lo tallamos nosotros por completo. false = que lo haga vanilla. (o_O) */
    @Unique
    private boolean organellium$carversGpu(WorldGenRegion region, long seed, RandomState randomState,
                                           BiomeManager biomeManager, StructureManager structures,
                                           ChunkAccess chunk, GenerationStep.Carving step) {
        if (!CarveGpu.disponible()) {
            return false;
        }
        // BAIL BARATO (medido 00:08: el fallback pagaba el setup completo y la tasa caia a 7,5 ch/s):
        // antes de construir NoiseChunk/CarvingContext/mascara, mirar el carver de cada bioma del
        // vecindario 3x3. Si aparece un carver que no sabemos caminar (canyon), nos vamos SIN
        // gastar nada: vanilla hara el chunk y el coste es ~9 consultas de registro. (x_x)
        if (!this.organellium$soloCuevas(region, step, chunk.getPos(), randomState)) {
            return false;
        }
        if (!(chunk instanceof ProtoChunk proto)) {
            return false;
        }
        int minY = chunk.getMinBuildHeight();
        int depth = chunk.getHeight();

        NoiseChunk noise = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structures, Blender.of(region), randomState));
        Aquifer aquifer = noise.aquifer();
        CarvingContext ctx = new CarvingContext((NoiseBasedChunkGenerator) (Object) this,
                region.registryAccess(), chunk.getHeightAccessorForGeneration(), noise, randomState,
                this.organellium$surfaceRule());
        CarvingMask mask = proto.getOrCreateCarvingMask(step);
        ChunkPos centro = chunk.getPos();

        double[] acumulado = new double[1024];
        int dobles = 0;
        CaveCarverConfiguration cfg = null;
        WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));

        for (int j = -8; j <= 8; j++) {
            for (int k = -8; k <= 8; k++) {
                ChunkPos pos = new ChunkPos(centro.x + j, centro.z + k);
                ChunkAccess vecino = region.getChunk(pos.x, pos.z);
                BiomeGenerationSettings ajustes = vecino.carverBiome(() -> ((NoiseBasedChunkGenerator) (Object) this).getBiomeGenerationSettings(
                        ((NoiseBasedChunkGenerator) (Object) this).getBiomeSource().getNoiseBiome(
                                QuartPos.fromBlock(pos.getMinBlockX()), 0,
                                QuartPos.fromBlock(pos.getMinBlockZ()), randomState.sampler())));
                int indice = 0;
                for (Holder<ConfiguredWorldCarver<?>> holder : ajustes.getCarvers(step)) {
                    ConfiguredWorldCarver<?> carver = holder.value();
                    rng.setLargeFeatureSeed(seed + (long) indice, pos.x, pos.z);
                    if (carver.isStartChunk(rng)) {
                        if (!(carver.worldCarver() instanceof CaveWorldCarver)) {
                            return false; // canyon (u otro): ese chunk lo hace vanilla y se cuenta
                        }
                        CaveCarverConfiguration suya = (CaveCarverConfiguration) carver.config();
                        if (cfg == null) {
                            cfg = suya;
                        } else if (cfg != suya) {
                            return false; // configs distintas: no mezclamos
                        }
                        double[] e = CarveGraph.elipsoidesConRng(suya, rng, pos.x, pos.z, minY, depth,
                                r -> suya.y.sample(r, ctx));
                        if (dobles + e.length > acumulado.length) {
                            acumulado = java.util.Arrays.copyOf(acumulado, (dobles + e.length) * 2);
                        }
                        System.arraycopy(e, 0, acumulado, dobles, e.length);
                        dobles += e.length;
                    }
                    indice++;
                }
            }
        }

        if (cfg == null || dobles == 0) {
            return false; // sin cuevas que tallar: que decida vanilla (barato)
        }

        double[] elipsoides = java.util.Arrays.copyOf(acumulado, dobles);
        int[] rango = {0, dobles / CarveGraph.CAMPOS};
        int[] coords = {centro.x, centro.z};
        long[][] grafos = CarveGpu.grafos(elipsoides, rango, coords, minY, depth);
        if (grafos == null || grafos.length != 1 || grafos[0] == null) {
            return false; // GPU no disponible en este momento: vanilla
        }

        Function<BlockPos, Holder<Biome>> biomas = biomeManager.withDifferentSource(
                (x, y, z) -> ((NoiseBasedChunkGenerator) (Object) this).getBiomeSource()
                        .getNoiseBiome(x, y, z, randomState.sampler()))::getBiome;
        CarveApply.aplicar(grafos[0], cfg, ctx, chunk, biomas, aquifer, mask);
        return true;
    }

    /** true si TODOS los carvers del vecindario 3x3 son cuevas (si no, ni empezamos). (o_-) */
    @Unique
    private boolean organellium$soloCuevas(WorldGenRegion region, GenerationStep.Carving step,
                                           ChunkPos centro, RandomState randomState) {
        for (int j = -1; j <= 1; j++) {
            for (int k = -1; k <= 1; k++) {
                ChunkPos pos = new ChunkPos(centro.x + j, centro.z + k);
                ChunkAccess vecino = region.getChunk(pos.x, pos.z);
                BiomeGenerationSettings ajustes = vecino.carverBiome(() -> ((NoiseBasedChunkGenerator) (Object) this)
                        .getBiomeGenerationSettings(((NoiseBasedChunkGenerator) (Object) this).getBiomeSource()
                                .getNoiseBiome(QuartPos.fromBlock(pos.getMinBlockX()), 0,
                                        QuartPos.fromBlock(pos.getMinBlockZ()), randomState.sampler())));
                for (Holder<ConfiguredWorldCarver<?>> holder : ajustes.getCarvers(step)) {
                    if (!(holder.value().worldCarver() instanceof CaveWorldCarver)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** `settings` es privado del target: dentro del mixin se puede leer. (mu_mu) */
    @Unique
    private net.minecraft.world.level.levelgen.SurfaceRules.RuleSource organellium$surfaceRule() {
        return ((NoiseBasedChunkGenerator) (Object) this).generatorSettings().value().surfaceRule();
    }
}
