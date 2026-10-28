// [DELTA] (2026-10-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.vk;

import net.vulkanmod.Initializer;

/**
 * Registro central de las banderas del port de Cauce al motor Vulkan (Lenin).
 *
 * <p>TODAS nacen APAGADAS: con la bandera en false el camino es el de hoy, byte a byte.
 * Se leen una sola vez al cargar la clase y se registran en el log (ley L9: un flag que no
 * aparece en el log de cada brazo no existe para el A/B).</p>
 *
 * <p>Las banderas nuevas que falten en la lista blanca de
 * {@code organellium-neoforge/build.gradle.kts} no llegan al daemon de test; para el cliente
 * se pasan como {@code -D} directos. Lista exacta en {@code docs/plans/cauce-vulkan-port.md}.</p>
 */
public final class CauceVkConfig {

    /** C0: fences por frame + semaforo transfer->graphics. Fuera el pool global de 50. */
    public static final boolean SYNC = bool("organellium.cauce.vk.sync", false);

    /** C0: presupuesto de espera acotada del frame reciclado, en ms. */
    public static final double SYNC_BUDGET_MS = dbl("organellium.cauce.vk.sync.budgetMs", 2.0d);

    /** C1: carriles de Cauce como ejecutor del TaskDispatcher (backpressure + prioridad). */
    public static final boolean LANES = bool("organellium.cauce.vk.lanes", false);

    /** C1: workers del carril BUILD (0 = derivar de los nucleos). */
    public static final int LANES_BUILD_WORKERS = integer("organellium.cauce.vk.lanes.buildWorkers", 0);

    /** C1: workers del carril SORT. */
    public static final int LANES_SORT_WORKERS = integer("organellium.cauce.vk.lanes.sortWorkers", 1);

    /** C1: factor de backpressure (tareas en vuelo = workers * factor). */
    public static final int LANES_INFLIGHT_FACTOR = integer("organellium.cauce.vk.lanes.inflightFactor", 2);

    /** C1: cache de snapshots de seccion (paleta + luz) en {@code RenderRegionBuilder}. */
    public static final boolean SNAPSHOTS = bool("organellium.cauce.vk.snapshots", false);

    /** C1: vida maxima de un snapshot de seccion, en ms. */
    public static final long SNAPSHOTS_TTL_MS = integer("organellium.cauce.vk.snapshots.ttlMs", 10000);

    /** C1: entradas maximas de la cache de snapshots. */
    public static final int SNAPSHOTS_MAX = integer("organellium.cauce.vk.snapshots.max", 512);

    /** C2: memcpy de subida en carril propio (fuera del hilo de render). */
    public static final boolean UPLOAD = bool("organellium.cauce.vk.upload", false);

    /** C2: workers del carril UPLOAD. */
    public static final int UPLOAD_WORKERS = integer("organellium.cauce.vk.upload.workers", 2);

    /** C2: tamano de la arena de staging por (worker, frame), en MiB. */
    public static final int UPLOAD_ARENA_MB = integer("organellium.cauce.vk.upload.arenaMb", 4);

    /** C2: presupuesto de la union por frame, en ms. */
    public static final double UPLOAD_JOIN_MS = dbl("organellium.cauce.vk.upload.joinMs", 4.0d);

    /** C3-lite: cache de comandos indirectos (la CPU solo reescribe al cambiar el contenido). */
    public static final boolean INDIRECT_CACHE = bool("organellium.cauce.vk.indirectCache", false);

    /** Instrumento: linea de metricas {@code [cauce]}/{@code [sync]}/{@code [upload]}. */
    public static final boolean LOG = bool("organellium.cauce.vk.log", true);

    private CauceVkConfig() {
    }

    /** true si al menos una capa esta encendida (para no tickear metricas sin motivo). */
    public static boolean anyEnabled() {
        return SYNC || LANES || SNAPSHOTS || UPLOAD || INDIRECT_CACHE;
    }

    /** Escribe en el log el valor efectivo de cada bandera (L9). */
    public static void logFlags() {
        Initializer.LOGGER.info("[cauce] vk.sync={} budget={}ms vk.lanes={} build={} sort={} inflight={} "
                        + "vk.snapshots={} ttl={}ms max={} vk.upload={} workers={} arena={}MiB join={}ms "
                        + "vk.indirectCache={} log={}",
                SYNC, SYNC_BUDGET_MS, LANES, LANES_BUILD_WORKERS, LANES_SORT_WORKERS, LANES_INFLIGHT_FACTOR,
                SNAPSHOTS, SNAPSHOTS_TTL_MS, SNAPSHOTS_MAX, UPLOAD, UPLOAD_WORKERS, UPLOAD_ARENA_MB, UPLOAD_JOIN_MS,
                INDIRECT_CACHE, LOG);
    }

    private static boolean bool(String key, boolean def) {
        return Boolean.parseBoolean(System.getProperty(key, Boolean.toString(def)));
    }

    private static int integer(String key, int def) {
        try {
            return Integer.parseInt(System.getProperty(key, Integer.toString(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double dbl(String key, double def) {
        try {
            return Double.parseDouble(System.getProperty(key, Double.toString(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}