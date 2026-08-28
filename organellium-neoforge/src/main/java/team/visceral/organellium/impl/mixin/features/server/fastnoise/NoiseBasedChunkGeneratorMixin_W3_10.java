// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.server.fastnoise;

import net.minecraft.core.Holder;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.lang.reflect.Method;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumFastBiomeGen;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumFastChunkSection;
import team.visceral.organellium.impl.server.fastnoise.OrganelliumNoiseFillDispatcher;

/**
 * W3.10: Mixin FastNoise-style adapted to Mojang 1.21.1.
 *
 * <p>Implementa DOS optimizaciones de FastNoise en una sola clase:
 *
 * <p><b>1. doFill (populateNoise phase)</b> via {@code @Inject} HEAD+cancellable:
 * Reescribe el ciclo triple-nested de
 * {@code NoiseBasedChunkGenerator.doFill}, escribiendo DIRECTO al {@code long[]}
 * storage del PalettedContainer.Data via {@link OrganelliumFastChunkSection}.
 *
 * <p><b>2. fillBiomesFromNoise (createBiomes phase)</b> via {@code @Inject} HEAD+cancellable:
 * Delega a {@link OrganelliumFastBiomeGen#tryPopulateBiomes} que crea el container
 * directamente con SingleValuePalette (caso single-biome) o cae a vanilla.
 *
 * <p><b>Lección módulo system (regla 14, quinta iteración)</b>: {@code @WrapMethod}
 * sobre método {@code private} NO se invoca (MixExtras 0.4.1 no intercepta
 * INVOKESPECIAL). {@code @Inject} HEAD + {@code cancellable=true} SÍ funciona
 * y es la solución correcta para métodos private.
 *
 * <p><b>Lección adapt Yarn→Mojang (regla 14, sexta iteración)</b>:
 * <ul>
 *   <li>Yarn {@code NoiseChunkGenerator.populateNoise (method_38332)} = Mojang {@code NoiseBasedChunkGenerator.doFill (private)}.</li>
 *   <li>Yarn {@code Chunk.populateBiomes} = Mojang {@code ChunkAccess.fillBiomesFromNoise} (llamada desde doCreateBiomes).</li>
 * </ul>
 *
 * <p><b>Default ON</b>: kill switch via {@code -Dorganellium.fastnoise=false} en gradle.properties.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin_W3_10 {

    @Shadow
    private Holder<NoiseGeneratorSettings> settings;

    /**
     * Fast path para {@code doFill} (populateNoise phase).
     *
     * <p>Substituímos el {@code @WrapMethod} original (que NO aplicaba por ser
     * un método private) por {@code @Inject} HEAD + {@code cancellable=true}.
     * Este es el patrón estándar de Mixin para "interceptar y opcionalmente cancelar"
     * un método, incluyendo los privados.
     *
     * <p>Si queremos aplicar el bypass, ejecutamos nuestra implementación y
     * cancelamos el método original (ci.setReturnValue(chunk)).
     */
    @Inject(
            method = "doFill(Lnet/minecraft/world/level/levelgen/blending/Blender;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/chunk/ChunkAccess;II)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"),
            cancellable = true)
    private void organellium$populateNoise_W3_10(
            Blender blender,
            StructureManager structureAccessor,
            RandomState noiseConfig_randomState,
            ChunkAccess chunk,
            int minimumCellY,
            int cellHeight,
            CallbackInfoReturnable<ChunkAccess> cir) {

        // Si NO somos el chunk generator activo (e.g., otro mod inyectó distinto).
        if (((Object) this.getClass()) != NoiseBasedChunkGenerator.class) {
            return; // No cancelamos — ejecuta vanilla.
        }

        // Kill switch (-Dorganellium.fastnoise=false via gradle.properties systemProp).
        if (!OrganelliumNoiseFillDispatcher.ENABLED) {
            OrganelliumNoiseFillDispatcher.recordFallbackKill();
            return; // No cancelamos — ejecuta vanilla.
        }

        // Vanilla hace acquire() en sections antes del doFill, también lo reproducimos.
        // Pero como vamos a escribir directamente via OrganelliumFastChunkSection,
        // el acquire no es estrictamente necesario (vanilla lo hace solo para
        // asegurar exclusividad con read de chunks). Lo dejamos a vanilla.

        // Si el chunk ya tiene contenido previo, caemos a vanilla para no destruirlo.
        if (!OrganelliumNoiseFillDispatcher.isEmpty(chunk)) {
            OrganelliumNoiseFillDispatcher.recordFallbackNonEmpty();
            return; // No cancelamos — ejecuta vanilla.
        }

        // === FAST PATH: nuestro pipeline optimizado ===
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

        // Cancelamos el método original de vanilla.
        cir.setReturnValue(chunk);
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
     * <p>Usa {@code @Inject} HEAD+cancellable. Si el fast path aplica, cancelamos
     * la llamada original; si no, dejamos que vanilla corra.
     */
    @Inject(
            method = "doCreateBiomes",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;fillBiomesFromNoise(Lnet/minecraft/world/level/biome/BiomeResolver;Lnet/minecraft/world/level/biome/Climate$Sampler;)V"),
            cancellable = true)
    private void organellium$redirect_fillBiomesFromNoise(
            Blender blender,
            RandomState randomState,
            net.minecraft.world.level.StructureManager structureManager,
            ChunkAccess chunk,
            CallbackInfo ci) {

        // Kill switch.
        if (!OrganelliumNoiseFillDispatcher.ENABLED) {
            return;
        }

        // Fast path para biomas: iterar secciones manualmente.
        // biomeSource es campo protected en ChunkGenerator (superclase); @Shadow no funciona
        // cross-class loading, usamos reflection.
        net.minecraft.world.level.biome.BiomeSource biomeSource = getBiomeSourceViaReflection();
        BiomeResolver biomeResolver = blender.getBiomeResolver(biomeSource);
        LevelChunkSection[] sections = chunk.getSections();
        int chunkX = chunk.getPos().x * 4;
        int chunkZ = chunk.getPos().z * 4;
        int sectionMinY = chunk.getHeightAccessorForGeneration().getMinSection();
        int sectionMaxY = chunk.getHeightAccessorForGeneration().getMaxSection();

        // Obtenemos el NoiseChunk (ya cacheado) y su Climate.Sampler cached.
        // NoiseChunk.cachedClimateSampler es protected, NO usamos Accessor mixin (module barrier
        // en runtime). Reflection via cachedClimateSamplerMethod.
        NoiseChunk noisechunk = chunk.getOrCreateNoiseChunk(
                c -> this.createNoiseChunk(c, structureManager, blender, randomState));
        Climate.Sampler sampler;
        try {
            sampler = (Climate.Sampler) cachedClimateSamplerMethod.invoke(
                    noisechunk,
                    randomState.router(),
                    this.settings.value().spawnTarget());
        } catch (Throwable reflectEx) {
            // Si falla reflection (module barrier runtime, NoSuchMethod, etc),
            // caemos a vanilla fillBiomesFromNoise.
            org.slf4j.LoggerFactory.getLogger("W3.10").warn(
                    "[W3.10-Biomes] reflection failure: {}", reflectEx.toString());
            return; // No cancelamos — vanilla corre.
        }

        // ALL-OR-NOTHING (fix regresión de paridad W3.11): si CUALQUIER sección es
        // multi-bioma (tryPopulateBiomes=false), NO cancelamos — vanilla corre y
        // SOBREESCRIBE todas las secciones (fillBiomesFromNoise reemplaza el container
        // completo por sección), descartando de forma segura las que el fast path ya tocó.
        // El bug anterior usaba anyOptimized: cancelaba vanilla dejando secciones
        // multi-bioma SIN llenar -> surface rules con biomas incorrectos -> 81.7% mismatch.
        boolean allOptimized = true;
        for (int sectionY = sectionMinY; sectionY < sectionMaxY; sectionY++) {
            int idx = chunk.getSectionIndexFromSectionY(sectionY);
            LevelChunkSection section = sections[idx];
            if (section == null) continue;
            int quartY = net.minecraft.core.QuartPos.fromSection(sectionY);
            if (!OrganelliumFastBiomeGen.tryPopulateBiomes(
                    section, biomeResolver, sampler, chunkX, quartY, chunkZ)) {
                allOptimized = false;
                break; // Vanilla sobreescribirá todo — no importa el estado parcial.
            }
        }

        if (!allOptimized) {
            return; // No cancelamos — vanilla corre y normaliza todo.
        }

        // Cancelamos la llamada original de vanilla fillBiomesFromNoise.
        ci.cancel();
    }

    /**
     * Reflection helpers: biomeSource es campo {@code protected final} en ChunkGenerator
     * (clase padre de NoiseBasedChunkGenerator). {@code @Shadow} falla en clases
     * heredadas via Mixin, así que usamos reflection.
     *
     * <p>NoiseChunk.cachedClimateSampler es PROTECTED (NO accesible via AT), así que
     * también reflection. Estos dos usos son las trampas del module barrier Java 9+.
     */
    @Unique
    private static final java.lang.reflect.Field BIOME_SOURCE_FIELD;
    @Unique
    private static final java.lang.reflect.Method cachedClimateSamplerMethod;

    static {
        java.lang.reflect.Field f;
        java.lang.reflect.Method m;
        try {
            f = net.minecraft.world.level.chunk.ChunkGenerator.class.getDeclaredField("biomeSource");
            f.setAccessible(true);
            m = net.minecraft.world.level.levelgen.NoiseChunk.class.getDeclaredMethod(
                    "cachedClimateSampler",
                    net.minecraft.world.level.levelgen.NoiseRouter.class,
                    java.util.List.class);
            m.setAccessible(true);
        } catch (NoSuchFieldException | NoSuchMethodException e) {
            f = null;
            m = null;
        }
        BIOME_SOURCE_FIELD = f;
        cachedClimateSamplerMethod = m;
    }

    @Unique
    private net.minecraft.world.level.biome.BiomeSource getBiomeSourceViaReflection() {
        try {
            if (BIOME_SOURCE_FIELD == null) return null;
            return (net.minecraft.world.level.biome.BiomeSource) BIOME_SOURCE_FIELD.get(this);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read ChunkGenerator.biomeSource", e);
        }
    }
}
