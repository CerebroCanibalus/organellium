// [DELTA] (2026-10-27) S3-d ROBO DE COHORTE - estado compartido de los 2 mixins (los statics
// NO viven en clases mixin: InvalidMixinException "contains non-private static field", pagado
// en el smoke 27-10). Aqui vive TODO lo estatico del corte: flag, geometria del bloque, el
// registro VISTOS (pos-long -> task, lo llena el observe en runUntilWait), las tiras de
// lock y los contadores. Semantica del corte: ver ChunkMapCohortStealMixin. (⌒‿⌒)
package team.visceral.organellium.worldgen;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.server.level.ChunkGenerationTask;

public final class OrganelliumDispatchCohorte {

    private OrganelliumDispatchCohorte() {
    }

    /** Leido al boot: el -D llega al game JVM por la lista blanca del kts (L9). */
    public static final boolean ACTIVO = Boolean.getBoolean("organellium.dispatch.cohorte");

    public static final int LADO = orgLado();

    public static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** pos-long -> ultimo task VISTO correr para ese holder. */
    public static final ConcurrentHashMap<Long, ChunkGenerationTask> VISTOS =
            new ConcurrentHashMap<>();

    /**
     * Lock EXACTO por chunk-key (⊘ tiras compartidas: con 64 tiras sobre ~1089 chunks el
     * convoy de falsa contenido era sospecha viva - mensajes de chunks distintos se bloqueaban
     * entre si al compartir franja). Un lock por pos-long, creado a demanda bajo computeIfAbsent.
     */
    public static final ConcurrentHashMap<Long, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    public static ReentrantLock lockDe(long key) {
        return LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
    }

    public static final AtomicLong ROBOS = new AtomicLong();
    public static final AtomicLong SALTOS_POR_OCUPADO = new AtomicLong();
    public static final AtomicLong SIN_TAREA = new AtomicLong();
    public static final AtomicLong FALLOS = new AtomicLong();
    /** Robos que DE VERDAD avanzaron la cadena del vecino (persisted status nuevo). */
    public static final AtomicLong AVANZADOS = new AtomicLong();
    /** Robos no-op (la cabeza seguia incompleta): caridad barata, ⊘ ahorro. */
    public static final AtomicLong NOOPS = new AtomicLong();

    private static int orgLado() {
        int p = Integer.getInteger("organellium.dispatch.cohorte.lado", 4);
        return (p == 2 || p == 4 || p == 8) ? p : 4;
    }
}
