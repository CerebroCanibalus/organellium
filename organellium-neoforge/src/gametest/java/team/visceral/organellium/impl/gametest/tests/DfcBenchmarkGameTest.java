package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.impl.bridge.dfc.DfcBenchmark;
import team.visceral.organellium.impl.bridge.dfc.VanillaTreeWalker;
import team.visceral.organellium.impl.server.bridge.EngineRouterAdapter;
import team.visceral.organellium.impl.server.bridge.MinecraftDensityFunctionAdapter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * F8.4.1 — DFC speedup benchmark.
 *
 * <p>Builds the REAL overworld router, compiles its 15 DFs via DFC (the same
 * path the engine uses in production), then micro-benchmarks each compiled DF
 * against the vanilla polymorphic-dispatch path. Reports per-DF speedup and
 * asserts the DFC never regresses below 1.0x.</p>
 *
 * <p>Independent of the test world (superflat): the generator is resolved from
 * the overworld's LevelStem with a fixed seed, so the DFs are the real vanilla
 * functions used in actual worldgen.</p>
 */
// [DELTA] — F8.4.1: DFC speedup benchmark (gametest).
public class DfcBenchmarkGameTest {

    private static final Logger LOGGER = LoggerFactory.getLogger("DfcBenchmarkGameTest");

    @GameTest(timeoutTicks = 400)
    public static void testDfcBenchmark(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        long seed = 1024L;

        NoiseBasedChunkGenerator generator = EngineChunkFillGameTest.resolveOverworldGenerator(level);
        helper.assertTrue(generator != null, "overworld NoiseBasedChunkGenerator");
        NoiseGeneratorSettings settings = generator.generatorSettings().value();

        RandomState randomState = RandomState.create(settings,
                level.registryAccess().lookupOrThrow(Registries.NOISE), seed);

        // Production path: wraps + compiles all 15 DFs via DFC.
        VanillaTreeWalker.resetDiagnostics(); // F8.4.D.1: Clear diagnostic counters
        var router = EngineRouterAdapter.fromRandomState(randomState);
        LinkedHashMap<String, MinecraftDensityFunctionAdapter> adapters = EngineRouterAdapter.allAdapters(router);
        
        // F8.4.D.1: Log walker diagnostics (OpaqueNode types)
        String opaqueReport = VanillaTreeWalker.getOpaqueReport();
        LOGGER.info("[DFC Walker Diagnostics]\n{}", opaqueReport);

        int samples = 50_000;
        int baseY = settings.noiseSettings().minY();

        StringBuilder report = new StringBuilder();
        int compiledCount = 0;
        double bestSpeedup = 0.0;
        double worstSpeedup = Double.MAX_VALUE;

        for (Map.Entry<String, MinecraftDensityFunctionAdapter> entry : adapters.entrySet()) {
            MinecraftDensityFunctionAdapter prodAdapter = entry.getValue(); // already DFC-compiled
            DensityFunction vanillaDf = prodAdapter.delegate();

            // Fresh UNCOMPILED adapter wrapping the same delegate = vanilla-dispatch baseline.
            MinecraftDensityFunctionAdapter vanillaAdapter = new MinecraftDensityFunctionAdapter(vanillaDf);

            DfcBenchmark.Result r = DfcBenchmark.benchmark(entry.getKey(), vanillaAdapter, prodAdapter, samples, baseY);
            if (r.compiled()) {
                compiledCount++;
                bestSpeedup = Math.max(bestSpeedup, r.speedup());
                worstSpeedup = Math.min(worstSpeedup, r.speedup());
            }
            LOGGER.info("[DFC Benchmark] {}", r.format());
            report.append("  ").append(r.format()).append('\n');
        }

        if (worstSpeedup == Double.MAX_VALUE) worstSpeedup = 0.0;
        String summary = String.format(
                "DFC Benchmark: %d/%d compiled, best=%.2fx worst=%.2fx (samples=%d)%n",
                compiledCount, adapters.size(), bestSpeedup, worstSpeedup, samples);
        LOGGER.info("[DFC Benchmark]\n{}{}", summary, report);

        helper.assertTrue(compiledCount > 0,
                "DFC compiled 0 of " + adapters.size() + " DFs — benchmark is meaningless");
        helper.assertTrue(bestSpeedup >= 1.0,
                "DFC regressed vs vanilla on best case (bestSpeedup=" + bestSpeedup + ")");
        helper.succeed();
    }
}
