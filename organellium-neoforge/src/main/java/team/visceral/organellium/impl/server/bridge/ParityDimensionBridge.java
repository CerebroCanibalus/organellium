package team.visceral.organellium.impl.server.bridge;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.aquifer.FluidKind;
import team.visceral.organellium.engine.aquifer.FluidPicker;
import team.visceral.organellium.engine.noise.NoiseSettings;
import team.visceral.organellium.engine.parity.ParityProfile;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;

import java.util.Optional;

/**
 * F8.3b — NeoForge bridge that resolves a {@link ParityProfile} (pure engine
 * data) to real worldgen settings and runs the parity comparison against
 * vanilla, dimension-agnostic.
 *
 * <p>Supported dimensions are those whose chunk generator is a
 * {@link NoiseBasedChunkGenerator} (vanilla overworld/nether/end AND modded
 * dimensions that use the noise pipeline). Flat or debug dimensions are
 * unsupported and skipped — the bridge never fabricates settings for them.</p>
 *
 * <p>Modded dimension support is config-driven (no code changes in the mod):
 * {@code -Dorganellium.engine.parity.dimensions=+modid:dim,-modid:dim2}.
 * The {@code +} form registers a default profile (auto-detectable from the
 * level stem), the {@code -} form excludes a dimension.</p>
 */
// [DELTA] — F8.3b: puente de paridad multi-dimensión (engine ↔ vanilla).
public final class ParityDimensionBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("ParityDimensionBridge");

    private ParityDimensionBridge() {
    }

    /** True if the dimension has resolvable noise settings: either its
     *  {@code LevelStem} uses a {@code NoiseBasedChunkGenerator}, or the
     *  dimension key matches a registered {@code NOISE_SETTINGS} entry (the
     *  test world is superflat, so the overworld's LevelStem is Flat even
     *  though the real dimension is noise). */
    public static boolean isSupported(ServerLevel level, String dimensionKey) {
        return resolveSettings(level, dimensionKey).isPresent();
    }

    /** Resolves the dimension's noise settings, or empty if unsupported.
     *  Resolution order: (1) the dimension's {@code LevelStem} generator if it
     *  is a {@code NoiseBasedChunkGenerator}; (2) the {@code NOISE_SETTINGS}
     *  registry keyed by the dimension key (covers vanilla overworld/nether/end
     *  even when the test world's stems are Flat). */
    public static Optional<NoiseGeneratorSettings> resolveSettings(ServerLevel level, String dimensionKey) {
        Optional<LevelStem> stem = findLevelStem(level, dimensionKey);
        if (stem.isPresent() && stem.get().generator() instanceof NoiseBasedChunkGenerator noise) {
            return Optional.of(noise.generatorSettings().value());
        }
        // Fallback: the dimension key may still map to a NOISE_SETTINGS entry
        // (e.g. minecraft:overworld in a superflat test world).
        ResourceLocation location = ResourceLocation.tryParse(dimensionKey);
        if (location == null) {
            return Optional.empty();
        }
        ResourceKey<NoiseGeneratorSettings> settingsKey =
            ResourceKey.create(Registries.NOISE_SETTINGS, location);
        return level.registryAccess()
            .lookupOrThrow(Registries.NOISE_SETTINGS)
            .get(settingsKey)
            .map(Holder.Reference::value);
    }

    /**
     * Runs the parity comparison for one profile: samples a vertical column
     * through both the vanilla aquifer (via {@code NoiseChunk.forChunk}) and
     * the engine aquifer (pure), comparing the resulting fluid/solid kind at
     * every {@code stepY} block. Returns the mismatch count.
     */
    public static int runParity(ServerLevel level, ParityProfile profile) {
        Optional<NoiseGeneratorSettings> optionalSettings =
            resolveSettings(level, profile.dimensionKey());
        if (optionalSettings.isEmpty()) {
            LOGGER.warn("[Parity] dimensión no soportada: {} (sin LevelStem noise)", profile.dimensionKey());
            return Integer.MAX_VALUE;
        }
        NoiseGeneratorSettings settings = optionalSettings.get();

        RandomState randomState = RandomState.create(settings,
            level.registryAccess().lookupOrThrow(Registries.NOISE), profile.seed());
        net.minecraft.world.level.levelgen.NoiseRouter vanillaRouter = randomState.router();

        // Engine side: same router wrapped + pure aquifer. The engine picker
        // must mirror the dimension's default fluid (nether = LAVA, end = AIR).
        team.visceral.organellium.engine.router.NoiseRouter engineRouter =
            EngineRouterAdapter.fromVanilla(vanillaRouter);
        FluidPicker enginePicker = FluidPicker.vanilla(settings.seaLevel(),
            FluidKindMapper.fromBlockState(settings.defaultFluid()));
        team.visceral.organellium.engine.random.PositionalRandomFactory engineRandom =
            new XoroshiroRandomSource(profile.seed()).forkPositional();

        // Vanilla side: the real aquifer via NoiseChunk.forChunk.
        StructureManager structureManager = level.structureManager();
        ChunkPos chunkPos = new ChunkPos(profile.chunkX(), profile.chunkZ());
        ChunkAccess chunk = level.getChunk(chunkPos.x, chunkPos.z);
        Aquifer.FluidPicker vanillaPicker = createVanillaPicker(settings);
        NoiseChunk vanillaNoiseChunk = NoiseChunk.forChunk(chunk, randomState,
            Beardifier.forStructuresInChunk(structureManager, chunkPos),
            settings, vanillaPicker, Blender.empty());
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

        // Sample the column at the chunk's center block (x,z local 8).
        int x = chunkPos.getMinBlockX() + 8;
        int z = chunkPos.getMinBlockZ() + 8;
        int minY = settings.noiseSettings().minY();
        int height = settings.noiseSettings().height();
        int checked = 0;
        int mismatches = 0;
        StringBuilder report = new StringBuilder();

        for (int y = minY; y < minY + height; y += profile.stepY()) {
            double density = vanillaRouter.finalDensity().compute(new DensityFunctionSinglePoint(x, y, z));

            net.minecraft.world.level.block.state.BlockState vanillaState =
                vanillaAquifer.computeSubstance(new DensityFunctionSinglePoint(x, y, z), density);
            FluidKind vanillaKind = FluidKindMapper.fromBlockState(vanillaState);
            FluidKind engineKind = engineAquifer.computeSubstance(
                new team.visceral.organellium.engine.func.DensityFunction.SinglePointContext(x, y, z), density);

            checked++;
            if (vanillaKind != engineKind) {
                mismatches++;
                if (report.length() < 500) {
                    report.append("y=").append(y)
                        .append(" vanilla=").append(vanillaKind)
                        .append(" engine=").append(engineKind)
                        .append("; ");
                }
            }
        }

        LOGGER.info("[Parity] dim={} seed={} chunk={},{} checked={} mismatches={} {}",
            profile.dimensionKey(), profile.seed(), profile.chunkX(), profile.chunkZ(),
            checked, mismatches, report);
        return mismatches;
    }

    /** Replicates {@code NoiseBasedChunkGenerator.createFluidPicker}. */
    private static Aquifer.FluidPicker createVanillaPicker(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        int seaLevel = settings.seaLevel();
        Aquifer.FluidStatus water = new Aquifer.FluidStatus(seaLevel, settings.defaultFluid());
        return (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : water;
    }

    private static Optional<LevelStem> findLevelStem(ServerLevel level, String dimensionKey) {
        ResourceLocation location = ResourceLocation.tryParse(dimensionKey);
        if (location == null) {
            return Optional.empty();
        }
        ResourceKey<LevelStem> stemKey = ResourceKey.create(Registries.LEVEL_STEM, location);
        return level.registryAccess()
            .lookupOrThrow(Registries.LEVEL_STEM)
            .get(stemKey)
            .map(Holder.Reference::value);
    }

    /** Minimal vanilla DensityFunction.FunctionContext implementation. */
    private record DensityFunctionSinglePoint(int x, int y, int z)
            implements net.minecraft.world.level.levelgen.DensityFunction.FunctionContext {
        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return y;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }
}
