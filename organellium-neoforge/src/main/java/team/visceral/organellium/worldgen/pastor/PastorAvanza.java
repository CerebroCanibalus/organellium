// [DELTA] (2026-10-27) ADR-0020 P2/P3 MOTOR: PastorAvanza, el avanzador DIRECTO de estados.
// Sustituye el reloj ajeno (ChunkGenerationTask + mailbox + wake-tell) por una cola propia:
// un impulso por clave, un paso por impulso, y al completarse el futuro se re-impulsa el
// cuadrado de vecinos (que incluye la propia clave: asi encadena el siguiente status sin hop).
//
// CONTRATOS DEL VENDOR QUE ESTE MOTOR PISA (leidos en build/_extract, ninguno inventado):
//  * applyStep(GenerationChunkHolder L60-75) = isStatusDisallowed -> acquireStatusBump (CAS de
//    startedWork parent->target) -> chunkMap.applyStep -> .handle -> completeFuture. El GANADOR
//    del CAS es el unico que ejecuta cuerpo; el perdedor recibe el futuro existente SIN tocar
//    nada (L73). Por eso la exclusion de mutacion es DOBLE: estado.reclamar (nuestra) y el CAS
//    (vanilla); ninguna de las dos se puede saltar (ley W2).
//  * acquireStatusBump EXIGE que startedWork sea EXACTAMENTE el padre del status pedido; si va
//    por detras lanza ISE (L223) y quema el bump para siempre. De ahi que el siguiente status se
//    derive de startedWork y jamas de un salto (sangre de la campana paseo).
//  * completeFuture lanza ISE si el futuro ya estaba completo con exito (L182): conducir un
//    status YA pagado es un tiro en el pie; se detecta con `hecho` antes del bump.
//  * StaticCache2D.get FUERA DE RANGO LANZA (no devuelve null) -> el radio del cache no se
//    negocia y el loader es null-safe (holder ausente = celda vacia, no excepcion).
//  * releaseGeneration pareado con cada increaseGenerationRefCount del loader y con los nulls
//    que el loader null-safe deja en la tabla (releaseGeneration(null) seria NPE).
//  * ChunkLevel.generationStatus(nivelTicket) es la funcion PUBLICA del techo: si el status
//    pedido la pasa, no hay ticket que lo arregle (es el gradiente del jugador, no un permiso).
//
// SIN BLOQUEO: nunca managedBlock, nunca esperar un futuro, nunca tocar el worldgenMailbox.
// Un paso que queda pendiente se continua con un whenComplete que (a) completa el estado del
// pastor, (b) re-impulsa el cuadrado y (c) jamas propaga (CICATRICES). (o_O)
package team.visceral.organellium.worldgen.pastor;

import java.util.PriorityQueue;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

public final class PastorAvanza {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/pastor");

    /** La escalera de estados UNA vez (ChunkStatus.getStatusList construye una lista nueva) (mu_mu). */
    private static final List<ChunkStatus> ESTADOS = ChunkStatus.getStatusList();

    /**
     * Radio MAXIMO de las dependencias directas de la piramide de generacion (8 en 1.21.1: SS en
     * BIOMES/NOISE/SURFACE/CARVERS/FEATURES). El cache NUNCA puede ser menor que esto: la regla
     * 5-bis pregunta por anillos y `StaticCache2D.get` FUERA DE RANGO LANZA (o_O).
     */
    private static final int RADIO_DEPENDENCIAS = radioMaximoDependencias();

    /** Indice de STRUCTURE_STARTS: el objetivo del ANILLO (cobertura). El CORE va a FULL. (o_-) */
    private static final int IDX_SS = ChunkStatus.STRUCTURE_STARTS.getIndex();

    private static int radioMaximoDependencias() {
        int max = 0;
        for (ChunkStatus status : ESTADOS) {
            max = Math.max(max,
                    ChunkPyramid.GENERATION_PYRAMID.getStepTo(status).directDependencies().size() - 1);
        }
        return max;
    }

    /**
     * Radio EXACTO al que cada status es dependencia directa de algun paso: `RADIO_DE[S]` = mayor
     * r tal que algun paso T pide `deps.get(r) <= S` (es decir, un chunk que acaba de alcanzar S
     * desbloquea a T a esa distancia). Sustituye el barrido del cuadrado completo por status. (o_O)
     */
    static final int[] RADIO_DE_DEPENDENCIA = radiosDeDependencia(); // visible para la OLEADA (o_-)

    private static int[] radiosDeDependencia() {
        int[] radios = new int[ESTADOS.size()];
        for (ChunkStatus completado : ESTADOS) {
            int max = 0;
            for (ChunkStatus paso : ESTADOS) {
                ChunkDependencies deps =
                        ChunkPyramid.GENERATION_PYRAMID.getStepTo(paso).directDependencies();
                for (int r = 1; r < deps.size(); r++) {
                    if (deps.get(r).isOrBefore(completado) && r > max) {
                        max = r;
                    }
                }
            }
            radios[completado.getIndex()] = max;
        }
        return radios;
    }
    /** Valor por defecto de getNow: "todavia no hay nada" (no se confunde con un ChunkAccess) (o_o). */
    private static final ChunkResult<ChunkAccess> NADA = ChunkResult.error("pastor: no listo");

    // ------------------------------------------------------------------ costura de test
    /**
     * COSTURA INTERNA (documentada en el informe de la rama motor): la busqueda del holder NO
     * esta en la interfaz `GeneratingChunkMap` (vive en `ChunkMap.getUpdatingChunkIfPresent`,
     * AT'd, protected) y por tanto no es falseable implementando la interfaz. El constructor
     * publico del contrato sigue con la firma congelada y construye este buscador; el
     * constructor package-private permite inyectar el de los fakes. (^-^)
     */
    @FunctionalInterface
    public interface Buscador {
        /** Holder del chunk o null si el mapa no lo tiene (incluye la carrera de rehash) (~_~). */
        GenerationChunkHolder buscar(long clave);
    }

    // ------------------------------------------------------------------ estado del motor
    private final GeneratingChunkMap cm;
    private final Buscador buscador;
    private final PastorEstado estado;
    private final PastorTickets tickets;
    private final int radioCache;
    private final int radioReimpulso;
    private final boolean espectador;
    private final int hilos;
    private final ExecutorService pool;
    private final boolean poolPropio;
    /**
     * [DELTA] (2026-10-27) ADR-0020 P5: si el CORAL ya tiene el cuadro de la celda, el paso NOISE
     * se PAGA con el producto en vez de ejecutar el cuerpo de vanilla. null = apagado (el motor
     * se comporta exactamente como antes). (o_O)
     */
    private final PastorProducto producto;

    private volatile boolean vivo = true;

    /** Un solo candado para cola, dedupe, cuarentena, workers activos y aviso de ociosidad (o_-). */
    private final Object candado = new Object();

    /**
     * Turno en la cola: (nivel de re-impulso, clave). El orden natural es nivel ASC y, dentro del
     * nivel, clave ASC. Esto es la regla 11 del contrato al pie de la letra: la cola es una
     * PriorityQueue (no un insert ordenado a mano) y los re-impulsos van DETRAS del nivel que los
     * genero, nunca delante. Consecuencia util: la ola avanza por capas (todas las claves hacen
     * su paso N antes de que ninguna haga el N+1) y la SECUENCIA de claves es determinista aunque
     * cambie el numero de hilos (^-^).
     */
    private record Turno(long nivel, long clave) implements Comparable<Turno> {
        @Override
        public int compareTo(Turno otro) {
            int porNivel = Long.compare(this.nivel, otro.nivel);
            return porNivel != 0 ? porNivel : Long.compare(this.clave, otro.clave);
        }
    }

    private final PriorityQueue<Turno> cola = new PriorityQueue<>();
    /** Dedupe: una clave encolada NO se repite; al tomarla sale del set y ya puede re-impulsarse (^-^). */
    private final Set<Long> enCola = new HashSet<>();
    /** Nivel de re-impulso que se esta drenando (los nuevos empujones entran al nivel vigente) (o_-). */
    private long nivel;
    /** Claves ENVENENADAS: su applyStep exploto; no se reintentan jamas (ley 4 del plan) (x_x). */
    private final Set<Long> envenenadas = new HashSet<>();
    /** Esperantes por (chunk, status): el callback de un solo uso (patron Moonrise). (o_O) */
    private final PastorEspera espera = new PastorEspera();
    /** Claves parqueadas esperando PRODUCTO (NOISE estricto): las re-empuja el tick del puente. (o_-) */
    private final Set<Long> parqueadosProducto = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * Claves aparcadas esperando una DEPENDENCIA (los sin-task del waitset del 28/10: ~1300-1800
     * chunks con las deps casi listas y SIN tarea de vanilla, o sea sin nadie que los despierte).
     * El tick del puente re-impulsa un lote acotado; si siguen faltando, vuelven a aparcar barato. (x_x)
     */
    private final Set<Long> parqueadosDep = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Marca del ultimo aviso de ocio (instrumento de atasco). (o_-) */
    private volatile long ultimoAvisoOcio;
    /** Claves tomadas y todavia en procesar(): esperarOciosos las espera (mu_mu). */
    private int activos;
    private final List<Future<?>> workers = new ArrayList<>();
    /** Avisos de iteracion fallida acotados (un bucle roto no puede inundar el log) (x_x). */
    private final AtomicInteger fallosWorker = new AtomicInteger();
    /** Avisos de explosion acotados por la misma razon (x_x). */
    private final AtomicInteger avisosExplosion = new AtomicInteger();
    /** Avisos de park transitorio (sin holder / sin permiso): acotados, y con coordenadas (x_x). */
    private final AtomicInteger avisosSinHolder = new AtomicInteger();
    private final AtomicInteger avisosSinPermiso = new AtomicInteger();
    /** Reintentos por clave de parks TRANSITORIOS (techo 8). Los parks de dependencia NO. (o_-) */
    private final java.util.concurrent.ConcurrentHashMap<Long, AtomicInteger> reintentos =
            new java.util.concurrent.ConcurrentHashMap<>();

    // ------------------------------------------------------------------ construccion
    /**
     * Constructor PUBLICO congelado (contrato 2.4). `radioCache` es el semilado de la tabla del
     * paso (el del paseo: 16, cubre el radio acumulado real del FULL, 11). `hilos` es el tamano
     * del pool propio cuando `poolExterno == null`. (o_o)
     */
    public PastorAvanza(GeneratingChunkMap cm, PastorEstado estado, PastorTickets tickets,
                        int radioCache, int hilos, ExecutorService poolExterno) {
        this(cm, buscadorDe(cm), estado, tickets, radioCache, hilos, poolExterno,
                Math.max(0, Integer.getInteger("organellium.pastor.reimpulso", 8)), true, null);
    }

    /**
     * [DELTA] (2026-10-27) ADR-0020 P5: la PUERTA DEL PUENTE. Es el constructor publico con la
     * misma firma mas el producto del coral al final, para que `PastorPuente.arrancar` solo tenga
     * que anadir un argumento (sin construir el buscador ni conocer la costura del motor). (^o^)
     */
    PastorAvanza(GeneratingChunkMap cm, PastorEstado estado, PastorTickets tickets,
                 int radioCache, int hilos, ExecutorService poolExterno, PastorProducto producto) {
        this(cm, buscadorDe(cm), estado, tickets, radioCache, hilos, poolExterno,
                Math.max(0, Integer.getInteger("organellium.pastor.reimpulso", 8)), true, producto);
    }

    /**
     * Constructor de la casa: el unico sitio donde se decide pool, radio de re-impulso y si los
     * hilos arrancan ya: los tests de orden encienden la cola DESPUES de encolar (o_-).
     */
    PastorAvanza(GeneratingChunkMap cm, Buscador buscador, PastorEstado estado,
                 PastorTickets tickets, int radioCache, int hilos, ExecutorService poolExterno,
                 int radioReimpulso, boolean arrancarYa) {
        this(cm, buscador, estado, tickets, radioCache, hilos, poolExterno, radioReimpulso,
                arrancarYa, null); // [DELTA] (2026-10-27) P5: sin producto = motor de siempre (o_-)
    }

    /**
     * [DELTA] (2026-10-27) ADR-0020 P5: el MISMO motor con el producto del coral enchufado. Lo
     * construye el puente (que es quien tiene el ServerLevel); `producto` null deja el
     * comportamiento intacto. (o_O)
     */
    PastorAvanza(GeneratingChunkMap cm, Buscador buscador, PastorEstado estado,
                 PastorTickets tickets, int radioCache, int hilos, ExecutorService poolExterno,
                 int radioReimpulso, boolean arrancarYa, PastorProducto producto) {
        if (cm == null || buscador == null || estado == null || tickets == null) {
            throw new IllegalArgumentException("pastor: avanzador sin mapa/estado/tickets");
        }
        this.cm = cm;
        this.buscador = buscador;
        this.estado = estado;
        this.tickets = tickets;
        this.producto = producto;
        this.radioCache = Math.max(RADIO_DEPENDENCIAS, Math.max(1, radioCache));
        this.radioReimpulso = Math.max(0, radioReimpulso);
        // ESPECTADOR: si esta ON, la tarea de vanilla del chunk que conducimos se calla
        // (markForCancellation) para que deje de competir por los bumps. Se lee VIGENTE aqui, una
        // vez por motor (no static final: landmine 18). (o_O)
        this.espectador = Boolean.getBoolean("organellium.pastor.espectador");
        this.hilos = Math.max(1, hilos);
        this.poolPropio = poolExterno == null;
        if (this.poolPropio) {
            // Hilos PROPIOS y daemon con nombre fijo: si el server cae, no lo retienen (o_o).
            AtomicInteger n = new AtomicInteger();
            this.pool = Executors.newFixedThreadPool(this.hilos, r -> {
                Thread t = new Thread(r, "organellium-pastor-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
        } else {
            this.pool = poolExterno;
        }
        if (arrancarYa) {
            this.arrancar();
        }
    }

    /**
     * Buscador por defecto: SOLO un `ChunkMap` expone holders (via el AT de
     * getUpdatingChunkIfPresent). Cualquier otro `GeneratingChunkMap` contesta null, y el motor
     * lo cuenta como SIN_HOLDER en vez de inventarse un camino (jerarquia: AT, no reflection). (o_o)
     */
    private static Buscador buscadorDe(GeneratingChunkMap cm) {
        if (cm instanceof ChunkMap real) {
            return clave -> {
                try {
                    return real.getUpdatingChunkIfPresent(clave);
                } catch (RuntimeException rehash) {
                    // fastutil abierto + rehash del main thread: se pierde un impulso, no la
                    // cadena (la admision re-empuja) (x_x).
                    return null;
                }
            };
        }
        return clave -> null;
    }

    /** Arranca los workers (idempotente). En produccion lo hace el constructor (o_o). */
    synchronized void arrancar() {
        if (!this.workers.isEmpty()) {
            return;
        }
        for (int i = 0; i < this.hilos; i++) {
            this.workers.add(this.pool.submit(this::trabajar));
        }
    }

    // ------------------------------------------------------------------ API congelada

    /**
     * Encola un impulso para la clave. NO bloquea y es idempotente por clave en cola: dos
     * impulsos iguales seguidos = un solo trabajo (el segundo se descarta) (^-^).
     */
    public void impulsar(long clave) {
        if (!this.vivo) {
            return;
        }
        if (encolar(clave, false)) {
            PastorContadores.IMPULSOS.incrementAndGet();
        }
    }

    /**
     * Re-empuja hasta `max` claves parqueadas esperando producto. Lo llama el TICK del puente
     * (~200 ms), no un timer del scheduler: si el productor publico la celda, el chunk despierta;
     * si no, vuelve a parquearse sin ejecutar cuerpo. (o_-)
     */
    public void reimpulsarParqueados(int max) {
        int tope = Math.max(1, max);
        int n = 0;
        // 1) los que esperan PRODUCTO (NOISE estricto)
        java.util.Iterator<Long> it = this.parqueadosProducto.iterator();
        while (it.hasNext() && n < tope) {
            long k = it.next();
            it.remove();
            if (encolar(k, false)) {
                n++;
            }
        }
        // 2) los aparcados por DEPENDENCIA: son los `sin-task` del waitset del 28/10 (nadie los
        //    despierta porque el mailbox de vanilla solo reentra con un futuro pendiente).
        java.util.Iterator<Long> it2 = this.parqueadosDep.iterator();
        while (it2.hasNext() && n < tope) {
            long k = it2.next();
            it2.remove();
            if (encolar(k, false)) {
                n++;
            }
        }
        if (n > 0) {
            PastorContadores.REIMPULSOS.addAndGet(n);
        }
    }

    /** Solo tests: claves parqueadas esperando producto. (mu_mu) */
    int parqueadosParaPrueba() {
        return this.parqueadosProducto.size();
    }

    /** Apaga el motor. Los workers propios terminan; el pool externo NO se apaga (es ajeno) (o_o). */
    public void parar() {
        if (!this.vivo) {
            return;
        }
        this.vivo = false;
        this.reintentos.clear();
        this.espera.limpiar();
        this.parqueadosProducto.clear();
        this.parqueadosDep.clear();
        synchronized (this.candado) {
            this.candado.notifyAll();
        }
        if (this.poolPropio) {
            // ⊘ shutdownNow: interrumpiria un worker DENTRO de un cuerpo de vanilla, el cuerpo
            // lanzaria y ChunkMap.applyStep convertiria eso en crash del hilo principal en pleno
            // DONE. Los workers salen solos (vivo=false + wait de 2 ms en tomar()). (x_x)
            this.pool.shutdown();
        }
        LOGGER.info("[pastor] avanzador parado");
    }

    /**
     * SOLO tests: true si la cola quedo vacia y ningun worker tiene una clave en la mano. Los
     * futuros pendientes NO cuentan como ociosidad (por diseno no bloquean) (mu_mu).
     */
    public boolean esperarOciosos(long timeoutMs) {
        long limite = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        synchronized (this.candado) {
            while (this.vivo && (this.activos > 0 || !this.cola.isEmpty())) {
                long resto = limite - System.nanoTime();
                if (resto <= 0L) {
                    return this.activos == 0 && this.cola.isEmpty();
                }
                try {
                    this.candado.wait(resto / 1_000_000L, (int) (resto % 1_000_000L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return this.activos == 0 && this.cola.isEmpty();
        }
    }

    // ------------------------------------------------------------------ hilo de trabajo

    /** Ley 5 del plan: el hilo es INMORTAL - atrapa Throwable por iteracion y sigue (x_x). */
    private void trabajar() {
        while (this.vivo) {
            Long clave = tomar();
            if (clave == null) {
                return;
            }
            try {
                procesar(clave);
            } catch (Throwable t) {
                if (this.fallosWorker.incrementAndGet() <= 5) {
                    LOGGER.warn("[pastor] iteracion fallo (el hilo SIGUE): {}", t.toString());
                    LOGGER.warn("detalle", t);
                }
            } finally {
                terminar();
            }
        }
    }

    /**
     * INSTRUMENTO DE ATASCO: con la cola vacia y sin workers activos, publica el estado
     * (contadores + esperantes + reintentos + claves en vuelo). Se dispara SOLO en el ocio: no es
     * un timer del scheduler, es una sonda del socavon. (o_O)
     */
    private void avisarOcio() {
        long ahora = System.nanoTime();
        if (ahora - this.ultimoAvisoOcio < 3_000_000_000L) {
            return;
        }
        this.ultimoAvisoOcio = ahora;
        long[] enVuelo = this.estado.clavesEnVuelo();
        LOGGER.info("[pastor] ocioso {} esperantes={} reintentos={} enVuelo={} espera[{}]",
                PastorContadores.resumen(), this.espera.tamano(), this.reintentos.size(),
                enVuelo.length, this.espera.muestra(4));
    }

    /** Toma el turno MENOR (nivel, clave); null = motor parado. (o_o) */
    private Long tomar() {
        synchronized (this.candado) {
            while (this.vivo && this.cola.isEmpty()) {
                avisarOcio(); // cola vacia: si esto dura, el aviso nombra el bloqueador (o_O)
                try {
                    this.candado.wait(2L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            if (!this.vivo) {
                return null;
            }
            Turno turno = this.cola.poll();
            if (turno == null) {
                return null;
            }
            this.nivel = turno.nivel();
            this.enCola.remove(turno.clave());
            this.activos++;
            return turno.clave();
        }
    }

    /** Suelta la clave y avisa a esperarOciosos si ya no queda nada (mu_mu). */
    private void terminar() {
        synchronized (this.candado) {
            this.activos--;
            if (this.activos == 0 && this.cola.isEmpty()) {
                this.candado.notifyAll();
            }
        }
    }

    // ------------------------------------------------------------------ el paso

    /** Un impulso = como mucho UN paso de la cadena (ley: un paso a la vez; bump CAS) (o_o). */
    private void procesar(long clave) {
        if (esEnvenenada(clave)) {
            return;
        }
        int objetivo = this.tickets.objetivo(clave);
        if (objetivo < 0) {
            return; // nadie lo exige: el impulso se suelta (regla 1) (o_-).
        }
        int status = this.estado.status(clave);
        if (status < 0) {
            return; // no registrado (^-^).
        }

        GenerationChunkHolder holder;
        try {
            holder = this.buscador.buscar(clave);
        } catch (RuntimeException rehash) {
            holder = null;
        }
        if (holder == null) {
            // PARK TRANSITORIO: el holder puede nacer en el proximo tick (ticket dm). Sin vanilla
            // de respaldo (espectador) un park sin reintento es un chunk MUERTO: medido en p4b
            // (972/1089 y 117 en vuelo para siempre porque las admisiones ya habian terminado y el
            // latido de admision se apago). Reintento ACOTADO, no bucle. (x_x)
            PastorContadores.SIN_HOLDER.incrementAndGet();
            if (this.avisosSinHolder.incrementAndGet() <= 8) {
                LOGGER.warn("[pastor] sin holder en ({},{}) -> reintento acotado",
                        ChunkPos.getX(clave), ChunkPos.getZ(clave));
            }
            reintentarTransitorio(clave);
            return;
        }


        // BARRERA POR CAPAS (27/10): el NIVEL DE TICKET ya contiene la corona. ChunkLevel
        // .generationStatus(33+k) == accDep del paso FULL a radio k (leido en el vendor L17-30),
        // asi que a 8 chunks de un centro FULL el nivel 41 exige exactamente STRUCTURE_STARTS.
        // Demandar FULL plano a TODO viola la escalera: los vecinos del borde se quedan esperando
        // BIOMES/CARVERS que nadie va a generar (p4e/p4f: 1325 esperantes, 0 claims, ciclo).
        // Con este tope, cada posicion conduce hasta su profundidad de corona y el grafo es un DAG
        // por construccion, igual que en vanilla. El `objetivo` de la bandera sigue siendo el techo
        // (min). (o_O)
        ChunkStatus techo = ChunkLevel.generationStatus(holder.getTicketLevel());
        if (techo == null) {
            PastorContadores.SIN_PERMISO.incrementAndGet();
            reintentarTransitorio(clave);
            return; // nivel fuera de la escalera: no hay status que conducir (o_-).
        }
        int objetivoCorona = Math.min(objetivo, techo.getIndex());
        if (status >= objetivoCorona) {
            return; // ya esta a la profundidad que su nivel permite (regla 2) (^-^).
        }

        // CON EL BARRIER, EL ESPECTADOR ES INCONDICIONAL: el motor conduce exactamente hasta la
        // profundidad que el nivel de ticket permite (objetivoCorona), asi que todo chunk cuya
        // tarea se calla sigue teniendo quien lo lleve. La excepcion del anillo que hubo que meter
        // en p4f existia porque el motor pedia FULL plano a chunks de nivel 40 (imposible) y los
        // dejaba muertos: eso ya no ocurre. (o_O)
        if (this.espectador) {
            callarTareaVanilla(holder);
        }

        ChunkStatus siguiente = siguiente(holder);
        if (siguiente == null || siguiente.getIndex() > objetivoCorona) {
            return; // startedWork en FULL o la corona ya se alcanzo (regla 2) (mu_mu).
        }

        // Status YA pagado pero bump atrasado (promo/vanilla): se adelanta el bookkeeping por
        // CAS y NO se conduce (completeFuture lanzaria ISE, L182) (o_O).
        if (hecho(holder, siguiente)) {
            adelantar(holder, siguiente);
            this.estado.completado(clave, siguiente.getIndex());
            reimpulsar(clave, siguiente);
            return;
        }

        if (despermitido(holder, siguiente)) {
            // Tambien puede ser TRANSITORIO: highestAllowedStatus lo pone el hilo principal y el
            // worker puede leerlo un tick antes. Con vanilla callado, no reintentar = chunk muerto.
            PastorContadores.SIN_PERMISO.incrementAndGet();
            if (this.avisosSinPermiso.incrementAndGet() <= 8) {
                LOGGER.warn("[pastor] sin permiso en ({},{}) nivel={} pedido={} -> reintento acotado",
                        ChunkPos.getX(clave), ChunkPos.getZ(clave), holder.getTicketLevel(), siguiente);
            }
            reintentarTransitorio(clave);
            return;
        }

        // LEY ANTI-HUERFANO (sangre W1): sin el futuro del PADRE completo, applyStep consume el
        // bump y deja la cadena huerfana para siempre. El padre en vuelo re-empuja al terminar
        // (regla 5) (x_x).
        if (siguiente != ChunkStatus.EMPTY) {
            ChunkStatus padre = siguiente.getParent();
            if (padre == null || !hecho(holder, padre)) {
                return;
            }
        }

        // REGLA 5-BIS (enmienda 1 del contrato): el padre NO es la unica dependencia. El cuerpo
        // del paso lee vecinos POR ANILLO (WorldGenRegion usa step.directDependencies()) y si
        // falta uno lanza ReportedException; ChunkMap.applyStep la relanza en el hilo principal
        // (L640-642) y ademas setFatalException en el handle. El catch de abajo NO desactiva esa
        // bomba: la unica defensa es no llamar. (x_x)
        final StaticCache2D<GenerationChunkHolder> cache =
                crearCache(ChunkPos.getX(clave), ChunkPos.getZ(clave));
        boolean cedida = false;
        try {
            // ESPECTADOR TARDIO: la tarea de vanilla se calla SOLO si de verdad vamos a conducir
            // (permiso y dependencias ya verificados). Callarla antes castigaba a los chunks que el
            // motor NO puede mover (nivel 34 de la escalera: pedido=LIGHT sin permiso) y los dejaba
            // sin nadie: medido en p4c (143/1089 en 93 s). (x_x)
            if (this.espectador && this.tickets.objetivo(clave) > IDX_SS) {
                callarTareaVanilla(holder);
            }
            if (!dependenciasListas(clave, holder, cache, siguiente)) {
                return; // PARK: el vecino que falto re-impulsa el cuadrado r8 al completarse (o_-).
            }
            if (!this.estado.reclamar(clave, siguiente.getIndex())) {
                return; // otro lo llevaba: exclusion ganada por el (regla 6) (o_o).
            }
            this.reintentos.remove(clave); // park superado: los transitorios vuelven a cero (o_-)
            // [DELTA] (2026-10-27) ADR-0020 P5: si el CORAL tiene el cuadro de la celda, el paso
            // NOISE se PAGA con el producto (bump CAS + servir + completeFuture) y el cuerpo de
            // vanilla NO se ejecuta: el bump ya esta gastado, applyStep lanzaria ISE. El producto
            // nunca deja el futuro huesco (ley anti-hueco de W1) y devuelve false sin tocar nada
            // cuando no le compete, asi que el motor sigue su camino normal. (o_O)
            if (this.producto != null && this.producto.intentar(clave, holder, siguiente)) {
                this.parqueadosProducto.remove(clave);
                this.estado.completado(clave, siguiente.getIndex());
                reimpulsar(clave, siguiente);
                cedida = false;
                PastorContadores.PASOS.incrementAndGet(); // un paso "ejecutado" por el producto
                return;
            }
            if (this.producto != null && this.producto.faltaProducto(clave, holder, siguiente)) {
                // NOISE A GPU COMPLETO: sin producto NO se ejecuta el cuerpo de CPU. Se parquea y
                // el tick del puente re-empuja (el coral no notifica publicaciones). Park = claim
                // suelto, no colgado: si el productor no llega, el reloj lo delata. (x_x)
                this.parqueadosProducto.add(clave);
                this.estado.caido(clave, siguiente.getIndex());
                PastorContadores.SIN_DEPENDENCIA.incrementAndGet();
                return;
            }
            cedida = ejecutar(clave, holder, siguiente, cache);
        } finally {
            if (!cedida) {
                liberar(cache);
            }
        }
    }

    /**
     * Cache del paso con loader NULL-SAFE (regla 7): holder ausente = celda vacia; el refcount
     * SOLO se incrementa si el holder existe. AVISO DE SANGRE (ChunkMap L617-644): con una celda
     * null el cuerpo NPEa y ChunkMap lo convierte en ReportedException relanzada en el main
     * thread = server muerto. La red de verdad es la COBERTURA de tickets (ley 4 del plan): el
     * motor NO inventa holders, el puente los cubre. (o_o)
     */
    private StaticCache2D<GenerationChunkHolder> crearCache(int cx, int cz) {
        return StaticCache2D.create(cx, cz, this.radioCache, (x, z) -> {
            GenerationChunkHolder g;
            try {
                g = this.buscador.buscar(ChunkPos.asLong(x, z));
            } catch (RuntimeException rehash) {
                return null;
            }
            if (g == null) {
                return null;
            }
            g.increaseGenerationRefCount();
            return g;
        });
    }

    /**
     * Releases PAREJOS con los creates del loader y null-safe (los huecos no llevan release):
     * espejo de ChunkGenerationTask.releaseClaim (mu_mu).
     */
    private void liberar(StaticCache2D<GenerationChunkHolder> cache) {
        cache.forEach(g -> {
            if (g != null) {
                try {
                    this.cm.releaseGeneration(g);
                } catch (Throwable t) {
                    LOGGER.warn("[pastor] releaseGeneration fallo: {}", t.toString());
                }
            }
        });
    }

    /**
     * REGLA 5-BIS: todas las dependencias DIRECTAS del paso presentes, por anillo Chebyshev
     * (ChunkDependencies trae el status exigido a cada distancia; el anillo 0 es el propio
     * chunk). Se pregunta por el FUTURO (hecho) y no por el ChunkAccess: un exito de valor null
     * tambien cuenta como pagado. (x_x)
     */
    private boolean dependenciasListas(long clave, GenerationChunkHolder holder,
            StaticCache2D<GenerationChunkHolder> cache, ChunkStatus siguiente) {
        ChunkDependencies deps =
                ChunkPyramid.GENERATION_PYRAMID.getStepTo(siguiente).directDependencies();
        int radio = deps.size() - 1;
        if (radio < 0) {
            return true; // EMPTY no exige nada (o_o).
        }
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int dz = -radio; dz <= radio; dz++) {
            for (int dx = -radio; dx <= radio; dx++) {
                int d = Math.max(Math.abs(dx), Math.abs(dz));
                GenerationChunkHolder vecino = d == 0 ? holder : cache.get(cx + dx, cz + dz);
                ChunkStatus exigido = deps.get(d);
                if (vecino == null) {
                    PastorContadores.SIN_DEPENDENCIA.incrementAndGet();
                    this.parqueadosDep.add(clave); // sin holder: que el tick lo reintente (o_-)
                    return false;
                }
                if (hecho(vecino, exigido)) {
                    continue;
                }
                // ESPERANTE CON CALLBACK (patron Moonrise `scheduleChunkLoad(complete)`): se
                // registra ANTES de re-comprobar. Si el vecino completo entre el check y el
                // registro, la re-comprobacion lo ve; si completa despues, el que completa nos
                // encuentra. Sin esto hay wake perdido y el chunk muere (p4b: 117 muertos). (x_x)
                this.espera.esperar(clave, vecino.getPos().toLong(), exigido.getIndex());
                if (!hecho(vecino, exigido)) {
                    PastorContadores.SIN_DEPENDENCIA.incrementAndGet();
                    this.parqueadosDep.add(clave); // ademas del esperante, el tick lo reintenta (o_-)
                    return false;
                }
                // Llego en la ventana: seguimos (el esperante sobrante se limpia al dispararse).
            }
        }
        return true;
    }

    /**
     * Ejecuta el paso reclamado. Devuelve true si el cache queda CEDIDO al cierre diferido del
     * futuro (el cuerpo puede seguir leyendo vecinos en vuelo); false = ya lo solto aqui. (o_o)
     */
    private boolean ejecutar(long clave, GenerationChunkHolder holder, ChunkStatus siguiente,
                             StaticCache2D<GenerationChunkHolder> cache) {
        final int cx = ChunkPos.getX(clave);
        final int cz = ChunkPos.getZ(clave);
        CompletableFuture<ChunkResult<ChunkAccess>> futuro = null;
        try {
            ChunkStep paso = ChunkPyramid.GENERATION_PYRAMID.getStepTo(siguiente);
            futuro = holder.applyStep(paso, this.cm, cache);
        } catch (Throwable explosivo) {
            PastorContadores.EXPLOSIONES.incrementAndGet();
            this.estado.caido(clave, siguiente.getIndex());
            envenenar(clave);
            if (this.avisosExplosion.incrementAndGet() <= 8) {
                LOGGER.warn("[pastor] applyStep({}) en ({},{}) EXPLOTO: la clave queda "
                        + "ENVENENADA (sin reintento): {}", siguiente, cx, cz,
                        explosivo.toString());
            }
            return false;
        }
        if (futuro == null) {
            this.estado.caido(clave, siguiente.getIndex());
            return false;
        }
        PastorContadores.PASOS.incrementAndGet();

        ChunkResult<ChunkAccess> ahora;
        try {
            ahora = futuro.getNow(null);
        } catch (Throwable t) {
            // Futuro completado de forma excepcional (completeFuture ISE dentro del handle,
            // ReportedException...): se cuenta y se suelta el claim (regla 9) (x_x).
            PastorContadores.CICATRICES.incrementAndGet();
            this.estado.caido(clave, siguiente.getIndex());
            return false;
        }
        if (ahora == null) {
            // PENDIENTE: no se espera. La continuacion es OTRO impulso, armado aqui mismo (regla
            // 9). El cache viaja con el futuro: el cuerpo puede seguir leyendo vecinos y sus
            // refcounts no se pueden soltar antes de que termine (mu_mu).
            PastorContadores.EN_VUELO.incrementAndGet();
            futuro.whenComplete((resultado, error) -> cerrarEnVuelo(clave, holder, siguiente,
                    resultado, error, cache));
            return true;
        }
        if (!ahora.isSuccess()) {
            this.estado.caido(clave, siguiente.getIndex()); // fallo del paso: status NO cambia.
            return false;
        }
        if (!hecho(holder, siguiente)) {
            // Exito en la copia pero el futuro del holder no quedo pagado: no es nuestro (x_x).
            PastorContadores.CICATRICES.incrementAndGet();
            this.estado.caido(clave, siguiente.getIndex());
            return false;
        }
        PastorContadores.COMPLETADOS.incrementAndGet();
        this.estado.completado(clave, siguiente.getIndex());
        reimpulsar(clave, siguiente);
        return false;
    }

    /** Cierre de un futuro pendiente: completa el estado, re-impulsa y JAMAS propaga (regla 9). */
    private void cerrarEnVuelo(long clave, GenerationChunkHolder holder, ChunkStatus siguiente,
                               ChunkResult<ChunkAccess> resultado, Throwable error,
                               StaticCache2D<GenerationChunkHolder> cache) {
        try {
            if (error != null || resultado == null || !resultado.isSuccess()
                    || !hecho(holder, siguiente)) {
                // Cicatriz: el bump se gano pero el status no quedo pagado (W1/W2) (x_x).
                PastorContadores.CICATRICES.incrementAndGet();
                this.estado.caido(clave, siguiente.getIndex());
                return;
            }
            this.estado.completado(clave, siguiente.getIndex());
            reimpulsar(clave, siguiente);
        } catch (Throwable t) {
            PastorContadores.CICATRICES.incrementAndGet();
            LOGGER.warn("[pastor] cierre de futuro fallo en ({},{}): {}",
                    ChunkPos.getX(clave), ChunkPos.getZ(clave), t.toString());
        } finally {
            liberar(cache); // el claim del cache termina cuando termina el cuerpo (o_o).
        }
    }

    // ------------------------------------------------------------------ piezas

    /**
     * Siguiente status legal para el bump: startedWork + 1 (parent EXACTO, ISE si se salta).
     * null = startedWork ya es FULL (nada que conducir) (o_o).
     */
    private static ChunkStatus siguiente(GenerationChunkHolder holder) {
        ChunkStatus started = holder.startedWork.get();
        int idx = started == null ? -1 : started.getIndex();
        int n = idx + 1;
        return n >= 0 && n < ESTADOS.size() ? ESTADOS.get(n) : null;
    }

    /**
     * "El status esta pagado": su futuro existe y completo con exito. Se pregunta por el FUTURO
     * (no por getChunkIfPresentUnchecked, que devuelve null con exito de valor null y ademas
     * esconde el caso de un futuro Fail ya resuelto) (mu_mu).
     */
    private static boolean hecho(GenerationChunkHolder holder, ChunkStatus status) {
        AtomicReferenceArray<CompletableFuture<ChunkResult<ChunkAccess>>> ranuras = holder.futures;
        if (ranuras == null) {
            return false;
        }
        CompletableFuture<ChunkResult<ChunkAccess>> f = ranuras.get(status.getIndex());
        if (f == null) {
            return false;
        }
        try {
            return f.getNow(NADA).isSuccess();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Espejo del CAS de vanilla para un status YA pagado: mueve el bump sin ejecutar cuerpo (^-^). */
    private static void adelantar(GenerationChunkHolder holder, ChunkStatus siguiente) {
        ChunkStatus actual = holder.startedWork.get();
        holder.startedWork.compareAndSet(actual, siguiente);
    }

    /**
     * ESPECTADOR: calla la tarea de generacion de vanilla de ESTE chunk para que deje de competir
     * por los bumps. Se usa su API PUBLICA (`markForCancellation`): su `runUntilWait` suelta el
     * claim y sale sin conducir. El campo `task` (AtomicReference) solo se LEE - el
     * compareAndSet es de vanilla. Si vanilla vuelve a crear tarea (cambio de nivel de ticket),
     * el siguiente impulso la vuelve a callar: es idempotente y se autocura. (o_O)
     */
    private static void callarTareaVanilla(GenerationChunkHolder holder) {
        java.util.concurrent.atomic.AtomicReference<net.minecraft.server.level.ChunkGenerationTask> ref =
                holder.task;
        if (ref == null) {
            return;
        }
        net.minecraft.server.level.ChunkGenerationTask tarea = ref.get();
        if (tarea != null) {
            tarea.markForCancellation();
            PastorContadores.TAREAS_CALLADAS.incrementAndGet();
        }
    }

    /**
     * Capa no permitida (regla 4). El techo de `ChunkLevel.generationStatus` se consulta para
     * distinguir "falta ticket" (el puente escala) de "el gradiente ya no da mas" (nada que
     * escalar): en ambos casos el motor SUELTA, solo cambia el aviso (o_-).
     */
    private static boolean despermitido(GenerationChunkHolder holder, ChunkStatus siguiente) {
        boolean no;
        try {
            no = holder.isStatusDisallowed(siguiente);
        } catch (RuntimeException t) {
            no = true;
        }
        if (!no) {
            return false;
        }
        ChunkStatus techo = ChunkLevel.generationStatus(holder.getTicketLevel());
        if (techo != null && siguiente.isAfter(techo) && LOGGER.isDebugEnabled()) {
            LOGGER.debug("[pastor] techo: ({},{}) nivel={} techo={} pedido={}",
                    holder.getPos().x, holder.getPos().z, holder.getTicketLevel(), techo, siguiente);
        }
        return true;
    }

    /**
     * Re-impulsa SOLO el radio en el que el status recien completado es dependencia DIRECTA de
     * algun paso (formula exacta; `radioReimpulso` es el tope de seguridad). Antes se barria el
     * cuadrado 17x17 entero en cada completado: 289 encolados por status con UN candado global
     * detras (~4 M de secciones criticas por pregen r16). Ahora SS empuja r8 (289) y el resto
     * r0/r1: ~330 k en total. Misma semantica: un chunk solo puede desbloquearse donde la
     * dependencia existe. (o_O)
     */
    private void reimpulsar(long clave, ChunkStatus completado) {
        int cx = ChunkPos.getX(clave);
        int cz = ChunkPos.getZ(clave);
        // 1) ESPERANTES EXACTOS: los que se registraron esperando (clave, completado). Es el
        //    callback de un solo uso; quitar el barrido pierde ~4 M de encolados (L7: delta, no
        //    barrido) y elimina el wake perdido por construccion. (o_O)
        long[] despiertos = this.espera.despertar(clave, completado.getIndex());
        for (long k : despiertos) {
            if (encolar(k, true)) {
                PastorContadores.REIMPULSOS.incrementAndGet();
            }
        }
        // 2) El barrido geometrico se queda como RED DE SEGURIDAD del radio exacto (dependencias
        //    de pasos que no pasan por el registro: re-comprobaciones y veinos no registrados).
        int r = Math.min(this.radioReimpulso, RADIO_DE_DEPENDENCIA[completado.getIndex()]);
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                long k = ChunkPos.asLong(cx + dx, cz + dz);
                if (!this.estado.contiene(k)) {
                    continue; // solo claves registradas: el pastor no inventa demanda (o_o).
                }
                if (encolar(k, true)) {
                    PastorContadores.REIMPULSOS.incrementAndGet();
                }
            }
        }
    }

    /** Encolado interno con dedupe; true si la clave entro de verdad (se usa para contar) (^-^). */
    private boolean encolar(long clave, boolean nivelSiguiente) {
        if (!this.vivo) {
            return false;
        }
        synchronized (this.candado) {
            if (this.envenenadas.contains(clave)) {
                return false;
            }
            if (!this.enCola.add(clave)) {
                return false;
            }
            this.cola.add(new Turno(nivelSiguiente ? this.nivel + 1 : this.nivel, clave));
            this.candado.notifyAll();
            return true;
        }
    }

    /**
     * Reintento ACOTADO para parks TRANSITORIOS (holder aun sin nacer, techo aun sin actualizar):
     * maximo 8 vueltas por clave. Los parks por DEPENDENCIA no entran aqui: tienen su evento
     * (el completado del blocker) y reintentarlos seria un bucle caliente. (o_-)
     */
    private void reintentarTransitorio(long clave) {
        java.util.concurrent.atomic.AtomicInteger n =
                this.reintentos.computeIfAbsent(clave, k -> new java.util.concurrent.atomic.AtomicInteger());
        if (n.incrementAndGet() <= 8) {
            encolar(clave, true);
        }
    }

    private boolean esEnvenenada(long clave) {
        synchronized (this.candado) {
            return this.envenenadas.contains(clave);
        }
    }

    private void envenenar(long clave) {
        synchronized (this.candado) {
            this.envenenadas.add(clave);
            this.cola.removeIf(turno -> turno.clave() == clave);
            this.enCola.remove(clave);
        }
    }
}