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

import net.minecraft.core.Registry;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorSync {

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.syncbiomes.enabled");

    // ==== STEPWORK (2026-10-17): TRABAJO real por paso, no la PARED de fase ====
    // La tabla del harness (`phases:` via ChunkStep.apply / PregenPhaseStats) mide el DESPACHO:
    // su propio docstring lo dice (`ChunkStepMixin` L36-38) y G0 lo midio en carne: BIOMES figura
    // 0.112ms y su trabajo real es 9.85ms. Una fase ASYNCRONA no incluye su trabajo en su pared
    // -> el ranking queda SESGADO hacia las sincronas y `NOISE = 0.049ms` es CEGUERA, no un dato.
    // Esto mide la duracion de las funciones que HACEN el trabajo, en el hilo que las corre.
    // Concurrencia: cada paso corre ENTERO en un hilo (el worker) -> ThreadLocal, y sin boxing
    // (un long[1] por hilo) para no ensuciar la medicion.
    private static final boolean STEPWORK = Boolean.getBoolean("organellium.stepwork");
    private static final java.util.concurrent.atomic.LongAdder NOISE_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder NOISE_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SURFACE_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder SURFACE_N =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder CARVERS_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder CARVERS_N =
            new java.util.concurrent.atomic.LongAdder();

    @org.spongepowered.asm.mixin.Unique
    private static final ThreadLocal<long[]> NOISE_T0 = ThreadLocal.withInitial(() -> new long[1]);
    @org.spongepowered.asm.mixin.Unique
    private static final ThreadLocal<long[]> SURFACE_T0 = ThreadLocal.withInitial(() -> new long[1]);
    @org.spongepowered.asm.mixin.Unique
    private static final ThreadLocal<long[]> CARVERS_T0 = ThreadLocal.withInitial(() -> new long[1]);
    /** Una sola linea de trazabilidad: prueba que el mixin se aplico y con que flags. */
    @org.spongepowered.asm.mixin.Unique
    private static final java.util.concurrent.atomic.AtomicBoolean STEPWORK_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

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

    // ==== STEPWORK: los 3 pasos que HACEN trabajo ====
    // NOISE (`fillFromNoise` = supplyAsync -> `doFill`) es el ASINCRONO: por eso la tabla no lo ve.
    // SURFACE y CARVERS son SINCRONOS -> se miden para CALIBRAR: su pared de fase deberia coincidir
    // aproximadamente con su trabajo; si no coincide, la tabla tambien les miente.

    @Inject(method = "doFill", at = @At("HEAD"))
    private void organellium$noiseBegin(Blender blender, StructureManager structureManager,
                                        RandomState randomState, ChunkAccess chunk, int cellMinY, int cellCount,
                                        CallbackInfoReturnable<ChunkAccess> cir) {
        // OJO: `doFill` DEVUELVE ChunkAccess -> el callback es CallbackInfoReturnable INCLUSO en HEAD.
        // Con CallbackInfo: "Invalid descriptor ... CallbackInfoReturnable is required!" y el juego
        // crashea al aplicar mixins. Y javac NO lo detecta: BUILD SUCCESSFUL no valida mixins.
        // (Lo valida scripts/mixin_pregate.py.)
        if (!STEPWORK_LOGGED.getAndSet(true)) {
            // TRAZABILIDAD: sin esta linea, "el flag no llego" y "el timer no disparo" son
            // INDISTINGUIBLES (la leccion de los 23 flags). El handler SI corre = el mixin se aplico.
            LOGGER.info("[StepWork] handler de doFill CORRIENDO: stepwork={} syncbiomes={}"
                            + "  <- si esto dice false, el flag no llego al JVM del juego",
                    STEPWORK, ENABLED);
        }
        if (!STEPWORK) {
            return;
        }
        NOISE_T0.get()[0] = System.nanoTime();
    }

    @Inject(method = "doFill", at = @At("RETURN"))
    private void organellium$noiseEnd(Blender blender, StructureManager structureManager,
                                      RandomState randomState, ChunkAccess chunk, int cellMinY, int cellCount,
                                      CallbackInfoReturnable<ChunkAccess> cir) {
        if (!STEPWORK) {
            return;
        }
        NOISE_NS.add(System.nanoTime() - NOISE_T0.get()[0]);
        NOISE_N.increment();
        long n = NOISE_N.sum();
        if ((n & 127L) == 0L) {
            organellium$logStepWork(n);
        }
    }

    @Inject(method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/world/level/levelgen/WorldGenerationContext;"
            + "Lnet/minecraft/world/level/levelgen/RandomState;"
            + "Lnet/minecraft/world/level/StructureManager;"
            + "Lnet/minecraft/world/level/biome/BiomeManager;"
            + "Lnet/minecraft/core/Registry;"
            + "Lnet/minecraft/world/level/levelgen/blending/Blender;)V", at = @At("HEAD"))
    private void organellium$surfaceBegin(ChunkAccess chunk, WorldGenerationContext context, RandomState randomState,
                                          StructureManager structureManager, BiomeManager biomeManager,
                                          Registry<Biome> biomes, Blender blender, CallbackInfo ci) {
        if (!STEPWORK) {
            return;
        }
        SURFACE_T0.get()[0] = System.nanoTime();
    }

    @Inject(method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/world/level/levelgen/WorldGenerationContext;"
            + "Lnet/minecraft/world/level/levelgen/RandomState;"
            + "Lnet/minecraft/world/level/StructureManager;"
            + "Lnet/minecraft/world/level/biome/BiomeManager;"
            + "Lnet/minecraft/core/Registry;"
            + "Lnet/minecraft/world/level/levelgen/blending/Blender;)V", at = @At("RETURN"))
    private void organellium$surfaceEnd(ChunkAccess chunk, WorldGenerationContext context, RandomState randomState,
                                        StructureManager structureManager, BiomeManager biomeManager,
                                        Registry<Biome> biomes, Blender blender, CallbackInfo ci) {
        if (!STEPWORK) {
            return;
        }
        SURFACE_NS.add(System.nanoTime() - SURFACE_T0.get()[0]);
        SURFACE_N.increment();
    }

    @Inject(method = "applyCarvers", at = @At("HEAD"))
    private void organellium$carversBegin(net.minecraft.server.level.WorldGenRegion region, long seed,
                                          RandomState randomState, BiomeManager biomeManager,
                                          StructureManager structureManager, ChunkAccess chunk,
                                          net.minecraft.world.level.levelgen.GenerationStep.Carving step,
                                          CallbackInfo ci) {
        if (!STEPWORK) {
            return;
        }
        CARVERS_T0.get()[0] = System.nanoTime();
    }

    @Inject(method = "applyCarvers", at = @At("RETURN"))
    private void organellium$carversEnd(net.minecraft.server.level.WorldGenRegion region, long seed,
                                        RandomState randomState, BiomeManager biomeManager,
                                        StructureManager structureManager, ChunkAccess chunk,
                                        net.minecraft.world.level.levelgen.GenerationStep.Carving step,
                                        CallbackInfo ci) {
        if (!STEPWORK) {
            return;
        }
        CARVERS_NS.add(System.nanoTime() - CARVERS_T0.get()[0]);
        CARVERS_N.increment();
    }

    /**
     * Tabla de TRABAJO: ms por chunk de cada paso, medidos en el hilo que los corre. Comparar
     * contra la tabla `phases:` del harness (pared de fase) es el punto: para NOISE deben diferir
     * MUCHO (es async) y para SURFACE/CARVERS deberian parecerse (calibracion).
     */
    @org.spongepowered.asm.mixin.Unique
    private static void organellium$logStepWork(long noiseChunks) {
        LOGGER.info("[StepWork] ms/chunk (n={}): NOISE(doFill)={}  SURFACE={}  CARVERS={}"
                        + "  <- TRABAJO del worker; comparar con la tabla 'phases:' (pared de fase)",
                noiseChunks,
                perChunk(noiseChunks, NOISE_NS.sum()),
                perChunk(SURFACE_N.sum(), SURFACE_NS.sum()),
                perChunk(CARVERS_N.sum(), CARVERS_NS.sum()));
    }

    @org.spongepowered.asm.mixin.Unique
    private static String perChunk(long n, long nanos) {
        return n <= 0 ? "n/a" : f(nanos / 1e6 / n);
    }

    private static String f(double ms) {
        return String.format(java.util.Locale.ROOT, "%.1f", ms);
    }

    private static String pct(double part, double total) {
        return total <= 0.0 ? "n/a" : String.format(java.util.Locale.ROOT, "%.0f%%", 100.0 * part / total);
    }
}
