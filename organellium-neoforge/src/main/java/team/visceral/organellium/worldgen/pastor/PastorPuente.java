// [DELTA] (2026-10-27) ADR-0020 PASTOR: EL PUENTE con vanilla (arranque, altas de ticket, parada).
// Por que existe: el motor (PastorAvanza) posee el CUANDO, pero la demanda y la cobertura se
// declaran por la PUERTA OFICIAL de vanilla - DistanceManager.addTicket desde el hilo del
// servidor - y los objetos de mundo siguen siendo de vanilla (contrato L11 del ADR). Este
// fichero es el unico punto donde el pastor toca el DistanceManager. (o_o)
//
// Reglas que respeta, todas pagadas en sangre:
// 1. Banderas LEIDAS VIGENTES por llamada (landmine 18): jamas en static final. El log de
//    arranque es la prueba L9 de que el -D llego al JVM. (u_u)
// 2. Cero efectos con el flag apagado: la PRIMERA linea de arrancar() es el check. (mu_mu)
// 3. Estado construido del TODO antes de publicarse: `avanza` es la ultima escritura y es lo
//    que vivo() lee (nunca un puente a medio construir). (o_O)
// 4. Todo ticket de anillo que se pone se libera en parar(): 0 huerfanos. (T_T)
// 5. El anillo es DEMANDA DE COBERTURA (ley 4 del plan): pide SS por delante de la ola y NO se
//    registra en PastorEstado - (2*ring+1)^2-1 claves por admision agotarian el tope del
//    estado, que es de los chunks que el pastor CONDUCE, no de los que vanilla cubre. (=^.^=)
package team.visceral.organellium.worldgen.pastor;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puente entre el driver de pregen (hilo del servidor) y el motor del pastor.
 *
 * <p>Contrato: {@code docs/plans/pastoreo-contratos.md} seccion 2.5 (congelado). Este fichero
 * NO conduce estados ni ejecuta pasos: solo declara DEMANDA (tickets) y arranca/para el motor.
 * El avanzado real vive en {@link PastorAvanza}, el estado en {@link PastorEstado} y la
 * contabilidad de exigencias en {@link PastorTickets}. (^o^)</p>
 */
public final class PastorPuente {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Pastor");

    // Claves de bandera: constantes de TEXTO (no valores) - el VALOR se lee por llamada, asi el
    // operador puede encender/apagar entre corridas del harness sin recompilar. (mu_mu)
    private static final String FLAG_ON = "organellium.pastor";
    private static final String FLAG_HILOS = "organellium.pastor.hilos";
    private static final String FLAG_RING = "organellium.pastor.ring";
    private static final String FLAG_OBJETIVO = "organellium.pastor.objetivo";
    private static final String FLAG_RADIO = "organellium.pastor.radio";
    private static final String FLAG_REIMPULSO = "organellium.pastor.reimpulso";

    // Topes de CORDURA (no son banderas: no se miden, solo evitan que un typo en un -D pida
    // 10^6 tickets o 512 hilos). El valor por defecto del contrato no se toca. (o_o)
    private static final int TOPE_ESTADO = 16384;
    private static final int MAX_RING = 16;
    private static final int MAX_HILOS = 32;
    private static final int MAX_RADIO_CACHE = 33;
    private static final int MAX_REIMPULSO = 32;

    /**
     * Objetivo por defecto: **FULL**, no SURFACE. Motivo medido en el driver (2026-10-27):
     * `chunksPerSec` cuenta chunks que alcanzaron **FULL** (`getChunkNow != null`, L508-524).
     * Parar el pastor en SURFACE deja la banda CARVERS/FEATURES/LIGHT/FULL en manos del mailbox
     * de vanilla, que es exactamente el reloj que este ADR viene a sustituir: la metrica no se
     * moveria por construccion. `-Dorganellium.pastor.objetivo=surface` sigue disponible como
     * experimento controlado. (o_O)
     */
    private static final String OBJETIVO_POR_DEFECTO = "full";

    /**
     * Hilos por defecto = APC-1 (el mismo presupuesto que usa el worldgen de vanilla, que ya
     * respeta `-XX:ActiveProcessorCount`). Los hilos del pastor son ADICIONALES al pool del
     * worldgen: los cuerpos se ejecutan en el hilo que llama a applyStep, asi que este numero es
     * el que decide cuantos cuerpos corren a la vez. Con 4 fijos y APC=6 el techo de trabajo
     * queda por debajo del presupuesto de CPU. (mu_mu)
     */
    private static final int HILOS_POR_DEFECTO =
            Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

    /** EMPTY es el estado 0 de {@code ChunkStatus.getStatusList()} (el primero de la cadena). */
    private static final int STATUS_EMPTY = 0;

    /**
     * Ticket PROPIO del anillo (clave {@link Unit}, sin timeout): el nivel lo pone el que exige
     * -{@code ChunkLevel.byStatus(STRUCTURE_STARTS)}- y se retira con la MISMA terna
     * (type, level, key) o queda huerfano. Nombre del contrato: {@code organellium-pastor}. (u_u)
     */
    private static final TicketType<Unit> ANILLO_TICKET =
            TicketType.create("organellium-pastor", (a, b) -> 0);

    // Estado vivo. `avanza` es el INTERRUPTOR de publicacion (vivo() lo lee) y va siempre el
    // ultimo al arrancar y el primero al parar (landmine 18: nadie ve medio puente). (o_O)
    private static volatile PastorEstado estado;
    private static volatile PastorTickets tickets;
    private static volatile PastorAvanza avanza;
    private static volatile ServerLevel nivel;
    /** Nivel crudo del ticket de anillo (byStatus(SS)); se guarda para liberar el MISMO nivel. */
    private static volatile int nivelAnillo = -1;

    /** Dedupe del anillo: un chunk pide su ticket de cobertura UNA vez por sesion. (^o^) */
    private static final Set<Long> anillo = ConcurrentHashMap.newKeySet();

    private PastorPuente() {
    }

    /**
     * Arranca el pastor para {@code level} si {@code organellium.pastor} esta encendido.
     *
     * @return true si ESTA llamada construyo el pastor; false si el flag esta apagado (sin
     *         efectos), si ya habia uno vivo o si no hay nivel.
     */
    public static synchronized boolean arrancar(ServerLevel level) {
        if (!Boolean.getBoolean(FLAG_ON)) {
            return false; // cero efectos con el flag apagado (ley del contrato). (mu_mu)
        }
        if (level == null || avanza != null) {
            return false; // sin nivel no hay ChunkMap; con motor vivo esto es idempotente. (u_u)
        }
        // Lectura VIGENTE de cada bandera (una vez por arranque: el resto de la sesion usa estos
        // valores, y el log de abajo los publica como prueba L9). (o_o)
        String objetivo = System.getProperty(FLAG_OBJETIVO, OBJETIVO_POR_DEFECTO);
        int hilos = clamp(Integer.getInteger(FLAG_HILOS, HILOS_POR_DEFECTO), 1, MAX_HILOS);
        int ring = clamp(Integer.getInteger(FLAG_RING, 12), 0, MAX_RING);
        int radio = clamp(Integer.getInteger(FLAG_RADIO, 16), 1, MAX_RADIO_CACHE);
        // reimpulso lo consume el MOTOR (parametro suyo, default 8); aqui solo se lee para que el
        // log diga el valor real que vera el motor (si el -D no llego, ambos leen 8). (mu_mu)
        int reimpulso = clamp(Integer.getInteger(FLAG_REIMPULSO, 8), 0, MAX_REIMPULSO);

        // Construccion completa en locales: nada se publica hasta que todo existe. (o_O)
        PastorEstado est = new PastorEstado(TOPE_ESTADO);
        PastorTickets tix = new PastorTickets();
        // [DELTA] (2026-10-27) ADR-0020 P5: el producto del CORAL viaja con el motor. Con la
        // bandera OFF el objeto existe pero `disponible()` es false: cero efecto. (o_O)
        PastorAvanza av = new PastorAvanza(level.getChunkSource().chunkMap, est, tix,
                radio, hilos, null, new PastorProducto(level));

        estado = est;
        tickets = tix;
        nivel = level;
        nivelAnillo = ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);
        anillo.clear(); // sesion nueva = dedupe nuevo (los tickets viejos murieron en parar). (T_T)
        avanza = av;    // ULTIMA escritura: desde aqui el puente esta vivo. (^o^)

        LOGGER.info("[pastor] arrancado hilos={} ring={} objetivo={} radio={} reimpulso={} idx={} espectador={}",
                hilos, ring, objetivo, radio, reimpulso, objetivoIdx(objetivo),
                Boolean.getBoolean("organellium.pastor.espectador"));
        return true;
    }

    /**
     * Declara la demanda de un chunk admitido por el driver: alta de estado + exigencia del
     * objetivo en el core, y cobertura SS en el anillo r=ring.
     *
     * <p>SOLO desde el hilo del servidor: toca el {@link DistanceManager} por la puerta oficial
     * ({@code addTicket}); el pastor jamas llama a esa ruta desde sus hilos (contrato L11). (u_u)</p>
     */
    public static void exigirAdmitido(int chunkX, int chunkZ) {
        PastorAvanza av = avanza;
        PastorTickets tix = tickets;
        PastorEstado est = estado;
        if (av == null || tix == null || est == null) {
            return; // pastor apagado/parado: el driver no tiene que saberlo. (o_o)
        }
        long clave = ChunkPos.asLong(chunkX, chunkZ);
        int objetivo = objetivoIdx();
        // ALTA DEL CORE: registrar en EMPTY (idempotente; false = ya estaba o tope lleno) y
        // exigir el objetivo. El IMPULSO es lo que convierte la exigencia en trabajo: sin el,
        // el motor no sabe que hay demanda y todo el ADR se queda en una tabla. (mu_mu)
        est.registrar(clave, STATUS_EMPTY);
        tix.exigir(clave, objetivo);
        PastorContadores.TICKETS_ALTA.incrementAndGet();
        av.impulsar(clave);

        // ANILLO DE COBERTURA (ley 4: cobertura antes que audacia): pide SS alrededor para que
        // los cuerpos del core lean vecinos con holder. El dedupe es por posicion y de por vida
        // de la sesion: repetir la exigencia del mismo anillo no multiplica tickets. (^o^)
        int ring = clamp(Integer.getInteger(FLAG_RING, 12), 0, MAX_RING);
        if (ring == 0) {
            return;
        }
        ServerLevel lvl = nivel;
        if (lvl == null) {
            return;
        }
        DistanceManager dm;
        try {
            dm = lvl.getChunkSource().chunkMap.getDistanceManager();
        } catch (Throwable t) {
            // El driver sigue: sin DistanceManager el anillo no se puede declarar, pero el core
            // ya tiene su exigencia (se pierde cobertura, no la corrida). (T_T)
            LOGGER.warn("[pastor] sin DistanceManager para el anillo: {}", t.toString());
            return;
        }
        int nivelTicket = nivelAnillo > 0
                ? nivelAnillo
                : ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);
        int ss = ssIdx();
        for (long k : ringDe(chunkX, chunkZ, ring)) {
            if (anillo.add(k)) { // primera vez en la sesion: ticket + demanda + alta (o_O)
                // DEMANDA = TECHO (no SS): la profundidad real de la corona la pone el NIVEL DE
                // TICKET del chunk (ChunkLevel.generationStatus = accDep del FULL a ese radio) y el
                // motor la aplica como tope. Pedir SS plano dejaba sin BIOMES/CARVERS a los vecinos
                // del borde que el core necesita a r1. (o_O)
                tix.exigir(k, objetivo);
                // SIN TICKET PROPIO PARA EL ANILLO (27/10): un ticket a nivel 44 NO radia la
                // escalera (solo aporta el holder). La profundidad de la corona la radia vanilla
                // desde cada ticket 33: 33+d = accDep del FULL a radio d. Con nuestro 44 clavado,
                // la esquina del anillo creia merecer EMPTY y el vecino que le pedia SS a r8 se
                // quedaba esperando para siempre (sonda p4g: espera[(27,27)@1 (19,19)@3]).
                // Se deja que la propagacion de los 33 del CORE cree los holders con su nivel REAL.
                // El set `anillo` se mantiene: es la lista de posiciones que el pastor registra y
                // conduce, y liberarAnillo() queda como no-op (nada que retirar). (o_O)
                // [DELTA] (2026-10-27) ADR-0020 P3: el anillo TAMBIEN lo conduce el pastor. Dejarlo
                // solo al ticket dm reimporta la cadencia ajena (ChunkGenerationTask) justo en el
                // anillo donde el CORE lee (dependencia SS r8 del guardia 5-bis): el borde parquea
                // esperando a vanilla y el plateau vuelve por la puerta de atras. El ticket sigue
                // siendo lo que CREA el holder; el impulso es lo que lo mueve. (o_-)
                est.registrar(k, STATUS_EMPTY);
                PastorContadores.TICKETS_ALTA.incrementAndGet();
            }
            // LATIDO DE ADMISION ACOTADO: solo se re-impulsa lo que AUN no llego a SS. Antes se
            // empujaban las 624 claves de anillo en CADA admision (523 k impulsos medidos en p4,
            // 124 por paso ejecutado) para reanimar parks; ahora los parks por dependencia tienen
            // esperante con callback (PastorEspera) y esto queda como red para SIN_HOLDER (holder
            // que aun no ha nacido). Coste cuando ya esta todo: una lectura de mapa. (o_-)
            if (est.status(k) < ss) {
                av.impulsar(k);
            }
        }
    }

    /**
     * Apaga el motor y deja el DistanceManager como estaba: libera TODOS los tickets de anillo
     * registrados y limpia estado/tickets. Idempotente (sin pastor vivo no hace nada). (T_T)
     */
    public static synchronized void parar() {
        PastorAvanza av = avanza;
        if (av == null) {
            return;
        }
        avanza = null; // PRIMERO: exigirAdmitido deja de exigir mientras se libera. (o_O)
        int liberados = liberarAnillo();
        try {
            av.parar();
        } catch (Throwable t) {
            // Un fallo del motor no puede dejar tickets vivos: se informa y se sigue limpiando. (u_u)
            LOGGER.warn("[pastor] el parar del motor fallo: {}", t.toString());
        }
        PastorEstado est = estado;
        PastorTickets tix = tickets;
        if (est != null) {
            est.limpiar();
        }
        if (tix != null) {
            tix.limpiar();
        }
        estado = null;
        tickets = null;
        nivel = null;
        nivelAnillo = -1;
        LOGGER.info("[pastor] parado anillo={} {} {}",
                liberados, PastorContadores.resumen(), PastorProducto.resumen());
    }

    /**
     * LATIDO DEL PUENTE (una vez por tick del servidor): re-empuja los chunks parqueados esperando
     * producto. Es el despertar del NOISE A GPU COMPLETO - el coral no notifica cuando publica una
     * celda, asi que el unico evento barato y honesto es el tick. (o_-)
     */
    public static void tick() {
        PastorAvanza av = avanza;
        if (av == null) {
            return;
        }
        av.reimpulsarParqueados(64);
    }

    /** Hay motor vivo (el driver no declara demanda si no). (o_o) */
    public static boolean vivo() {
        return avanza != null;
    }


    // ------------------------------------------------------------------ OLEADA (ADR-0021)
    /** Bandera de la campana de capas (ambas zonas del kts; default OFF). (o_-) */
    public static final String FLAG_OLEADA = "organellium.pastor.oleada";

    private static volatile Thread hiloOleada;

    /**
     * Arranca la oleada sobre el cuadrado de radio `radio` (hilo PROPIO: bloquea por capas, no puede
     * correr en el del servidor ni en el pool de worldgen). (o_O)
     */
    public static synchronized void oleada(net.minecraft.server.level.ServerLevel level, int radio,
                                           int hilos) {
        if (!Boolean.getBoolean(FLAG_OLEADA) || level == null || hiloOleada != null) {
            return;
        }
        final PastorEstado est = new PastorEstado(16384);
        final PastorAvanza.Buscador buscador = clave -> {
            try {
                return level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(clave);
            } catch (RuntimeException rehash) {
                return null;
            }
        };
        final java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(Math.max(2, hilos), r -> {
                    Thread t = new Thread(r, "organellium-oleada-" + System.nanoTime() % 1000);
                    t.setDaemon(true);
                    return t;
                });
        // Se registra el area INFLADA por el mayor radio de dependencia (8: SS): la capa de
        // SS toca la corona y necesita celda en el estado. (o_O)
        final long[] posiciones = cuadro(radio);
        final long[] corona = cuadro(radio + 8);
        for (long k : corona) {
            est.registrar(k, -1);
        }
        final int objetivo = objetivoIdx();
        Thread t = new Thread(() -> {
            try {
                PastorOleada oleada = new PastorOleada(level.getChunkSource().chunkMap, buscador, est,
                        pool, 16);
                oleada.correrHasta(posiciones, objetivo, 180_000L);
            } catch (Throwable ex) {
                LOGGER.warn("[pastor] oleada termino con {}", ex.toString());
            } finally {
                pool.shutdownNow();
            }
        }, "organellium-oleada");
        t.setDaemon(true);
        hiloOleada = t;
        t.start();
        LOGGER.info("[pastor] OLEADA arrancada radio={} objetivo={} posiciones={} hilos={}", radio,
                objetivo, posiciones.length, hilos);
    }

    /** Cuadrado Chebyshev del area (claves), orden determinista. (mu_mu) */
    private static long[] cuadro(int radio) {
        int r = Math.max(1, radio);
        long[] salida = new long[(2 * r + 1) * (2 * r + 1)];
        int i = 0;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                salida[i++] = ChunkPos.asLong(dx, dz);
            }
        }
        return salida;
    }

    /** Linea unica para el log del driver: estado del puente + contadores de la sesion. (^o^) */
    public static String resumen() {
        PastorEstado est = estado;
        PastorTickets tix = tickets;
        return "vivo=" + (avanza != null)
                + " objetivos=" + (tix == null ? 0 : tix.tamano())
                + " estado=" + (est == null ? 0 : est.tamano())
                + " anillo=" + anillo.size()
                + " " + PastorContadores.resumen();
    }

    /**
     * Indice del objetivo pedido por {@code organellium.pastor.objetivo} (default "surface"),
     * resuelto por NOMBRE sobre {@code ChunkStatus.getStatusList()} sin importar mayusculas.
     * Desconocido = aviso + SURFACE (nunca deja el pastor sin objetivo). (mu_mu)
     */
    static int objetivoIdx() {
        return objetivoIdx(System.getProperty(FLAG_OBJETIVO, OBJETIVO_POR_DEFECTO));
    }

    /** Variante pura (sin propiedades) para el test y para el log del arranque. (u_u) */
    static int objetivoIdx(String nombre) {
        List<ChunkStatus> lista = ChunkStatus.getStatusList();
        int surface = lista.indexOf(ChunkStatus.SURFACE);
        if (nombre == null || nombre.isBlank()) {
            return surface;
        }
        String buscado = nombre.trim();
        for (int i = 0; i < lista.size(); i++) {
            // LANDMINE MEDIDO (2026-10-27): ChunkStatus.getName() NO devuelve "surface", devuelve
            // la CLAVE CON NAMESPACE ("minecraft:surface"). Comparar solo contra el nombre dejaba
            // el flag en el fallback SIEMPRE (el paseo tiene el mismo agujero y no se noto porque
            // su fallback era su default). Se aceptan las dos formas. (o_O)
            String completo = lista.get(i).getName();
            String ruta = completo;
            int dosPuntos = completo.indexOf(':');
            if (dosPuntos >= 0) {
                ruta = completo.substring(dosPuntos + 1);
            }
            if (completo.equalsIgnoreCase(buscado) || ruta.equalsIgnoreCase(buscado)) {
                return i;
            }
        }
        LOGGER.warn("[pastor] objetivo '{}' desconocido: cae a SURFACE (idx={})", buscado, surface);
        return surface;
    }

    /**
     * Cuadrado Chebyshev de radio {@code radio} alrededor de (chunkX, chunkZ) SIN el centro, en
     * orden determinista (dz ascendente, dx ascendente) y sin duplicados. Puro: lo valida el
     * test sin ServerLevel. (^o^)
     */
    static long[] ringDe(int chunkX, int chunkZ, int radio) {
        int r = Math.max(0, radio);
        if (r == 0) {
            return new long[0];
        }
        long[] out = new long[(2 * r + 1) * (2 * r + 1) - 1];
        int i = 0;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                if (dx == 0 && dz == 0) {
                    continue; // el centro es el CORE, no cobertura. (o_o)
                }
                out[i++] = ChunkPos.asLong(chunkX + dx, chunkZ + dz);
            }
        }
        return out;
    }

    /** Indice de STRUCTURE_STARTS (la cobertura barata que la ola necesita). (mu_mu) */
    private static int ssIdx() {
        return ChunkStatus.getStatusList().indexOf(ChunkStatus.STRUCTURE_STARTS);
    }

    /**
     * Retira del DistanceManager cada ticket de anillo puesto por el puente. Empareja la terna
     * completa (tipo, nivel, clave): un nivel distinto = ticket huerfano. (T_T)
     *
     * @return tickets retirados (0 si no habia anillo o no habia nivel que tocar)
     */
    private static int liberarAnillo() {
        if (anillo.isEmpty()) {
            return 0;
        }
        int liberados = 0;
        ServerLevel lvl = nivel;
        int nivelTicket = nivelAnillo > 0
                ? nivelAnillo
                : ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);
        if (lvl != null) {
            try {
                DistanceManager dm = lvl.getChunkSource().chunkMap.getDistanceManager();
                for (long k : anillo) {
                    try {
                        dm.removeTicket(ANILLO_TICKET, new ChunkPos(k), nivelTicket, Unit.INSTANCE);
                        liberados++;
                    } catch (Throwable t) {
                        // Se informa y se sigue: un fallo no puede abandonar el resto del anillo. (u_u)
                        LOGGER.warn("[pastor] removeTicket fallo en ({},{}): {}",
                                ChunkPos.getX(k), ChunkPos.getZ(k), t.toString());
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("[pastor] sin DistanceManager al parar: {}", t.toString());
            }
        }
        anillo.clear();
        return liberados;
    }

    /** Cordura de bandera numerica (el default del contrato queda intacto). (o_o) */
    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}