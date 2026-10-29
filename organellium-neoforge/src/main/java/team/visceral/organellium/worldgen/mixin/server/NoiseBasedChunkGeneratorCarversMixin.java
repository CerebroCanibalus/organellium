// [DELTA] (2026-10-28) CARVERS/G1 - ENGANCHE: applyCarvers con CUEVAS Y CANONES en GPU.
//
// NO es @Overwrite: es un @Inject a HEAD cancelable. Con la bandera apagada, sin GPU, o con algo
// que no sepamos caminar, el metodo NO se cancela y vanilla corre EXACTAMENTE igual. Kill-switch
// real.
//
// ORDEN = MASCARA: vanilla intercala vecino -> carver -> elipsoide y la mascara de tallado depende
// de ese orden. Por eso cuevas y canones se acumulan EN EL MISMO `Acumulador` y se aplican de una
// pasada; dos pipelines separados cambiarian el terreno.
//
// El RNG vive aqui (CPU). La GPU solo enumera: no puede divergir por un sorteo.
package team.visceral.organellium.worldgen.mixin.server;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.carver.CarveApply;
import team.visceral.organellium.worldgen.carver.CarveCelda;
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
        // [DELTA] (2026-10-28) CAMINO CELDA: la geometria ya la produjo el hilo de la celda
        // (16 chunks por despacho). Aqui SOLO se aplica. Un fallo de cache NO cae al camino por
        // chunk: devuelve el chunk a vanilla, que es lo mismo que hacia antes de existir la GPU,
        // y deja limpio el `loteMedio` de `CarveGpu` (que pasa a medir solo despachos de celda).
        // (o_O)
        if (CarveCelda.activo()) {
            boolean hecho;
            try {
                hecho = this.organellium$carversCelda(region, seed, randomState, biomeManager,
                        structures, chunk, step);
            } catch (Throwable t) {
                CarveCelda.FALLIDAS.incrementAndGet();
                hecho = false;
            }
            if (hecho) {
                ci.cancel();
            }
            return;
        }
        if (!CarveGpu.encendido()) {
            return; // cero efectos (kill switch)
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
            ci.cancel();
        }
    }

    /**
     * [DELTA] (2026-10-28) EL CAMINO CELDA: mira el producto de la celda y lo aplica. Nada mas.
     *
     * <p>Lo que NO hace, a proposito: no camina cuevas, no despacha a la GPU y no espera. Si la
     * celda no esta, la PIDE (fire-and-forget) y devuelve {@code false} para que vanilla haga
     * este chunk; sus 15 hermanos de celda llegan despues y ya la encuentran. (^o^)</p>
     */
    @Unique
    private boolean organellium$carversCelda(WorldGenRegion region, long seed, RandomState randomState,
                                             BiomeManager biomeManager, StructureManager structures,
                                             ChunkAccess chunk, GenerationStep.Carving step) {
        if (!(chunk instanceof ProtoChunk proto)) {
            return false;
        }
        ChunkPos centro = chunk.getPos();
        if (!this.organellium$carversConocidos(region, step, centro, randomState)) {
            return false;
        }
        NoiseBasedChunkGenerator self = (NoiseBasedChunkGenerator) (Object) this;
        int minY = chunk.getMinBuildHeight();
        int depth = chunk.getHeight();
        int lado = team.visceral.organellium.worldgen.corazon.CorazonCeldas.LADO;
        CarveCelda.FuenteCarvers fuente = pos -> this.organellium$ajustes(pos, randomState)
                .getCarvers(step);
        CarveCelda.Peticion peticion = new CarveCelda.Peticion(seed,
                Math.floorDiv(centro.x, lado), Math.floorDiv(centro.z, lado), lado, minY, depth,
                step, fuente, CarveCelda.alturas(self, minY, depth));
        CarveCelda.Mascara mascara = CarveCelda.servir(peticion, centro.x, centro.z);
        if (mascara == null) {
            return false; // pedida: este chunk lo hace vanilla (1 de cada 16 con LADO=4) (o_-)
        }
        if (mascara.cfg() == null) {
            return true; // la celda no tiene NADA que tallar: cancelar es lo mismo que vanilla (mu_mu)
        }
        // [DELTA] la MASCARA ADICIONAL del blender: `ChunkStatusTasks.generateCarvers` la pone
        // antes de llamar aqui (L129) y el camino por chunk de abajo la pierde. Se replica, que
        // es lo correcto respecto de vanilla. (x_x)
        Blender.addAroundOldChunksCarvingMaskFilter(region, proto);
        CarvingMask carvingMask = proto.getOrCreateCarvingMask(step);
        // SONDA: separa CONTEXTO (NoiseChunk + acuifero + CarvingContext) de APLICAR. Sin esto no se
        // sabe si el NoiseChunk es siquiera el objetivo, o si el coste es recorrer la mascara. (o_-)
        long t0 = System.nanoTime();
        NoiseChunk noise = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structures, Blender.of(region), randomState));
        Aquifer aquifer = noise.aquifer();
        CarvingContext ctx = new CarvingContext(self, region.registryAccess(),
                chunk.getHeightAccessorForGeneration(), noise, randomState,
                self.generatorSettings().value().surfaceRule());
        Function<BlockPos, Holder<Biome>> biomas = biomeManager.withDifferentSource(
                (x, y, z) -> self.getBiomeSource().getNoiseBiome(x, y, z, randomState.sampler()))
                ::getBiome;
        CarveCelda.NS_CONTEXTO.addAndGet(System.nanoTime() - t0);
        long t1 = System.nanoTime();
        CarveApply.aplicar(mascara.de(centro.x, centro.z), mascara.cfg(), ctx, chunk, biomas,
                aquifer, carvingMask);
        CarveCelda.NS_APLICAR.addAndGet(System.nanoTime() - t1);
        return true;
    }

    @Unique
    private boolean organellium$carversGpu(WorldGenRegion region, long seed, RandomState randomState,
                                           BiomeManager biomeManager, StructureManager structures,
                                           ChunkAccess chunk, GenerationStep.Carving step) {
        if (!CarveGpu.disponible()) {
            return false;
        }
        // BAIL BARATO: si el vecindario 3x3 tiene un carver que no sabemos caminar, salimos sin
        // construir NADA (medido: el fallback tardio costaba la tasa entera). (x_x)
        if (!this.organellium$carversConocidos(region, step, chunk.getPos(), randomState)) {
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
                ((NoiseBasedChunkGenerator) (Object) this).generatorSettings().value().surfaceRule());
        CarvingMask mask = proto.getOrCreateCarvingMask(step);
        ChunkPos centro = chunk.getPos();

        long t_caminar = CarveGpu.TRAMOS ? System.nanoTime() : 0L;
        CarveGraph.Acumulador acumulador = new CarveGraph.Acumulador();
        CarverConfiguration cfg = null;
        WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));

        for (int j = -8; j <= 8; j++) {
            for (int k = -8; k <= 8; k++) {
                ChunkPos pos = new ChunkPos(centro.x + j, centro.z + k);
                ChunkAccess vecino = region.getChunk(pos.x, pos.z);
                BiomeGenerationSettings ajustes = vecino.carverBiome(() -> this.organellium$ajustes(
                        pos, randomState));
                int indice = 0;
                for (Holder<ConfiguredWorldCarver<?>> holder : ajustes.getCarvers(step)) {
                    ConfiguredWorldCarver<?> carver = holder.value();
                    rng.setLargeFeatureSeed(seed + (long) indice, pos.x, pos.z);
                    if (carver.isStartChunk(rng)) {
                        CarverConfiguration suya = carver.config();
                        if (cfg == null) {
                            cfg = suya;
                        } else if (!this.organellium$compatible(cfg, suya)) {
                            return false; // replaceable/lava distintos: lo hace vanilla
                        }
                        if (carver.worldCarver() instanceof CaveWorldCarver) {
                            acumulador.anexarCueva(CarveGraph.elipsoidesConRng(
                                    (CaveCarverConfiguration) suya, rng, pos.x, pos.z, minY, depth,
                                    r -> ((CaveCarverConfiguration) suya).y.sample(r, ctx)));
                        } else if (carver.worldCarver() instanceof CanyonWorldCarver) {
                            acumulador.anexarCanon(CarveGraph.canonConRng(
                                    (CanyonCarverConfiguration) suya, rng, pos.x, pos.z, minY, depth,
                                    r -> ((CanyonCarverConfiguration) suya).y.sample(r, ctx)));
                        } else {
                            return false; // carver desconocido
                        }
                    }
                    indice++;
                }
            }
        }

        if (cfg == null || acumulador.celdas() == 0) {
            return false; // nada que tallar: que decida vanilla (barato)
        }

        if (CarveGpu.TRAMOS) {
            CarveGpu.NS_CAMINAR.addAndGet(System.nanoTime() - t_caminar);
        }
        long t_buscar = CarveGpu.TRAMOS ? System.nanoTime() : 0L;
        long[] posiciones = CarveGpu.grafoEnLote(acumulador.elipsoides(), acumulador.anchuras(),
                centro.x, centro.z, minY, depth);
        if (posiciones == null) {
            return false; // GPU no disponible ahora mismo: vanilla
        }

        Function<BlockPos, Holder<Biome>> biomas = biomeManager.withDifferentSource(
                (x, y, z) -> ((NoiseBasedChunkGenerator) (Object) this).getBiomeSource()
                        .getNoiseBiome(x, y, z, randomState.sampler()))::getBiome;
        if (CarveGpu.TRAMOS) {
            CarveGpu.NS_BUSCAR.addAndGet(System.nanoTime() - t_buscar);
        }
        long t_aplicar = CarveGpu.TRAMOS ? System.nanoTime() : 0L;
        CarveApply.aplicar(posiciones, cfg, ctx, chunk, biomas, aquifer, mask);
        if (CarveGpu.TRAMOS) {
            CarveGpu.NS_APLICAR.addAndGet(System.nanoTime() - t_aplicar);
        }
        return true;
    }

    /** Ajustes de bioma del vecino (misma expresion que vanilla). (mu_mu) */
    @Unique
    private BiomeGenerationSettings organellium$ajustes(ChunkPos pos, RandomState randomState) {
        NoiseBasedChunkGenerator self = (NoiseBasedChunkGenerator) (Object) this;
        return self.getBiomeGenerationSettings(self.getBiomeSource().getNoiseBiome(
                QuartPos.fromBlock(pos.getMinBlockX()), 0, QuartPos.fromBlock(pos.getMinBlockZ()),
                randomState.sampler()));
    }

    /** Dos configs son intercambiables para el aplicador si comparten replaceable y lava. (o_-) */
    @Unique
    private boolean organellium$compatible(CarverConfiguration a, CarverConfiguration b) {
        return a.replaceable.equals(b.replaceable) && a.lavaLevel.equals(b.lavaLevel);
    }

    /** true si TODOS los carvers del vecindario 3x3 son cuevas o canones. (o_O) */
    @Unique
    private boolean organellium$carversConocidos(WorldGenRegion region, GenerationStep.Carving step,
                                                 ChunkPos centro, RandomState randomState) {
        for (int j = -1; j <= 1; j++) {
            for (int k = -1; k <= 1; k++) {
                ChunkPos pos = new ChunkPos(centro.x + j, centro.z + k);
                ChunkAccess vecino = region.getChunk(pos.x, pos.z);
                BiomeGenerationSettings ajustes = vecino.carverBiome(() -> this.organellium$ajustes(
                        pos, randomState));
                for (Holder<ConfiguredWorldCarver<?>> holder : ajustes.getCarvers(step)) {
                    if (!(holder.value().worldCarver() instanceof CaveWorldCarver)
                            && !(holder.value().worldCarver() instanceof CanyonWorldCarver)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
