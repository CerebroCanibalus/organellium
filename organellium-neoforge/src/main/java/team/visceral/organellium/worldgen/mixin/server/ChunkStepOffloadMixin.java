// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.B
//
// FASE 2.8.B — Chunk-level lock + Cytoplasm-driven parallel worldgen.
//
// Innovation vs FASE 2.3/2.7 previous approaches:
// - FASE 2.3 racing (PhaseRouter): vanilla executes + Cytoplasm races on it.
//   Duplicate work. Zero speedup. Pure overhead (+8%).
// - FASE 2.7 simple offload (WorldgenPhaseOffloader): vanilla execution moved
//   to thread pool but NO chunk-level coordination. Different chunks execute
//   freely but the SAME chunk can be raced by multiple workers (race).
// - FASE 2.8.B (this): vanilla execution moved to Cytoplasm workers via the
//   existing offload mixin, plus per-chunk StampedLock acquired BEFORE the
//   worker enters the critical section.
//
// Pattern:
// 1. Mixin HEAD cancellable on ChunkStep.apply (motor.enabled gates the path).
// 2. If phase is parallelizable, submit vanilla work to Cytoplasm worker pool.
// 3. Worker acquires per-chunk StampedLock write lock.
// 4. Worker invokes task.doWork() which mutates the chunk.
// 5. Worker releases lock when done; vanilla's CompletableFuture completes.
//
// Workers on DIFFERENT chunks never block. Workers on SAME chunk serialize.

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.BatchingPhaseScheduler;
import team.visceral.organellium.worldgen.ChunkAreaLock;
import team.visceral.organellium.worldgen.ChunkStepContextRegistry;
import team.visceral.organellium.worldgen.EngineConfig;
import team.visceral.organellium.worldgen.FeaturesOrderGate;
import team.visceral.organellium.worldgen.PendingPhaseFutures;
import team.visceral.organellium.worldgen.WorldgenBatcher;
import team.visceral.organellium.worldgen.WorldgenPhaseOffloader;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/**
 * FASE 2.8.B — Cytoplasm-driven parallel worldgen via StampedLock per chunk.
 */
@Mixin(ChunkStep.class)
public abstract class ChunkStepOffloadMixin {

    /**
     * Fases paralelizables SIN coordinacion: escriben solo a su propio chunk
     * (blockStateWriteRadius 0).
     */
    @Unique
    private static final Set<String> PARALLELIZABLE_PHASES = Set.of(
            "BIOMES", "NOISE", "SURFACE", "CARVERS"
    );

    /**
     * [DELTA] FEATURES: escribe a VECINOS - ChunkPyramid lo registra con
     * blockStateWriteRadius(1) y WorldGenRegion.ensureCanWrite DESCARTA lo de mas alla.
     * Se puede paralelizar SOLO con {@link ChunkAreaLock} (area 3x3).
     *
     * <p><b>NO USAR: medido -43%.</b> El A/B del 2026-09-21 (radio 32, 3 repes) dio 66.60 ->
     * 37.80 ch/s y `parallelism` 2.11 -> 0.91: el gate agrega una dependencia que el chunk
     * system NO conoce, admite chunks que quedan plantados, el cupo "en vuelo" se drena y el
     * pool queda idle 2/3 del tiempo. Ver `docs/perf/ab-ledger.md` (RESULTADO 2026-09-21) y
     * `docs/perf/plan-own-flow.md` (el orden tiene que vivir en el grafo del scheduler).</p>
     *
     * <p>Flag aparte y default OFF. Activar: {@code -Dorganellium.threading.features=true}
     * (requiere motor ON).</p>
     */
    @Unique
    private static final boolean FEATURES_PARALLEL =
            Boolean.getBoolean("organellium.threading.features");

    /**
     * [DELTA] (2026-10-18) MEDICION: offload de FEATURES con SOLO el area lock, SIN
     * {@link FeaturesOrderGate}. Existe para separar dos cosas que el A/B del 2026-09-21
     * midio juntas:
     *   (a) "FEATURES se puede paralelizar" (el area lock basta para la SEGURIDAD de datos)
     *   (b) "el gate lo mata" (el gate agrega una dependencia que el chunk system no conoce)
     * Con este flag el throughput mide (a) pura. NO es determinista por si solo: el ORDEN
     * de dos escrituras al MISMO bloque desde chunks vecinos queda al azar del scheduler.
     * Por eso es un instrumento de MEDICION, no una feature de producto.
     *
     * <p>Motivo (medido 2026-10-18, DISSECTION del pregen radio 14): el hilo `worldgen`
     * (mailbox de ChunkMap) ejecuta EN SERIE FEATURES (5.05s) + STRUCTURE_STARTS (1.92s) +
     * el resto = 7.33s de los 11.3s de pared. FEATURES solo = 45% de la pared.</p>
     */
    @Unique
    private static final boolean FEATURES_LOCK_ONLY =
            Boolean.parseBoolean(System.getProperty("organellium.threading.features.lock", "true"));

    /**
     * [DELTA] (2026-10-18) FASES DEL MAILBOX al pool: STRUCTURE_STARTS + STRUCTURE_REFERENCES.
     *
     * <p>Son SINCRONAS en vanilla (`ChunkStatusTasks.generateStructureStarts` /
     * `generateStructureReferences` devuelven `completedFuture`) => corren EN SERIE en el hilo
     * `worldgen`. Medido (DISSECTION radio 14): SS = 1.92s de los 11.3s de pared, y su radio
     * acumulado es 8 (SR/BIOMES/NOISE/SURFACE/CARVERS/FEATURES lo requieren a 8) => la ola de
     * SS es la BARRERA que impide a un chunk pasar de BIOMES:
     * `D(BIOMES->NOISE) = 1423 ms` = espera de deps.</p>
     *
     * <p>SS escribe a su PROPIO chunk: `ChunkPyramid` no le pone `blockStateWriteRadius` (-1),
     * asi que `WorldGenRegion.ensureCanWrite` RECHAZA todo `setBlock` (|k| &lt;= -1 es falso).
     * El unico estado compartido es `StructureCheck.loadedChunks` / `featureChecks`, que son
     * `Long2ObjectOpenHashMap` / `HashMap` PLANOS (no thread-safe) y se tocan SOLO desde
     * `checkStart` (llamado exclusivamente por `ChunkGenerator:295`, dentro de createStructures).
     * => un lock global alrededor de SS alcanza para hacerlo seguro.</p>
     */
    @Unique
    private static final boolean MAILBOX_PHASES = Boolean.getBoolean("organellium.threading.mailbox");

    @Unique
    private static final Object STRUCTURE_CHECK_LOCK = new Object();

    /**
     * Executor SERIAL propio para las fases que necesitan exclusion global (SS toca
     * {@code StructureCheck}, cuyos mapas son planos). Un solo hilo => serializado por
     * construccion, sin consumir el pool de 6 ni bloquearlo con esperas.
     */
    @Unique
    private static final java.util.concurrent.ExecutorService SERIAL_MAILBOX =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "organellium-mailbox-phases");
                t.setDaemon(true);
                return t;
            });

    @Unique
    private static final int FEATURES_WRITE_RADIUS = 1;

    /**
     * [DELTA] F1b.19: area lock NO BLOQUEANTE para FEATURES (port MIT de C2ME via FastChunkGen).
     *
     * <p>Hoy el worker PARKEA en `ChunkAreaLock.acquire` (StampedLock.writeLock). Con un pool de 6
     * hilos, dos FEATURES con areas solapadas pueden consumir los 6 esperando => deadlock (medido:
     * F1.6.B) y MSPT +48% (F1.4). C2ME nunca bloquea: intenta, y si no puede se re-encola cuando el
     * lock se libera. Mismo contrato de exclusion, distinta espera.</p>
     *
     * <p>default FALSE = comportamiento EXACTO de hoy (bloqueante).</p>
     */
    @Unique
    private static final boolean ASYNC_AREA_LOCK = Boolean.getBoolean("organellium.features.asyncLock");

    /** Guard para loguear la senal de tratamiento UNA sola vez. */
    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean FEATURES_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Counter: how many chunks we parallelized. */
    @Unique
    private static final LongAdder PARALLELIZED_CHUNKS = new LongAdder();

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$offloadPhase(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            if (!EngineConfig.motorEnabled()) {
                return; // vanilla mode (default off in production)
            }
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            String phase = normalize(((ChunkStep) (Object) this).targetStatus());

            // Extract chunk coords once (shared by batching + single-chunk offload).
            int chunkX = chunk.getPos().x;
            int chunkZ = chunk.getPos().z;

            // [DELTA] FEATURES va por su propio camino (area lock). El resto son fases
            // "seguras": escriben solo a si mismas (writeRadius 0).
            boolean isFeatures = "features".equals(phase);
            if (isFeatures) {
                if (!FEATURES_PARALLEL && !FEATURES_LOCK_ONLY) {
                    return; // default: FEATURES queda vanilla (serial, en el hilo worldgen)
                }
            } else if (!PARALLELIZABLE_PHASES.contains(phase.toUpperCase(Locale.ROOT))) {
                return;
            }
            // Anti-recursion: when work submitted to pool re-invokes apply().
            // offloader guard covers the simple-offload + scheduler-driven paths
            // (both run on the WorldgenPhaseOffloader pool). BatchingPhaseScheduler
            // guard covers the multi-chunk batching path (same pool, different flag).
            if (offloader.isOnPoolWorker()) return;
            if (BatchingPhaseScheduler.isRecursing()) return;

            // [DELTA] FEATURES: el area lock se toma DENTRO del worker. Tomarlo aca (hilo
            // worldgen) bloquearia el driver y perderiamos justamente el offload.
            if (isFeatures) {
                if (FEATURES_LOGGED.compareAndSet(false, true)) {
                    // Senal POSITIVA para el harness (mismo formato que el [MixinGate] del
                    // plugin): sin esto no se puede probar que el tratamiento se aplico.
                    org.slf4j.LoggerFactory.getLogger("Organellium/AreaLock").info(
                            "[MixinGate] FeaturesParallel APLICADO (flag organellium.threading.features={})",
                            FEATURES_PARALLEL);
                }
                final ChunkStep selfFeatures = (ChunkStep) (Object) this;
                if (FEATURES_LOCK_ONLY && !FEATURES_PARALLEL) {
                    // MEDICION: area lock, SIN gate. Mide el techo de paralelismo de FEATURES
                    // separado del costo del orden.
                    cir.setReturnValue(offloader.offload(phase, () -> organellium$featuresApply(
                            selfFeatures, context, region, chunk, chunkX, chunkZ)));
                    PARALLELIZED_CHUNKS.increment();
                    return;
                }
                // ORDEN CANONICO: esperar a los 4 vecinos de clave menor, ENCADENANDO
                // futures (no bloqueando: bloquear deadlockearia el pool de 6 hilos). Sin
                // esto, dos FEATURES vecinos que escriben el MISMO bloque dejan el resultado
                // a merced del scheduler y el terreno varia entre corridas del mismo seed.
                cir.setReturnValue(FeaturesOrderGate.gate(chunkX, chunkZ, region::get)
                        .thenCompose(ignored -> offloader.offload(phase, () -> organellium$featuresApply(
                                selfFeatures, context, region, chunk, chunkX, chunkZ)))
                        // complete() va DESPUES de que vanilla setee el persisted status (el
                        // offload re-entra apply(), asi que el futuro externo completa despues
                        // de completeChunkGeneration). Por eso un sucesor posterior ve el
                        // status ya actualizado y no busca una entrada removida.
                        .whenComplete((ignored2, error) -> FeaturesOrderGate.complete(chunkX, chunkZ)));
                PARALLELIZED_CHUNKS.increment();
                return;
            }

            // FASE 2.9.B scheduler-driven path RETIRADO (2026-09-18, ADR 0006):
            // lo reemplaza el own-scheduling de 1.2c (@Overwrite runGenerationTasks
            // + ChunkAreaLock). El path viejo interceptaba apply() y devolvia futures
            // que solo el driver (retirado junto con MixinChunkMapRunGeneration)
            // completaba -> deadlock si quedaba activo.

            // [DELTA] (2026-10-18) FASES DEL MAILBOX al pool: SS + SR. Ver MAILBOX_PHASES.
            // SS va a un executor SERIAL PROPIO (no al pool de 6): si fuera al pool compartido,
            // las tareas de SS esperando el lock de StructureCheck CONSUMIRIAN los 6 hilos y
            // SURFACE/CARVERS/FEATURES se quedarian sin worker => el pipeline se clava. Con un
            // hilo propio, SS corre en serie SIN tocar el pool, y el mailbox queda libre.
            if (MAILBOX_PHASES
                    && ("structure_starts".equals(phase) || "structure_references".equals(phase))) {
                final ChunkStep selfMb = (ChunkStep) (Object) this;
                final WorldgenPhaseOffloader off = offloader;
                final boolean isSs = "structure_starts".equals(phase);
                final java.util.concurrent.ExecutorService exec = isSs ? SERIAL_MAILBOX : off.getPool();
                cir.setReturnValue(CompletableFuture.supplyAsync(() -> {
                    off.setOnPoolWorker(true);
                    try {
                        return selfMb.apply(context, region, chunk);
                    } finally {
                        off.setOnPoolWorker(false);
                    }
                }, exec).thenCompose(f -> f));
                PARALLELIZED_CHUNKS.increment();
                return;
            }

            // Multi-chunk batching: BIOMES, NOISE, SURFACE, CARVERS all use the
            // generic BatchingPhaseScheduler (2x2 grid, 4 chunks per batch).
            // Aligned chunks batch in groups of 4; misaligned fall through to
            // single-chunk offload below.
            if (BatchingPhaseScheduler.enabled()
                    && BatchingPhaseScheduler.isAligned(chunkX, chunkZ)) {
                final ChunkStep self = (ChunkStep) (Object) this;
                CompletableFuture<ChunkAccess> batched = switch (phase) {
                    case "noise"    -> BatchingPhaseScheduler.submitNoise(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "biomes"   -> BatchingPhaseScheduler.submitBiomes(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "surface"  -> BatchingPhaseScheduler.submitSurface(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "carvers"  -> BatchingPhaseScheduler.submitCarvers(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    default -> null;
                };
                if (batched != null) {
                    cir.setReturnValue(batched);
                    PARALLELIZED_CHUNKS.increment();
                    return;
                }
            }

            // SURFACE/CARVERS → WorldgenBatcher (batching general).
            if ((phase.equals("surface") || phase.equals("carvers")) && WorldgenBatcher.ENABLED) {
                final ChunkStep self = (ChunkStep) (Object) this;
                cir.setReturnValue(WorldgenBatcher.getInstance().submit(
                        phase, chunk,
                        () -> self.apply(context, region, chunk)));
                PARALLELIZED_CHUNKS.increment();
                return;
            }

            // BIOMES + fallback → WorldgenPhaseOffloader (1 chunk a la vez).
            final ChunkStep self = (ChunkStep) (Object) this;
            cir.setReturnValue(offloader.offload(phase, () -> self.apply(context, region, chunk)));
            PARALLELIZED_CHUNKS.increment();
        } catch (Throwable t) {
            org.slf4j.LoggerFactory.getLogger("Organellium/Threading")
                    .error("[Threading] offload fallo — cayendo a vanilla para esta fase", t);
        }
    }

    private static String normalize(net.minecraft.world.level.chunk.status.ChunkStatus status) {
        String raw = status.getName();
        int colon = raw.indexOf(':');
        return (colon >= 0 ? raw.substring(colon + 1) : raw).toLowerCase(Locale.ROOT);
    }

    /**
     * [DELTA] F1b.19: aplica la fase FEATURES con el area lock. Dos caminos:
     * <ul>
     *   <li><b>ASYNC_AREA_LOCK (nuevo)</b>: NO bloquea ningun hilo. Si el area esta ocupada se
     *       registra y reintenta cuando se libere (evento, no polling). El lock se retiene hasta
     *       que el futuro COMPLETA, porque las escrituras de FEATURES viven dentro del futuro.</li>
     *   <li><b>default</b>: comportamiento original -- `StampedLock.writeLock()` => el worker
     *       parkea.</li>
     * </ul>
     */
    @Unique
    private CompletableFuture<ChunkAccess> organellium$featuresApply(
            ChunkStep self, WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
            ChunkAccess chunk, int chunkX, int chunkZ) {
        if (ASYNC_AREA_LOCK) {
            return ChunkAreaLock.acquireAsync(chunkX, chunkZ, FEATURES_WRITE_RADIUS)
                    .thenCompose(areaKey -> ChunkAreaLock.runHolding(areaKey,
                            () -> self.apply(context, region, chunk)));
        }
        final long areaKey = ChunkAreaLock.acquire(chunkX, chunkZ, FEATURES_WRITE_RADIUS);
        try {
            return self.apply(context, region, chunk);
        } finally {
            ChunkAreaLock.release(areaKey);
        }
    }
}
