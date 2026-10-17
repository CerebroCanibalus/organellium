// [DELTA] Trabajo real de SURFACE (2026-10-17) - Module: neoforge
//
// POR QUE: SURFACE es el 59-60% del camino SERIAL (14.75-15.27 ms/chunk, medido con el instrumento
// del proyecto) y NUNCA se miro por dentro. Y hay una sospecha con fundamento: `SurfaceSystem.buildSurface`
// llama `BiomeManager.getBiome(...)` UNA VEZ POR COLUMNA (256 por chunk), y ese getBiome no es un
// lookup: hace 8 muestras con "fiddled distance" (BiomeManager.java:31-65) -> es computo de ruido.
//
// QUE MIDE
//   1. El total de `buildSurface` por chunk, en el HILO QUE LO CORRE (no la pared de fase del harness).
//   2. Acumulado de las llamadas a `getBiome` (cuantas y cuanto): su parte del total.
//   Y el resto del total queda como residual (el loop de reglas de bloque).
//
// FIRMAS VERIFICADAS con javap sobre neoforge-21.1.61-merged.jar:
//   public void SurfaceSystem.buildSurface(RandomState, BiomeManager, Registry<Biome>, boolean,
//       WorldGenerationContext, ChunkAccess, NoiseChunk, SurfaceRules$RuleSource);   <- UNICA (nombre basta)
//   public Holder<Biome> BiomeManager.getBiome(BlockPos);
//
// Gate: -Dorganellium.stepwork.surface=true (default OFF).
// Concurrencia: distintos chunks corren en distintos workers -> estado por HILO (ThreadLocal), sin boxing.

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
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

@Mixin(SurfaceSystem.class)
public abstract class SurfaceSystemWorkMixin {

    private static final boolean ENABLED = Boolean.getBoolean("organellium.stepwork.surface");

    private static final java.util.concurrent.atomic.LongAdder TOTAL_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder CHUNKS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder BIOME_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder BIOME_N =
            new java.util.concurrent.atomic.LongAdder();

    @Unique
    private static final ThreadLocal<long[]> T0 = ThreadLocal.withInitial(() -> new long[1]);

    // NOTA (2026-10-17): los timers de updateXZ/updateY/tryApply NO van aca. Este mixin NO puede
    // usar @Redirect en esos call sites: `SurfaceCompiledRuleMixin` YA los tiene, y Mixin no admite
    // dos @Redirect sobre la misma instruccion ("@Redirect conflict"). El desglose de esas tres
    // vive DENTRO de esos handlers (ver SurfaceCompiledRuleMixin -> [SurfaceRules]).
    // Aca queda lo que NO esta redirecteado: el total por chunk y las llamadas a getBiome.

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void organellium$surfaceBegin(RandomState randomState, BiomeManager biomeManager,
                                          Registry<Biome> biomes, boolean useLegacy, WorldGenerationContext context,
                                          ChunkAccess chunk, NoiseChunk noiseChunk,
                                          SurfaceRules.RuleSource ruleSource, CallbackInfo ci) {
        if (!ENABLED) {
            return;
        }
        T0.get()[0] = System.nanoTime();
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void organellium$surfaceEnd(RandomState randomState, BiomeManager biomeManager,
                                        Registry<Biome> biomes, boolean useLegacy, WorldGenerationContext context,
                                        ChunkAccess chunk, NoiseChunk noiseChunk,
                                        SurfaceRules.RuleSource ruleSource, CallbackInfo ci) {
        if (!ENABLED) {
            return;
        }
        TOTAL_NS.add(System.nanoTime() - T0.get()[0]);
        CHUNKS.increment();
        long n = CHUNKS.sum();
        if ((n & 63L) == 0L) {
            double totalMs = TOTAL_NS.sum() / 1e6;
            double biomeMs = BIOME_NS.sum() / 1e6;
            org.slf4j.LoggerFactory.getLogger("Organellium/SurfaceWork").info(
                    "[SurfaceWork] {} chunks | buildSurface={}ms/chunk | getBiome {}ms/chunk ({} ll/chunk)"
                            + "  <- el desglose del loop de reglas sale en [SurfaceRules]",
                    n,
                    String.format(java.util.Locale.ROOT, "%.2f", totalMs / n),
                    String.format(java.util.Locale.ROOT, "%.2f", biomeMs / n),
                    String.format(java.util.Locale.ROOT, "%.0f", BIOME_N.sum() / n));
        }
    }

    @Redirect(method = "buildSurface",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/biome/BiomeManager;getBiome("
                            + "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"))
    private Holder<Biome> organellium$timeBiomeLookup(BiomeManager biomeManager, BlockPos pos) {
        if (!ENABLED) {
            return biomeManager.getBiome(pos);
        }
        long t0 = System.nanoTime();
        Holder<Biome> out = biomeManager.getBiome(pos);
        BIOME_NS.add(System.nanoTime() - t0);
        BIOME_N.increment();
        return out;
    }
}
