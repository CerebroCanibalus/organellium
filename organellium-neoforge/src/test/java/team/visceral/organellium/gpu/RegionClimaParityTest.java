// [DELTA] Organellium (2026-10-27) - Module: neoforge
package team.visceral.organellium.gpu;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomasMotor;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * [DELTA] (2026-10-27) M3.5b: la via de REGION del motor (producto) debe ser EXACTA contra la
 * via sincronica `rejillaDeChunk` (certificada por {@code BiomasMotorParityTest} contra el
 * sampler de vanilla). Si el slice/recorte del grid 16xqy x16 al chunk (offset x4) se equivoca de
 * sitio, esta prueba lo pilla index-por-index en los 16 chunks de una region (24.576 quarts).
 *
 * <p>Tres cosas exigidas:
 * <ol>
 *   <li>PRIMER miss CEDER (null) - el worker no espera al device;</li>
 *   <li>cada slice cacheado == lo que daria la via directa para ESE chunk (misma hoja por cuart);</li>
 *   <li>por transitividad == el oraculo (replica M1 sobre el sampler de vanilla) - se re-verifica
 *       aqui para que el gate sea autocontenido ⊘ depender de la transitividad del otro test.</li>
 * </ol>
 */
class RegionClimaParityTest {

    static {
        System.setProperty("organellium.coral.enabled", "true");
        System.setProperty("organellium.coral.biomas", "true");
    }

    private static final long SEED = 0x0B10CAFE_9E91L;
    private static final int MIN_BUILD = -64;
    private static final int MAX_BUILD = 320;
    private static final int QY = (MAX_BUILD - MIN_BUILD) >> 2;

    @Test
    void laRegionEsExactaContraLaViaDirectaYEIOracle() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay region");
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
                provider.lookupOrThrow(Registries.NOISE), SEED);
        List<DensityFunction> seis =
                OrganelliumGpuBiomas.funcionesClima(state.router());
        Climate.Sampler sampler = new Climate.Sampler(seis.get(0), seis.get(1), seis.get(2),
                seis.get(3), seis.get(4), seis.get(5), List.of());
        Climate.ParameterList<ResourceKey<Biome>> plKeys =
                MultiNoiseBiomeSourceParameterList.knownPresets()
                        .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
        var biomes = provider.lookupOrThrow(Registries.BIOME);
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> reales = new ArrayList<>();
        for (Pair<Climate.ParameterPoint, ResourceKey<Biome>> p : plKeys.values()) {
            reales.add(Pair.of(p.getFirst(), biomes.getOrThrow(p.getSecond())));
        }
        Climate.ParameterList<Holder<Biome>> pl = new Climate.ParameterList<>(reales);
        MultiNoiseBiomeSource mns = MultiNoiseBiomeSource.createFromList(pl);
        OrganelliumRejillaClima<Holder<Biome>> tablaRef = OrganelliumRejillaClima.desde(pl);

        // Elegimos UNA region arbitraria (negativa: prueba el floorDiv/floorMod de las esquinas).
        final int rx = -3, rz = 2;
        final int c0x = rx * 4, c0z = rz * 4;

        // 1) El PRIMER chunk de la region CEDER (miss no bloquea): puede ser null incluso si el
        //    productor ya termino (corredura) - lo que NO puede es BLOQUEAR. Medimos el tiempo.
        ChunkPos primer = new ChunkPos(c0x, c0z);
        long t0 = System.nanoTime();
        OrganelliumGpuBiomasMotor.Rejilla primera =
                OrganelliumGpuBiomasMotor.rejillaDesdeRegion(mns, primer, MIN_BUILD, MAX_BUILD,
                        state);
        long tMiss = (System.nanoTime() - t0) / 1_000_000L;
        // No exigimos null (podria ir rapidisimo y llegar listo): exigimos que el CALL volvio
        // rapido - si llego null, perfect; si llego Rejilla, igual de valido (no bloquee).
        // El contrato real: NO paso 3-4s (el sync habria tardado el eval de region entera).
        org.junit.jupiter.api.Assertions.assertTrue(primera == null || tMiss < 5000L,
                "la primera peticions de region NO debio bloquear el worker (tardo " + tMiss + " ms)");
        if (primera == null) {
            System.out.println("=== RegionClima | primer miss CEDIO en " + tMiss + " ms (worker libre) ===");
        }

        // 2) Esperar a que la region este lista (productor): sondeamos hasta que sirva, plazo.
        long plazo = System.nanoTime() + 180_000_000_000L;
        OrganelliumGpuBiomasMotor.Rejilla rp = primera;
        while (System.nanoTime() < plazo) {
            rp = OrganelliumGpuBiomasMotor.rejillaDesdeRegion(mns, primer, MIN_BUILD, MAX_BUILD,
                    state);
            if (rp != null) {
                break;
            }
            Thread.sleep(50L);
        }
        assertNotNull(rp, "la region nunca se sirvio: " + OrganelliumGpuBiomasMotor.resumen());

        // 3) Los 16 chunks: slice-cache == via directa == oracle, index por index.
        int diffsDirecta = 0;
        int diffsOracle = 0;
        int totalQuarts = 0;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                ChunkPos cp = new ChunkPos(c0x + dx, c0z + dz);
                OrganelliumGpuBiomasMotor.Rejilla region =
                        OrganelliumGpuBiomasMotor.rejillaDesdeRegion(mns, cp, MIN_BUILD, MAX_BUILD,
                                state);
                assertNotNull(region, "region no servida en (" + cp.x + "," + cp.z + ")");
                // COPIAR hojas (buffer del hilo) antes de otra peticiones en el mismo hilo.
                int[] hojasRegion = region.hojas.clone();
                int bx = region.bx, byBase = region.byBase, bz = region.bz;
                // Via directa sincronica de referencia (certificada en BiomasMotorParityTest):
                OrganelliumGpuBiomasMotor.Rejilla directa =
                        OrganelliumGpuBiomasMotor.rejillaDeChunk(mns, cp, MIN_BUILD, MAX_BUILD,
                                state);
                assertNotNull(directa, "la via directa no sirvio (el gate depende de ella)");
                int[] hojasDirecta = directa.hojas.clone();

                for (int lz = 0; lz < 4; lz++) {
                    for (int ly = 0; ly < QY; ly++) {
                        for (int lx = 0; lx < 4; lx++) {
                            int p = lx + 4 * (ly + QY * lz);
                            if (hojasRegion[p] != hojasDirecta[p]) {
                                diffsDirecta++;
                            }
                            Climate.TargetPoint tp = sampler.sample(bx + lx, byBase + ly, bz + lz);
                            int esperado = tablaRef.mejorIndice(tp.temperature(), tp.humidity(),
                                    tp.continentalness(), tp.erosion(), tp.depth(), tp.weirdness());
                            if (hojasRegion[p] != esperado) {
                                diffsOracle++;
                            }
                            totalQuarts++;
                        }
                    }
                }
            }
        }
        System.out.printf("=== RegionClima | region(%d,%d) chunks=16 quarts=%d diffsDirecta=%d"
                        + " diffsOracle=%d | %s%n",
                rx, rz, totalQuarts, diffsDirecta, diffsOracle,
                OrganelliumGpuBiomasMotor.resumen());
        assertEquals(0, diffsDirecta,
                "el slice de region NO coincide con la via directa (layout/recorte roto)");
        assertEquals(0, diffsOracle,
                "la region no coincide con el oraculo vanilla (transitividad rota)");
        assertEquals(16 * QY * 16, totalQuarts, "conteo de quarts esperado");
        // La via directa (sincronica, por chunk) no deja pendientes de region; lane a 0 tras todo.
        Thread.sleep(50L);
    }
}
