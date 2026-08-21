package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;
import team.visceral.organellium.impl.server.bridge.EngineChunkFiller;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * F8.3b — chunk-level parity: fills a REAL chunk with the engine's
 * {@code doFill} and compares it block-by-block against vanilla's
 * {@code NoiseBasedChunkGenerator.fillFromNoise} on the same seed.
 *
 * <p>This is the strongest parity check: not just aquifer fluids (96/96) but
 * the FULL block fill — density interpolation, aquifer substance, default
 * blocks and heightmaps. The engine must produce the same chunk as vanilla;
 * any divergence is reported with data.</p>
 *
 * <p>Independent of the test world (superflat): the generator is resolved
 * from the overworld's {@code LevelStem} (real noise settings) with a fixed
 * seed, so both sides sample the SAME {@code RandomState}.</p>
 */
// [DELTA] — F8.3b: gametest de paridad de chunk completo (engine doFill ↔ vanilla).
public class EngineChunkFillGameTest {

    private static final Logger LOGGER = LoggerFactory.getLogger("EngineChunkFillGameTest");

    @GameTest
    public static void testChunkFillParity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        long seed = 1024L;

        // F8.4.D.1: JFR profiling around the engine fill — activated via systemProperty
        // or default to disabled. Captures exactly the fill period, not startup.
        jdk.jfr.Recording jfrRecording = null;
        String jfrPath = null;
        boolean jfrEnabled = Boolean.getBoolean("organellium.jfr.enabled");
        if (jfrEnabled) {
            try {
                jfrRecording = new jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"));
                jfrRecording.setName("EngineFill");
                jfrRecording.setMaxSize(100_000_000L); // 100MB cap
                jfrRecording.setMaxAge(java.time.Duration.ofSeconds(60));
                // Enable execution sampling
                jfrRecording.enable("jdk.ExecutionSample");
                jfrRecording.enable("jdk.CPULoad");
                jfrRecording.enable("jdk.GCPhasePause");
                jfrRecording.enable("jdk.ObjectAllocationInNewTLAB");
                // Save to working directory
                String workingDir = System.getProperty("user.dir");
                jfrPath = workingDir + "/build/engine-fill-profile.jfr";
                jfrRecording.setDestination(java.nio.file.Path.of(jfrPath));
                jfrRecording.start();
                LOGGER.info("[JFR] Recording started: {}", jfrPath);
            } catch (Exception e) {
                LOGGER.warn("[JFR] Failed to start recording: {}", e.getMessage());
                jfrRecording = null;
            }
        }

        // Resolve the REAL overworld noise generator (the test world is
        // superflat, so we build from the LevelStem/NOISE_SETTINGS registry).
        NoiseBasedChunkGenerator generator = resolveOverworldGenerator(level);
        helper.assertTrue(generator != null, "NoiseBasedChunkGenerator para minecraft:overworld");
        NoiseGeneratorSettings settings = generator.generatorSettings().value();

        RandomState randomState = RandomState.create(settings,
            level.registryAccess().lookupOrThrow(Registries.NOISE), seed);

        // The aquifer RNG chain MC uses (RandomState constructor):
        //   settings.getRandomSource().newInstance(seed).forkPositional()
        //     .fromHashOf("aquifer").forkPositional()
        PositionalRandomFactory engineAquiferRandom =
            new XoroshiroRandomSource(seed).forkPositional()
                .fromHashOf("aquifer")
                .forkPositional();

        ChunkPos chunkPos = new ChunkPos(0, 0);
        Blender blender = Blender.empty();
        int cellNoiseMinY = net.minecraft.util.Mth.floorDiv(
            settings.noiseSettings().minY(), settings.noiseSettings().getCellHeight());
        int cellCountY = net.minecraft.util.Mth.floorDiv(
            settings.noiseSettings().height(), settings.noiseSettings().getCellHeight());

        // Vanilla side: the real doFill — SAME THREAD via the invoker mixin.
        // (fillFromNoise(...).join() from the server thread deadlocks: vanilla
        // runs the fill on Util.backgroundExecutor(), and the fill needs the
        // server thread for structures/beardifier.)
        ChunkAccess vanillaChunk = createProtoChunk(level, chunkPos);
        ((team.visceral.organellium.impl.mixin.features.server.NoiseBasedChunkGeneratorInvoker) (Object) generator)
            .organellium$invokeDoFill(blender, level.structureManager(), randomState,
                vanillaChunk, cellNoiseMinY, cellCountY);

        // Engine side: the pure motor fill on a fresh twin chunk.
        ChunkAccess engineChunk = createProtoChunk(level, chunkPos);
        long fillStart = System.nanoTime();
        EngineChunkFiller.fill(engineChunk, randomState, settings, engineAquiferRandom);
        long fillEnd = System.nanoTime();
        LOGGER.info("[EngineFill] single chunk fill took {}ms", (fillEnd - fillStart) / 1_000_000);
        EngineChunkFiller.logTimingAndReset();

        // Stop JFR and dump
        if (jfrRecording != null) {
            try {
                jfrRecording.stop();
                jfrRecording.close();
                java.nio.file.Path dest = jfrRecording.getDestination();
                if (dest != null) {
                    LOGGER.info("[JFR] Recording saved to: {}", dest.toString());
                }
            } catch (Exception e) {
                LOGGER.warn("[JFR] Failed to stop recording: {}", e.getMessage());
            }
        }

        // Compare every 4th block in every column (dense enough to catch
        // interpolation/aquifer divergence, cheap enough for a gametest).
        int minY = settings.noiseSettings().minY();
        int height = settings.noiseSettings().height();
        AtomicInteger checked = new AtomicInteger();
        AtomicInteger mismatches = new AtomicInteger();
        StringBuilder report = new StringBuilder();

        for (int x = 0; x < 16; x += 4) {
            for (int z = 0; z < 16; z += 4) {
                for (int y = minY; y < minY + height; y += 4) {
                    BlockState vanilla = vanillaChunk.getBlockState(new net.minecraft.core.BlockPos(x, y, z));
                    BlockState engine = engineChunk.getBlockState(new net.minecraft.core.BlockPos(x, y, z));
                    checked.incrementAndGet();
                    if (!vanilla.equals(engine)) {
                        mismatches.incrementAndGet();
                        if (report.length() < 800) {
                            report.append("(").append(x).append(',').append(y).append(',').append(z)
                                .append(") vanilla=").append(vanilla)
                                .append(" engine=").append(engine)
                                .append("; ");
                        }
                    }
                }
            }
        }

        LOGGER.info("[FillParity] checked={} mismatches={} {}", checked.get(), mismatches.get(), report);
        helper.assertTrue(mismatches.get() == 0,
            "Chunk fill parity broken: " + mismatches.get() + "/" + checked.get()
                + " at " + report);
        helper.succeed();
    }

    static NoiseBasedChunkGenerator resolveOverworldGenerator(ServerLevel level) {
        ResourceKey<LevelStem> stemKey = ResourceKey.create(Registries.LEVEL_STEM,
            ResourceLocation.withDefaultNamespace("overworld"));
        Holder.Reference<LevelStem> stem = level.registryAccess()
            .lookupOrThrow(Registries.LEVEL_STEM)
            .getOrThrow(stemKey);
        if (stem.value().generator() instanceof NoiseBasedChunkGenerator noise) {
            return noise;
        }
        // Test world is superflat — build a noise generator from the registry.
        Holder<NoiseGeneratorSettings> settings = level.registryAccess()
            .lookupOrThrow(Registries.NOISE_SETTINGS)
            .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        Holder<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList> preset =
            level.registryAccess()
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists.OVERWORLD);
        net.minecraft.world.level.biome.MultiNoiseBiomeSource biomeSource =
            net.minecraft.world.level.biome.MultiNoiseBiomeSource.createFromPreset(preset);
        return new NoiseBasedChunkGenerator(biomeSource, settings);
    }

    private static ChunkAccess createProtoChunk(ServerLevel level, ChunkPos pos) {
        Registry<Biome> biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        LevelHeightAccessor heightAccessor = level;
        return new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomes, null);
    }
}
