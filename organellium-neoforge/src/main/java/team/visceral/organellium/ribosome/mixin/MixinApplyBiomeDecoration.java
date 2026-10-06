// [DELTA]
package team.visceral.organellium.ribosome.mixin;

import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.slf4j.Logger;
import com.mojang.logging.LogUtils;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.ribosome.DecorationPlanCache;
import team.visceral.organellium.ribosome.RibosomeEngine;
import team.visceral.organellium.ribosome.RibosomeStats;

/**
 * H1 de Ribosoma (ADR 0010): reemplazo del cuerpo de
 * {@code ChunkGenerator.applyBiomeDecoration} con memo de iteracion.
 *
 * <p>Que cambia (y SOLO eso):
 * <ul>
 *   <li>structure-step map: computada UNA vez por Registry (vanilla: un
 *       {@code Collectors.groupingBy} por chunk).</li>
 *   <li>int[] de features por step: memo en {@link DecorationPlanCache} con
 *       clave (step, set de biomas) (vanilla: IntArraySet + sort por chunk).</li>
 * </ul>
 *
 * <p>Que NO cambia: orden de ejecucion (step asc, feature index asc), todos los
 * {@code setFeatureSeed}/{@code setDecorationSeed}, la pasada de estructuras,
 * los CrashReport, y las llamadas a {@code placeWithBiomeCheck} (mods intactos).
 *
 * <p>Seguridad: flag {@code organellium.ribosome.planner} default OFF; sin
 * cancel vanilla corre; cualquier throw cae al catch y deja pasar vanilla.
 */
@Mixin(ChunkGenerator.class)
public abstract class MixinApplyBiomeDecoration {

    @Unique private static final Logger RIBOSOME_LOGGER = LogUtils.getLogger();
    /** Log una sola vez: senal positiva de que el planner esta activo en el run. */
    @Unique private static final java.util.concurrent.atomic.AtomicBoolean RIBOSOME_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** Cache global del structure-step map (Registry es inmutable post-freeze). */
    @Unique private static final Map<Registry<Structure>, Map<Integer, List<Structure>>>
            RIBOSOME_STRUCT_MAPS = new ConcurrentHashMap<>();

    // Fields final de vanilla: @Accessor en vez de @Shadow (javac exige
    // inicializador en finals y @Accessor evita mismatch de modificadores).
    @Accessor("biomeSource")
    protected abstract BiomeSource ribosome$biomeSource();

    @Accessor("featuresPerStep")
    abstract Supplier<List<FeatureSorter.StepFeatureData>> ribosome$featuresPerStep();

    @Accessor("generationSettingsGetter")
    abstract Function<Holder<Biome>, BiomeGenerationSettings> ribosome$generationSettingsGetter();

    @Shadow
    private static BoundingBox getWritableArea(ChunkAccess chunk) {
        throw new AssertionError();
    }

    @Inject(method = "applyBiomeDecoration", at = @At("HEAD"), cancellable = true)
    @SuppressWarnings("unchecked")
    private void ribosome$decorationPlan(WorldGenLevel level, ChunkAccess chunk,
            StructureManager structureManager, CallbackInfo ci) {
        if (!RibosomeEngine.plannerEnabled()) {
            return;
        }
        if (RIBOSOME_LOGGED.compareAndSet(false, true)) {
            RIBOSOME_LOGGER.info("[Ribosoma] planner ACTIVO (applyBiomeDecoration reemplazado, "
                    + "memo de plans por bioma-set+step, structure-map por registro)");
        }
        try {
            if (ribosome$run(level, chunk, structureManager)) {
                ci.cancel();
            }
        } catch (Throwable t) {
            // Fallback patron Ferrumius: sin cancel vanilla re-corre el camino
            // completo (determinista por seed -> mismas escrituras).
            RIBOSOME_LOGGER.error("[Ribosoma] planner fallo, deja vanilla correr: ", t);
        }
    }

    /**
     * @return true si el cuerpo completo corrio (cancel seguro)
     */
    @Unique
    private boolean ribosome$run(WorldGenLevel level, ChunkAccess chunk,
            StructureManager structureManager) {
        ChunkPos chunkpos = chunk.getPos();
        if (SharedConstants.debugVoidTerrain(chunkpos)) {
            // Vanilla tambien no hace nada aca: no hay nada que reemplazar.
            return true;
        }
        SectionPos sectionpos = SectionPos.of(chunkpos, level.getMinSection());
        BlockPos blockpos = sectionpos.origin();
        Registry<Structure> registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        Map<Integer, List<Structure>> map = RIBOSOME_STRUCT_MAPS.computeIfAbsent(registry,
                r -> r.stream().collect(Collectors.groupingBy(s -> s.step().ordinal())));
        List<FeatureSorter.StepFeatureData> list = this.ribosome$featuresPerStep().get();
        WorldgenRandom worldgenrandom =
                new WorldgenRandom(new XoroshiroRandomSource(RandomSupport.generateUniqueSeed()));
        long seed = worldgenrandom.setDecorationSeed(level.getSeed(), blockpos.getX(), blockpos.getZ());
        ObjectArraySet<Holder<Biome>> set = new ObjectArraySet<>();
        ChunkPos.rangeClosed(sectionpos.chunk(), 1).forEach(cpos -> {
            ChunkAccess ca = level.getChunk(cpos.x, cpos.z);
            for (LevelChunkSection section : ca.getSections()) {
                section.getBiomes().getAll(set::add);
            }
        });
        set.retainAll(this.ribosome$biomeSource().possibleBiomes());
        int stepCount = list.size();

        try {
            Registry<PlacedFeature> placedRegistry =
                    level.registryAccess().registryOrThrow(Registries.PLACED_FEATURE);
            int totalSteps = Math.max(GenerationStep.Decoration.values().length, stepCount);

            for (int k = 0; k < totalSteps; k++) {
                int structIdx = 0;
                if (structureManager.shouldGenerateStructures()) {
                    if (RibosomeStats.ENABLED) {
                        RibosomeStats.begin(RibosomeStats.ZONE_STRUCT);
                    }
                    for (Structure structure : map.getOrDefault(k, Collections.emptyList())) {
                        worldgenrandom.setFeatureSeed(seed, structIdx, k);
                        Supplier<String> supplier = () -> registry.getResourceKey(structure)
                                .map(Object::toString).orElseGet(structure::toString);
                        try {
                            level.setCurrentlyGenerating(supplier);
                            structureManager.startsForStructure(sectionpos, structure)
                                    .forEach(start -> start.placeInChunk(level, structureManager,
                                            (ChunkGenerator) (Object) this, worldgenrandom,
                                            getWritableArea(chunk), chunkpos));
                        } catch (Exception e) {
                            CrashReport report = CrashReport.forThrowable(e, "Feature placement");
                            report.addCategory("Feature").setDetail("Description", supplier::get);
                            throw new ReportedException(report);
                        }
                        structIdx++;
                    }
                    if (RibosomeStats.ENABLED) {
                        RibosomeStats.STRUCT_STEPS.increment();
                        RibosomeStats.STRUCT_NS.add(RibosomeStats.end(RibosomeStats.ZONE_STRUCT));
                    }
                }

                if (k < stepCount) {
                    int[] aint = DecorationPlanCache.INSTANCE.featuresFor(k, set,
                            (step, biomeSet) -> {
                                IntSet intset = new IntArraySet();
                                FeatureSorter.StepFeatureData sfd = list.get(step);
                                for (Object o : biomeSet) {
                                    Holder<Biome> holder = (Holder<Biome>) o;
                                    List<HolderSet<PlacedFeature>> perBiome =
                                            ribosome$generationSettingsGetter().apply(holder).features();
                                    if (step < perBiome.size()) {
                                        HolderSet<PlacedFeature> forStep = perBiome.get(step);
                                        forStep.stream().map(Holder::value).forEach(pf ->
                                                intset.add(sfd.indexMapping().applyAsInt(pf)));
                                    }
                                }
                                int[] sorted = intset.toIntArray();
                                Arrays.sort(sorted);
                                return sorted;
                            });

                    if (RibosomeStats.ENABLED) {
                        RibosomeStats.begin(RibosomeStats.ZONE_FEATURE);
                    }
                    for (int k1 = 0; k1 < aint.length; k1++) {
                        int featureIdx = aint[k1];
                        FeatureSorter.StepFeatureData sfd = list.get(k);
                        PlacedFeature placedfeature = sfd.features().get(featureIdx);
                        Supplier<String> supplier1 = () -> placedRegistry.getResourceKey(placedfeature)
                                .map(Object::toString).orElseGet(placedfeature::toString);
                        worldgenrandom.setFeatureSeed(seed, featureIdx, k);
                        try {
                            level.setCurrentlyGenerating(supplier1);
                            placedfeature.placeWithBiomeCheck(level,
                                    (ChunkGenerator) (Object) this, worldgenrandom, blockpos);
                            if (RibosomeStats.ENABLED) {
                                RibosomeStats.FEATURE_CALLS.increment();
                            }
                        } catch (Exception e) {
                            CrashReport report = CrashReport.forThrowable(e, "Feature placement");
                            report.addCategory("Feature").setDetail("Description", supplier1::get);
                            throw new ReportedException(report);
                        }
                    }
                    if (RibosomeStats.ENABLED) {
                        RibosomeStats.FEATURE_NS.add(RibosomeStats.end(RibosomeStats.ZONE_FEATURE));
                    }
                }
            }

            level.setCurrentlyGenerating(null);
            return true;
        } catch (Exception e) {
            CrashReport report = CrashReport.forThrowable(e, "Biome decoration");
            report.addCategory("Generation")
                    .setDetail("CenterX", chunkpos.x)
                    .setDetail("CenterZ", chunkpos.z)
                    .setDetail("Decoration Seed", seed);
            throw new ReportedException(report);
        }
    }
}
