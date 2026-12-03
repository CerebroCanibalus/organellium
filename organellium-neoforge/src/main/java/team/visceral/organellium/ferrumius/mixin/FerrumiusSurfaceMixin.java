// [DELTA] Ferrumius (2026-10-05/06) - Module: ferrumius
package team.visceral.organellium.ferrumius.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.common.util.PreviewFfm;
import team.visceral.organellium.ferrumius.FerrumiusConfig;
import team.visceral.organellium.ferrumius.FerrumiusSurfaceEngine;

/**
 * [DELTA] G2: mixin REAL de Ferrumius sobre {@code SurfaceSystem.buildSurface}.
 *
 * <p>El stub de Fase 7 siempre devolvia false (vanilla corria igual y el A/B
 * end-to-end mediria CERO). Ahora: se capturan TODOS los parametros de
 * buildSurface, el engine evalua con Rust + aplica, y las extensiones de
 * vanilla (erodedBadlands/frozenOcean) se llaman via @Shadow con el MISMO
 * codigo de vanilla. {@code ci.cancel()} SOLO con exito total; cualquier
 * excepcion -> vanilla corre (kill-switch intacto).</p>
 *
 * <p>Los @Shadow dan acceso a miembros protected/privados de SurfaceSystem
 * (getSurfaceDepth/getSurfaceSecondary/defaultBlock/las extensiones) sin AT
 * extra: este mixin se fusiona en la propia clase.</p>
 */
@Mixin(SurfaceSystem.class)
public abstract class FerrumiusSurfaceMixin {

    @Shadow
    protected int getSurfaceDepth(int x, int z) {
        throw new AssertionError();
    }

    @Shadow
    protected double getSurfaceSecondary(int x, int z) {
        throw new AssertionError();
    }

    @Shadow
    @Final
    private BlockState defaultBlock;

    @Shadow
    private void erodedBadlandsExtension(BlockColumn column, int x, int z, int k1,
                                         LevelHeightAccessor height) {
        throw new AssertionError();
    }

    @Shadow
    private void frozenOceanExtension(int minSurfaceLevel, Biome biome, BlockColumn column,
                                      BlockPos.MutableBlockPos tmp, int x, int z, int k1) {
        throw new AssertionError();
    }

    /**
     * Intercepta buildSurface() por completo (escaneo + reglas + extensiones).
     * Firma macheada 1:1 con SurfaceSystem.buildSurface (extract 1.21.1:66-75).
     */
    @Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
    private void organellium$ferrumiusBuildSurface(
        RandomState randomState,
        BiomeManager biomeManager,
        Registry<Biome> biomeRegistry,
        boolean biomeAtZero,
        WorldGenerationContext worldGenContext,
        ChunkAccess chunk,
        NoiseChunk noiseChunk,
        SurfaceRules.RuleSource ruleSource,
        CallbackInfo ci
    ) {
        // [DELTA] 2026-12-03: la sonda NO carga FerrumiusFFM (clase preview). Antes, con
        // ferrumius.enabled=true y el JVM sin --enable-preview, `FerrumiusFFM.isLoaded()`
        // lanzaba UnsupportedClassVersionError y se llevaba por delante la generacion del
        // chunk. Sin preview = vanilla, sin drama. (o_-)
        if (!FerrumiusConfig.ENABLED
                || !PreviewFfm.disponible("team.visceral.organellium.ferrumius.FerrumiusFFM")) {
            return; // vanilla
        }

        // PRECEDENCIA I1 (ADR 0007, 2026-10-07): dos dueenos del scan no
        // pueden coexistir - si organellium.surface.compiledRules esta ON, el
        // compilador de bytecode es dueno y Ferrumius cede (el cancel de
        // Ferrumius dejaba al path I1 SIN EJECUTAR jamas: smoke sin logs [I1]).
        // Arms de A/B: I1 ON / Ferrumius ON / vanilla (ambos OFF).
        if (Boolean.getBoolean("organellium.surface.compiledRules")) {
            return;
        }

        // El access bridge corre dentro de ESTA instancia (this == SurfaceSystem):
        // surfaceDepth/secundary/extensiones/defaultBlock son miembros de vanilla.
        FerrumiusSurfaceEngine.SurfaceAccess access = new FerrumiusSurfaceEngine.SurfaceAccess() {
            @Override
            public int surfaceDepth(int x, int z) {
                return getSurfaceDepth(x, z);
            }

            @Override
            public double surfaceSecondary(int x, int z) {
                return getSurfaceSecondary(x, z);
            }

            @Override
            public BlockState defaultBlock() {
                return defaultBlock;
            }

            @Override
            public void erodedBadlands(BlockColumn column, int x, int z, int k1,
                                       LevelHeightAccessor height) {
                erodedBadlandsExtension(column, x, z, k1, height);
            }

            @Override
            public void frozenOcean(int minSurfaceLevel, Biome biome, BlockColumn column,
                                    BlockPos.MutableBlockPos tmp, int x, int z, int k1) {
                frozenOceanExtension(minSurfaceLevel, biome, column, tmp, x, z, k1);
            }
        };

        boolean ok;
        try {
            ok = FerrumiusSurfaceEngine.evaluateAndApply(
                access, randomState, biomeManager, biomeRegistry, biomeAtZero,
                chunk, noiseChunk, ruleSource);
        } catch (Throwable t) {
            // Ultima red: el engine ya captura internamente; aqui solo cerramos.
            FerrumiusConfig.ENABLED = false;
            ok = false;
        }
        if (ok) {
            ci.cancel();
        }
    }
}
