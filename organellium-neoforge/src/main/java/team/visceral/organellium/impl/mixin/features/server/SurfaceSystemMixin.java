package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
 *
 * <p>W2.9: prototipo de pre-warm — escribir cada state colectado por RulePruner
 * UNA VEZ en (0,0,0) de cada slot, luego revertir a AIR. Esto pre-resiza la
 * paleta para todos los states que vanilla va a usar, eliminando resizes durante
 * el fill real. Coste: 2N escrituras (N states) — despreciable vs 8.2ms fill.
 * Kill switch: -Dorganellium.prewarm=false.</p>
 */
// [DELTA] — P1 SUPERFICIE I4-a+b+c+d + #8: activar SurfaceFastSetter durante buildSurface.
// W2.7: telemetría adicional de paleta + análisis de regla (independiente del bypass).
// W2.9: prototipo de pre-warm con rollback AIR (independiente del bypass).
@Mixin(SurfaceSystem.class)
public abstract class SurfaceSystemMixin {

    // W2.9: kill switch del prototipo pre-warm. Default OFF hasta validar.
    private static final boolean PREWARM_ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.prewarm", "false"));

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
        // W2.7: telemetría independiente del bypass — capturar ANTES de pre-warm.
        LevelChunkSection[] sections = chunk.getSections();
        long chunkPos = chunk.getPos().toLong();
        SurfaceAnalysisMetrics.captureInitialPaletteSizes(sections, chunkPos);
        SurfaceAnalysisMetrics.classifyRule(ruleSource);

        // W2.9: prototipo pre-warm — escribir cada state colectado por RulePruner
        // UNA VEZ en una posición de cada sección, luego revertir a AIR.
        // Esto pre-resiza la paleta para todos los states que vanilla va a usar,
        // eliminando resizes durante el fill real (medidos: 6 resizes/chunk, 100% chunks).
        if (PREWARM_ENABLED) {
            Set<BlockState> primeStates = RulePruner.collectPossibleStates(ruleSource);
            prewarmWithRollback(chunk, primeStates);
            // W2.9 fix: capturar tamaños POST-pre-warm para que la telemetría
            // no cuente el pre-warm mismo como un resize del fill.
            SurfaceAnalysisMetrics.capturePostPrewarmPaletteSizes(sections);
        }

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

    /**
     * W2.9: pre-warm prototipo.
     *
     * <p>Por cada state del set, escribimos UNA VEZ en (x=0,y=minBuild+1,z=0)
     * de cada sección. Esto fuerza a la paleta a resizear/agregar el state.
     * Inmediatamente después escribimos AIR encima — la paleta QUEDA con el state
     * registrado, pero el bloque visible es AIR.
     *
     * <p>Resultado: cuando vanilla ejecute buildSurface, todos los states del
     * set ya están en la paleta → 0 resizes durante el fill.
     */
    private static void prewarmWithRollback(ChunkAccess chunk, Set<BlockState> primeStates) {
        if (primeStates == null || primeStates.isEmpty()) return;
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null) return;
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int yStart = chunk.getMinBuildHeight() + 1;
        for (LevelChunkSection section : sections) {
            if (section == null) continue;
            // Pre-warm también sections air-only: si vanilla luego escribe la primera
            // piedra/agua/etc en esa section, sin pre-warm sería un resize. Con
            // pre-warm la paleta ya contiene los states primados.
            pos.set(0, yStart, 0);
            for (BlockState state : primeStates) {
                if (state == null || state.isAir()) continue;
                chunk.setBlockState(pos, state, false);
                chunk.setBlockState(pos, air, false);
            }
        }
    }
}