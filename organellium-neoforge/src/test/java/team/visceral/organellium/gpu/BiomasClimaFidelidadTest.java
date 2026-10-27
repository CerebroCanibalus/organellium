// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M2.5: FIDELIDAD de las 6 densidades de clima por dfcl.
 *
 * <p>M2 demostro que el kernel es exacto CONTRA LA REPLICA. Este test cierra el otro eslabon:
 * que los q que le echamos son los de vanilla. Compara, sobre 4.096 quarts REALES del overworld:
 * <ul>
 *   <li>{@code Climate.Sampler} de vanilla (6 funciones crudas del router, compute en double,
 *       cast a (float) dentro del sampler) contra</li>
 *   <li>{@code evalTreesMany} de los 6 arboles compilados por dfcl en fp32.</li>
 * </ul>
 * Mide dos cosas distintas: flips del entero cuantizado por dimension (la deriva fp32 tocando
 * un borde) y flips de la hoja ELEGIDA (lo unico que ve el mundo). El segundo es el criterio
 * L11: el terreno列宁 no es bit-exact con vanilla por designio; que no se mueva la eleccion
 * de bioma mas alla de una capita marginal es la exigencia real.
 *
 * <p>Nota de fidelidad del MONTAJE: el sampler se construye con las funciones CRUDAS (sin el
 * `wrap` de NoiseChunk). Eso es legitimo porque los marcadores cache (FlatCache/Cache2D) no
 * cambian valores, solo los recuerdan; y dfcl con cp=null pasa los marcadores directo al
 * compute - los dos lados miden la misma funcion en las mismas coordenadas. La interaccion
 * wrap-en-el-relleno real queda para el A/B end-to-end de M3, que es quien la paga.
 */
class BiomasClimaFidelidadTest {

    private static final long SEED = 0x0B10CAFE_9E91L;

    private static RandomState overworldState() {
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
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), SEED);
    }

    private static Climate.ParameterList<ResourceKey<Biome>> overworldPl() {
        return MultiNoiseBiomeSourceParameterList.knownPresets()
                .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
    }

    @Test
    void densidadesDeClimaFp32NoMuevenLaSeleccion() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay dfcl");
        RandomState state = overworldState();
        NoiseRouter router = state.router();
        List<DensityFunction> seis = OrganelliumGpuBiomas.funcionesClima(router);
        assertEquals(6, seis.size());

        Climate.Sampler sampler = new Climate.Sampler(seis.get(0), seis.get(1), seis.get(2),
                seis.get(3), seis.get(4), seis.get(5), List.of());

        // Malla de quarts: 64x16 en XZ (un cuarto de region), Y cada 2 quarts sobre 96 ->
        // 4.096 puntos reales, barridos por un Random con semilla fija (determinista).
        final int n = 4096;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        var r = new Random(4242L);
        int baseQuartX = r.nextInt(4000) - 2000;
        int baseQuartZ = r.nextInt(4000) - 2000;
        for (int i = 0; i < n; i++) {
            xs[i] = baseQuartX + r.nextInt(64);
            ys[i] = r.nextInt(48);                       // 48 quarts Y cubre 384 bloque
            zs[i] = baseQuartZ + r.nextInt(64);
        }

        // --- lado vanilla: sampler.sample (dobles del arbol -> (float) -> cuantizado) ---
        long[] qVanilla = new long[n * 6];
        for (int i = 0; i < n; i++) {
            Climate.TargetPoint tp = sampler.sample(xs[i], ys[i], zs[i]);
            qVanilla[i * 6] = tp.temperature();
            qVanilla[i * 6 + 1] = tp.humidity();
            qVanilla[i * 6 + 2] = tp.continentalness();
            qVanilla[i * 6 + 3] = tp.erosion();
            qVanilla[i * 6 + 4] = tp.depth();
            qVanilla[i * 6 + 5] = tp.weirdness();
        }

        // --- lado dfcl: 6 arboles fp32, UN finish (el batch de columnasVarias). OJO: dfcl
        // evalua en coordenadas de BLOQUE (lo que el SinglePointContext de vanilla recibe);
        // `sample()` toma quarts y los x4 el solo. Aqui hay que x4 a mano. ---
        int[] bxs = new int[n];
        int[] bys = new int[n];
        int[] bzs = new int[n];
        for (int i = 0; i < n; i++) {
            bxs[i] = QuartPos.toBlock(xs[i]);
            bys[i] = QuartPos.toBlock(ys[i]);
            bzs[i] = QuartPos.toBlock(zs[i]);
        }
        List<OrganelliumDfClCompiler.Compiled> comps = new ArrayList<>(6);
        for (DensityFunction df : seis) {
            comps.add(OrganelliumDfClCompiler.compile(df, null, true));
        }
        for (OrganelliumDfClCompiler.Compiled c : comps) {
            OrganelliumGpuDfKernels.prepare(c);   // idempotente; puede ser async (landmine #8)
        }
        // El contrato async: reintentar hasta que EXISTAN los seis (plazo finito).
        long plazo = System.nanoTime() + 120_000_000_000L;
        while (System.nanoTime() < plazo) {
            boolean todos = true;
            for (OrganelliumDfClCompiler.Compiled c : comps) {
                if (!OrganelliumGpuDfKernels.listo(c)) {
                    todos = false;
                    break;
                }
            }
            if (todos) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (OrganelliumDfClCompiler.Compiled c : comps) {
            assertTrue(OrganelliumGpuDfKernels.listo(c), "un arbol de clima no compilo en 120 s");
        }
        List<double[]> salidas = OrganelliumGpuDfKernels.evalTreesMany(comps, bxs, bys, bzs,
                0, 0, 4, 0);
        assertTrue(salidas != null && salidas.size() == 6, "el batch de clima fallo");

        int[] qKernel = new int[n * 6];
        long[] flipsDim = new long[6];
        for (int d = 0; d < 6; d++) {
            double[] v = salidas.get(d);
            for (int i = 0; i < n; i++) {
                float f = (float) v[i];
                long q = Climate.quantizeCoord(f);
                qKernel[i * 6 + d] = (int) q;
                if (q != qVanilla[i * 6 + d]) {
                    flipsDim[d]++;
                }
            }
        }

        // --- y la hoja ELEGIDA: vanilla-q vs kernel-q, ambos por la replica exacta (M1) ---
        var tabla = OrganelliumRejillaClima.desde(overworldPl());
        int flipsHoja = 0;
        for (int i = 0; i < n; i++) {
            int hVanilla = tabla.mejorIndice(qVanilla[i * 6], qVanilla[i * 6 + 1],
                    qVanilla[i * 6 + 2], qVanilla[i * 6 + 3], qVanilla[i * 6 + 4],
                    qVanilla[i * 6 + 5]);
            int hKernel = tabla.mejorIndice(qKernel[i * 6], qKernel[i * 6 + 1], qKernel[i * 6 + 2],
                    qKernel[i * 6 + 3], qKernel[i * 6 + 4], qKernel[i * 6 + 5]);
            if (hVanilla != hKernel) {
                flipsHoja++;
            }
        }

        System.out.printf("=== BiomasClimaFidelidad | n=%d | flips por dim: %d/%d/%d/%d/%d/%d"
                        + " | hojas cambiadas=%d (%.3f %%)%n",
                n, flipsDim[0], flipsDim[1], flipsDim[2], flipsDim[3], flipsDim[4], flipsDim[5],
                flipsHoja, 100.0 * flipsHoja / n);

        // Umbral APRETADO a lo medido (26-10 noche): 0/4096 hojas cambiadas pese a 109-280
        // flips por dimension (deriva fp32 ~1e-7 tocando bordes de cuantizacion, inofensiva:
        // las cajas de las hojas se solapan con margen y el vecino gana solo si CAMBIA la
        // distancia minima, no el entero). 0,1 % = 4 puntos de margen sobre el cero medido:
        // un salto real de emision lo pilla, el ruido no lo dispara. (mu_mu)
        assertTrue(flipsHoja * 100.0 / n <= 0.1,
                "dfcl fp32 esta moviendo la seleccion de bioma (" + flipsHoja + "/" + n
                        + "); revisar emision, no el umbral");
    }
}
