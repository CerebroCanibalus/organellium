// [DELTA] MERMA (2026-12-24) A-BIS - Module: neoforge
//
// GATE DE PARIDAD de la cache de bioma por voxel de cuarto:
//  - `MermaFuente.biomaExacto` (6 funciones del router + Climate.target + getNoiseBiome(TargetPoint))
//    contra el camino vanilla `BiomeSource.getNoiseBiome(qx,qy,qz,sampler)` (Climate.Sampler.sample).
//  - El mismo bioma para el mismo voxel de cuarto repetido (lo que aprovecha la cache): 4096
//    celdas de una tesela p2 caen en ~1024-1500 quart-voxeles y deben dar SIEMPRE el mismo
//    resultado. Si el atajo del sampler no reprodujera el cuantizado, aqui se ve. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomas;

class MermaBiomaCacheTest {

    private static MultiNoiseBiomeSource mns;
    private static Climate.Sampler sampler;

    @BeforeAll
    static void preparar() {
        TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .add(Registries.BIOME, net.minecraft.data.worldgen.biome.BiomeData::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(ResourceKey.create(Registries.NOISE_SETTINGS,
                        ResourceLocation.withDefaultNamespace("overworld"))).value();
        RandomState state = RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 0x0B10CAFE_9E91L);
        NoiseRouter router = state.router();
        Climate.ParameterList<ResourceKey<Biome>> keys =
                MultiNoiseBiomeSourceParameterList.knownPresets()
                        .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
        var biomas = provider.lookupOrThrow(Registries.BIOME);
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> reales = new ArrayList<>();
        for (Pair<Climate.ParameterPoint, ResourceKey<Biome>> p : keys.values()) {
            reales.add(Pair.of(p.getFirst(), biomas.getOrThrow(p.getSecond())));
        }
        mns = MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(reales));
        List<DensityFunction> seis = OrganelliumGpuBiomas.funcionesClima(router);
        sampler = new Climate.Sampler(seis.get(0), seis.get(1), seis.get(2),
                seis.get(3), seis.get(4), seis.get(5), List.of());
    }

    @ParameterizedTest(name = "paridad bioma quart ({0},{1},{2})")
    @CsvSource({
            "0, 16, 0",
            "100, 16, -73",
            "-2048, 20, 1536",
            "777, 8, -999",
            "-317, 14, -1221"
    })
    void elAtajoDelSamplerDaElMismoBiomaQueVanilla(int qx, int qy, int qz) {
        Holder<Biome> ref = mns.getNoiseBiome(qx, qy, qz, sampler);
        Holder<Biome> fast = MermaFuente.biomaExacto(mns, sampler, true, qx, qy, qz);
        assertEquals(ref, fast, "mismo Holder para (" + qx + "," + qy + "," + qz + ")"); // (o_-)
    }

    @ParameterizedTest(name = "4096 celdas de tesela p2 ({1},{2}) semilla {0}")
    @CsvSource({
            "1, 0, 0, 1024",
            "4242, 512, -3072, 1024",
            "-7, -1536, 2048, 1024"
    })
    void lasCeldasP2SeColapsanEnMenosQuartVoxelsSinCambiarElBioma(long semilla, int x0, int z0,
                                                                   int maxUnicos) {
        java.util.HashSet<Long> unicos = new java.util.HashSet<>();
        int celdas = 0;
        for (int j = 0; j < 64; j++) {
            for (int i = 0; i < 64; i++) {
                // superficie plana con micro-relieve (+-1 bloque): las 4 celdas de un quart
                // (2x2 en paso 2) caen en el MISMO voxel de cuarto. (o_-)
                int y = 64 + ((i + j + (int) semilla) & 1);
                int xc = x0 + i * 2 + 1;
                int zc = z0 + j * 2 + 1;
                int qx = xc >> 2;
                int qz = zc >> 2;
                int qy = y >> 2;
                Holder<Biome> a = MermaFuente.biomaExacto(mns, sampler, true, qx, qy, qz);
                Holder<Biome> b = mns.getNoiseBiome(qx, qy, qz, sampler);
                assertEquals(b, a, "quart (" + qx + "," + qy + "," + qz + ")"); // (o_-)
                unicos.add((((long) qx) << 32) ^ (qy * 0x9E3779B1L) ^ qz);
                celdas++;
            }
        }
        assertEquals(4096, celdas);
        assertTrue(unicos.size() <= maxUnicos,
                "voxeles de cuarto unicos=" + unicos.size() + " (<= " + maxUnicos + ")"); // (o_-)
    }
}
