// [DELTA]
package team.visceral.organellium.worldgen.mixin.server;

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
import team.visceral.organellium.worldgen.surface.CompiledSurfaceRule;
import team.visceral.organellium.worldgen.surface.SurfaceRuleCompiler;
import team.visceral.organellium.worldgen.surface.SurfaceRuleFrame;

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
        if (ORGANELLIUM_SURFACE_STATS) {
            SW_CHUNKS.increment();
            long n = SW_CHUNKS.sum();
            if ((n & 63L) == 0L) {
                java.util.Locale L = java.util.Locale.ROOT;
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                        "[SurfaceRules] {} chunks | por chunk: tryApply VANILLA={}ms ({} ll)  COMPILED={}ms ({} ll)"
                                + " | updateXZ={}ms ({} ll)  updateY={}ms ({} ll)  <- updateY = loop por bloque de piedra",
                        n,
                        String.format(L, "%.2f", SW_TRY_VANILLA_NS.sum() / 1e6 / n),
                        String.format(L, "%.0f", SW_TRY_VANILLA_N.sum() / (double) n),
                        String.format(L, "%.2f", SW_TRY_COMPILED_NS.sum() / 1e6 / n),
                        String.format(L, "%.0f", SW_TRY_COMPILED_N.sum() / (double) n),
                        String.format(L, "%.2f", SW_UPDATE_XZ_NS.sum() / 1e6 / n),
                        String.format(L, "%.0f", SW_UPDATE_XZ_N.sum() / (double) n),
                        String.format(L, "%.2f", SW_UPDATE_Y_NS.sum() / 1e6 / n),
                        String.format(L, "%.0f", SW_UPDATE_Y_N.sum() / (double) n));
            }
        }
        if (SW_TUPLES) {
            java.util.HashSet<Long> set = SW_KEYSET.get();
            SW_KEYS_TOTAL.add(set.size());
            set.clear();
            long chunks = SW_CHUNKS.sum();
            if (chunks > 0 && (chunks & 63L) == 0L) {
                double evals = SW_UPDATE_Y_N.sum();
                double keys = SW_KEYS_TOTAL.sum();
                org.slf4j.LoggerFactory.getLogger("Organellium-Surface").info(
                        "[SurfaceTuples] {} chunks | {} tuplas distintas (total) | {} evals | hit-rate de tabla ~{}%  (COTA OPTIMISTA: no incluye el bioma)",
                        chunks,
                        String.format(java.util.Locale.ROOT, "%.0f", keys),
                        String.format(java.util.Locale.ROOT, "%.0f", evals),
                        String.format(java.util.Locale.ROOT, "%.1f",
                                100.0 * (1.0 - keys / Math.max(evals, 1.0))));
            }
        }
    }

    // ------------------------------------------------------------------
    // MEDICION (2026-10-17): el desglose del loop de SURFACE.
    // SURFACE cuesta ~32 ms/chunk y NO son los biomas (0.15 ms medido): es este loop. Los tres
    // call sites ya estan redirecteados por ESTE mixin -> los timers van DENTRO de los handlers,
    // que es exactamente lo que el juego paga (incluido nuestro propio overhead del mirror).
    // Gate: -Dorganellium.stepwork.surface=true (default OFF).
    // ------------------------------------------------------------------
    private static final boolean ORGANELLIUM_SURFACE_STATS =
            Boolean.getBoolean("organellium.stepwork.surface");
    private static final java.util.concurrent.atomic.LongAdder SW_TRY_VANILLA_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_TRY_VANILLA_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_TRY_COMPILED_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_TRY_COMPILED_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_UPDATE_XZ_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_UPDATE_XZ_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_UPDATE_Y_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_UPDATE_Y_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SW_CHUNKS =
            new java.util.concurrent.atomic.LongAdder();

    // ---- ESPACIO DE ENTRADAS (2026-10-17): la tabla es viable? ----
    // El arbol de reglas es una cadena de 137 condiciones con 100 resultados (prof 14), y lee
    // entradas DISCRETAS: bioma, profundidad de superficie (int), secundario (double), stoneDepth
    // above/below, altura de agua, Y. Si las tuplas DISTINTAS por chunk son pocas contra las
    // ~33.400 evaluaciones, una tabla/memo las colapsa.
    // El bioma NO se captura (chocaria con otro redirect): el numero es una COTA INFERIOR.
    private static final boolean SW_TUPLES =
            Boolean.getBoolean("organellium.stepwork.surface.tuples");
    @Unique
    private static final ThreadLocal<java.util.HashSet<Long>> SW_KEYSET =
            ThreadLocal.withInitial(java.util.HashSet::new);
    @Unique
    private static final ThreadLocal<long[]> SW_COL = ThreadLocal.withInitial(() -> new long[2]);
    private static final java.util.concurrent.atomic.LongAdder SW_KEYS_TOTAL =
            new java.util.concurrent.atomic.LongAdder();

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
            if (!ORGANELLIUM_SURFACE_STATS) {
                return self.tryApply(x, y, z);
            }
            long t = System.nanoTime();
            BlockState out = self.tryApply(x, y, z);
            SW_TRY_VANILLA_NS.add(System.nanoTime() - t);
            SW_TRY_VANILLA_N.increment();
            return out;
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
                            team.visceral.organellium.worldgen.surface.SurfaceRuleInterpreter.consumeTrace(),
                            frame.eval.waterHeight, frame.eval.minSurfaceLevel,
                            frame.eval.surfaceDepth, frame.eval.stoneDepthAbove,
                            frame.eval.biome, ORGANELLIUM_PROBE_HITS.get());
                } else if (vanilla != null || ours != null) {
                    // Limpiar el trace de evals sin divergencia (evita acumular).
                    if (team.visceral.organellium.worldgen.surface.SurfaceRuleInterpreter.PROBE_TRACE) {
                        team.visceral.organellium.worldgen.surface.SurfaceRuleInterpreter.consumeTrace();
                    }
                }
                return ours;
            }
            // null = sin match (mismo contrato que vanilla).
            if (!ORGANELLIUM_SURFACE_STATS) {
                return frame.rule.tryApply(x, y, z, frame.eval);
            }
            long t = System.nanoTime();
            BlockState out = frame.rule.tryApply(x, y, z, frame.eval);
            SW_TRY_COMPILED_NS.add(System.nanoTime() - t);
            SW_TRY_COMPILED_N.increment();
            return out;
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
        long t = ORGANELLIUM_SURFACE_STATS ? System.nanoTime() : 0L;
        self.updateXZ(x, z); // vanilla intacto (frozenOceanExtension lo usa)
        SurfaceRuleFrame frame = ORGANELLIUM_FRAME.get();
        if (frame != null) {
            // Recalcula depth/secondary/minSurfaceLevel con los MISMOS metodos
            // que vanilla (SurfaceSystem AT'd) -> mismo valor, cero AT de campos.
            frame.eval.updateXZ(x, z);
        }
        if (ORGANELLIUM_SURFACE_STATS) {
            SW_UPDATE_XZ_NS.add(System.nanoTime() - t);
            SW_UPDATE_XZ_N.increment();
        }
        if (SW_TUPLES) {
            SurfaceSystem sys = (SurfaceSystem) (Object) this;
            long[] col = SW_COL.get();
            col[0] = sys.getSurfaceDepth(x, z);
            col[1] = Double.doubleToRawLongBits(sys.getSurfaceSecondary(x, z));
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
        long t = ORGANELLIUM_SURFACE_STATS ? System.nanoTime() : 0L;
        self.updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, x, y, z);
        SurfaceRuleFrame frame = ORGANELLIUM_FRAME.get();
        if (frame != null) {
            // Orden de params de vanilla: updateY(i2=above, k3=below, j2=water,
            // i1=x, i3=y, j1=z) (buildSurface linea 148 del extract).
            frame.eval.updateY(x, y, z, stoneDepthAbove, stoneDepthBelow, waterHeight);
        }
        if (ORGANELLIUM_SURFACE_STATS) {
            SW_UPDATE_Y_NS.add(System.nanoTime() - t);
            SW_UPDATE_Y_N.increment();
        }
        if (SW_TUPLES) {
            long[] col = SW_COL.get();
            long h = col[0] * 0x9E3779B97F4A7C15L;
            h ^= col[1] * 0xC2B2AE3D27D4EB4FL;
            h ^= stoneDepthAbove * 0x165667B19E3779F9L;
            h ^= waterHeight * 0x27D4EB2F165667C5L;
            h ^= y * 0x9E3779B185EBCA87L;
            SW_KEYSET.get().add(h);
        }
    }
}
