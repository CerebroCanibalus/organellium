// [DELTA] FASE W (2026-10-17) - Module: neoforge
//
// Pase PLANO de STRUCTURE_STARTS: produce por delante un producto que NO tiene
// dependencias, para que la arista `SS @ 8` (la que declaran 6 pasos consecutivos)
// encuentre sus futures YA resueltos cuando el grafo la pida.
//
// Por que es otra cosa que E3: E3 *demandaba* SS (tickets) y dejaba que el sorter
// vanilla lo produjera (prioridad = distancia -> NEUTRAL). Aca lo PRODUCIMOS
// nosotros, en un lote plano y sin espera (regla 17: poseer la INFORMACION, no el
// orden). Vanilla queda entero: sorter, queueLevel, urgencia del tick y la barrera.
//
// Evidencia (extract, 2026-10-17): `ChunkStatusTasks.generateStructureStarts` NO
// arma WorldGenRegion, NO usa el cache de vecinos, y devuelve
// `CompletableFuture.completedFuture(...)` -> sincronica, solo su chunk, pura.
// Y en ChunkPyramid: el paso STRUCTURE_STARTS no declara ningun `addRequirement`.
//
// Default OFF: `-Dorganellium.fastss.enabled=true`.

package team.visceral.organellium.worldgen;

import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskPriorityQueueSorter;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;

public final class FastStructureStartsPass {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/FastSS");

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.fastss.enabled");

    /**
     * Ticket propio (NO `TicketType.FORCED`). Nivel = `byStatus(STRUCTURE_STARTS)` (=44):
     * el minimo que hace existir el holder y permite el paso. Se mantiene durante la
     * corrida porque el anillo +8 tiene que seguir vivo mientras la ola lo consume.
     */
    private static final TicketType<ChunkPos> PASS_TICKET =
            TicketType.create("organellium_fastss", Comparator.comparingLong(ChunkPos::toLong));

    /**
     * Tope de re-encolados por chunk. El ProtoChunk se carga por I/O asincrona; si no
     * completa, cortamos y avisamos en vez de girar para siempre.
     */
    private static final int MAX_RETRIES = 400;

    /** Prioridad del lote: 0 = la mas alta del sorter (nuestro SS se sirve primero). */
    private static final int BATCH_PRIORITY = 0;

    private FastStructureStartsPass() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /**
     * Arma y dispara el pase sobre el cuadrado Chebyshev `radius`.
     *
     * <p>Debe llamarse desde el HILO SERVER y ANTES de que el grafo demande la region.
     * OJO: cubrir el area pedida **+8** (el fanout de la arista `SS @ 8`), si no el
     * borde sigue esperando su anillo.
     */
    public static void run(ServerLevel level, int radius) {
        if (!ENABLED) {
            return;
        }
        ChunkMap cm = level.getChunkSource().chunkMap;
        ChunkStep emptyStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.EMPTY);
        ChunkStep ssStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.STRUCTURE_STARTS);
        int ssLevel = ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);

        long t0 = System.nanoTime();
        int queued = 0;
        int noHolder = 0;
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                ChunkPos pos = new ChunkPos(x, z);
                var dm = cm.getDistanceManager();
                dm.addTicket(PASS_TICKET, pos, ssLevel, pos);
                GenerationChunkHolder holder = cm.getUpdatingChunkIfPresent(pos.toLong());
                if (holder == null) {
                    noHolder++;
                    continue;
                }
                cm.worldgenMailbox.tell(ChunkTaskPriorityQueueSorter.message(
                        () -> drive(cm, holder, emptyStep, ssStep, pos, 0),
                        pos.toLong(),
                        () -> BATCH_PRIORITY));
                queued++;
            }
        }
        LOGGER.info("[FastSS] armado radius={} side={} queued={} sinHolder={} level={} ({}ms)",
                radius, 2 * radius + 1, queued, noHolder, ssLevel,
                (System.nanoTime() - t0) / 1_000_000L);
    }

    /**
     * Un chunk del lote. Corre en el HILO DEL MAILBOX (nunca en el I/O worker ni en el
     * server thread): el estado de chunk es de un solo hilo por diseno.
     *
     * <p><b>`EMPTY` primero, obligatorio</b>: `acquireStatusBump(STRUCTURE_STARTS)` hace
     * `compareAndExchange(EMPTY, SS)` sobre `startedWork`; con `startedWork == null` la
     * rama final **tira `IllegalStateException`**. O sea: pedir SS en frio NO es no-op,
     * es una excepcion.
     *
     * <p>Si el ProtoChunk todavia se esta cargando, se **re-encola** en el mailbox. NO se
     * encadena con `thenRun`: eso correria en el hilo que completa el future (I/O worker)
     * y ahi el estado de chunk no es seguro.
     */
    private static void drive(ChunkMap cm, GenerationChunkHolder holder, ChunkStep emptyStep,
                              ChunkStep ssStep, ChunkPos pos, int attempt) {
        try {
            if (holder.isStatusDisallowed(ChunkStatus.STRUCTURE_STARTS)) {
                return;
            }
            // Cache minimo: `ChunkMap.applyStep` solo lo usa para resolver el PROPIO chunk
            // en sus propias coords (el paso SS no lee vecinos -> el radius 0 alcanza).
            StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(pos.x, pos.z, 0,
                    (cx, cz) -> cm.getUpdatingChunkIfPresent(ChunkPos.asLong(cx, cz)));

            var loaded = holder.applyStep(emptyStep, cm, cache);
            if (!loaded.isDone()) {
                if (attempt >= MAX_RETRIES) {
                    LOGGER.warn("[FastSS] {} sin cargar tras {} reintentos; se abandona", pos, attempt);
                    return;
                }
                cm.worldgenMailbox.tell(ChunkTaskPriorityQueueSorter.message(
                        () -> drive(cm, holder, emptyStep, ssStep, pos, attempt + 1),
                        pos.toLong(),
                        () -> BATCH_PRIORITY));
                return;
            }
            // El bump es idempotente (compareAndExchange): si vanilla ya tomo SS, esto
            // devuelve el future existente y NO re-ejecuta el paso.
            holder.applyStep(ssStep, cm, cache);
        } catch (Throwable t) {
            // Un fallo en UN chunk no debe abortar el lote: se loguea y sigue.
            LOGGER.warn("[FastSS] fallo en {}: {}", pos, t.toString());
        }
    }
}
