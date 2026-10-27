// [DELTA] Organellium (2026-10-26) - Module: neoforge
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
import net.minecraft.world.level.levelgen.NoiseRouter;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M3: gate end-to-end del MOTOR de biomas por chunk.
 *
 * <p>{@code rejillaDeChunk} es TODO el codigo nuevo del motor (coordenadas del chunk -> 6 arboles
 * dfcl en coordenadas de bloque -> cuantizacion -> kernel -> indice de hoja). El gate coteja, por
 * cada uno de los 1.536 quarts de cada chunk (posiciones variadas y negativas, para pillar
 * hardcodeos de origen - familia landmine #1/#2):
 * <ol>
 *   <li>indice de hoja del kernel == indice que elige la REPLICA M1 sobre el TargetPoint del
 *       SAMPLER DE VANILLA (dobles Java). M1 demostro replica==brute-force (0/30k), asi que esto
 *       es `motor == vanilla` por transitividad, y</li>
 *   <li>el holder que devuelve el RESOLVER en la coordenada == el holder de esa hoja en el
 *       ParameterList de la fuente - la eleccion correcta aterriza en la coordenada correcta,
 *       que es lo que vanilla escribira en el contenedor con su {@code fillBiomesFromNoise}
 *       (codigo de vanilla, fuera del gate).</li>
 * </ol>
 *
 * <p>No se construye {@code ProtoChunk}: en 1.21.1 un JUnit no tiene {@code Registry<Biome>} real
 * (biomas es registro de datapack; no hay forma de obtener el objeto `Registry` sin server -
 * probado con sonda de compilacion). El writing queda refrendado por el A/B end-to-end del juego
 * (regla 18: el veredicto es del sistema completo).
 *
 * <p>Ojo buffers: {@code Rejilla.holders} apunta al buffer del hilo - cada chunk se verifica
 * ENTERO antes de pedir el siguiente (asi esta documentado en el motor).
 */
class BiomasMotorParityTest {

    static {
        // El motor y el organo leen VIGENTE (System.getProperty por llamada): no hay carrera
        // con el orden de init de clases en el JVM de la suite (landmine 26-10).
        System.setProperty("organellium.coral.enabled", "true");
        System.setProperty("organellium.coral.biomas", "true");
    }

    private static final long SEED = 0x0B10CAFE_9E91L;
    private static final int MIN_BUILD = -64;
    private static final int MAX_BUILD = 320;

    @Test
    void elMotorIgualaAVanillaEnChunksReales() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay motor");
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
        NoiseRouter router = state.router();

        // Fuente del motor con holders REALES del provider, en el MISMO orden que el preset:
        // la replica es posicional (hoja i <-> pair i), y el kernel escanea por ese orden.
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

        // Oraculo: la replica M1 (demostrada == brute-force de vanilla) sobre la MISMA lista.
        OrganelliumRejillaClima<Holder<Biome>> tablaRef = OrganelliumRejillaClima.desde(pl);
        List<DensityFunction> seis = OrganelliumGpuBiomas.funcionesClima(router);
        Climate.Sampler sampler = new Climate.Sampler(seis.get(0), seis.get(1), seis.get(2),
                seis.get(3), seis.get(4), seis.get(5), List.of());

        final int qy = (MAX_BUILD - MIN_BUILD) >> 2;
        final int n = 4 * qy * 4;
        final int[][] posiciones = {{0, 0}, {3, -7}, {17, 42}, {-40, -3}, {102, -58}};

        int diffsIndice = 0;
        int diffsHolder = 0;
        int quarts = 0;
        for (int[] pc : posiciones) {
            ChunkPos cp = new ChunkPos(pc[0], pc[1]);
            OrganelliumGpuBiomasMotor.Rejilla r = null;
            long plazo = System.nanoTime() + 180_000_000_000L;
            while (System.nanoTime() < plazo && r == null) {
                r = OrganelliumGpuBiomasMotor.rejillaDeChunk(mns, cp, MIN_BUILD, MAX_BUILD, state);
                if (r == null) {
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            assertNotNull(r, "el motor no sirvio el chunk (" + pc[0] + "," + pc[1] + "): "
                    + OrganelliumGpuBiomasMotor.resumen());

            // COPIAR antes de tocar nada mas (holders vive en buffer del hilo).
            @SuppressWarnings("unchecked")
            Holder<Biome>[] snapshot = (Holder<Biome>[]) new Holder<?>[n];
            System.arraycopy(r.holders, 0, snapshot, 0, n);
            int[] hojas = r.hojas;
            final OrganelliumGpuBiomasMotor.Rejilla rr =
                    new OrganelliumGpuBiomasMotor.Rejilla(snapshot, hojas, r.bx, r.byBase, r.bz,
                            r.qy);
            var res = OrganelliumGpuBiomasMotor.resolverDe(rr);

            for (int lz = 0; lz < 4; lz++) {
                for (int ly = 0; ly < qy; ly++) {
                    for (int lx = 0; lx < 4; lx++) {
                        int qx = r.bx + lx, qyq = r.byBase + ly, qz = r.bz + lz;
                        Climate.TargetPoint tp = sampler.sample(qx, qyq, qz);
                        int esperado = tablaRef.mejorIndice(tp.temperature(), tp.humidity(),
                                tp.continentalness(), tp.erosion(), tp.depth(), tp.weirdness());
                        int p = lx + 4 * (ly + qy * lz);
                        if (hojas[p] != esperado) {
                            diffsIndice++;
                        }
                        // Y el holder del RESOLVER (indices del chunk) es el de esa hoja:
                        Holder<Biome> hRes = res.getNoiseBiome(qx, qyq, qz, null);
                        if (hRes != reales.get(esperado).getSecond()) {
                            diffsHolder++;
                        }
                        quarts++;
                    }
                }
            }
        }
        System.out.printf("=== BiomasMotorParity | chunks=%d | quarts=%d | diffsIndice=%d"
                        + " | diffsHolder=%d | %s%n",
                posiciones.length, quarts, diffsIndice, diffsHolder,
                OrganelliumGpuBiomasMotor.resumen());
        assertEquals(0, diffsIndice, "el kernel del motor movio la hoja elegida frente al oraculo");
        assertEquals(0, diffsHolder, "el resolver no devuelve el holder de la hoja en la coordenada");

        // Determinismo: el MISMO chunk servido de nuevo (arboles ya listos: servicion
        // inmediata) reproduce el oraculo - misma base, mismas coordenadas, mismos indices.
        ChunkPos cp = new ChunkPos(posiciones[1][0], posiciones[1][1]);
        OrganelliumGpuBiomasMotor.Rejilla r2 =
                OrganelliumGpuBiomasMotor.rejillaDeChunk(mns, cp, MIN_BUILD, MAX_BUILD, state);
        assertNotNull(r2, "la segunda servicion no llego (arboles ya listos: debe ser inmediata)");
        int diffsDeterminismo = 0;
        for (int lz = 0; lz < 4; lz++) {
            for (int ly = 0; ly < qy; ly++) {
                for (int lx = 0; lx < 4; lx++) {
                    int qx = r2.bx + lx, qyq = r2.byBase + ly, qz = r2.bz + lz;
                    Climate.TargetPoint tp = sampler.sample(qx, qyq, qz);
                    int esperado = tablaRef.mejorIndice(tp.temperature(), tp.humidity(),
                            tp.continentalness(), tp.erosion(), tp.depth(), tp.weirdness());
                    int p = lx + 4 * (ly + qy * lz);
                    if (r2.hojas[p] != esperado) {
                        diffsDeterminismo++;
                    }
                }
            }
        }
        assertEquals(0, diffsDeterminismo, "el motor no es determinista entre serviciones");
    }

    /**
     * CONCURRENCIA real: el bug que mato el smoke del juego (27-00: `est.comps` null - el
     * Estado se publicaba a medio construir y el worker #2 lo leia) NO era visible monohilo.
     * Este test lanza 4 hilos al MISMO router (el de verdad: 5 workers de BIOMES corren
     * concurrentes) y exige que todos sirvan rejillas correctas sin excepcion.
     */
    @Test
    void cuatroWorkersSimultaneosNoRompenNada() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay motor");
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
        List<DensityFunction> seis = OrganelliumGpuBiomas.funcionesClima(state.router());
        Climate.Sampler sampler = new Climate.Sampler(seis.get(0), seis.get(1), seis.get(2),
                seis.get(3), seis.get(4), seis.get(5), List.of());
        final int qy = (MAX_BUILD - MIN_BUILD) >> 2;

        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        var tareas = new java.util.ArrayList<java.util.concurrent.Future<int[]>>();
        for (int t = 0; t < 4; t++) {
            final int tc = t;
            tareas.add(pool.submit(() -> {
                ChunkPos cp = new ChunkPos(200 + tc, 300 + tc);
                OrganelliumGpuBiomasMotor.Rejilla r = null;
                long plazo = System.nanoTime() + 180_000_000_000L;
                while (System.nanoTime() < plazo && r == null) {
                    r = OrganelliumGpuBiomasMotor.rejillaDeChunk(mns, cp, MIN_BUILD, MAX_BUILD,
                            state);
                    if (r == null) {
                        try {
                            Thread.sleep(50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return new int[]{-1, -1};
                        }
                    }
                }
                if (r == null) {
                    return new int[]{-1, -1};
                }
                int diffs = 0;
                int[] hojas = r.hojas.clone();
                for (int lz = 0; lz < 4; lz++) {
                    for (int ly = 0; ly < qy; ly++) {
                        for (int lx = 0; lx < 4; lx++) {
                            int p = lx + 4 * (ly + qy * lz);
                            Climate.TargetPoint tp = sampler.sample(r.bx + lx, r.byBase + ly,
                                    r.bz + lz);
                            int esperado = tablaRef.mejorIndice(tp.temperature(), tp.humidity(),
                                    tp.continentalness(), tp.erosion(), tp.depth(), tp.weirdness());
                            if (hojas[p] != esperado) {
                                diffs++;
                            }
                        }
                    }
                }
                return new int[]{diffs, 1};
            }));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(300, java.util.concurrent.TimeUnit.SECONDS),
                "el concurrente no termino en 300 s");
        int totalDiffs = 0;
        for (var f : tareas) {
            int[] res = f.get();
            assertNotEquals(-1, res[0], "un worker no sirvio (timeout/cedido eterno)");
            totalDiffs += res[0];
        }
        assertEquals(0, totalDiffs, "bajo concurrencia el motor movio la hoja elegida");
    }
}
