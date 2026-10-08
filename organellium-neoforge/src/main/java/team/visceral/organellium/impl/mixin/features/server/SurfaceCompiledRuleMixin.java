// [DELTA]
package team.visceral.organellium.impl.mixin.features.server;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.surface.CompiledSurfaceRule;
import team.visceral.organellium.impl.server.surface.SurfaceRuleCompiler;
import team.visceral.organellium.impl.server.surface.SurfaceRuleFrame;

/**
 * I1 R2 (ADR 0007) - REEMPLAZO SOLO de la EVALUACION de reglas de superficie.
 *
 * <p><b>Diseno (reemplaza al spike con scan propio - era incorrecto):</b>
 * vanilla conserva el SCAN completo de {@code buildSurface} (columnas,
 * stoneDepth incremental, erodedBadlandsExtension/frozenOceanExtension,
 * BlockColumn) = <b>paridad por construccion</b>. Nosotros interceptamos
 * UNA sola invocacion: {@code surfacerules$surfacerule.tryApply(x,y,z)} ->
 * interprete de bytecode. Los datos de posicion entran por REDIRECTS de
 * {@code updateXZ/updateY} (ARGS de vanilla = exactos, sin leer campos de
 * Context); el resto desde los PARAMS de buildSurface (todos publicos).
 * El frame vive en {@link SurfaceRuleFrame} (clase top-level: las clases
 * internas de mixin estan prohibidas - IllegalClassLoadError).</p>
 *
 * <p><b>Failsafe triple</b>: flag OFF -> sin frame; compile null
 * (fail-closed: nodos de mods) -> frame sin rule -> tryApply vanilla;
 * excepcion en compile/eval -> vanilla + log UNA vez.</p>
 *
 * <p>Kill switch: {@code organellium.surface.compiledRules} (default OFF,
 * reforwarded en build.gradle.kts).</p>
 */
@Mixin(SurfaceSystem.class)
public class SurfaceCompiledRuleMixin {

    @Unique
    private static final boolean ORGANELLIUM_COMPILED_RULES =
            Boolean.getBoolean("organellium.surface.compiledRules");

    /**
     * Cache global por RuleSource: el bytecode es independiente del mundo
     * (anchors sin resolver, biomas por ResourceKey) -> Sirve para todos los
     * chunks/worlds. Optional = cachea tambien el fail-closed (null) para no
     * reintentar compile 16k veces.
     */
    @Unique
    private static final ConcurrentHashMap<SurfaceRules.RuleSource, Optional<CompiledSurfaceRule>>
            ORGANELLIUM_COMPILE_CACHE = new ConcurrentHashMap<>();

    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean ORGANELLIUM_COMPILE_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean ORGANELLIUM_EVAL_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Senal de tratamiento (MixinGate-style): 1 linea por JVM. */
    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean ORGANELLIUM_HEAD_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Sonda de paridad por bloque (debug): evalua vanilla Y bytecode en la
     * MISMA posicion y loguea las primeras divergencias. Solo con flag
     * organellium.surface.parityProbe=true (default OFF, reforwarded).
     */
    @Unique
    private static final boolean ORGANELLIUM_PARITY_PROBE =
            Boolean.getBoolean("organellium.surface.parityProbe");

    @Unique
    private static final java.util.concurrent.atomic.AtomicInteger ORGANELLIUM_PROBE_HITS =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Frame por hilo (buildSurface = 1 por hilo a la vez). */
    @Unique
    private static final ThreadLocal<SurfaceRuleFrame> ORGANELLIUM_FRAME = new ThreadLocal<>();

    // ------------------------------------------------------------------
    // HEAD: capturar params + compilar (cacheado) + armar el frame. NO cancela.
    // ------------------------------------------------------------------
    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void organellium$captureFrame(
        RandomState randomState,
        BiomeManager biomeManager,
        Registry<Biome> biomeRegistry,
        boolean findSpawn,
        WorldGenerationContext worldGenContext,
        ChunkAccess chunk,
        NoiseChunk noiseChunk,
        SurfaceRules.RuleSource ruleSource,
        CallbackInfo ci
    ) {
        if (ORGANELLIUM_HEAD_LOGGED.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                    "[I1] HEAD corrio: flag={} sysprop={}",
                    ORGANELLIUM_COMPILED_RULES,
                    System.getProperty("organellium.surface.compiledRules"));
        }
        if (!ORGANELLIUM_COMPILED_RULES) {
            return;
        }
        try {
            Optional<CompiledSurfaceRule> cached =
                    ORGANELLIUM_COMPILE_CACHE.computeIfAbsent(ruleSource,
                            rs -> Optional.ofNullable(SurfaceRuleCompiler.compile(rs)));
            CompiledSurfaceRule rule = cached.orElse(null);
            if (rule != null && ORGANELLIUM_COMPILE_LOGGED.compareAndSet(false, true)) {
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                        "[I1] reglas compiladas: {} instrs, {} estados, {} constantes",
                        rule.bytecode().length, rule.blockStates().length,
                        rule.constants().length);
            } else if (rule == null && ORGANELLIUM_COMPILE_LOGGED.compareAndSet(false, true)) {
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                        "[I1] compile skip (nodos desconocidos/fail-closed) -> arbol vanilla");
            }
            SurfaceRuleFrame frame = SurfaceRuleFrame.create(
                    rule, randomState, noiseChunk, chunk, biomeManager,
                    (SurfaceSystem) (Object) this);
            frame.eval.minGenY = worldGenContext.getMinGenY();
            frame.eval.genDepth = worldGenContext.getGenDepth();
            ORGANELLIUM_FRAME.set(frame);
        } catch (Throwable t) {
            ORGANELLIUM_FRAME.remove();
            org.slf4j.LoggerFactory.getLogger("Organellium-Surface")
                    .warn("[I1] frame init fallo -> vanilla: {}", t.toString());
        }
    }

    /** Limpieza del frame al terminar (y en el camino vanilla puro). */
    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$clearFrame(CallbackInfo ci) {
        ORGANELLIUM_FRAME.remove();
    }

    // ------------------------------------------------------------------
    // EVAL: el unico punto reemplazado.
    // ------------------------------------------------------------------
    @Redirect(
        method = "buildSurface",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/SurfaceRules$SurfaceRule;tryApply(III)Lnet/minecraft/world/level/block/state/BlockState;"
        )
    )
    private BlockState organellium$evalCompiled(
        SurfaceRules.SurfaceRule self, int x, int y, int z
    ) {
        SurfaceRuleFrame frame = ORGANELLIUM_FRAME.get();
        if (frame == null || frame.rule == null) {
            return self.tryApply(x, y, z);
        }
        try {
            if (ORGANELLIUM_PARITY_PROBE) {
                BlockState vanilla = self.tryApply(x, y, z);
                BlockState ours = frame.rule.tryApply(x, y, z, frame.eval);
                if (!java.util.Objects.equals(vanilla, ours)
                        && ORGANELLIUM_PROBE_HITS.incrementAndGet() <= 40) {
                    org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                            "[I1PROBE] pos=({}, {}, {}) vanilla={} ours={} trace=[{}] ctx{water={} minSL={} sd={} above={} biome={}} hits={}",
                            x, y, z, vanilla, ours,
                            team.visceral.organellium.impl.server.surface.SurfaceRuleInterpreter.consumeTrace(),
                            frame.eval.waterHeight, frame.eval.minSurfaceLevel,
                            frame.eval.surfaceDepth, frame.eval.stoneDepthAbove,
                            frame.eval.biome, ORGANELLIUM_PROBE_HITS.get());
                } else if (vanilla != null || ours != null) {
                    // Limpiar el trace de evals sin divergencia (evita acumular).
                    if (team.visceral.organellium.impl.server.surface.SurfaceRuleInterpreter.PROBE_TRACE) {
                        team.visceral.organellium.impl.server.surface.SurfaceRuleInterpreter.consumeTrace();
                    }
                }
                return ours;
            }
            // null = sin match (mismo contrato que vanilla).
            return frame.rule.tryApply(x, y, z, frame.eval);
        } catch (Throwable t) {
            // Fail-loud -> log UNA vez y caer al arbol vanilla de ESTA posicion
            // (el flag esta en dev; nunca silencioso).
            if (ORGANELLIUM_EVAL_LOGGED.compareAndSet(false, true)) {
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface")
                        .error("[I1] eval fallo -> vanilla: {}", t.toString());
            }
            return self.tryApply(x, y, z);
        }
    }

    // ------------------------------------------------------------------
    // MIRROR de posicion: los ARGS de vanilla = fuente exacta (sin AT de Context).
    // ------------------------------------------------------------------
    @Redirect(
        method = "buildSurface",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;updateXZ(II)V"
        )
    )
    private void organellium$mirrorUpdateXZ(SurfaceRules.Context self, int x, int z) {
        self.updateXZ(x, z); // vanilla intacto (frozenOceanExtension lo usa)
        SurfaceRuleFrame frame = ORGANELLIUM_FRAME.get();
        if (frame != null) {
            // Recalcula depth/secondary/minSurfaceLevel con los MISMOS metodos
            // que vanilla (SurfaceSystem AT'd) -> mismo valor, cero AT de campos.
            frame.eval.updateXZ(x, z);
        }
    }

    @Redirect(
        method = "buildSurface",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;updateY(IIIIII)V"
        )
    )
    private void organellium$mirrorUpdateY(SurfaceRules.Context self,
            int stoneDepthAbove, int stoneDepthBelow, int waterHeight,
            int x, int y, int z) {
        self.updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, x, y, z);
        SurfaceRuleFrame frame = ORGANELLIUM_FRAME.get();
        if (frame != null) {
            // Orden de params de vanilla: updateY(i2=above, k3=below, j2=water,
            // i1=x, i3=y, j1=z) (buildSurface linea 148 del extract).
            frame.eval.updateY(x, y, z, stoneDepthAbove, stoneDepthBelow, waterHeight);
        }
    }
}
