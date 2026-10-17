// [DELTA] FASE W v4 - paso 1 de "etapas puras SINCRONAS" (2026-10-17) - Module: neoforge
//
// Hace que `createBiomes` complete INLINE en vez de despacharse a `Util.backgroundExecutor()`.
// Y v5/G0 (2026-10-17): cronometra los 3 sub-costos de `doCreateBiomes` para decidir SI el MAPA
// DE BIOMAS (`docs/plans/mapa-biomas.md`) es el arreglo correcto.
//
// POR QUE (mecanismo medido, no supuesto): el ranking de ORACULO por TIEMPO de espera es
// `NOISE` (860ms) y `BIOMES` (722-892ms) -- y esas son EXACTAMENTE las dos etapas que
// `NoiseBasedChunkGenerator` implementa con `CompletableFuture.supplyAsync(...,
// Util.backgroundExecutor())`. Las síncronas (SS, SR, CARVERS, SURFACE) NO aparecen en el ranking.
//
// El park no lo causa el TRABAJO (BIOMES ~0.05ms): lo causa el VIAJE. `GenerationChunkHolder.applyStep`
// corre el paso INLINE, pero si el paso devuelve un future PENDIENTE el llamador se parkea, y volver
// cuesta: completar en el worker -> re-encolar -> cola del sorter -> turno. **Sincronizar el paso
// elimina el viaje.**
//
// TRADE DECLARADO: el trabajo pasa al hilo que llama (serializa lo que estaba paralelizado).
// Con BIOMES ~0.05ms el trade es enorme a favor; hay que MEDIRLO (CON-TRABAJO y tasa) y evaluarlo
// CON el motor puesto (regla de medicion de AGENTS.md).
//
// Default OFF: -Dorganellium.syncbiomes.enabled=true

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorSync {

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.syncbiomes.enabled");

    // ---- G0 / MEDICION (2026-10-17): de que estan hechos los 10.6ms de UNA llamada? ----
    // La sonda midio 640 llamadas x 10.6ms = 6.8s de trabajo de hilo en una corrida de 1.7s. Pero ese
    // total son TRES costos con arreglos DISTINTOS, y cada uno se resuelve en otro lugar:
    //   (a) NOISECHUNK  crear el NoiseChunk        -> palanca: ciclo de vida (NO es un mapa)
    //   (b) SAMPLER     `cachedClimateSampler`     -> palanca: cachear el sampler (~5 lineas, NO es un mapa)
    //   (c) FILL        las 1536 celdas de biomas  -> palanca: EL MAPA (`docs/plans/mapa-biomas.md`)
    // Regla escrita ANTES de medir: si domina (b), el mapa NO se construye.
    private static final java.util.concurrent.atomic.LongAdder NOISECHUNK_NANOS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder FILL_NANOS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder INLINE_NANOS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder INLINE_CALLS =
            new java.util.concurrent.atomic.LongAdder();
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/SyncBiomes");

    /**
     * El trabajo real de BIOMES (resolver los biomas por celda). `createBiomes` solo lo envuelve en
     * un `supplyAsync` -> sombrearlo permite correrlo en el hilo que llama y devolver un future YA
     * completado.
     */
    @Shadow
    private void doCreateBiomes(Blender blender, RandomState randomState, StructureManager structureManager,
                                ChunkAccess chunk) {
        throw new AssertionError();
    }

    @Inject(method = "createBiomes", at = @At("HEAD"), cancellable = true)
    private void organellium$syncBiomes(RandomState randomState, Blender blender,
                                        StructureManager structureManager, ChunkAccess chunk,
                                        CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        if (!ENABLED) {
            return;
        }
        // Inline: se hace el trabajo aca y se devuelve un future COMPLETADO -> el llamador NO se parkea
        // y la capa completa dentro de su mismo turno (el SPIN de runUntilWait avanza sin soltar el hilo).
        long t0 = System.nanoTime();
        this.doCreateBiomes(blender, randomState, structureManager, chunk);
        INLINE_NANOS.add(System.nanoTime() - t0);
        INLINE_CALLS.increment();
        long calls = INLINE_CALLS.sum();
        if ((calls & 127L) == 0L) {
            double totalMs = INLINE_NANOS.sum() / 1e6;
            double chunkMs = NOISECHUNK_NANOS.sum() / 1e6;
            double fillMs = FILL_NANOS.sum() / 1e6;
            double samplerMs = totalMs - chunkMs - fillMs; // (b) derivado: pasos secuenciales
            LOGGER.info(
                    "[SyncBiomes] {} llamadas: total={}ms (media={}us) | (a)noiseChunk={}ms ({})"
                            + " (b)sampler+glue={}ms ({}) (c)fill={}ms ({})  <- si (b) domina, el arreglo es"
                            + " cachear el sampler y el MAPA NO SE CONSTRUYE",
                    calls, f(totalMs), f(totalMs * 1000.0 / calls),
                    f(chunkMs), pct(chunkMs, totalMs),
                    f(samplerMs), pct(samplerMs, totalMs),
                    f(fillMs), pct(fillMs, totalMs));
        }
        cir.setReturnValue(CompletableFuture.completedFuture(chunk));
    }

    /**
     * G0 (a): el costo de CREAR el NoiseChunk (`ChunkAccess` lo memoiza en su campo `noiseChunk`, asi
     * que solo la primera llamada por chunk paga). Delega la llamada original -> semantica intacta.
     */
    @Redirect(method = "doCreateBiomes",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getOrCreateNoiseChunk("
                            + "Ljava/util/function/Function;)Lnet/minecraft/world/level/levelgen/NoiseChunk;"))
    private NoiseChunk organellium$timeNoiseChunk(ChunkAccess chunk,
                                                  Function<ChunkAccess, NoiseChunk> factory) {
        long t0 = System.nanoTime();
        NoiseChunk noiseChunk = chunk.getOrCreateNoiseChunk(factory);
        NOISECHUNK_NANOS.add(System.nanoTime() - t0);
        return noiseChunk;
    }

    /**
     * G0 (b): NO se puede cronometrar con un `@Redirect` porque `NoiseChunk.cachedClimateSampler` es
     * `protected` (un AT seria superficie permanente solo para una sonda). Se DERIVA: los tres pasos
     * son SECUENCIALES dentro de `doCreateBiomes` y el total ya se mide -> (b) = total - (a) - (c).
     * El residuo incluye ademas el glue (`BelowZeroRetrogen.getBiomeResolver`), que es trivial.
     */

    /**
     * G0 (c): el costo de resolver las 1536 celdas (24 secciones x 64). ESTE es el unico de los tres
     * que un MAPA de biomas evita.
     */
    @Redirect(method = "doCreateBiomes",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;fillBiomesFromNoise("
                            + "Lnet/minecraft/world/level/biome/BiomeResolver;"
                            + "Lnet/minecraft/world/level/biome/Climate$Sampler;)V"))
    private void organellium$timeFill(ChunkAccess chunk, BiomeResolver resolver, Climate.Sampler sampler) {
        long t0 = System.nanoTime();
        chunk.fillBiomesFromNoise(resolver, sampler);
        FILL_NANOS.add(System.nanoTime() - t0);
    }

    private static String f(double ms) {
        return String.format(java.util.Locale.ROOT, "%.1f", ms);
    }

    private static String pct(double part, double total) {
        return total <= 0.0 ? "n/a" : String.format(java.util.Locale.ROOT, "%.0f%%", 100.0 * part / total);
    }
}
