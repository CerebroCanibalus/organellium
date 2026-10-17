// [DELTA] Lenin F0 - harness `live`: generacion NORMAL, runs cortas (2026-10-16).
package team.visceral.organellium.glue;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;

/**
 * Harness `live` - mide generacion NORMAL (demanda de jugador), NO pregen.
 *
 * <p><b>Por que existe</b> (ver {@code docs/architecture/lenin-harness.md}): el pregen agrega N
 * tickets a nivel 33 ({@code ChunkLevel.FULL_CHUNK_LEVEL}) -> nivel PLANO -> sin gradiente. Un
 * jugador real usa UN ticket a nivel {@code 31 - simulationDistance} y la propagacion
 * ({@code DistanceManager.runAllUpdates -> ticketTracker.runDistanceUpdates}) construye el
 * gradiente. Medir el ORDEN en el pregen = medir un caso degenerado justo en la variable que el
 * orden usa (lo encontro el smoke de F1.6: "nivel uniforme 31-38, nunca <31").
 *
 * <p><b>Demanda</b>: NO sintetizamos tickets. Movemos al JUGADOR real a paso de chunk (lo hace el
 * autopilot) -> vanilla corre su propio {@code PlayerTicketTracker} + ticking tracker +
 * propagacion -> fidelidad maxima. Esto cierra la trampa H1: un ticket agregado por
 * {@code DistanceManager.addTicket(TicketType, ...)} NO pasa por el ticking tracker, asi que el
 * perfil de tick no seria el real.
 *
 * <p><b>Metricas</b>: MSPT por tick (Pre -> Post), percentiles, chunks cargados, e histograma de
 * niveles. El histograma es el <b>gate G1</b>: si sale plano, el instrumento esta mal.
 *
 * <p>Sin request = jamas se arma (cero overhead: dos volatiles por tick, mismo patron que
 * {@code LightStress}).
 */
public final class LiveBenchmark {

    public static final LiveBenchmark INSTANCE = new LiveBenchmark();

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LiveBench");

    /** Radio (en chunks) sobre el que se muestrea el histograma de niveles. */
    private static final int SAMPLE_RADIUS = 12;

    /** Tope del histograma (MAX_LEVEL = 41 en 1.21.1; 64 da margen). */
    private static final int HIST_SIZE = 64;

    // ---- config ----
    /** Volatiles: el autopilot arma desde el hilo cliente, el server los lee. */
    private volatile boolean armed;
    private volatile boolean done;

    private ServerLevel level;
    private int totalTicks;

    // ---- estado del muestreo (solo hilo server) ----
    private long tickStartNanos;
    private long[] tickNanos;
    private int[] levelHistogram;
    private int samples;

    /**
     * [DELTA] Lenin F0.2: nanos BLOQUEADOS por tick (la cola medida como cantidad ACUMULABLE en
     * vez de cuantil). Ver {@link ChunkJamProbe}.
     */
    private long[] jamNanos;
    private int loadedAtStart = -1;
    private int loadedAtEnd = -1;
    /**
     * Lenin F0 (2026-10-18): MOVIMIENTO REAL del jugador. Con la guarda de flujo del autopilot
     * la caminata se autolimita a la velocidad de generacion, asi que
     * {@code (lastChunkX-firstChunkX)/elapsed} es "chunks de movimiento por segundo" = la
     * velocidad SOSTENIDA que el mundo permite. Es la metrica del objetivo (100 ch/s EN
     * MOVIMIENTO), complementaria a {@code WorldgenRate} (que mide generacion).
     */
    private int firstChunkX = Integer.MIN_VALUE;
    private int lastChunkX = Integer.MIN_VALUE;

    /**
     * CAMINATA SERVER-SIDE (2026-10-18). Por que: mover al JUGADOR CLIENTE no puede
     * autolimitarse -- la vista de tracking del server SIGUE al jugador, asi que el cliente
     * siempre tiene el chunk de mas adelante y la guarda del lado cliente nunca muerde. Medido:
     * step=1 y step=2 colapsan el server (`Can't keep up! 42 ticks behind` a los 3s, TIMEOUT de
     * 200s sin completar 400 ticks) incluso con lookahead 6.
     *
     * <p>Aca la caminata la conduce el SERVER, con la guarda sobre el ESTADO REAL del mundo: solo
     * avanza si el chunk {@code playerX + 1 + lookahead} ya tiene LevelChunk (FULL). Asi la
     * velocidad de la caminata = la velocidad REAL de generacion => el harness mide la tasa
     * MAXIMA SOSTENIDA en movimiento, sin demanda artificial.
     */
    private static final boolean SERVER_WALK =
            !"false".equals(System.getProperty("organellium.live.serverwalk", "true"));
    private static final int WALK_LOOKAHEAD = Integer.getInteger("organellium.live.lookahead", 4);

    /**
     * [DELTA] (2026-10-18) F1b.2: diseccion de fases (PregenPhaseStats/PhaseGapStats) durante el
     * run LIVE. Default FALSE porque la sonda CONTIENDE (escribe en CHMs por fase y por hilo, y su
     * costo crece con los hilos): encenderla cambia el numero que se publica. Es instrumento de
     * diagnostico - se pasa explicita en el A/B (`-Dorganellium.live.phasedissect=true`).
     */
    private static final boolean PHASE_DISSECT =
            Boolean.parseBoolean(System.getProperty("organellium.live.phasedissect", "false"));

    private int walkSteps;
    private int walkBlocked;

    /** [DELTA] (2026-10-18) F1b.3: corredor de pre-generacion por delante del jugador (default OFF). */
    private final LiveCorridor corridor = new LiveCorridor();

    /** [DELTA] (2026-10-18) F1b.4: baseline del CPU del proceso (es acumulativo desde el JVM). */
    private long cpuBaselineNanos = -1L;
    private int lastWalkChunkX = Integer.MIN_VALUE;
    private int minLevel = Integer.MAX_VALUE;
    private int maxLevel = Integer.MIN_VALUE;
    private int lastDistinctLevels;

    private LiveBenchmark() {
    }

    /**
     * Arma el muestreo. Se llama SOLO en el hilo server (via {@code server.execute}).
     *
     * @param level      el nivel a medir (overworld)
     * @param totalTicks cuantas ticks muestrear. RUN CORTA a proposito (200-600): la varianza vive
     *                   en la COLA (p95/p99), no en el promedio; runs largas la diluyen y
     *                   acumulan deriva de sesion.
     */
    public void start(ServerLevel level, int totalTicks) {
        if (this.armed || this.done) {
            LOGGER.warn("[LiveBench] ya armado/terminado; ignorando start()");
            return;
        }
        this.level = level;
        this.totalTicks = Math.max(20, totalTicks);
        this.tickNanos = new long[this.totalTicks];
        this.jamNanos = new long[this.totalTicks];
        // [DELTA] Lenin F0.2 fix2: la sonda arranca ACa. Sin esto, su `pared` incluia la carga del
        // mundo (un bloqueo de 7.18s) y el duty cycle mezclaba carga con medicion.
        ChunkJamProbe.reset();
        this.levelHistogram = new int[HIST_SIZE];
        this.samples = 0;
        this.loadedAtStart = level.getChunkSource().getLoadedChunksCount();
        this.loadedAtEnd = -1;
        this.minLevel = Integer.MAX_VALUE;
        this.maxLevel = Integer.MIN_VALUE;
        this.lastDistinctLevels = 0;
        this.tickStartNanos = 0L;
        this.armed = true;
        // Instrumento de tasa: el delta de chunks CARGADOS no sirve en regimen estacionario
        // (carga al frente, descarga atras -> delta ~0). Esto cuenta COMPLETIONS.
        team.visceral.organellium.worldgen.WorldgenRate.reset();
        this.cpuBaselineNanos = processCpuNanos();
        // [DELTA] (2026-10-18) F1b.2: DISECCION DE FASES TAMBIEN EN LIVE.
        // Por que: la metrica OBJETIVO es "ch/s en movimiento" y hasta hoy estabamos CIEGOS ahi
        // (PregenPhaseStats solo lo encendia el pregen driver). Dato que motivo el instrumento:
        // en live hay ~350 chunks entre SURFACE y FULL (SURFACE=1510, FULL=1156 en 20s) y la tasa
        // es 58 FULL/s => residencia SURFACE->FULL = 6,05 s por chunk, mientras el jugador espera
        // 78% de los ticks. El muro esta en ese tramo y no teniamos con que mirarlo.
        //
        // GATEADO (default FALSE): la sonda escribe en CHMs por fase y por hilo, o sea CONTIENDE, y
        // su costo crece con los hilos. Encenderla en la corrida de comparacion final cambiaria el
        // numero que se publica. Es un instrumento de diagnostico: se pasa explicita en el A/B.
        if (PHASE_DISSECT) {
            team.visceral.organellium.worldgen.PregenPhaseStats.getInstance().enable();
            team.visceral.organellium.worldgen.PhaseGapStats.getInstance().enable();
        }
        LOGGER.info("[LiveBench] ARMED ticks={} chunksCargadosIniciales={} phaseDissect={}",
                this.totalTicks, this.loadedAtStart, PHASE_DISSECT);
    }

    public boolean isDone() {
        return done;
    }

    public boolean isArmed() {
        return armed;
    }

    @SubscribeEvent
    public void onServerTickPre(ServerTickEvent.Pre event) {
        if (armed) {
            tickStartNanos = System.nanoTime();
        }
    }

    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        if (!armed) {
            return;
        }
        long now = System.nanoTime();
        if (tickStartNanos != 0L) {
            long dur = now - tickStartNanos;
            if (dur > 0L && samples < tickNanos.length) {
                tickNanos[samples] = dur;
            }
        }
        sampleLevels();
        // [DELTA] Lenin F0.2: la cola medida como ESPERA ACUMULABLE (no como cuantil de MSPT).
        // resetTick() SIEMPRE (aunque el probe este apagado): es lo que sanea el depth del probe.
        if (jamNanos != null && samples < jamNanos.length) {
            jamNanos[samples] = ChunkJamProbe.nanosThisTick();
        }
        ChunkJamProbe.resetTick();
        // [DELTA] (2026-10-18) F1b.3: el corredor corre ANTES de la caminata y SIN depender de ella:
        // justamente cuando la guarda de flujo BLOQUEA al jugador es cuando el pool necesita trabajo.
        corridorTick();
        serverWalk();
        samples++;
        if (samples >= totalTicks) {
            finish();
        }
    }

    /**
     * Caminata SERVER-SIDE con guarda sobre el ESTADO REAL del mundo: avanza 1 chunk en +X solo
     * si el chunk a {@code playerX + 1 + lookahead} ya es un {@code LevelChunk} (FULL). Corre en
     * el hilo server, asi que la velocidad de avance = la velocidad real de generacion.
     */
    private void serverWalk() {
        if (!SERVER_WALK || level == null || level.players().isEmpty()) {
            return;
        }
        var p = level.players().get(0);
        int cx = p.chunkPosition().x;
        int cz = p.chunkPosition().z;
        if (lastWalkChunkX == Integer.MIN_VALUE) {
            lastWalkChunkX = cx;
        }
        int targetX = cx + 1;
        if (level.getChunkSource().getChunkNow(targetX + WALK_LOOKAHEAD, cz) != null) {
            p.connection.teleport(targetX * 16.0 + 8.0, p.getY(), p.getZ(), p.getYRot(), p.getXRot());
            walkSteps++;
        } else {
            walkBlocked++;
        }
    }

    /**
     * [DELTA] (2026-10-18) F1b.4: CPU acumulado del PROCESO en nanos (todos los hilos del JVM).
     * Acumulativo desde el arranque del JVM => usar SIEMPRE el delta contra el baseline de start().
     */
    private static long processCpuNanos() {
        try {
            return ((com.sun.management.OperatingSystemMXBean) java.lang.management
                    .ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * [DELTA] (2026-10-18) F1b.3: un paso del corredor de pre-generacion por delante del jugador.
     * Corre en el hilo del servidor (ticket-safe). No-op si `organellium.live.corridor` esta OFF.
     */
    private void corridorTick() {
        if (!LiveCorridor.enabled() || level == null || level.players().isEmpty()) {
            return;
        }
        var p = level.players().get(0);
        corridor.tick(level, p.chunkPosition().x, p.chunkPosition().z);
    }

    /**
     * Histograma de niveles alrededor del jugador SERVER-SIDE (el centro de demanda real).
     * Lee {@code ChunkHolder.getTicketLevel()} de los holders visibles.
     */
    private void sampleLevels() {
        if (level == null || level.players().isEmpty()) {
            return;
        }
        ChunkPos center = level.players().get(0).chunkPosition();
        if (firstChunkX == Integer.MIN_VALUE) {
            firstChunkX = center.x;
        }
        lastChunkX = center.x;
        var chunkMap = level.getChunkSource().chunkMap;
        for (int dx = -SAMPLE_RADIUS; dx <= SAMPLE_RADIUS; dx++) {
            for (int dz = -SAMPLE_RADIUS; dz <= SAMPLE_RADIUS; dz++) {
                var holder = chunkMap.getVisibleChunkIfPresent(
                        ChunkPos.asLong(center.x + dx, center.z + dz));
                if (holder == null) {
                    continue;
                }
                int lvl = holder.getTicketLevel();
                if (lvl >= 0 && lvl < levelHistogram.length) {
                    levelHistogram[lvl]++;
                    if (lvl < minLevel) {
                        minLevel = lvl;
                    }
                    if (lvl > maxLevel) {
                        maxLevel = lvl;
                    }
                }
            }
        }
    }

    private void finish() {
        loadedAtEnd = level.getChunkSource().getLoadedChunksCount();
        armed = false;
        done = true;
        LOGGER.info("[LiveBench] DONE\n{}", report());
        // [DELTA] (2026-10-18) F1b.4: medidor GLOBAL de trabajo (inmune a los puntos ciegos del
        // harness: la tabla `phases:` mide DESPACHO). cores_avg = cpu del proceso / pared.
        try {
            long cpuNanos = processCpuNanos() - Math.max(cpuBaselineNanos, 0L);
            double wall = Math.max(team.visceral.organellium.worldgen.WorldgenRate.elapsedSec(), 1e-9);
            int full = (int) team.visceral.organellium.worldgen.WorldgenRate.countOf(
                    net.minecraft.world.level.chunk.status.ChunkStatus.FULL.getIndex());
            LOGGER.info("[ProcessCpu] cpu_s={} wall_s={} cores_avg={} cpuPerChunkMs={} nucleos_logicos={}"
                            + "  <- DELTA desde el arranque del run live",
                    String.format(java.util.Locale.ROOT, "%.1f", cpuNanos / 1e9),
                    String.format(java.util.Locale.ROOT, "%.2f", wall),
                    String.format(java.util.Locale.ROOT, "%.2f", cpuNanos / 1e9 / wall),
                    String.format(java.util.Locale.ROOT, "%.1f", cpuNanos / 1e6 / Math.max(full, 1)),
                    Runtime.getRuntime().availableProcessors());
        } catch (Throwable t) {
            LOGGER.info("[ProcessCpu] no disponible: {}", t.toString());
        }
        // [DELTA] (2026-10-18) F1b.3: reporte del corredor + liberacion de sus tickets.
        corridor.logReport();
        corridor.clear(level);
        // Tasa real de generacion (chunks/s). Linea de MAQUINA, la parsea el A/B.
        team.visceral.organellium.worldgen.WorldgenRate.stop();
        LOGGER.info("{}", team.visceral.organellium.worldgen.WorldgenRate.report());
        // [DELTA] (2026-10-18) F1b.2: la diseccion de fases en LIVE (ver el enable() en start()).
        // `chunks` = completions de FULL (la unidad comparable con el pregen).
        if (PHASE_DISSECT) {
            long wallNanos = (long) (team.visceral.organellium.worldgen.WorldgenRate.elapsedSec() * 1e9);
            int full = (int) team.visceral.organellium.worldgen.WorldgenRate.countOf(
                    net.minecraft.world.level.chunk.status.ChunkStatus.FULL.getIndex());
            try {
                for (String line : team.visceral.organellium.worldgen.PregenPhaseStats.getInstance()
                        .dissection(wallNanos, full).split("\n")) {
                    LOGGER.info(line);
                }
                for (String line : team.visceral.organellium.worldgen.PhaseGapStats.getInstance()
                        .report(full).split("\n")) {
                    LOGGER.info(line);
                }
            } finally {
                team.visceral.organellium.worldgen.PregenPhaseStats.getInstance().disable();
                team.visceral.organellium.worldgen.PhaseGapStats.getInstance().disable();
            }
        }
        // MOVIMIENTO: cuantos chunks avanzo el jugador por segundo (con la guarda de flujo la
        // caminata se autolimita al mundo, asi que esto ES la velocidad sostenida permitida).
        if (SERVER_WALK) {
            double sec = Math.max(team.visceral.organellium.worldgen.WorldgenRate.elapsedSec(), 1e-9);
            LOGGER.info(String.format(java.util.Locale.ROOT,
                    "[LiveMove] serverwalk pasos=%d bloqueados=%d en %.2fs = %.2f chunksPerSec de"
                            + " MOVIMIENTO (lookahead=%d)",
                    walkSteps, walkBlocked, sec, walkSteps / sec, WALK_LOOKAHEAD));
        } else if (firstChunkX != Integer.MIN_VALUE && lastChunkX != Integer.MIN_VALUE) {
            double sec = Math.max(team.visceral.organellium.worldgen.WorldgenRate.elapsedSec(), 1e-9);
            int moved = lastChunkX - firstChunkX;
            LOGGER.info(String.format(java.util.Locale.ROOT,
                    "[LiveMove] chunkX %d -> %d (+%d) en %.2fs = %.2f chunksPerSec de MOVIMIENTO"
                            + " | caminata bloqueada %d ticks",
                    firstChunkX, lastChunkX, moved, sec, moved / sec,
                    team.visceral.organellium.glue.BenchmarkAutoPilot.getInstance().liveWalkBlockedTicks()));
        }
        // [DELTA] Lenin F0.2: la cola del bloqueo y DONDE se produce. Va como linea APARTE a
        // proposito: la linea de maquina (la que parsea el A/B) queda intacta.
        if (jamNanos != null) {
            int jn = Math.min(samples, jamNanos.length);
            long[] js = Arrays.copyOf(jamNanos, jn);
            Arrays.sort(js);
            LOGGER.info(String.format(java.util.Locale.ROOT,
                    "[LiveBench] jam (bloqueo hilo server, ms): p50=%.2f p95=%.2f p99=%.2f max=%.2f",
                    pct(js, 50.0), pct(js, 95.0), pct(js, 99.0), maxMs(js)));
        }
        String panel = ChunkJamProbe.report();
        if (panel != null) {
            LOGGER.info("{}", panel);
        }
    }

    /** Reporte final: percentiles de MSPT, chunks, y el gate G1 del gradiente. */
    public String report() {
        if (tickNanos == null) {
            return "[LiveBench] (sin datos)";
        }
        int n = Math.min(samples, tickNanos.length);
        long[] sorted = Arrays.copyOf(tickNanos, n);
        Arrays.sort(sorted);
        int distinct = countDistinctLevels();
        this.lastDistinctLevels = distinct;
        // El conteo va SIEMPRE en el string: el parser del A/B lo extrae con \((\d+)\).
        String gate = distinct >= 2
                ? "GRADIENTE OK (" + distinct + " niveles)"
                : "PLANO (" + distinct + " nivel) -> INSTRUMENTO INVALIDO";
        // Locale.ROOT: con locale es_* el separador decimal seria ',' y romperia el parser del
        // driver A/B (regex [\d.]+). Este reporte es un FORMATO DE MAQUINA, no de usuario.
        return String.format(java.util.Locale.ROOT,
                "[LiveBench] ticks=%d mspt p50=%.2f p95=%.2f p99=%.2f max=%.2f | chunks %d -> %d (+%d)"
                        + " | niveles %d..%d | %s | hist=%s",
                n, pct(sorted, 50.0), pct(sorted, 95.0), pct(sorted, 99.0), maxMs(sorted),
                loadedAtStart, loadedAtEnd, loadedAtEnd - loadedAtStart,
                minLevel == Integer.MAX_VALUE ? -1 : minLevel,
                maxLevel == Integer.MIN_VALUE ? -1 : maxLevel,
                gate, histogramString());
    }

    /** Percentil en milisegundos sobre el array YA ordenado. */
    private static double pct(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.round(p / 100.0 * (sorted.length - 1));
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx] / 1_000_000.0;
    }

    private static double maxMs(long[] sorted) {
        return sorted.length == 0 ? 0.0 : sorted[sorted.length - 1] / 1_000_000.0;
    }

    private int countDistinctLevels() {
        int c = 0;
        for (int v : levelHistogram) {
            if (v > 0) {
                c++;
            }
        }
        return c;
    }

    /** Histograma compacto: solo los buckets no vacios, "nivel:cuenta". */
    private String histogramString() {
        StringBuilder sb = new StringBuilder();
        for (int lvl = 0; lvl < levelHistogram.length; lvl++) {
            int c = levelHistogram[lvl];
            if (c == 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(lvl).append(':').append(c);
        }
        return sb.length() == 0 ? "(vacio)" : sb.toString();
    }

    /** Para el autopilot: cuantos niveles distintos vio (gate G1). */
    public int distinctLevels() {
        return lastDistinctLevels;
    }
}
