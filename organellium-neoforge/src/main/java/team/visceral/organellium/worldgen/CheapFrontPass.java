// [DELTA] FASE W v2 (2026-10-17) - Module: neoforge
//
// EL FRENTE BARATO: produce POR DELANTE los productos que ORACULO midio como los mas
// ESPERADOS -- `NOISE` (860ms de espera por ~0.05ms de trabajo) y `BIOMES` (722ms) -- para
// que los futures completen al instante y el pipeline deje de parquearse.
//
// POR QUE ESTO NO ES FASE W v1 (refutada): v1 producia `SS` y el diagnostico por arista
// mostro que a nadie le importa esperar SS. Mismo mecanismo, PRODUCTO EQUIVOCADO.
// Ahora se produce la cadena completa del frente: EMPTY -> SS -> SR -> BIOMES -> NOISE.
//
// TRES COSAS VERIFICADAS ANTES DE ESCRIBIR (no supuestas):
//  1. `generateBiomes`/`generateNoise` SI arman `WorldGenRegion` (a diferencia de
//     `generateStructureStarts`) -> el cache que le pasamos debe cubrir el radio de la etapa,
//     no ser 1x1, y el encadenamiento (SS antes que BIOMES antes que NOISE) es obligatorio.
//  2. `createBiomes`/`fillFromNoise` devuelven `supplyAsync(...)` sobre `Util.backgroundExecutor()`,
//     o sea futures PENDIENTES. Descartar el retorno es seguro igual: la cadena de completado
//     (`.handle(... completeFuture(status, chunk))`) va DENTRO de `GenerationChunkHolder.applyStep`
//     -> el trabajo async y su finalizacion ya quedan cableados al llamar.
//  3. `acquireStatusBump` hace `compareAndExchange(EMPTY, status)`: pedir un status en frio
//     TIRA `IllegalStateException` -> `EMPTY` va primero, siempre.
//
// LECCION DE v1 QUE NO SE REPITE: v1 metio 1015 chunks con ticket propio contra los 289 del
// pregen y pago p99 +9.4% en vez de ganar. Aca los tickets se cuentan y se loguean para poder
// MEDIR el costo de demanda.
//
// Default OFF: -Dorganellium.front.enabled=true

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

public final class CheapFrontPass {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Front");

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.front.enabled");

    /**
     * EL FRENTE BARATO. v3 (2026-10-17): **solo los DOS EXTREMOS dependency-free de la cadena**.
     *
     * <p><b>Por que solo dos etapas</b> (aprendido del fallo de v2): `SR`/`BIOMES`/`NOISE` arman
     * `WorldGenRegion` y su validez exige que TODO el radio este al status requerido -> **exigen la
     * barrera de capa**, y emitir los pasos sin ella viola el invariante
     * (`WorldGenRegion.getChunk -> "Requested chunk unavailable during world generation"`).
     * `EMPTY` y `SS` **no tienen dependencias en su propio nivel** -> se pueden producir en cualquier
     * orden sin garantia de region (y fueron las dos UNICAS que pasaron en el pase fallido).
     *
     * <p><b>Por que atacar justo estos dos</b>: para un task con target=FULL, `getRadiusForLayer`
     * da `EMPTY @ r11` (el fan-out mas grande y el producto mas barato: solo crear/cargar el holder)
     * y `SS @ r8`. La cadena del cuello medida es `NOISE@r1 -> (su vecino) -> BIOMES -> SR -> SS@8 ->
     * EMPTY@r11`: **cortar los dos extremos corta la cadena en la raiz**.
     */
    private static final ChunkStatus[] STAGES = {
            ChunkStatus.EMPTY,
            ChunkStatus.STRUCTURE_STARTS,
    };

    /** Cover (en chunks, ademas del radio pedido) por ETAPA: el radio que la capa demanda. */
    private static final int[] STAGE_COVER = {
            11,  // EMPTY @ r11 (fan-out maximo; producto trivial)
            8,   // SS    @ r8
    };

    private static final ChunkStep EMPTY_STEP =
            ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.EMPTY);

    /** Ticket propio (NO FORCED). Nivel = byStatus de la etapa: el minimo que la hace posible. */
    private static final TicketType<ChunkPos> TICKET =
            TicketType.create("organellium_front", Comparator.comparingLong(ChunkPos::toLong));

    /** Tope de re-encolados por chunk (el ProtoChunk se carga por I/O asincrona). */
    private static final int MAX_RETRIES = 400;
    /** Prioridad 0 = la mas alta del sorter: nuestro frente se sirve primero. */
    private static final int PRIORITY = 0;
    /** Radio extra de cobertura de tickets: el fan-out maximo de la piramide de generacion. */
    private static final int COVER_EXTRA = 11;

    private CheapFrontPass() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /**
     * Arma y dispara el frente sobre el cuadrado Chebyshev `radius`, cubriendo `radius + 11` (el
     * fan-out maximo) para que las etapas que leen vecinos tengan holders.
     *
     * <p>Debe llamarse desde el HILO SERVER y ANTES de armar el pregen.
     */
    public static void run(ServerLevel level, int radius) {
        if (!ENABLED) {
            return;
        }
        ChunkMap cm = level.getChunkSource().chunkMap;
        long t0 = System.nanoTime();
        int queued = 0;
        int noHolder = 0;
        StringBuilder perStage = new StringBuilder();
        // Etapa por etapa, cada una con SU cover: el radio que esa capa demanda (no el maximo).
        for (int si = 0; si < STAGES.length; si++) {
            ChunkStatus stage = STAGES[si];
            int cover = radius + STAGE_COVER[si];
            ChunkStep step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(stage);
            int lvl = ChunkLevel.byStatus(stage);
            int stageQueued = 0;
            for (int x = -cover; x <= cover; x++) {
                for (int z = -cover; z <= cover; z++) {
                    ChunkPos pos = new ChunkPos(x, z);
                    cm.getDistanceManager().addTicket(TICKET, pos, lvl, pos);
                    GenerationChunkHolder holder = cm.getUpdatingChunkIfPresent(pos.toLong());
                    if (holder == null) {
                        noHolder++;
                        continue;
                    }
                    cm.worldgenMailbox.tell(ChunkTaskPriorityQueueSorter.message(
                            () -> drive(cm, holder, step, pos, 0),
                            pos.toLong(),
                            () -> PRIORITY));
                    queued++;
                    stageQueued++;
                }
            }
            perStage.append(stage.getName().getPath()).append("=").append(stageQueued).append("(r")
                    .append(cover).append(") ");
        }
        LOGGER.info("[Front] armado radius={} etapas={} queued={} sinHolder={} ({}ms) | por etapa: {}"
                        + " | TICKETS TOTALES: {} vs 169 del pregen (criterio de demanda)",
                radius, STAGES.length, queued, noHolder,
                (System.nanoTime() - t0) / 1_000_000L, perStage.toString().trim(),
                cm.getDistanceManager().tickets.size());
    }

    /**
     * Un chunk de una etapa. Corre en el HILO DEL MAILBOX (el estado de chunk es de un solo hilo).
     *
     * <p>`EMPTY` va SIEMPRE primero (el bump exige el status previo). Si el ProtoChunk todavia se
     * esta cargando (I/O), se re-encola en el mailbox -- nunca se encadena con thenRun, que correria
     * en el hilo que completa el future.
     */
    private static void drive(ChunkMap cm, GenerationChunkHolder holder, ChunkStep step,
                              ChunkPos pos, int attempt) {
        try {
            if (holder.isStatusDisallowed(step.targetStatus())) {
                return;
            }
            // Radio del cache: el de ESTA etapa (BIOMES/NOISE arman WorldGenRegion y leen vecinos).
            int cr = Math.max(0, step.getAccumulatedRadiusOf(ChunkStatus.EMPTY));
            StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(pos.x, pos.z, cr,
                    (cx, cz) -> cm.getUpdatingChunkIfPresent(ChunkPos.asLong(cx, cz)));

            var loaded = holder.applyStep(EMPTY_STEP, cm, cache);
            if (!loaded.isDone()) {
                if (attempt >= MAX_RETRIES) {
                    LOGGER.warn("[Front] {} sin cargar tras {} reintentos; se abandona", pos, attempt);
                    return;
                }
                cm.worldgenMailbox.tell(ChunkTaskPriorityQueueSorter.message(
                        () -> drive(cm, holder, step, pos, attempt + 1),
                        pos.toLong(),
                        () -> PRIORITY));
                return;
            }
            if (step == EMPTY_STEP) {
                return;
            }
            // El retorno se DESCARTA a proposito: la cadena de completado ya va dentro de applyStep.
            // El bump es idempotente (compareAndExchange): si vanilla ya lo tomo, esto devuelve su
            // future existente y NO re-ejecuta el paso.
            holder.applyStep(step, cm, cache);
        } catch (Throwable t) {
            // Un fallo en UN chunk no debe abortar el lote.
            LOGGER.warn("[Front] fallo en {} etapa={}: {}", pos, step.targetStatus(), t.toString());
        }
    }
}
