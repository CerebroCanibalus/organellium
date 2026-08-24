package team.visceral.organellium.impl.mixin.features.server.fastnoise;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.Holder;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import team.visceral.organellium.impl.server.fastnoise.NoiseChunkAccessor;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumFastBiomeGen;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumFastChunkSection;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumNoiseFillDispatcher;

/**
 * W3.10: Mixin FastNoise-style adapted to Mojang 1.21.1.
 *
 * <p>Reemplaza dos métodos críticos del ciclo worldgen de vanilla con versiones
 * optimizadas que escriben DIRECTO al {@code long[]} storage del
 * {@code PalettedContainer.Data}:
 * <ul>
 *   <li>{@link #zenxarch$populateNoise_W3_10} (vía {@code @WrapMethod doFill}) —
 *       reemplaza el ciclo triple-nested que escribe bloques via
 *       {@code LevelChunkSection.setBlockState(...)}. Vanilla hace HashMap lookup
 *       + counts update per write; nosotros hacemos linear scan + write directo
 *       + counts diferidos.
 *   <li>{@link #zenxarch$redirect_fillBiomesFromNoise} (vía {@code @WrapOperation}) —
 *       reemplaza {@code ChunkAccess.fillBiomesFromNoise(...)} por
 *       {@link OrganelliumFastBiomeGen#populateBiomes}. Vanilla hace
 *       {@code recreate() + 64 getAndSetUnchecked}; nosotros hacemos
 *       {@code byte[64] + linear scan + create Data} con paleta mínima.
 * </ul>
 *
 * <p><b>Adaptación Mojang 1.21.1</b>:
 * <ul>
 *   <li>Yarn {@code NoiseChunkGenerator.populateNoise (method_38332)} = Mojang {@code NoiseBasedChunkGenerator.doFill (private)}.</li>
 *   <li>Yarn {@code Chunk.populateBiomes} = Mojang {@code ChunkAccess.fillBiomesFromNoise} (diferente signature, mismo package).</li>
 * </ul>
 *
 * <p><b>Por qué NO @Overwrite</b>: causa module conflict en Java 9+ cuando se hace
 * en el mismo package que la clase target ({@code net.minecraft.world.level.levelgen}).
 * {@code @WrapMethod} + {@code @Redirect} evitan generar métodos synthetic en el
 * mismo package, eliminando el error {@code ResolutionException}.
 *
 * <p><b>Default ON</b>: kill switch via {@code -Dorganellium.fastnoise=false} (no
 * implementado aún; por ahora el mixin aplica siempre).
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin_W3_10 {

    @Shadow
    private Holder<NoiseGeneratorSettings> settings;

    /**
     * Fast path para {@code NoiseBasedChunkGenerator.doFill}.
     *
     * <p>{@code @WrapMethod} intercepta el método entero. Si somos exactamente
     * {@code NoiseBasedChunkGenerator} (no subclase custom), ejecutamos el fast path.
     * En cualquier otro caso delegamos al original via {@code op.call(...)}.
     *
     * <p>CRÍTICO: el cast a {@code NoiseBasedChunkGenerator} es porque
     * {@code this} en un mixin es un Object del tipo target, no del mixin.
     */
    @WrapMethod(method = "doFill")
    private ChunkAccess zenxarch$populateNoise_W3_10(
            Blender blender,
            StructureManager structureAccessor,
            RandomState noiseConfig_randomState,
            ChunkAccess chunk,
            int minimumCellY,
            int cellHeight,
            Operation<ChunkAccess> original) {

        if (((Object) this.getClass()) != NoiseBasedChunkGenerator.class) {
            return original.call(blender, structureAccessor, noiseConfig_randomState, chunk, minimumCellY, cellHeight);
        }

        // Mismas validaciones que vanilla doFill.
        if (noiseConfig_randomState == null || chunk.getHighestGeneratedStatus().isBefore(net.minecraft.world.level.chunk.status.ChunkStatus.NOISE)) {
            return original.call(blender, structureAccessor, noiseConfig_randomState, chunk, minimumCellY, cellHeight);
        }

        // Si el chunk ya tiene contenido (regeneración), caemos a vanilla para no destruir datos.
        if (!OrganelliumNoiseFillDispatcher.isEmpty(chunk)) {
            return original.call(blender, structureAccessor, noiseConfig_randomState, chunk, minimumCellY, cellHeight);
        }

        // Fast path: extrae NoiseChunk (cached) y dispatcha.
        NoiseChunk noisechunk = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structureAccessor, blender, noiseConfig_randomState));

        OrganelliumFastChunkSection[] fastSections = new OrganelliumFastChunkSection[chunk.getSections().length];
        int minimumY = this.settings.value().noiseSettings().minY();

        OrganelliumNoiseFillDispatcher.populateNoise(
                noisechunk,
                this.settings.value().defaultBlock(),
                chunk,
                minimumCellY,
                cellHeight,
                fastSections,
                minimumY);

        return chunk;
    }

    /**
     * Crea un NoiseChunk para el chunk dado (replica vanilla).
     * Accedemos via shadow porque createNoiseChunk es private en vanilla.
     */
    @Shadow
    protected abstract NoiseChunk createNoiseChunk(
            ChunkAccess p_chunk,
            StructureManager p_world,
            Blender p_blender,
            RandomState p_noiseConfig);

    /**
     * Hook para la llamada {@code fillBiomesFromNoise(BiomeResolver, Climate.Sampler)}
     * dentro de {@code doCreateBiomes}.
     *
     * <p>{@code doCreateBiomes} llama directamente a
     * {@code ChunkAccess.fillBiomesFromNoise(...)} — usamos {@code @WrapOperation} para
     * interceptar esa llamada y aplicar fast path si el chunk generator es
     * {@code NoiseBasedChunkGenerator}.
     */
    @WrapOperation(
            method = "doCreateBiomes",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;fillBiomesFromNoise(Lnet/minecraft/world/level/biome/BiomeResolver;Lnet/minecraft/world/level/biome/Climate$Sampler;)V"))
    private void zenxarch$redirect_fillBiomesFromNoise(
            ChunkAccess chunk,
            BiomeResolver biomeResolver,
            Climate.Sampler climateSampler,
            Operation<Void> original) {

        // Si NO somos el chunk generator activo (e.g., otro mod inyectó distinto), usar vanilla.
        if (((Object) this.getClass()) != NoiseBasedChunkGenerator.class) {
            original.call(chunk, biomeResolver, climateSampler);
            return;
        }

        // Fast path para biomas: iterar secciones manualmente.
        LevelChunkSection[] sections = chunk.getSections();
        int chunkX = chunk.getPos().x * 4;
        int chunkZ = chunk.getPos().z * 4;
        int sectionMinY = chunk.getHeightAccessorForGeneration().getMinSection();
        int sectionMaxY = chunk.getHeightAccessorForGeneration().getMaxSection();

        boolean anyOptimized = false;
        for (int sectionY = sectionMinY; sectionY < sectionMaxY; sectionY++) {
            int idx = chunk.getSectionIndexFromSectionY(sectionY);
            LevelChunkSection section = sections[idx];
            if (section == null) continue;
            int quartY = net.minecraft.core.QuartPos.fromSection(sectionY);
            anyOptimized |= OrganelliumFastBiomeGen.tryPopulateBiomes(
                    section, biomeResolver, climateSampler, chunkX, quartY, chunkZ);
        }

        // Si no pudimos aplicar el fast path para NINGUNA sección, usamos vanilla entero.
        if (!anyOptimized) {
            original.call(chunk, biomeResolver, climateSampler);
        }
    }
}
