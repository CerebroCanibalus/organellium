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

    public static final ReentrantLock[] TIRAS = new ReentrantLock[64];

    static {
        for (int i = 0; i < TIRAS.length; i++) {
            TIRAS[i] = new ReentrantLock();
        }
    }

    public static final AtomicLong ROBOS = new AtomicLong();
    public static final AtomicLong SALTOS_POR_OCUPADO = new AtomicLong();
    public static final AtomicLong SIN_TAREA = new AtomicLong();
    public static final AtomicLong FALLOS = new AtomicLong();

    private static int orgLado() {
        int p = Integer.getInteger("organellium.dispatch.cohorte.lado", 4);
        return (p == 2 || p == 4 || p == 8) ? p : 4;
    }

    public static int tiraDe(long key) {
        int h = (int) (key ^ (key >>> 32));
        return Math.floorMod(h ^ (h >>> 7), TIRAS.length);
    }
}
