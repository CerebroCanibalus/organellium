package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.RulePruner;
import team.visceral.organellium.impl.server.SurfaceAnalysisMetrics;
import team.visceral.organellium.impl.server.SurfaceFastSetter;

import java.util.Set;

/**
 * P1 SUPERFICIE I4-a+b+c+d + #8 — activa el SurfaceFastSetter durante buildSurface.
 *
 * <p>El bypass del setBlockState SOLO es válido durante SURFACE (no CARVERS,
 * no FEATURES, no LIGHT). Activamos un ThreadLocal aquí; el mixin en
 * {@code ProtoChunk.setBlockState} lo consulta para enrutar a la escritura
 * directa a BitStorage. Al cerrar, I4d aplica los deltas de contadores
 * (en lugar de recalcBlockCounts O(N)).</p>
 *
 * <p>P1-#8: el set de BlockStates para primar la paleta viene del
 * {@link RulePruner}, que analiza estáticamente el RuleSource tree. Esto
 * evita resizes durante el fill real.</p>
 *
 * <p>W2.7: telemetría independiente del bypass (corre con fastsetter=false).
 * Captura tamaños iniciales de paleta + clasifica la regla en HEAD; compara
 * tamaños finales en RETURN. Responde: ¿Cuántos chunks caen en regla constante?
 * ¿Cuántas resizes hace vanilla durante fill?</p>
 */
// [DELTA] — P1 SUPERFICIE I4-a+b+c+d + #8: activar SurfaceFastSetter durante buildSurface.
// W2.7: telemetría adicional de paleta + análisis de regla (independiente del bypass).
@Mixin(SurfaceSystem.class)
public abstract class SurfaceSystemMixin {

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void organellium$activateFastSetter(
            net.minecraft.world.level.levelgen.RandomState randomState,
            net.minecraft.world.level.biome.BiomeManager biomeManager,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomeRegistry,
            boolean useLegacyRandom,
            net.minecraft.world.level.levelgen.WorldGenerationContext context,
            ChunkAccess chunk,
            net.minecraft.world.level.levelgen.NoiseChunk noiseChunk,
            net.minecraft.world.level.levelgen.SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {
        // W2.7: telemetría independiente del bypass — capturar ANTES de activar fastsetter.
        LevelChunkSection[] sections = chunk.getSections();
        long chunkPos = chunk.getPos().toLong();
        SurfaceAnalysisMetrics.captureInitialPaletteSizes(sections, chunkPos);
        SurfaceAnalysisMetrics.classifyRule(ruleSource);

        // P1-#8: walk el RuleSource tree para colectar states posibles.
        Set<net.minecraft.world.level.block.state.BlockState> primeStates =
                RulePruner.collectPossibleStates(ruleSource);
        SurfaceFastSetter.activate(chunk, primeStates);
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$deactivateFastSetter(
            net.minecraft.world.level.levelgen.RandomState randomState,
            net.minecraft.world.level.biome.BiomeManager biomeManager,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomeRegistry,
            boolean useLegacyRandom,
            net.minecraft.world.level.levelgen.WorldGenerationContext context,
            ChunkAccess chunk,
            net.minecraft.world.level.levelgen.NoiseChunk noiseChunk,
            net.minecraft.world.level.levelgen.SurfaceRules.RuleSource ruleSource,
            CallbackInfo ci) {
        // W2.7: comparar tamaños finales vs iniciales ANTES de desactivar fastsetter
        // (queremos ver la paleta que vanilla o el fastsetter dejó).
        SurfaceAnalysisMetrics.recordFinalAndCompare(chunk.getSections());
        SurfaceFastSetter.deactivate();
    }
}