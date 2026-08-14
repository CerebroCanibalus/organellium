package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.aquifer.FluidKind;
import team.visceral.organellium.engine.aquifer.FluidPicker;
import team.visceral.organellium.engine.noise.NoiseSettings;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;
import team.visceral.organellium.impl.server.bridge.EngineRouterAdapter;
import team.visceral.organellium.impl.server.bridge.FluidKindMapper;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * F8.3a — parity gametest: the engine's pure aquifer vs the REAL vanilla
 * aquifer on the same seed, block by block.
 *
 * <p>Independent of the test world (which is superflat): it builds
 * {@code NoiseGeneratorSettings.OVERWORLD} from the registry and a fixed seed,
 * so both sides sample the SAME {@code RandomState} and the SAME
 * {@code NoiseRouter} (vanilla wrapped by the bridge). The vanilla side is the
 * actual {@code NoiseChunk.aquifer()} built by {@link NoiseChunk#forChunk};
 * the engine side is {@link team.visceral.organellium.engine.aquifer.Aquifer#create}
 * fed by {@link EngineRouterAdapter}. If they agree on every sampled block,
 * parity holds; any divergence is reported with data.</p>
 */
// [DELTA] — F8.3a: gametest de paridad engine ↔ vanilla (mundo superflat-safe).
public class EngineParityGameTest {

    private static final Logger LOGGER = LoggerFactory.getLogger("EngineParityGameTest");

    @GameTest
    public static void testAquiferParity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        long seed = 1024L;

        // Overworld settings from the registry (the test world is superflat —
        // the parity check must not depend on the generator type).
        Holder<NoiseGeneratorSettings> settingsHolder =
            level.registryAccess().lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        NoiseGeneratorSettings settings = settingsHolder.value();

        RandomState randomState = RandomState.create(settings,
            level.registryAccess().lookupOrThrow(Registries.NOISE), seed);
        NoiseRouter vanillaRouter = randomState.router();

        // Engine side: same router wrapped.
        team.visceral.organellium.engine.router.NoiseRouter engineRouter = EngineRouterAdapter.fromVanilla(vanillaRouter);
        FluidPicker enginePicker = FluidPicker.vanilla(settings.seaLevel(), FluidKind.WATER);
        team.visceral.organellium.engine.random.PositionalRandomFactory engineRandom =
            new XoroshiroRandomSource(seed).forkPositional();

        // Vanilla side: the real aquifer via NoiseChunk.forChunk.
        StructureManager structureManager = level.structureManager();
        Blender blender = Blender.empty();
        ChunkPos chunkPos = new ChunkPos(0, 0);
        ChunkAccess chunk = level.getChunk(chunkPos.x, chunkPos.z);
        Aquifer.FluidPicker vanillaPicker = createVanillaPicker(settings);
        NoiseChunk vanillaNoiseChunk = NoiseChunk.forChunk(chunk, randomState,
            Beardifier.forStructuresInChunk(structureManager, chunkPos),
            settings, vanillaPicker, blender);
        Aquifer vanillaAquifer = vanillaNoiseChunk.aquifer();

        // Engine chunk at the same position.
        NoiseSettings engineSettings = NoiseSettings.create(
            settings.noiseSettings().minY(), settings.noiseSettings().height(), 1, 2);
        team.visceral.organellium.engine.noise.NoiseChunk engineChunk =
            team.visceral.organellium.engine.noise.NoiseChunk.forChunk(
                engineSettings, chunkPos.getMinBlockX(), chunkPos.getMinBlockZ(),
                team.visceral.organellium.engine.func.DensityFunctions.BeardifierMarker.INSTANCE);
        engineChunk.setInitialDensityNoJaggedness(engineRouter.initialDensityWithoutJaggedness());
        team.visceral.organellium.engine.aquifer.Aquifer engineAquifer =
            team.visceral.organellium.engine.aquifer.Aquifer.create(
                engineChunk, chunkPos.getMinBlockX(), chunkPos.getMinBlockZ(),
                engineRouter, engineRandom,
                engineSettings.minY(), engineSettings.height(), enginePicker);

        // Sample a column at (x=8, z=8) — a central, representative block.
        int x = chunkPos.getMinBlockX() + 8;
        int z = chunkPos.getMinBlockZ() + 8;
        AtomicInteger checked = new AtomicInteger();
        AtomicInteger mismatches = new AtomicInteger();
        StringBuilder report = new StringBuilder();

        for (int y = settings.noiseSettings().minY();
             y < settings.noiseSettings().minY() + settings.noiseSettings().height();
             y += 4) {
            DensityFunction.FunctionContext ctx = new DensityFunction.SinglePointContext(x, y, z);
            double density = vanillaRouter.finalDensity().compute(ctx);

            net.minecraft.world.level.block.state.BlockState vanillaState = vanillaAquifer.computeSubstance(ctx, density);
            FluidKind vanillaKind = FluidKindMapper.fromBlockState(vanillaState);
            FluidKind engineKind = engineAquifer.computeSubstance(
                new team.visceral.organellium.engine.func.DensityFunction.SinglePointContext(x, y, z), density);

            checked.incrementAndGet();
            if (vanillaKind != engineKind) {
                mismatches.incrementAndGet();
                if (report.length() < 500) {
                    report.append("y=").append(y)
                        .append(" vanilla=").append(vanillaKind)
                        .append(" engine=").append(engineKind)
                        .append("; ");
                }
            }
        }

        LOGGER.info("[Parity] checked={} mismatches={} {}", checked.get(), mismatches.get(), report);
        helper.assertTrue(mismatches.get() == 0,
            "Aquifer parity broken: " + mismatches.get() + "/" + checked.get()
                + " mismatches at " + report);
        helper.succeed();
    }

    /** Replicates {@code NoiseBasedChunkGenerator.createFluidPicker}: lava
     *  under min(-54, seaLevel), default fluid under sea level. */
    private static Aquifer.FluidPicker createVanillaPicker(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        int seaLevel = settings.seaLevel();
        Aquifer.FluidStatus water = new Aquifer.FluidStatus(seaLevel, settings.defaultFluid());
        return (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : water;
    }
}
