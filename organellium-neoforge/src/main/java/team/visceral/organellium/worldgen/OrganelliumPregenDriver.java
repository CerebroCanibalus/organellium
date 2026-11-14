// [DELTA] Organellium (2026-09-19) - Module: neoforge
package team.visceral.organellium.worldgen;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.lighting.LightEngine;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pregen driver (FASE D / "distant view"): generates a chunk view LARGER than the
 * vanilla 32-chunk cap.
 *
 * <h2>Por que existe</h2>
 * <p>Vanilla limita la view distance a 32 chunks y solo genera chunks alrededor de
 * un ticket de jugador. Para medir - y mas adelante servir - una vista distante
 * (hasta {@link #MAX_RADIUS} = 128) el servidor necesita un driver de generacion
 * independiente del jugador. Ese es este driver.</p>
 *
 * <h2>Por que ventana acotada y NO un flood plano (aprendido a golpes 2026-09-19)</h2>
 * <p>La primera version metia un ticket nivel 33 (FULL) por chunk para TODA el area
 * de golpe. Eso parecia lo natural, pero vanilla {@code ChunkGenerationTask} NO
 * escala asi:</p>
 * <pre>
 *   scheduleLayer(status):
 *     for x in [pos-r .. pos+r]:            // r = radio acumulado de la capa
 *       for z in [...]:
 *         scheduleChunkInLayer(status, cache.get(x,z));   // applyStep POR VECINO
 * </pre>
 * <p>Cada tarea ejecuta su capa sobre todo el vecindario y <b>queda esperando los
 * futures de vecinos que a su vez esperan</b>. Con un nivel plano (todos 33) no hay
 * direccion: el fan-out es O(N*r^2) y el trabajo se multiplica. Vanilla evita esto
 * con el <b>gradiente</b> del ticket de jugador (nivel = 26 + distancia): los chunks
 * internos terminan antes y ya estan listos cuando los externos los necesitan.</p>
 * <p>Medido: radio 4 (81 chunks, ~81 en vuelo) = 65 chunks/s; radio 32 con 4096 en
 * vuelo = 1.6 chunks/s (los 11 Worker-Main quemaban 374s de CPU para 90 chunks).</p>
 * <p>Fix: mantener solo {@link #MAX_INFLIGHT} chunks vivos a la vez y liberar el
 * ticket en cuanto alcanzan FULL. El vecindario del chunk recien completado queda
 * sostenido por la propagacion de sus vecinos aun en vuelo (mismo nivel de status
 * que necesitan), asi que no se descarga ni regenera: la ventana avanza como un
 * frente de onda y la memoria queda O(ventana) en vez de O(radio^2).</p>
 *
 * <h2>Metrica</h2>
 * <p>{@code chunksPerSec} = chunks que alcanzaron FULL / segundos. Es THROUGHPUT
 * (multiplayer-first), no latencia single-chunk.</p>
 *
 * <p>Kill switch: {@link #stop()} libera los tickets vivos. El driver nunca corre
 * solo; lo arrancan {@code /organellium pregen <radius>} o el autopilot del harness
 * ({@code mode=pregen}).</p>
 */
public final class OrganelliumPregenDriver {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Pregen");
    private static final OrganelliumPregenDriver INSTANCE = new OrganelliumPregenDriver();

    /**
     * Ticket propio (NO {@code TicketType.FORCED}): evita solaparse con `/forceload`
     * (que usa nivel 31 = ENTITY_TICKING). Nivel 33 = FULL sin ticking: worldgen puro,
     * sin simulacion de bloques/entidades.
     */
    private static final TicketType<ChunkPos> PREGEN_TICKET =
            TicketType.create("organellium_pregen", Comparator.comparingLong(ChunkPos::toLong));

    /** Hard cap: la vista mas grande que el driver genera. */
    public static final int MAX_RADIUS = 128;
    /**
     * Chunks con ticket vivo a la vez. Calibrado contra la explosion O(N*r^2) de
     * {@code ChunkGenerationTask}: con ~100 en vuelo el frente de onda se comporta
     * como un pregen normal (decenas de chunks/s); con miles, colapsa a ~1.6 ch/s.
     *
     * <p><b>E1 (2026-10-06, deshardcodeado)</b>: flag {@code organellium.pregen.window}
     * (default 128 = valor calibrado, clamp 32..4096). Motivo: el diagnostico de
     * paralelismo midio que un chunk espera el 98.5% de su residencia (1.57s en la
     * ventana vs 23ms de trabajo efectivo) y la ventana 11x11 con fanout=11 de la
     * piramide avanza casi lockstep. El A/B 128 vs 256 mide si el ancho del frente
     * de onda es el pacer.</p>
     */
    private static final int MAX_INFLIGHT = Math.max(32, Math.min(4096,
            Integer.getInteger("organellium.pregen.window", 128)));
    /**
     * E2b (2026-10-06): ventana ADAPTATIVA. Sonda de escalera (base*2, base*4,
     * base/2) en intervalos de {@link #PROBE_NANOS} con veto de heap (&lt;=78%)
     * y minimo 60 chunks por sonda; queda en el mejor candidato factible (con
     * margen +4% para mover el best, porque el ruido entre sondas es ~4-5 ch/s).
     * Motivo: E1 midio el optimum en 256 para ESTE hardware (6 cores/4G); otra
     * maquina tiene otro optimum y el tunel debe encontrarlo solo.
     */
    private static final boolean WINDOW_AUTO =
            Boolean.getBoolean("organellium.pregen.window.auto");

    /**
     * L1 (muro de luz): purga activa del carril liberado. Al quitar nuestro ticket,
     * vanilla sube el nivel del chunk a MAX_LEVEL+1 UNA VEZ y {@code getComputedLevel}
     * lo tira de vuelta a <=MAX_LEVEL con los niveles stale de sus vecinos; nadie
     * re-dispara la recomputa -> el chunk queda cargado para siempre -> luz/chunks
     * O(area) -> OOM en radio 64 (medido: 0 descargas mid-run, light 207K secciones).
     * Default ON desde 2026-10-07 (gate PASSED en el ledger: radio 64 sin OOM).
     *
     * <p><b>[DELTA] 2026-10-20 - default = TRUE (el del Gradle)</b>: declaraba
     * {@code Boolean.getBoolean(...)} (ausente = FALSE) mientras el Gradle lo reenviaba con
     * {@code getOrElse("true")} ⇒ en el JAR INSTALADO la purga quedaba OFF. El default vive en
     * el CODIGO; el Gradle solo reenvia con {@code orNull}.
     * Auditoria: {@code scripts/audit_flag_defaults.py}.</p>
     */
    private static final boolean PURGE =
            Boolean.parseBoolean(System.getProperty("organellium.pregen.purge", "true"));

    /** Re-disparos de recomputa por tick (cada uno = un checkEdge del grafo de niveles). */
    private static final int PURGE_BUDGET = 4096;

    /**
     * Radio que la vista del jugador pinnea permanentemente: PLAYER tickets (nivel 31)
     * cubren |x|,|z| <= 8 y cada uno alcanza +10 (41 - 31) -> cheb <= 18 jamas se
     * descarga con el jugador ahi. Purgar esos indices solo desperdicia presupuesto.
     */
    private static final int VIEW_PIN_CHEB = 18;
    /**
     * [DELTA] (2026-10-29) EL GOBERNADOR DEL PREGEN. Por defecto PASIVO: gotea, cede al live y usa
     * ventana minima. Se declara ANTES de `windowLimit` porque los inicializadores de campo corren
     * en orden de declaracion y ese lee `ventana()`. Ver `PregenPace`. (o_-)
     */
    private final PregenPace gobernador = PregenPace.desdePropiedades();

    /** Ventana efectiva: la sonda la mueve con auto; si no, la del perfil del gobernador. */
    private volatile int windowLimit = gobernador.ventana();
    /** [DELTA] ADR-0019 W1.2: radio del anillo de dependencias que el driver ticketea+ofrece. */
    private static final int RING =
            Math.max(0, Math.min(6, Integer.getInteger("organellium.paseo.ring", 4)));
    private static final int RING_TARGET_IDX = net.minecraft.world.level.chunk.status.ChunkStatus
            .getStatusList().indexOf(
                    net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
    private static final net.minecraft.server.level.TicketType<net.minecraft.util.Unit>
            PASEO_ANILLO_TICKET = net.minecraft.server.level.TicketType
                    .create("organellium-paseo-anillo", (a, b) -> 0);
    private final java.util.Set<Long> anilloVistos =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private int anilloTickets;
    private int nivelAnilloMuestra = -99;
    /** Duracion de cada sonda de ventana (WALL clock: la TPS varia con carga). */
    private static final long PROBE_NANOS =
            Integer.getInteger("organellium.pregen.window.probeSec", 10) * 1_000_000_000L;
    /**
     * Calentamiento: las primeras segundas (JIT + chunks faciles del centro)
     * ensucian la sonda BASE y sesgan toda la escalera - E2b midio base=55.1
     * contra un real ~65-70. Las sondas no arrancan hasta pasado esto.
     */
    private static final long PROBE_WARMUP_NANOS =
            Integer.getInteger("organellium.pregen.window.warmupSec", 10) * 1_000_000_000L;
    /** Heap maximo aceptable para ensayar ventanas grandes (veto de la sonda). */
    private static final double PROBE_HEAP_PCT = 0.78;
    /** Tick del log de progreso (20 ticks = 1s @ 20 TPS). */
    private static final int LOG_INTERVAL_TICKS = 20;

    // --- Estado de la sonda (solo con WINDOW_AUTO) ---
    private long probeStartNanos;
    private int probeStartCompleted;
    private int probeSeq;
    private double probeBestRate = -1.0;
    private int probeBestWindow = MAX_INFLIGHT;
    private boolean probeFinalized;

    // --- E3 spike (2026-10-06): prewarm de SS por delante del frente ---
    /**
     * E3 spike (2026-10-06): exige {@code STRUCTURE_STARTS} por delante del
     * frente. Screening: D(SS->SR) 26939.7 -> 14576.9 ms (-46%), GAP-SUM -46%,
     * 0 errores (ver ledger E3). Valores:
     * <ul>
     *   <li>{@code off} (default) - sin prewarm;</li>
     *   <li>{@code ahead} / {@code true} - FANOUT anillos por delante del
     *       frente (demandados a medida que avanza);</li>
     *   <li>{@code all} - TODO el cuadrado (MAX_RADIUS+FANOUT) exigido a SS
     *       en el primer tick: maxima anticipacion (memoria: ~7.5k chunks
     *       retenidos a nivel 44).</li>
     * </ul>
     * El ticket es NUESTRO (PREGEN_TICKET, sin timeout) al nivel
     * {@code ChunkLevel.byStatus(SS)} (=44 en 1.21.1) - el mismo nivel del
     * UNKNOWN de vanilla pero SIN expirar (evita cancel/retry de 1 tick).
     * Al entrar el anillo a la ventana (ticket nivel 33 = mas fuerte) se
     * libera el nuestro. Kill switch: flag default OFF.
     */
    private static final String SS_PREWARM = System.getProperty("organellium.pregen.sswarm", "off");

    private static boolean sswarmEnabled() {
        return !"off".equals(SS_PREWARM) && !"false".equals(SS_PREWARM);
    }
    /** Radio Chebyshev maximo ya demandado (monotonico, sin zigzag). */
    private int prewarmFrontier;
    /** Nivel crudo del ticket prewarm (lazy: ChunkLevel.byStatus(SS)). */
    private int prewarmSsLevel = -1;
    /** Anillos vivos: radio -&gt; posiciones (insercion = radio creciente). */
    private final java.util.LinkedHashMap<Integer, java.util.HashSet<Long>> prewarmRings =
            new java.util.LinkedHashMap<>();

    public static OrganelliumPregenDriver getInstance() {
        return INSTANCE;
    }

    private volatile boolean active;
    private volatile boolean done;
    private volatile int radius;
    private volatile int total;
    private volatile int completed;
    private volatile int admitted;

    /**
     * [DELTA] (2026-10-18) F1b.4 fix: baseline del CPU del PROCESO al arrancar el pregen.
     * `getProcessCpuTime()` es ACUMULATIVO desde el arranque del JVM (incluye el boot): sin baseline
     * la primera medicion dio cores_avg=26.9 sobre 12 nucleos logicos = imposible. El delta es lo
     * que vale (y es el numero que decide la estrategia: saturado vs ocioso).
     */
    private long cpuBaselineNanos = -1L;
    private volatile long startNanos;
    private volatile long endNanos;
    private volatile double chunksPerSec;

    private ServerLevel level;

    // [DELTA] (2026-10-30) UN PREGEN NO SIMULA, GENERA. Ver `docs/plans/lod-voxy.md` §7.1.
    // MEDIDO: 14.597.768 llamadas a `Level.getChunk(x,z)` en 289 chunks, 72 % de `FlowingFluid` y
    // 8 % de `LeavesBlock`, cero del render. El servidor se ahogaba simulando agua y hojas de chunks
    // recien generados (TPS 4,2 con MSPT 21,7). (x_x)
    private static final int DRENAJE_CADA = Math.max(1, Integer.getInteger("organellium.pregen.drenaje", 1));
    private int radioDrenaje = 32;
    private int ticksDesdeDrenaje;
    private Integer randomTickAntes;
    private long ticksDrenadosBloque;
    private long ticksDrenadosFluido;
    private List<ChunkPos> targets = List.of();
    /** rings[k] = chunks a distancia Chebyshev k del cuadrado (k=1..), ticket nivel 33+k. */
    private List<List<ChunkPos>> marginRings = List.of();

    private int marginTotal() {
        int n = 0;
        for (List<ChunkPos> ring : marginRings) {
            n += ring.size();
        }
        return n;
    }
    /** Indices de targets admitidos que aun NO alcanzaron FULL (swap-remove O(1)). */
    private int[] remainingIdx = new int[0];
    /** Indices de targets liberados pendientes de purga (solo con PURGE). */
    private int[] purgeIdx = new int[0];
    private int purgeCount = 0;
    private int remainingCount;
    private int ticksSinceLog;

    private OrganelliumPregenDriver() {
    }

    public boolean isActive() {
        return active;
    }

    /** True una vez que el run llego a 100% (hasta el siguiente start/stop). */
    public boolean isDone() {
        return done;
    }

    public int radius() {
        return radius;
    }

    public int total() {
        return total;
    }

    public int generated() {
        return completed;
    }

    public double chunksPerSec() {
        return chunksPerSec;
    }

    /** Arranca un run en {@code level} con radio Chebyshev en [1, {@link #MAX_RADIUS}]. */
    public synchronized boolean start(ServerLevel level, int requestedRadius) {
        if (active) {
            return false;
        }
        int r = Math.max(1, Math.min(MAX_RADIUS, requestedRadius));
        this.level = level;
        this.radius = r;
        this.targets = buildTargets(r);
        this.total = this.targets.size();
        // [DELTA] (2026-10-27) S3-g MARGEN DE DEPENDENCIAS: el wait-set de hoy probo que los
        // blockers viejos (PADRE_HECHO con sin-task) son los chunks del ANILLO EXTERIOR al
        // cuadrado del bench: las visitas de cuadrado (r=1..3) los necesitan pero nunca se
        // admiten -> nadie empuja sus cadenas -> el borde entero espera la visita lenta.
        // El margen los admite PERMANENTES (fuera de la ventana, nunca completan el objetivo
        // de conteo): cada blocker pasa a tener task propia y su ola se auto-empuja.
        // Flag `organellium.pregen.margin` (anillo extra; default 0 = vanilla del bench).
        this.marginRings = buildMargin(r, Integer.getInteger("organellium.pregen.margin", 0));
        if (this.marginTotal() > 0) {
            // La escalera: ring +k recibe nivel 33+k = el status que el paso FULL exige al
            // radio k (ChunkLevel.generationStatus(level)=accDep.get(level-33)). ⊘FULL-cap
            // (zombis con cancel-storm, medido: 14.2 ch/s) y ⊘ nivel plano 35 (no cubria el
            // FEATURES@r1 del interior, medido: gap sin tocar).
            net.minecraft.server.level.DistanceManager dm =
                    level.getChunkSource().chunkMap.getDistanceManager();
            for (int k = 1; k < this.marginRings.size(); k++) {
                int ticketLevel = 33 + k;
                for (ChunkPos p : this.marginRings.get(k)) {
                    dm.addTicket(PREGEN_TICKET, p, ticketLevel, p);
                }
            }
            LOGGER.info("[Pregen] margen escalonado: {} chunks anillos r+1..r+{} niveles 34..{} "
                    + "(ring1={} ring2={} ring3={})",
                    this.marginTotal(), this.marginRings.size() - 1,
                    32 + this.marginRings.size(),
                    this.marginRings.get(1).size(),
                    this.marginRings.size() > 2 ? this.marginRings.get(2).size() : 0,
                    this.marginRings.size() > 3 ? this.marginRings.get(3).size() : 0);
        }
        this.remainingIdx = new int[this.total];
        this.purgeIdx = new int[this.total];
        this.purgeCount = 0;
        this.remainingCount = 0;
        this.completed = 0;
        this.admitted = 0;
        this.ticksSinceLog = 0;
        this.startNanos = System.nanoTime();
        this.cpuBaselineNanos = processCpuNanos();
        this.endNanos = 0L;
        this.chunksPerSec = 0.0;
        this.done = false;
        this.active = true;
        // Arranca la diseccion por fase (count+total, hojas sin doble conteo).
        PregenPhaseStats.getInstance().enable();
        PhaseGapStats.getInstance().enable();
        ChunkDispatchStats.getInstance().enable();
        // W4.0 sonda de luz: limpia contadores de la sesion. Solo con el flag ON
        // (con OFF los mixins gateados ni se aplicaron y nada se acumula).
        if (team.visceral.organellium.worldgen.light.LightUpdateStats.isEnabled()) {
            team.visceral.organellium.worldgen.light.LightUpdateStats.reset();
        }
        // ORACULO: arma el libro mayor sobre la ventana observada. SOLO observa (no agrega
        // tickets ni cambia el comportamiento); no-op si el flag esta OFF.
        ChunkOracle.arm(level, this.targets);
        // Estado de la sonda de ventana adaptativa (E2b).
        windowLimit = MAX_INFLIGHT;
        probeStartNanos = 0L;
        probeStartCompleted = 0;
        probeSeq = 0;
        probeBestRate = -1.0;
        probeBestWindow = MAX_INFLIGHT;
        probeFinalized = false;
        // E3: estado del prewarm de SS.
        prewarmFrontier = 0;
        prewarmRings.clear();
        anilloVistos.clear(); // S3-W1.2: el registro de anillos es por corrida
        if (sswarmEnabled() && prewarmSsLevel < 0) {
            prewarmSsLevel = net.minecraft.server.level.ChunkLevel.byStatus(
                    net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
        }
        // [DELTA] (2026-10-27) S3-f: override de SIMULATION DISTANCE para la corrida. El
        // waitset de hoy probo que el muro es el near/far vanilla: los completados se congelan
        // en EXACTAMENTE (2*sim+1)^2 (sim=5 -> 121 clavados en window 512 y 4096) porque todo
        // lo "far" llega throttled por distance. Flag `organellium.pregen.simdist` (<=0 = no
        // tocar, default). (⌒‿⌒)
        int simOverride = Integer.getInteger("organellium.pregen.simdist", 0);
        if (simOverride > 0) {
            level.getServer().getPlayerList().setSimulationDistance(simOverride);
            LOGGER.info("[Pregen] simulationDistance override = {}", simOverride);
        }
        // [DELTA] (2026-10-27) ADR-0019: el PASEADOR arranca con el run (flag OFF = el hilo ni
        // nace; ⊘ server thread - hilo daemon propio clase-worker).
        team.visceral.organellium.worldgen.paseo.OrganelliumPaseador.arrancar(
                level.getChunkSource().chunkMap,
                level.getChunkSource().chunkMap.getDistanceManager(), level);
        team.visceral.organellium.worldgen.pastor.PastorPuente.arrancar(level); // [DELTA] ADR-0020 pastor (o_o)
        // [DELTA] (2026-10-28) ADR-0021: campana de CAPAS (barrera global por status). Da la
        // concurrencia masiva que exige L14; no-op con la bandera apagada. (o_O)
        team.visceral.organellium.worldgen.pastor.PastorPuente.oleada(level, radius, 5);
        // [DELTA] (2026-10-30) ANTES de empezar: un pregen no simula. Ver `apagarSimulacion`. (x_x)
        apagarSimulacion(level, r);
        Runtime rt = Runtime.getRuntime();
        LOGGER.info("[Pregen] START radius={} total={} chunks (Chebyshev view; vanilla cap 32) "
                        + "window={} auto={} prewarm={} heap={}/{}MB",
                r, this.total, windowLimit, WINDOW_AUTO, SS_PREWARM,
                (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L),
                rt.maxMemory() / (1024L * 1024L));
        // [DELTA] ADR-0019: nivel real de la escalera del anillo (44? 43? lo dice el vendor).
        LOGGER.info("[Pregen] paseo anillo: radio={} targetIdx={} nivelAnillo={} maxLevel={}",
                RING, RING_TARGET_IDX,
                net.minecraft.server.level.ChunkLevel.byStatus(
                        net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS),
                net.minecraft.server.level.ChunkLevel.MAX_LEVEL);
        return true;
    }

    /**
     * [DELTA] (2026-10-30) Apaga la SIMULACION durante el pregen.
     *
     * <p>Un pregen tiene que generar chunks, no jugarlos. La simulacion (fluidos, hojas, fuego,
     * mobs, enredaderas) no aporta nada al chunk generado y cuesta el tick entero: medido, 14,6 M
     * de `getChunk` con 72 % de `FlowingFluid`. Las reglas se guardan para devolverlas al parar.
     * (x_x)</p>
     */
    private void apagarSimulacion(ServerLevel lvl, int radioChunks) {
        this.radioDrenaje = Math.max(4, radioChunks);

        try {
            var reglas = lvl.getGameRules();
            var servidor = lvl.getServer();

            this.randomTickAntes = reglas.getInt(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING).set(0, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DOFIRETICK).set(false, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DOMOBSPAWNING).set(false, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DO_VINES_SPREAD).set(false, servidor);

            drenar(lvl);
            LOGGER.info("[Pregen] SIMULACION OFF: randomTickSpeed {}->0, fuego/mobs/enredaderas off",
                    this.randomTickAntes);
        } catch (Throwable t) {
            LOGGER.warn("[Pregen] no se pudo apagar la simulacion: {}", t.toString());
        }
    }

    /**
     * Vacia los ticks PROGRAMADOS (bloque y fluido) del area del pregen.
     *
     * <p>`randomTickSpeed=0` mata los ticks aleatorios, pero los fluidos no son aleatorios: se
     * PROGRAMAN al colocar agua junto a aire durante la generacion. Sin drenarlos, el servidor se
     * pasa el tick propagando flujo. Se drena cada {@link #DRENAJE_CADA} ticks, que es barato
     * (una consulta por area) y suficiente. (o_-)</p>
     */
    private void drenar(ServerLevel lvl) {
        try {
            int b = this.radioDrenaje * 16 + 32;
            var caja = new net.minecraft.world.level.levelgen.structure.BoundingBox(
                    -b, lvl.getMinBuildHeight(), -b,
                    b, lvl.getMaxBuildHeight(), b);

            int bloque = lvl.getBlockTicks().count();
            int fluido = lvl.getFluidTicks().count();

            lvl.getBlockTicks().clearArea(caja);
            lvl.getFluidTicks().clearArea(caja);

            this.ticksDrenadosBloque += bloque;
            this.ticksDrenadosFluido += fluido;
        } catch (Throwable t) {
            LOGGER.warn("[Pregen] drenaje fallo: {}", t.toString());
        }
    }

    /** Devuelve la simulacion a como estaba. Se llama desde `stop()`. */
    private void restaurarSimulacion(ServerLevel lvl) {
        if (this.randomTickAntes == null) {
            return;
        }

        try {
            var reglas = lvl.getGameRules();
            var servidor = lvl.getServer();

            reglas.getRule(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING).set(this.randomTickAntes, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DOFIRETICK).set(true, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DOMOBSPAWNING).set(true, servidor);
            reglas.getRule(net.minecraft.world.level.GameRules.RULE_DO_VINES_SPREAD).set(true, servidor);
            this.randomTickAntes = null;
            LOGGER.info("[Pregen] simulacion restaurada; ticks drenados en total: bloque={} fluido={}",
                    this.ticksDrenadosBloque, this.ticksDrenadosFluido);
        } catch (Throwable t) {
            LOGGER.warn("[Pregen] no se pudo restaurar la simulacion: {}", t.toString());
        }
    }

    /** Cancela el run y libera todos los tickets vivos. */
    public synchronized void stop() {
        // [DELTA] (2026-10-30) Devolver la simulacion a como estaba: el pregen no puede dejar el
        // mundo con randomTickSpeed=0 ni con los mobs apagados. (x_x)
        if (this.level != null) {
            restaurarSimulacion(this.level);
        }

        int released = 0;
        if (level != null) {
            for (int i = 0; i < remainingCount; i++) {
                ChunkPos p = targets.get(remainingIdx[i]);
                level.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
                released++;
            }
        }
        LOGGER.info("[Pregen] STOP (released {} tickets, completed {}/{})", released, completed, total);
        // [DELTA] (2026-10-28) F0-bis: informe FINAL del censo de features. El periodico salta cada
        // 20 s, y un pregen de 60 s puede terminar entre dos => sin esta linea la corrida se queda
        // sin respuesta y el dato se pierde. (o_-)
        if (FeaturesCenso.ON) {
            FeaturesCenso.informe();
        }
        // [DELTA] ADR-0019: el paseo tambien se para aqui (cancel del run).
        team.visceral.organellium.worldgen.paseo.OrganelliumPaseador.parar();
        team.visceral.organellium.worldgen.pastor.PastorPuente.parar(); // [DELTA] ADR-0020 pastor (u_u)
        // [DELTA] ADR-0019 W1.2: liberar los tickets del anillo (⊘ huerfanos tras cancel).
        if (level != null && !anilloVistos.isEmpty()) {
            int nivelAnillo = net.minecraft.server.level.ChunkLevel.byStatus(
                    net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
            var dmAnillo = level.getChunkSource().chunkMap.getDistanceManager();
            for (long rk : anilloVistos) {
                try {
                    dmAnillo.removeTicket(PASEO_ANILLO_TICKET, new ChunkPos(rk), nivelAnillo,
                            net.minecraft.util.Unit.INSTANCE);
                } catch (Throwable t) {
                    break; // ⊘ romper el cancel por la limpieza
                }
            }
        }
        anilloVistos.clear();
        // S3-g-2: el margen escalonado se libera con SU nivel de anillo (removeTicket empareja
        // por (type,level,key); ⊘ tickets huerfanos).
        if (!marginRings.isEmpty()) {
            net.minecraft.server.level.DistanceManager dm =
                    level != null ? level.getChunkSource().chunkMap.getDistanceManager() : null;
            if (dm != null) {
                for (int k = 1; k < marginRings.size(); k++) {
                    int ticketLevel = 33 + k;
                    for (ChunkPos p : marginRings.get(k)) {
                        dm.removeTicket(PREGEN_TICKET, p, ticketLevel, p);
                    }
                }
            }
        }
        marginRings = List.of();
        PregenPhaseStats.getInstance().disable();
        PhaseGapStats.getInstance().disable();
        ChunkDispatchStats.getInstance().disable();
        // E3: libera los anillos de prewarm que queden vivos.
        releaseAllPrewarm();
        active = false;
        done = false;
        targets = List.of();
        remainingIdx = new int[0];
        remainingCount = 0;
        purgeIdx = new int[0];
        purgeCount = 0;
        admitted = 0;
        completed = 0;
        total = 0;
    }

    /**
     * [DELTA] (2026-10-27) S3-a LA BOMBA del despacho (orden del General: el scheduler es la
     * maxima prioridad). El JFR de pregen (`dispatch_jfr_r16`) midio: workers al 60 % PARK con
     * la cola vacia, productores ociosos, y W ~2.1 s por chunk para ~24 ms de trabajo, con el
     * server tickando a ~4.8 TPS. La orquestacion del mundo (admision = este driver en
     * ServerTickEvent; liberacion de tareas bulk = `ChunkMap.runGenerationTasks()` una ronda por
     * tick; promociones FULL = `pollTask` del procesador principal en el bucle del tick) vive
     * ATADA AL COMPAS DEL TICK: cada hop de la cadena de un chunk espera, en el mejor caso, al
     * siguiente tick (~200 ms). Con ~8-10 hops eso ES el W medido.
     *
     * <p>La bomba no toca la cadena ni primitive ajena: REPITE las mismas vueltas de
     * orquestacion dentro del mismo tick (pollTasks hasta agotar con tope, `runGenerationTasks`,
     * ronda del driver) hasta completar o gastar rondas. Prediccion falsable: si el reloj era
     * el tick, la tasa del pregen sube hacia el techo de computo (150+ ch/s con los nucleos que
     * YA estan libres); si no se mueve, el metrodomo es otro (admission, ventana, o espera
     * genuine de dependencias) y S3 se rediseña con ese dato. ⊘ default: `organellium.pregen.
     * pump.rounds` = 0 (la corrida A/B lo sube). Reentrada protegida (`pumping`), solo-hilo del
     * servidor (ServerTickEvent.Post corre en el hilo del servidor: todo lo bombdo es legal ahi).
     */
    private static final int PUMP_ROUNDS = Math.max(0,
            Integer.getInteger("organellium.pregen.pump.rounds", 0));
    private static final int PUMP_POLL_CAP = 4096;
    private boolean pumping;

    private void pump(ServerLevel lvl) {
        if (PUMP_ROUNDS == 0 || pumping || isDone()) {
            return;
        }
        pumping = true;
        try {
            long t0 = System.nanoTime();
            int rounds = 0;
            for (int r = 0; r < PUMP_ROUNDS && !isDone(); r++, rounds++) {
                int polled = 0;
                while (polled < PUMP_POLL_CAP && lvl.getChunkSource().pollTask()) {
                    polled++;
                }
                lastPolled = polled;
                lvl.getChunkSource().chunkMap.runGenerationTasks();
                tick(lvl);
            }
            if (rounds > 0 && (roundsTaken % 64) == 0) {
                LOGGER.info("[PregenPump] {} rondas en {} ms (polls ultimos={} )",
                        rounds, (System.nanoTime() - t0) / 1_000_000L, lastPolled);
            }
            roundsTaken += rounds;
        } finally {
            pumping = false;
        }
    }

    private int roundsTaken;
    private int lastPolled;

    /**
     * [DELTA] (2026-10-30) DRENAJE EN `Pre`: vaciar la cola ANTES de que el nivel la procese.
     *
     * <p>En `Post` llegaba tarde. Los fluidos se procesan dentro del tick y una cascada de flujo
     * <b>re-programa dentro del mismo tick</b> (vanilla procesa hasta 65.536 ticks de bloque por
     * tick), asi que cuando el `Post` miraba, ya habian corrido decenas de miles de
     * `FlowingFluid.getNewLiquid`. Medido: con el drenaje solo en `Post` sobrevivian 7,5 M de
     * llamadas y el 54 % seguia siendo fluido. (x_x)</p>
     */
    @SubscribeEvent
    public void onServerTickPre(ServerTickEvent.Pre event) {
        if (this.randomTickAntes == null || this.level == null || isDone()) {
            return;
        }

        drenar(this.level);
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (!active) {
            return;
        }
        ServerLevel overworld = event.getServer().overworld();
        if (overworld != level) {
            return;
        }
        // [DELTA] (2026-10-29) EL PERIODO DEL TICK ES LA SENAL DEL LIVE. Si el servidor se alarga,
        // hay demanda viva esperando y el pregen cede (ver PregenPace). Se mide aqui porque este
        // evento es el unico punto que se ejecuta exactamente una vez por tick. (o_-)
        long ahora = System.nanoTime();
        if (this.ultimoTickNs != 0L) {
            this.periodoUltimoNs = ahora - this.ultimoTickNs;
        }
        this.ultimoTickNs = ahora;
        tick(overworld);
        // [DELTA] (2026-10-30) RED DE SEGURIDAD DEL GAMERULE. `randomTickSpeed` se guarda en
        // `level.dat`: si el pregen muere sin pasar por `stop()` (crash, fast-fail, cierre forzado),
        // el mundo se queda con 0 para siempre y nadie lo relaciona con la causa. Aqui se restaura en
        // cuanto el run consta como terminado. (x_x)
        if (this.randomTickAntes != null && isDone() && overworld != null) {
            restaurarSimulacion(overworld);
        }

        // [DELTA] (2026-10-30) DRENAJE DE SIMULACION EN CADA TICK DEL PREGEN. Los fluidos se PROGRAMAN
        // al colocar agua junto a aire durante la generacion; `randomTickSpeed=0` no los toca. Sin
        // esto el servidor se pasa el tick propagando flujo (medido: 72 % del trafico de getChunk).
        if (++this.ticksDesdeDrenaje >= DRENAJE_CADA) {
            this.ticksDesdeDrenaje = 0;
            drenar(overworld);
        }

        pump(overworld);
    }

    /** Reloj del tick anterior y periodo medido (proxy de MSPT para el gobernador). */
    private long ultimoTickNs;
    private long periodoUltimoNs = 50_000_000L;

    private void tick(ServerLevel lvl) {
        long now = System.nanoTime();

        // ORACULO: un censo por tick (no-op si el flag esta OFF). SOLO observa.
        ChunkOracle.tick();
        // [DELTA] (2026-10-27) ADR-0020: latido del pastor (no-op con el flag apagado). Despierta
        // los chunks parqueados esperando el producto del coral (NOISE a GPU completo). (o_-)
        team.visceral.organellium.worldgen.pastor.PastorPuente.tick();

        // 1. Contar los admitidos que llegaron a FULL y LIBERAR su ticket. El chunk
        //    queda sostenido por la propagacion de los vecinos aun en vuelo (justo
        //    el status que necesitan), asi que no se descarga ni regenera.
        int i = 0;
        while (i < remainingCount) {
            ChunkPos p = targets.get(remainingIdx[i]);
            if (lvl.getChunkSource().getChunkNow(p.x, p.z) != null) {
                int idx = remainingIdx[i];
                lvl.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
                // L1: encolar para purga (re-disparo de recomputa). Los que quedan
                // pinneados por la vista del jugador (cheb <= 18) no se encolan.
                if (PURGE && Math.max(Math.abs(p.x), Math.abs(p.z)) > VIEW_PIN_CHEB) {
                    purgeIdx[purgeCount++] = idx;
                }
                remainingIdx[i] = remainingIdx[remainingCount - 1];
                remainingCount--;
                completed++;
            } else {
                i++;
            }
        }

        // 1b. PURGA DEL CARRIL LIBERADO (ver PURGE): re-dispara la recomputa del
        // nivel hasta que el holder supera MAX_LEVEL (entra a toDrop) o cae.
        // removeTicket -> ticketTracker.update corre incondicional y sin tickets
        // previos (getTickets = computeIfAbsent) -> re-disparo idempotente seguro.
        if (PURGE && purgeCount > 0) {
            int budget = PURGE_BUDGET;
            int w = 0;
            while (w < purgeCount && budget > 0) {
                ChunkPos p = targets.get(purgeIdx[w]);
                var holder = lvl.getChunkSource().chunkMap.getUpdatingChunkIfPresent(p.toLong());
                if (holder == null
                        || holder.getTicketLevel() > net.minecraft.server.level.ChunkLevel.MAX_LEVEL) {
                    // Ya descargado o ya en ruta (nivel > MAX_LEVEL -> toDrop).
                    purgeIdx[w] = purgeIdx[--purgeCount];
                } else {
                    lvl.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
                    budget--;
                    w++;
                }
            }
        }

        // 2. Admitir mientras haya ventana libre (frente de onda acotado).
        // [DELTA] (2026-10-29) GOBERNADOR: la ADMISION es lo unico que se frena. El mantenimiento
        // de los pasos 1/1b corre en todos los ticks; si se frenara, los chunks quedarian cargados
        // para siempre (ver PregenPace). Pasivo por defecto. (o_-)
        boolean admite = this.gobernador.permite(now, this.periodoUltimoNs, this.completed);
        while (admite && admitted < total && (admitted - completed) < windowLimit) {
            int idx = admitted++;
            ChunkPos p = targets.get(idx);
            lvl.getChunkSource().addRegionTicket(PREGEN_TICKET, p, 0, p);
            // [DELTA] (2026-10-27) S3-c cell-warm: las celdas del cuadrado r=1 de este chunk
            // entran a la EDF del latido EN la admision (flag OFF = coste: un getProperty).
            team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche
                    .avisarWarm(lvl, p.x, p.z);
            // [DELTA] (2026-10-27) ADR-0019 W1.2: EL ANILLO SE TICKETEA (y se ofrece) DESDE EL
            // DRIVER en el momento de admitir, sobre el ChunkMap REAL: el acquireGeneration del
            // paseador creaba holders-huerfano nivel 63 y escalarlos contra ellos era un bucle
            // SIN_PERMISO eterno (smoke5: escaladas=42, sinPermiso=675, pasos=0). Nivel unico
            // byStatus(SS)=44: dentro del cuadrado el gradiente del player ya deja pasar al SS
            // (un ticket 44 encima de uno 33 NO debilita - holder level = MIN de tickets), y
            // fuera es exactamente lo que el SR del interior necesita. ⊘ mas generosidad: SS
            // cuesta 2.6 ms y no toca celdas.
            if (RING > 0 && team.visceral.organellium.worldgen.paseo.OrganelliumPaseador.vivo()) {
                for (int dz = -RING; dz <= RING; dz++) {
                    for (int dx = -RING; dx <= RING; dx++) {
                        long rk = ChunkPos.asLong(p.x + dx, p.z + dz);
                        if (!anilloVistos.add(rk)) {
                            continue;
                        }
                        lvl.getChunkSource().chunkMap.getDistanceManager().addTicket(
                                PASEO_ANILLO_TICKET, new ChunkPos(p.x + dx, p.z + dz),
                                net.minecraft.server.level.ChunkLevel.byStatus(
                                        net.minecraft.world.level.chunk.status
                                        .ChunkStatus.STRUCTURE_STARTS),
                                net.minecraft.util.Unit.INSTANCE);
                        // EL ANILLO NO CUENTA EN LA VENTANA: estos tickets no viven en el
                        // registro `ours` del driver (se veian como other=1682 y la ventana
                        // CREIA haber liberado huecos -> dejaba de admitir -> starvation,
                        // smoke6 con rate 29.5). Se cuentan aparte para poder liberarlos.
                        anilloTickets++;
                        nivelAnilloMuestra = net.minecraft.server.level.ChunkLevel.byStatus(
                                net.minecraft.world.level.chunk.status.ChunkStatus
                                        .STRUCTURE_STARTS);
                        team.visceral.organellium.worldgen.paseo.OrganelliumPaseador
                                .ofrecerClave(rk, RING_TARGET_IDX);
                    }
                }
            }
            // [DELTA] (2026-10-27) ADR-0019 W1.1: el frente admitido entra al MANIFIESTO con
            // su objetivo completo (el anillo, arriba, con SS). El humo de `pasos=0` enseno:
            // el interior ya lo conduce vanilla - el valor del paseo es el CIERRE.
            team.visceral.organellium.worldgen.paseo.OrganelliumPaseador.ofrecer(p.x, p.z);
            team.visceral.organellium.worldgen.pastor.PastorPuente.exigirAdmitido(p.x, p.z); // [DELTA] ADR-0020 pastor (mu_mu)
            remainingIdx[remainingCount++] = idx;
            // E2-debug: linea de admision para cruzar contra [GapSample] (¿el ancla
            // del gap es ANTERIOR a la admision? = espera fuera de la ventana).
            LOGGER.info("[PregenAdmit] idx={} chunk=({},{})", idx, p.x, p.z);
        }

        // 2b. E3 spike: demandar SS por delante del frente (atiaca D, ver E2).
        if (sswarmEnabled() && admitted > 0) {
            prewarmSs(lvl);
        }

        // 3. Log de progreso + recursos.
        if (++ticksSinceLog >= LOG_INTERVAL_TICKS) {
            ticksSinceLog = 0;
            // [DELTA] (2026-10-29) El gobernador se ve en el mismo latido que el progreso: si el
            // pregen parece lento, esta linea dice si es por perfil o por ceder al live. (o_-)
            LOGGER.info("[PregenPace] {}", this.gobernador.resumen());
            double elapsedSec = (now - startNanos) / 1e9;
            double rate = completed / Math.max(elapsedSec, 1e-9);
            double eta = rate > 1e-9 ? (total - completed) / rate : 0.0;
            Runtime rt = Runtime.getRuntime();
            // L1 (muro de luz): poblaciones reales detras del OOM de radio 64.
            // chunks = holders cargados (si crece ~al total -> chunks nunca descargados);
            // lightSky/lightBlock = |map| del storage updating (si crece ~lineal con el
            // progreso -> luz retenida O(area) pese al release de scheduleUnload).
            var chunkSrc = lvl.getChunkSource();
            var cm = chunkSrc.chunkMap;
            // Sonda 2: cadena de unload. lvl0 = nivel de ticket del target 0 (completado
            // al principio de la onda): 33 = sigue FULL-tiqueteado, >=36 = deberia descargar
            // y no lo hace, -999 = holder fuera del mapa de actualizacion.
            int lvl0 = -999;
            if (!targets.isEmpty()) {
                var h0 = cm.getUpdatingChunkIfPresent(targets.get(0).toLong());
                lvl0 = h0 == null ? -999 : h0.getTicketLevel();
            }
            var dm = cm.getDistanceManager();
            // Sonda 3: clasificacion de tickets vivos (quien mantiene el area cargada)
            // + distribucion near(f<=10)/far del centro + nivel de 2 targets ya completados.
            int ours = 0, player = 0, unknown = 0, other = 0, tixNear = 0, tixFar = 0;
            for (var e : dm.tickets.long2ObjectEntrySet()) {
                long key = e.getLongKey();
                if (Math.abs(ChunkPos.getX(key)) <= 10 && Math.abs(ChunkPos.getZ(key)) <= 10) {
                    tixNear++;
                } else {
                    tixFar++;
                }
                for (var t : e.getValue()) {
                    if (t.getType() == PREGEN_TICKET) {
                        ours++;
                    } else if (t.getType() == TicketType.PLAYER) {
                        player++;
                    } else if (t.getType() == TicketType.UNKNOWN) {
                        unknown++;
                    } else {
                        other++;
                    }
                }
            }
            int lvl50 = -999, n50 = -1, lvl200 = -999, n200 = -1, lvl600 = -999, n600 = -1, lvl1000 = -999, n1000 = -1;
            if (targets.size() > 50) {
                long k50 = targets.get(50).toLong();
                var h50 = cm.getUpdatingChunkIfPresent(k50);
                lvl50 = h50 == null ? -999 : h50.getTicketLevel();
                n50 = dm.tickets.containsKey(k50) ? dm.tickets.get(k50).size() : 0;
            }
            if (targets.size() > 200) {
                long k200 = targets.get(200).toLong();
                var h200 = cm.getUpdatingChunkIfPresent(k200);
                lvl200 = h200 == null ? -999 : h200.getTicketLevel();
                n200 = dm.tickets.containsKey(k200) ? dm.tickets.get(k200).size() : 0;
            }
            // Muestras FUERA de vista (r>10) y atras del frente: ahi deberia subir a 36.
            if (targets.size() > 600) {
                long k600 = targets.get(600).toLong();
                var h600 = cm.getUpdatingChunkIfPresent(k600);
                lvl600 = h600 == null ? -999 : h600.getTicketLevel();
                n600 = dm.tickets.containsKey(k600) ? dm.tickets.get(k600).size() : 0;
            }
            if (targets.size() > 1000) {
                long k1000 = targets.get(1000).toLong();
                var h1000 = cm.getUpdatingChunkIfPresent(k1000);
                lvl1000 = h1000 == null ? -999 : h1000.getTicketLevel();
                n1000 = dm.tickets.containsKey(k1000) ? dm.tickets.get(k1000).size() : 0;
            }
            // L1: refcount (generationRefCount) en targets lejanos YA liberados ->
            // si >0 sin tareas en vuelo que lo justifiquen = refs varadas.
            int ref2500 = -1, ref4000 = -1;
            if (targets.size() > 2500) {
                var h = cm.getUpdatingChunkIfPresent(targets.get(2500).toLong());
                ref2500 = h == null ? -999 : h.getGenerationRefCount();
            }
            if (targets.size() > 4000) {
                var h = cm.getUpdatingChunkIfPresent(targets.get(4000).toLong());
                ref4000 = h == null ? -999 : h.getGenerationRefCount();
            }
            long[] ph = ChunkDispatchStats.getInstance().taskPhaseHistogram();
            // L1: sondeo de tareas varadas - estado de su ultimo future pendiente.
            int xfDone = 0, xfPend = 0, xfEmpty = 0;
            for (Object t : ChunkDispatchStats.getInstance().cancelledSamples()) {
                var layer = ((team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskAccess) t)
                        .getScheduledLayer();
                if (layer.isEmpty()) {
                    xfEmpty++;
                } else if (layer.getLast().isDone()) {
                    xfDone++;
                } else {
                    xfPend++;
                }
            }
            LOGGER.info("[Pregen] progress={}/{} inflight={} elapsed={}s rate={} chunksPerSec eta={}s "
                            + "heap={}/{}MB chunks={} lightSky={} lightBlock={} "
                            + "toDrop={} pUnl={} uq={} upd={} "
                            + "tix={}/{}/{}/{} near/far={}/{} lvl50={} n50={} lvl200={} n200={} "
                            + "lvl600={} n600={} lvl1000={} n1000={} purge={} "
                            + "tasks={}/{} ref2500={} ref4000={} ph={}/{}/{}/{} xfs={}/{}/{} xfd={} enq={}",
                    completed, total, admitted - completed,
                    fmt(elapsedSec), fmt(rate), fmt(eta),
                    (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L),
                    rt.maxMemory() / (1024L * 1024L),
                    chunkSrc.getLoadedChunksCount(),
                    lightMapSize(chunkSrc.getLightEngine().skyEngine),
                    lightMapSize(chunkSrc.getLightEngine().blockEngine),
                    cm.toDrop.size(), cm.pendingUnloads.size(), cm.unloadQueue.size(),
                    cm.updatingChunkMap.size(),
                    ours, player, unknown, other, tixNear, tixFar,
                    lvl50, n50, lvl200, n200, lvl600, n600, lvl1000, n1000, purgeCount,
                    ChunkDispatchStats.getInstance().tasksCreatedCount(),
                    ChunkDispatchStats.getInstance().tasksAliveCount(),
                    ref2500, ref4000,
                    ph[0], ph[1], ph[2], ph[3],
                    xfDone, xfPend, xfEmpty,
                    ChunkDispatchStats.getInstance().sampleDispatchedCount(),
                    ChunkDispatchStats.getInstance().enqueuePendingCount());
            // E2b: sonda de ventana adaptativa (no-op sin el flag auto).
            adaptWindow(now, completed, rt);
        }

        if (completed >= total) {
            finish(now);
        }
    }

    /**
     * [DELTA] (2026-10-18) F1b.4: CPU acumulado del PROCESO en nanos (incluye todos los hilos).
     * Acumulativo desde el arranque del JVM => SIEMPRE usar el delta contra un baseline.
     */
    private static long processCpuNanos() {
        try {
            return ((com.sun.management.OperatingSystemMXBean) java.lang.management
                    .ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
        } catch (Throwable t) {
            return -1L;
        }
    }

    private void finish(long now) {
        active = false;
        done = true;
        endNanos = now;
        long wallNanos = now - startNanos;
        double elapsedSec = wallNanos / 1e9;
        chunksPerSec = total / Math.max(elapsedSec, 1e-9);
        // [DELTA] (2026-10-27) ADR-0019: parado del paseador + liberacion de escaladas + sumario.
        team.visceral.organellium.worldgen.paseo.OrganelliumPaseador.parar();
        // [DELTA] (2026-10-27) ADR-0020: el DONE tambien para al PASTOR (simetria con stop()).
        // Sin esto el motor seguia conduciendo despues del DONE (churn post-pregen) y el harness
        // mataba el JVM antes de volcar los contadores: una corrida sin numeros no es evidencia.
        // El parar() loguea `[pastor] parado <tickets> <resumen>` = la fila del ledger. (o_O)
        team.visceral.organellium.worldgen.pastor.PastorPuente.parar();
        LOGGER.info("[Pregen] DONE radius={} total={} elapsed={}s chunksPerSec={}",
                radius, total, fmt(elapsedSec), fmt(chunksPerSec));
        // [DELTA] (2026-10-28) fila de CARVERS-GPU: lotes/chunks/caidas/desbordes (0 con la bandera OFF). (o_-)
        LOGGER.info("[Pregen] CARVERS-GPU {}", team.visceral.organellium.worldgen.carver.CarveGpu.resumen());
        // [DELTA] (2026-10-28) Canaria del camino CELDA. Sin esta linea, encender
        // `organellium.carvers.gpu.celda` es el landmine 30 de §8.5: la pieza parece viva y no se sabe
        // si hizo trabajo. `aciertos/fallos` es la tasa de servicio del producto (LADO=4 => 15 de 16
        // chunks por celda si el productor va al dia). (o_-)
        LOGGER.info("[Pregen] CARVERS-CELDA {}", team.visceral.organellium.worldgen.carver.CarveCelda.resumen());
        // [DELTA] (2026-10-28) Reparto de MENAS: predicado vs geometria+escritura. Decide si el kernel
        // de Polisoma necesita el snapshot de bloques en VRAM o no. (o_-)
        LOGGER.info("[Pregen] {}", team.visceral.organellium.polisoma.PolisomaSonda.reparto());
        // [DELTA] (2026-11-12) SOMBRA DE LAS MENAS: el veredicto de la Fase 1 (`difs=0` o no).
        // Sin esta linea, "no hubo diferencias" y "el mixin no se aplico" son indistinguibles
        // (landmine 30). El `comparadas=` es la prueba de que corrio. (o_-)
        // [DELTA] (2026-11-13) La sonda del plan por paso. (o_-)
        if (team.visceral.organellium.worldgen.features.MenasPlanSonda.ON) {
            LOGGER.info("[Pregen] MENASPLAN {}",
                    team.visceral.organellium.worldgen.features.MenasPlanSonda.resumen());
        }
        // [DELTA] (2026-11-13) El DESGLOSE del camino GPU de las menas: despacho contra aplicacion.
        // Es el numero que el A/B no da y que decide donde esta el coste. (o_-)
        if (team.visceral.organellium.worldgen.features.MenasLote.ON) {
            LOGGER.info("[Pregen] MENASGPU {}",
                    team.visceral.organellium.worldgen.features.MenasLote.resumen());
        }
        // [DELTA] (2026-11-13) LAS LANES REALES del offloader. `DISSECTION` solo ve los hilos que
        // pasan por `ChunkStep.apply`, asi que no dice cuantas lanes hay. `poolSummary()` publica
        // `activos= cola= hilos=` y hasta hoy solo lo imprimia el watchdog de stall. Medido en una
        // corrida: `offloads=3133 workerTime=261s` en una pared de 19 s es imposible con 2 hilos,
        // asi que hay que ver el numero antes de tocar `threading.pool`. (o_o)
        LOGGER.info("[Pregen] LANES {}",
                team.visceral.organellium.worldgen.WorldgenPhaseOffloader.getInstance().poolSummary());
        if (team.visceral.organellium.worldgen.features.MenasSombra.ON) {
            LOGGER.info("[Pregen] SOMBRAMENAS {}",
                    team.visceral.organellium.worldgen.features.MenasSombra.resumen());
        }

        // [DELTA] (2026-10-29) Reparto de SALIDAS de monster room: que condicion mata cada llamada. (x_x)
        LOGGER.info("[Pregen] {}", team.visceral.organellium.worldgen.MonsterRoomSonda.resumen());
        // [DELTA] (2026-10-28) mision #3: acierto del memo de altura (0/0 con la bandera OFF).
        LOGGER.info("[Pregen] HEIGHTMEMO {}", team.visceral.organellium.worldgen.HeightMemoStats.resumen());
        // [DELTA] (2026-10-28) L18: que stack se aplico y cual respeto el usuario.
        LOGGER.info("[Pregen] STACK modo={}", team.visceral.organellium.worldgen.StackCanonico.modo());
        // [DELTA] (2026-10-28) F0-bis: informe FINAL del censo. Va AQUI y no solo en STOP porque el
        // pregen que COMPLETA termina en DONE (medido: el run de F0bis no paso nunca por STOP y el
        // informe se perdio). El STOP se conserva para el caso de cancelacion. (x_x)
        if (FeaturesCenso.ON) {
            FeaturesCenso.informe();
        }
        // [DELTA] (2026-10-28) S2/arboles: I/O del WorldGenRegion. Si `getChunk` explota por lectura,
        // los 722 us por arbol son RESOLUCION; si no, es escritura o reintento fallido. (o_-)
        if (RegionIoCenso.ON) {
            LOGGER.info("[Pregen] IOCENSO {}", RegionIoCenso.resumen());
        }
        // [DELTA] (2026-10-28) Sonda del memo de LECTURAS: fuera del if del iocenso. (x_x)
        if (team.visceral.organellium.worldgen.LecturaMemoStats.alguna()) {
            LOGGER.info("[Pregen] LECTURAMEMO {}", team.visceral.organellium.worldgen.LecturaMemoStats.resumen());
        }
        // [DELTA] (2026-10-28) LA PIRAMIDE: sin esta linea, "no hace nada" y "no se aplico" son
        // indistinguibles (landmine 30, tres veces hoy). `vistos=` es la prueba del enganche. (x_x)
        LOGGER.info("[Pregen] PIRAMIDE {}", team.visceral.organellium.worldgen.piramide.PiramideSS8.resumen());
        // [DELTA] (2026-10-28) Canaria de ARBOLES GPU: FUERA de cualquier if de otra sonda.
        LOGGER.info("[Pregen] ARBOLESGPU {}", team.visceral.organellium.worldgen.features.ArbolesConector.resumen());
        // [DELTA] (2026-10-28) fila de la OLEADA (capas aplicadas; 0 con la bandera OFF). (o_-)
        LOGGER.info("[Pregen] OLEADA {}", team.visceral.organellium.worldgen.pastor.PastorOleada.resumen());
        // [DELTA] (2026-10-28) fila de la BOMBA (N drains; hilos=0 con la bandera OFF). (o_o)
        LOGGER.info("[Pregen] BOMBA {}", team.visceral.organellium.worldgen.pastor.PastorBomba.resumen());
        // [DELTA] (2026-10-28) fila de POLISOMA (0 venas con la bandera OFF). (o_o)
        LOGGER.info("[Pregen] POLISOMA {}", team.visceral.organellium.polisoma.PolisomaSonda.resumen());
        // [DELTA] (2026-10-18) F1b.4: MEDIDOR GLOBAL DE TRABAJO (inmune a los puntos ciegos).
        // Por que: la tabla `phases:` mide DESPACHO, no trabajo (BIOMES figura 0,10ms y su trabajo
        // real es ~10,5ms segun [SyncBiomes]; NOISE=0,049ms es ceguera, no un dato). Con eso,
        // `parallelism = phaseWork/wall` NO es la ocupacion real del CPU. Esto si lo es:
        // cpu del PROCESO / pared = cores promedio ocupados. Decide la estrategia entera:
        //   cores_avg ~= nucleos fisicos (6) => la maquina ESTA saturada => el limite es CPU.
        //   cores_avg ~= 1-2                => sobra CPU => el limite es dependencia/demanda.
        try {
            long cpuNanos = processCpuNanos() - Math.max(cpuBaselineNanos, 0L);
            double coresAvg = cpuNanos / 1e9 / Math.max(elapsedSec, 1e-9);
            LOGGER.info("[ProcessCpu] cpu_s={} wall_s={} cores_avg={} cpuPerChunkMs={} nucleos_logicos={}"
                            + "  <- DELTA desde el arranque del pregen (saturado ~6 => work-limited)",
                    fmt(cpuNanos / 1e9), fmt(elapsedSec), fmt(coresAvg),
                    fmt(cpuNanos / 1e6 / Math.max(total, 1)),
                    Runtime.getRuntime().availableProcessors());
        } catch (Throwable t) {
            LOGGER.info("[ProcessCpu] no disponible: {}", t.toString());
        }
        // Diseccion por proceso: donde se va el tiempo y cuanta concurrencia real hay.
        PregenPhaseStats stats = PregenPhaseStats.getInstance();
        try {
            for (String line : stats.dissection(wallNanos, total).split("\n")) {
                LOGGER.info(line);
            }
        } finally {
            stats.disable();
        }
        // E2 (mecanismo B): anatomia de la espera inter-fase por salto.
        PhaseGapStats gapStats = PhaseGapStats.getInstance();
        try {
            for (String line : gapStats.report(total).split("\n")) {
                LOGGER.info(line);
            }
        } finally {
            gapStats.disable();
        }
        ChunkDispatchStats.getInstance().disable();
        // ORACULO: vuelca el libro mayor (no-op si el flag esta OFF). Junto a los otros reportes.
        ChunkOracle.report();
        // E3: el pregen termino - libera los anillos de prewarm.
        releaseAllPrewarm();
        // E2b: cierra la sonda de ventana adaptativa (mejor medida hasta aqui).
        finalizeWindowProbe();
        // Ribosoma: contadores exclusivos de ore/decoration (idea A, R2).
        // Vacio salvo -Dorganellium.ribosome.stats=true.
        String riboStats = team.visceral.organellium.ribosome.RibosomeStats.dump();
        if (!riboStats.isEmpty()) {
            for (String line : riboStats.split("\n")) {
                LOGGER.info(line);
            }
        }
        // W4.0 sonda de luz: trabajo REAL del light engine (BFS en el hilo light + su
        // batch) como % del wall del pregen. Vacio salvo -Dorganellium.light.stats=true.
        if (team.visceral.organellium.worldgen.light.LightUpdateStats.isEnabled()) {
            for (String line : team.visceral.organellium.worldgen.light.LightUpdateStats.report(wallNanos).split("\n")) {
                LOGGER.info(line);
            }
        }
    }

    /** Estado legible para {@code /organellium pregen status}. */
    public String report() {
        if (done) {
            return "Pregen DONE radius=" + radius + " total=" + total
                    + " elapsed=" + fmt((endNanos - startNanos) / 1e9) + "s"
                    + " chunksPerSec=" + fmt(chunksPerSec);
        }
        if (active) {
            double elapsedSec = (System.nanoTime() - startNanos) / 1e9;
            double rate = completed / Math.max(elapsedSec, 1e-9);
            return "Pregen RUNNING radius=" + radius + " generated=" + completed + "/" + total
                    + " inflight=" + (admitted - completed)
                    + " elapsed=" + fmt(elapsedSec) + "s rate=" + fmt(rate) + " chunksPerSec";
        }
        return "Pregen idle (max radius " + MAX_RADIUS + ").";
    }

    /**
     * E2b: sonda de ventana adaptativa. Se llama en cada log de progreso
     * (~1s wall). Mide la tasa de la ventana ACTUAL en intervalos de
     * {@link #PROBE_NANOS}, ensaya base*2, base*4 y base/2, y deja la mejor
     * factible (veto de heap y minimo 60 muestras). Sin auto = 2 reads.
     */
    private void adaptWindow(long now, int completedNow, Runtime rt) {
        if (!WINDOW_AUTO || probeFinalized) {
            return;
        }
        if (probeStartNanos == 0L) {
            // Warmup: no se mide nada hasta que el mundo/JIT se asienten.
            if (now - startNanos < PROBE_WARMUP_NANOS) {
                return;
            }
            // Primer intervalo: mide la ventana BASE.
            probeStartNanos = now;
            probeStartCompleted = completedNow;
            return;
        }
        long dt = now - probeStartNanos;
        if (dt < PROBE_NANOS) {
            return;
        }
        int doneDelta = completedNow - probeStartCompleted;
        double r = doneDelta / Math.max(dt / 1e9, 1e-9);
        double heapPct = (rt.totalMemory() - rt.freeMemory())
                / (double) Math.max(rt.maxMemory(), 1L);
        boolean feasible = heapPct <= PROBE_HEAP_PCT && doneDelta >= 60;
        // +4% de margen para mover el best: el ruido entre sondas es ~4-5 ch/s.
        if (feasible && (probeBestRate < 0.0 || r >= probeBestRate * 1.04)) {
            probeBestRate = r;
            probeBestWindow = windowLimit;
        }
        LOGGER.info("[PregenWindow] auto: window={} rate={} feasible={} heap={}% best={}@{}",
                windowLimit, fmt(r), feasible, (int) (heapPct * 100.0),
                probeBestWindow, fmt(probeBestRate));

        probeSeq++;
        int next = switch (probeSeq) {
            case 1 -> clampWindow(MAX_INFLIGHT * 2);
            case 2 -> clampWindow(MAX_INFLIGHT * 4);
            case 3 -> clampWindow(MAX_INFLIGHT / 2);
            default -> -1;
        };
        if (next < 0 || next == windowLimit) {
            finalizeWindowProbe();
            return;
        }
        windowLimit = next;
        probeStartNanos = now;
        probeStartCompleted = completedNow;
    }

    /** E2b: fija la mejor ventana medida y lo loguea (idempotente). */
    private void finalizeWindowProbe() {
        if (!WINDOW_AUTO || probeFinalized) {
            return;
        }
        probeFinalized = true;
        if (probeBestRate >= 0.0) {
            windowLimit = probeBestWindow;
        }
        LOGGER.info("[PregenWindow] auto BEST={} (base={}) bestRate={} probes={}",
                probeBestWindow, MAX_INFLIGHT, fmt(probeBestRate), probeSeq + 1);
    }

    private static int clampWindow(int v) {
        return Math.max(32, Math.min(4096, v));
    }

    /**
     * E3: mantiene exigido SS en los FANOUT anillos por delante del frente
     * (monotonico) y libera los anillos que el frente alcanzo (ahi el ticket
     * de ventana nivel 33 ya es el mas fuerte). Idempotente.
     */
    /** L1: |map| del storage updating de un motor de luz (AT; -1 si el motor no existe). */
    private static int lightMapSize(LightEngine<?, ?> engine) {
        return engine == null ? -1 : engine.storage.updatingSectionData.map.size();
    }

    /**
     * L1 (muro de luz): trabajo de drenaje pendiente tras DONE = tareas vivas
     * (refs de generacion) + toDrop + pendingUnloads del overworld. 0 = todo el
     * flujo de descarga corrio; >0 = el storm de salida abortaria drenajes.
     */
    public long drainPending() {
        if (level == null) {
            return 0;
        }
        var cm = level.getChunkSource().chunkMap;
        return cm.toDrop.size() + cm.pendingUnloads.size()
                + ChunkDispatchStats.getInstance().tasksAliveCount();
    }

    /**
     * LUX-0 (2026-10-08): vierte el hash de luz de la region pregen (sky+block por
     * chunk) si {@code -Dorganellium.light.parity=<label>} esta armado. Se llama desde
     * la fase de salida del autopilot (tras DRAIN; el server sigue tiqueando y el
     * dumper espera quiescencia del hilo de luz). Sin armado = no-op total.
     */
    public void dumpLightParity() {
        if (!team.visceral.organellium.worldgen.light.LightParityDumper.isEnabled()
                || level == null || radius <= 0) {
            return;
        }
        try {
            team.visceral.organellium.worldgen.light.LightParityDumper.dump(level, radius);
        } catch (Throwable t) {
            LOGGER.warn("[LightParity] dump fallo: {}", t.toString(), t);
        }
    }

    private void prewarmSs(ServerLevel lvl) {
        ChunkPos last = targets.get(admitted - 1);
        int rFront = Math.max(Math.abs(last.x), Math.abs(last.z));
        if (rFront > prewarmFrontier) {
            prewarmFrontier = rFront;
        }
        int fanout = OrganelliumGenerationDriver.FANOUT_RADIUS;
        // "all" = todo el cuadrado de una (anticipacion maxima); "ahead" =
        // FANOUT anillos por delante del frente.
        int want = "all".equals(SS_PREWARM)
                ? MAX_RADIUS + fanout
                : Math.min(prewarmFrontier + fanout, MAX_RADIUS + fanout);
        while (prewarmMax < want) {
            prewarmMax++;
            if (prewarmMax > prewarmFrontier) {
                demandSsRing(lvl, prewarmMax);
            }
        }
        while (!prewarmRings.isEmpty()) {
            int first = prewarmRings.keySet().iterator().next();
            if (first > prewarmFrontier) {
                break;
            }
            releaseSsRing(lvl, first);
        }
    }

    /** Radio maximo ya demandado (se avanza de a uno). */
    private int prewarmMax;

    private void demandSsRing(ServerLevel lvl, int r) {
        if (prewarmSsLevel < 0) {
            prewarmSsLevel = net.minecraft.server.level.ChunkLevel.byStatus(
                    net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
        }
        java.util.HashSet<Long> ring = new java.util.HashSet<>();
        net.minecraft.server.level.DistanceManager dm =
                lvl.getChunkSource().chunkMap.getDistanceManager();
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != r) {
                    continue;
                }
                long key = ChunkPos.asLong(x, z);
                ring.add(key);
                ChunkPos p = new ChunkPos(key);
                dm.addTicket(PREGEN_TICKET, p, prewarmSsLevel, p);
            }
        }
        prewarmRings.put(r, ring);
        LOGGER.info("[PregenPrewarm] SS ring r={} chunks={} level={}", r, ring.size(), prewarmSsLevel);
    }

    private void releaseSsRing(ServerLevel lvl, int r) {
        java.util.HashSet<Long> ring = prewarmRings.remove(r);
        if (ring == null) {
            return;
        }
        net.minecraft.server.level.DistanceManager dm =
                lvl.getChunkSource().chunkMap.getDistanceManager();
        for (long key : ring) {
            ChunkPos p = new ChunkPos(key);
            dm.removeTicket(PREGEN_TICKET, p, prewarmSsLevel, p);
        }
    }

    /** E3: libera todos los anillos vivos (stop/finish; idempotente). */
    private void releaseAllPrewarm() {
        if (level == null) {
            prewarmRings.clear();
            return;
        }
        while (!prewarmRings.isEmpty()) {
            releaseSsRing(level, prewarmRings.keySet().iterator().next());
        }
    }

    /**
     * Lista de objetivos: el cuadrado Chebyshev de lado {@code 2r+1}, ordenado por
     * distancia al origen. El orden ES el gradiente practico: con la ventana
     * acotada, los chunks cercanos se admiten (y completan) primero, asi el frente
     * de onda crece como un disco y la cola se guarda/descarga sola.
     */
    /**
     * [DELTA] (2026-10-18) DEMANDA MULTI-OLA: cuantas regiones separadas se generan a la vez.
     *
     * <p><b>Por que</b>: el pipeline es WAIT-bound y el paralelismo medido es ~3.2 sobre 6 hilos,
     * con 128 chunks en vuelo. La hipotesis con mecanismo es que la demanda de UN disco genera
     * UNA SOLA ola de dependencias (las capas de radio 8 avanzan como un frente unico), asi que
     * solo hay ~3 chunks listos a la vez. Dos regiones LEJANAS (sin halo compartido) serian DOS
     * olas independientes => ~2x la concurrencia.</p>
     *
     * <p><b>Admision INTERCALADA</b>: los targets se ordenan anillo-a-anillo entre regiones
     * (no region por region), porque el driver admite en el orden de la lista: si una region
     * fuera primero, la otra no empezaria hasta terminarla y no habria dos olas.</p>
     *
     * <p>Flag {@code organellium.pregen.split} (default 1 = comportamiento de siempre),
     * separacion {@code organellium.pregen.split.stride} (default 256 chunks, mucho mayor que
     * el halo de 8 => no comparten vecindario).</p>
     */
    private static final int SPLIT =
            Math.max(1, Math.min(8, Integer.getInteger("organellium.pregen.split", 1)));
    private static final int SPLIT_STRIDE =
            Math.max(32, Integer.getInteger("organellium.pregen.split.stride", 256));

    /**
     * [DELTA] (2026-10-27) S3-g-2 MARGEN ESCALONADO (la diseccion del Ticket lo dicta):
     * `addRegionTicket` es un ticket PUNTO sin falloff (el gradiente del jugador vive en el
     * playerTicketTracker, ⊘ en nuestro tipo) -> el borde del cuadrado era un ACANTILADO:
     * nivel 33 en la ultima fila admitida y nada detras. La escalera que vanilla se pone a si
     * misma alrededor del jugador: ring +k admite el status que el paso FULL exige al radio k
     * (ChunkLevel: byStatus(S)=33+radioAcumulado(S)) => nivel(33+k). El cierre EXACTO son
     * RADIUS_AROUND_FULL_CHUNK=11 anillos (byStatus(SS)=44: el SS local es el ultimo peldano;
     * ⊘ parar antes deja un acantilado nuevo). Rings devueltos POR DISTANCIA (indice 1..m).
     * Default margin=0 => lista vacia => comportamiento historico exacto. (⌒‿⌒)
     */
    private static List<List<ChunkPos>> buildMargin(int r, int margin) {
        List<List<ChunkPos>> rings = new ArrayList<>();
        for (int i = 0; i <= Math.max(margin, 0); i++) {
            rings.add(new ArrayList<>());
        }
        if (margin <= 0) {
            return rings;
        }
        int depth = Math.min(margin, net.minecraft.server.level.ChunkLevel.RADIUS_AROUND_FULL_CHUNK);
        for (int s = 0; s < SPLIT; s++) {
            int ox = s * SPLIT_STRIDE;
            for (int x = ox - r - depth; x <= ox + r + depth; x++) {
                for (int z = -r - depth; z <= r + depth; z++) {
                    int d = Math.max(Math.abs(x - ox), Math.abs(z));
                    if (d <= r || d > r + depth) {
                        continue;
                    }
                    boolean enNucleoOtro = false;
                    for (int o = 0; o < SPLIT && !enNucleoOtro; o++) {
                        int o2 = o * SPLIT_STRIDE;
                        if (o != s && Math.max(Math.abs(x - o2), Math.abs(z)) <= r) {
                            enNucleoOtro = true;
                        }
                    }
                    if (!enNucleoOtro) {
                        rings.get(d - r).add(new ChunkPos(x, z));
                    }
                }
            }
        }
        return rings;
    }

    private static List<ChunkPos> buildTargets(int r) {        int side = 2 * r + 1;
        List<ChunkPos> list = new ArrayList<>(side * side * SPLIT);
        List<List<ChunkPos>> perRegion = new ArrayList<>(SPLIT);
        for (int s = 0; s < SPLIT; s++) {
            int ox = s * SPLIT_STRIDE;
            List<ChunkPos> region = new ArrayList<>(side * side);
            for (int x = -r; x <= r; x++) {
                for (int z = -r; z <= r; z++) {
                    region.add(new ChunkPos(x + ox, z));
                }
            }
            region.sort((a, b) -> {
                int ax = a.x - ox;
                int bx = b.x - ox;
                int da = ax * ax + a.z * a.z;
                int db = bx * bx + b.z * b.z;
                return Integer.compare(da, db);
            });
            perRegion.add(region);
        }
        // Intercalado anillo-a-anillo: el anillo i de TODAS las regiones entra junto.
        int n = perRegion.get(0).size();
        for (int i = 0; i < n; i++) {
            for (int s = 0; s < SPLIT; s++) {
                list.add(perRegion.get(s).get(i));
            }
        }
        return list;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }
}
