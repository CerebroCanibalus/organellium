// [DELTA] (2026-10-27) ADR-0019 W1: EL PASEADOR. Hilo propio (clase worker, JAMAS server
// thread) que empuja la cadena vanilla de los holders del MANIFIESTO por adelantado del wake.
// Contratos del vendor que este hilo pisa (todos leidos en build/_extract, ⊘ inventados):
//  * UN PASO A LA VEZ: `acquireStatusBump` (GenerationChunkHolder L215-224) tira ISE si
//    `startedWork` esta DETRAS del padre del status pedido (el caso "SS en frio" que ya mordio
//    a FastSS). La base del siguiente paso es max(persisted, startedWork), NUNCA un salto.
//  * Cache radio-need: StaticCache2D.get FUERA de rango LANZA (no devuelve null) - el radio se
//    construye con la formula exacta de ChunkGenerationTask.create(): getStepTo(next)
//    .getAccumulatedRadiusOf(EMPTY).
//  * applyStep es la puerta AT de siempre (accesstransformer L112); el loser de un bump CAS
//    obtiene el futuro existente SIN adjuntar handle: no hay doble completado (L64/L167-183).
//  * ⊘ managedBlock, ⊘ esperar futuros, ⊘ tocar objetos Task ajenos: si el paso queda en vuelo
//    se RE-OFRECE al final (rotacion, patron Corazon) y el wake de vanilla es el plan B - que
//    es exactamente el comportamiento de hoy: el paseo solo añade adelanto, nunca riesgo.
//  * Permisos: capa `isStatusDisallowed` -> escalamos ticket PROPIO ("organellium-paseo") al
//    nivel EXACTO ChunkLevel.byStatus(next) (33+radioAcumuladoFULL), lo que vanilla propaga a
//    sus anillos con el gradiente del jugador. Las escaladas se liberan en parar() (⊘ huerfas).
// Presupuesto por beat: pasos (`organellium.paseo.pasos` 64) y ms (`organellium.paseo.ms` 8);
// el menor manda; por entrada ademas tope de capas por beat (4). Kill-switch global
// `organellium.paseo` (default OFF: el hilo ni nace). (o_O)
package team.visceral.organellium.worldgen.paseo;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

public final class OrganelliumPaseador implements Runnable {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/paseo");

    /** Ticket propio: level = byStatus(exacto). Timeout 0 (lo quitamos nosotros). */
    private static final TicketType<Unit> PASEO_TICKET =
            TicketType.create("organellium-paseo", (a, b) -> 0);

    public static volatile OrganelliumManifiesto MANIFIESTO;
    private static volatile OrganelliumPaseador ACTUAL;

    private final ChunkMap cm;
    private final DistanceManager dm;
    /** [DELTA] W2: la promo necesita el nivel (structure manager, randomState, enganche). */
    private final net.minecraft.server.level.ServerLevel level;
    private final List<ChunkStatus> statuses = ChunkStatus.getStatusList();
    private final int objetivoIdx;
    private volatile boolean vivo = true;

    // (posKey -> niveles escalados) para la liberacion. Cada capa nueva del walk puede pedir
    // un nivel MAS FUERTE (menor numero = mas permitido: byStatus baja al subir de status), asi
    // que se guarda la LISTA y solo se añade el nivel si aun no esta. ⊘ el bug del primero
    // unico: ticket 44 (SS) no permite BIOMES (36) y el paseo giraria en sinPermiso para siempre.
    private final Map<Long, java.util.List<Integer>> escaladas = new HashMap<>();

    private final int pasosPorBeat = Math.max(1,
            Integer.getInteger("organellium.paseo.pasos", 64));
    private final long msPorBeat = Math.max(1L,
            Long.getLong("organellium.paseo.ms", 8L)) * 1_000_000L;
    private final long beatNs = Math.max(200_000L,
            Long.getLong("organellium.paseo.beatMs", 2L) * 1_000_000L);
    private static final int CAPA_POR_ENTRADA = 4;
    /**
     * Radio del cache de drive: 16 > todo radio acumulado del paso FULL (max real 11). La
     * tabla del paso result6 CORTA para lecturas reales del cuerpo (crash smoke3: IAE de
     * StaticCache2D fuera de rango -> ReportedException ARROJADA AL MAIN THREAD por
     * ChunkMap.applyStep L640-643: ⊘ hay forma de contener ese dano desde el hilo que
     * llama - solo se sobrevive NO lanzando nunca).
     */
    private static final int RADIO_GENEROSO =
            Integer.getInteger("organellium.paseo.radio", 16);

    private OrganelliumPaseador(ChunkMap cm, DistanceManager dm,
                                net.minecraft.server.level.ServerLevel level, String objetivo) {
        this.cm = cm;
        this.dm = dm;
        this.level = level;
        int idx = -1;
        for (int i = 0; i < statuses.size(); i++) {
            if (statuses.get(i).getName().equalsIgnoreCase(objetivo)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            // POR DEFECTO HASTA BIOMES, no SURFACE (W1.3, sangre de la esquina (16,-16)):
            // los cuerpos NOISE/SURFACE leen a r5-11 que mi anillo+4 NO garantiza -> explosión
            // -> bump quemado -> cadena huerfana -> el driver nunca ve DONE (screening B).
            // BIOMES lee a r<=3 (cubierto) y SS/SR del anillo a r<=4+8 (tambien). La carrera
            // de SURFACE la gana igual vanilla: cuando llega, el cuadro YA esta (hit 0.99) y
            // su paso es ~0.5-1 ms. El paseo no venia a hacer lo barato: venia a destrabar
            // la cola de ESTRUCTURAS, y eso vive por debajo de BIOMES.
            idx = statuses.indexOf(ChunkStatus.BIOMES);
        }
        this.objetivoIdx = idx;
    }

    /** Arranca el paseador para `cm` si el flag esta ON y no hay otro vivo. */
    public static synchronized void arrancar(ChunkMap cm, DistanceManager dm,
                                             net.minecraft.server.level.ServerLevel level) {
        if (!Boolean.getBoolean("organellium.paseo") || ACTUAL != null) {
            return;
        }
        MANIFIESTO = new OrganelliumManifiesto();
        OrganelliumPaseador p = new OrganelliumPaseador(cm, dm, level,
                System.getProperty("organellium.paseo.objetivo", "surface"));
        ACTUAL = p;
        Thread t = Thread.ofPlatform()
                .name("organellium-paseador")
                .daemon(true)
                .priority(Math.max(Thread.MIN_PRIORITY, Math.min(Thread.NORM_PRIORITY,
                        Integer.getInteger("organellium.paseador.prioridad",
                                Thread.MIN_PRIORITY))))
                .start(p);
        LOGGER.info("[paseo] arrancado objetivo={} pasos/beat={} ms/beat={} promo={}",
                p.objetivoIdx, p.pasosPorBeat, p.msPorBeat / 1_000_000L,
                OrganelliumPromocion.bandera());
    }

    public static void ofrecer(int x, int z) {
        OrganelliumManifiesto m = MANIFIESTO;
        OrganelliumPaseador p = ACTUAL;
        if (m == null || p == null) {
            return;
        }
        m.ofrecer(ChunkPos.asLong(x, z), p.objetivoIdx);
    }

    /** El anillo de dependencias: ofrecido con objetivo bajo (SS) - barato y lo que SR espera. */
    public static void ofrecerAnillo(int x, int z, int radio) {
        OrganelliumManifiesto m = MANIFIESTO;
        if (m == null || radio <= 0) {
            return;
        }
        for (int dz = -radio; dz <= radio; dz++) {
            for (int dx = -radio; dx <= radio; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                m.ofrecer(ChunkPos.asLong(x + dx, z + dz),
                        SS_IDX);
            }
        }
    }

    /** Hay un paseador vivo (el driver no ticketea anillos para nadie). */
    public static boolean vivo() {
        return ACTUAL != null;
    }

    /** Oferta por clave cruda (el driver ya calcula el anillo: ⊘ geometry x2). */
    public static void ofrecerClave(long clave, int objetivo) {
        OrganelliumManifiesto m = MANIFIESTO;
        if (m != null) {
            m.ofrecer(clave, objetivo);
        }
    }

    private static final int SS_IDX =
            ChunkStatus.getStatusList().indexOf(ChunkStatus.STRUCTURE_STARTS);

    public static synchronized void parar() {
        OrganelliumPaseador p = ACTUAL;
        if (p == null) {
            return;
        }
        p.vivo = false;
        ACTUAL = null;
    }

    @Override
    public void run() {
        long ultimoPromover = System.nanoTime();
        try {
            while (this.vivo) {
                long t0 = System.nanoTime();
                int gastados = 0;
                OrganelliumManifiesto.Entrada e;
                try {
                    // [DELTA] W2 SPIN-CID: los reintentos de promo dormidos se re-viven con su
                    // propio reloj (64 ms), ⊘ cada beat y ⊘ gastando presupuesto.
                    if (t0 - ultimoPromover >= 64_000_000L) {
                        ultimoPromover = t0;
                        OrganelliumPromocion.promoverVencidos(MANIFIESTO);
                    }
                    while (this.vivo && gastados < this.pasosPorBeat
                            && System.nanoTime() - t0 < this.msPorBeat
                            && (e = MANIFIESTO.tomar()) != null) {
                        // [DELTA] W2: las entradas PROMO completan futuros (⊘ applyStep ni
                        // cache: la mutacion es local y el CAS arbitra); el resto es el walk
                        // de W1. Cada promo consume 1 unidad de presupuesto (producto ~0.5 ms).
                        if (e.promo) {
                            OrganelliumPromocion.intento(e, this.cm, this.level);
                            gastados += 1;
                        } else {
                            gastados += pasear(e);
                        }
                    }
                } catch (Throwable latido) {
                    // LA LEY DE CORAZON (22-10): una excepcion no puede matar el hilo — el
                    // smoke7 murio AIRE (sin un solo contador): elThrowable escapaba del bucle
                    // y el finally lo disfrazaba de "parado" limpio. Se cuenta, se loguea y
                    // el beat continua.
                    if (PaseoContadores.FALLOS.incrementAndGet() <= 5) {
                        LOGGER.warn("[paseo] beat fallo (el hilo SIGUE): {}", latido.toString());
                        LOGGER.warn("detalle", latido);
                    }
                }
                LockSupport.parkNanos(this.beatNs);
            }
        } finally {
            liberarEscaladas();
            OrganelliumPromocion.limpiar(); // ⊘ heredar dormidos ni enganches muertos al next run
            LOGGER.info("[paseo] parado. {}", PaseoContadores.resumen());
        }
    }

    /** Capas cuyo cuerpo es LOCAL (no lee holders fuera de la cobertura del frente). */
    private static boolean conducible(ChunkStatus s) {
        return s == ChunkStatus.EMPTY || s == ChunkStatus.STRUCTURE_STARTS
                || s == ChunkStatus.BIOMES;
    }

    /** Devuelve los pasos (applyStep) gastados por esta entrada en este beat. */
    private int pasear(OrganelliumManifiesto.Entrada e) {
        int pasos = 0;
        // [DELTA] (2026-10-27) SCAR DEL ESCUADRON: aqui se leia `x = clave >> 32; z = clave` y
        // ChunkPos.asLong mete X en los 32 BAJOS (asLong = x | z<<32): las coordenadas salian
        // TRANSPUESTAS. Consecuencia medida en el codigo: el cache se centraba en (z,x) y la
        // promo preguntaba `productoListo(x,z)` por la celda equivocada -> PROMO_SIN_PRODUCTO en
        // toda la mitad lejos de la diagonal. Se usa la API de vanilla y se acabo. (x_x)
        long x = ChunkPos.getX(e.clave);
        long z = ChunkPos.getZ(e.clave);
        ChunkHolder h;
        try {
            h = this.cm.getUpdatingChunkIfPresent(e.clave);
        } catch (RuntimeException rehash) {
            // CARRERA DE REHASH (AIOOBE smoke8): `updatingChunkMap` es un fastutil abierto que
            // el main thread rehasha MIENTRAS nosotros leemos desde el paseador (vanilla tiene
            // la misma ventana en sus workers; nosotros nos defendemos). Se pierde un beat, no
            // la entrada.
            PaseoContadores.CARRERAS.incrementAndGet();
            MANIFIESTO.reofrecir(e);
            return pasos;
        }
        if (h == null) {
            // El holder del anillo nace cuando el ticket echa raiz (proximos ticks): NO soltar
            // la entrada (perderla seria perder el adelanto); re-ofrecer y seguir.
            PaseoContadores.SIN_HOLDER.incrementAndGet();
            MANIFIESTO.reofrecir(e);
            return pasos;
        }
        // LA LEY DEL CACHE (diag9+diag10, dos sangres): vanilla dimensiona el cache de la
        // tarea con la tabla del TARGET=FULL: stepTo(FULL).getAccumulatedRadiusOf(EMPTY)=11 -
        // UN cache de 23x23 por tarea, CON adquieras LAZY (solo se create-holder lo que el
        // cuerpo lee de verdad). Mi radio "inteligente" por objetivo (tabla SURFACE/SS) se
        // qued6 corto (diag10: applyStep pid6 (2,-8) a r2 => IAE => ReportedException): el
        // cuerpo del NOISE lee a distancia ~10 (estructuras vecinas). ⊘ reinventar: radio 11
        // para todas las entradas, identico a la tarea vanilla; el cap es solo el bounding.
        final int radioObjetivo = RADIO_GENEROSO;
        // Loader NULLOSO (diag11: `acquireGeneration` NPEa porque NO crea holders - vanilla
        // solo camina zonas cubiertas por tickets, mi anillo no). Holder ausente = sin futuro
        // = el cuerpo del paso hace su camino de "no disponible" como con cualquier vecino
        // sin generar. Si AUN ASI un cuerpo explota: el catch suelta la entrada y el churn de
        // tickets del driver reanima la cadena (los 441 completaron en 8.4s con esto mismo).
        StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create((int) x, (int) z,
                radioObjetivo,
                (cx, cz) -> {
                    long k = ChunkPos.asLong(cx, cz);
                    GenerationChunkHolder g;
                    try {
                        g = OrganelliumPaseador.this.cm.getUpdatingChunkIfPresent(k);
                    } catch (RuntimeException rehash) {
                        return null; // carrera de rehash del mapa (vease arriba): vecino invisible
                    }
                    if (g == null) {
                        return null;
                    }
                    g.increaseGenerationRefCount();
                    return g;
                });
        try {
            // Base LOCAL y monotona: max(persisted, startedWork) leido UNA vez.
            ChunkStatus pers = h.getPersistedStatus();
            ChunkStatus started = h.startedWork.get();
            int base = -1;
            if (pers != null) {
                base = pers.getIndex();
            }
            if (started != null && started.getIndex() > base) {
                base = started.getIndex();
            }
            while (this.vivo && pasos < CAPA_POR_ENTRADA && base < (e.objetivo & 0xFF)) {
                ChunkStatus next = this.statuses.get(base + 1);
                if (h.getChunkIfPresentUnchecked(next) != null) {
                    PaseoContadores.YA_HECHAS.incrementAndGet();
                    base++;
                    continue;
                }
                // === LEY ANTI-HUERFANO (sangre del smoke2, watchdog "FUTURO HUERFANO"):
                // applyStep CONSUME el bump CAS *antes* de que ChunkMap lance "Parent chunk
                // missing". Solo se conduce con el futuro del PADRE completo o el bump queda
                // quemado y la cadena huerfana para siempre. ===
                ChunkStatus padre = next.getParent();
                if (padre != null && h.getChunkIfPresentUnchecked(padre) == null) {
                    PaseoContadores.EN_CURSO.incrementAndGet();
                    MANIFIESTO.reofrecir(e);
                    return pasos;
                }
                if (h.isStatusDisallowed(next)) {
                    // ¿TECHO O WAITING? `generationStatus(nivel)` es la funcion PUBLICA con la que
                    // vanilla mismo deriva el techo del nivel de ticket. Si `next` pasa de techo,
                    // NO hay nada que escalar: el chunk ya esta tan lejos del jugador como su
                    // gradiente permite (los 19M de rotaciones del diag8 eran esto). Solo se
                    // escala (y rota) cuando el holder aun NO tiene permiso alguno.
                    ChunkStatus techo = ChunkLevel.generationStatus(h.getTicketLevel());
                    if (techo != null && next.isAfter(techo)) {
                        PaseoContadores.TECHOS.incrementAndGet();
                        return pasos;
                    }
                    escalar(x, z, next, e.clave);
                    long sp = PaseoContadores.SIN_PERMISO.incrementAndGet();
                    if (sp % 4096 == 1) {
                        LOGGER.info("[paseo] escalada {}: ({},{}) next={} nivel={} techo={}",
                                sp, x, z, next, h.getTicketLevel(), techo);
                    }
                    MANIFIESTO.reofrecir(e);
                    return pasos;
                }
                // === BLINDAJE SR (promo_smoke2, sangre de la (-9,0)): el cuerpo de
                // STRUCTURE_REFERENCES lee holders de estructura a r8+ que NI mi anillo NI el
                // gradiente garantizan -> IAE/ReportedException -> ChunkMap QUIEMA el bump antes
                // de lanzar (L64 de GenerationChunkHolder: CAS primero, apply despues) -> cadena
                // huerfana -> SIN DONE. El paseo solo conduce capas de cuerpo LOCAL:
                // EMPTY (load propio), SS (struct starts: lee su propio chunk) y BIOMES
                // (initBiomes: sampler propio + blender, ⊘ holders ajenos). SR/NOISE/SURFACE:
                // ⊘ perseguirlas - el wake es dueno (y desde W2, la promo). ===
                if (!conducible(next)) {
                    PaseoContadores.NO_CONDUCE.incrementAndGet();
                    return pasos; // ⊘ re-ofrecer: giraria eterno sobre la capa prohibida
                }
                CompletableFuture<ChunkResult<ChunkAccess>> f;
                ChunkStep step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(next);
                try {
                    f = h.applyStep(step, this.cm, cache);
                } catch (RuntimeException explosivo) {
                    if (PaseoContadores.CARRERAS.incrementAndGet() <= 8) {
                        LOGGER.warn("[paseo] applyStep({}) en ({},{}) EXPLOTO (entrada "
                                + "SOLTADA, no perseguida): {}", next, x, z, explosivo.toString());
                    }
                    // ⊘ re-ofrecer una entrada que EXPLOTO: la reaparacion re-arma la bomba
                    // del main-thread. Se suelta; el wake vanilla es dueno ya de la cadena.
                    return pasos;
                }
                pasos++;
                PaseoContadores.PASOS.incrementAndGet();
                ChunkResult<ChunkAccess> ahora = f.getNow(null);
                if (ahora == null) {
                    PaseoContadores.EN_CURSO.incrementAndGet();
                    MANIFIESTO.reofrecir(e);
                    return pasos;
                }
                if (!ahora.isSuccess()) {
                    PaseoContadores.ERRORADAS.incrementAndGet();
                    return pasos;
                }
                base++;
            }
            if (this.vivo && base < (e.objetivo & 0xFF)) {
                MANIFIESTO.reofrecir(e); // presupuesto de entrada agotado: rotar, ⊘ inanicion
            } else if (base >= (e.objetivo & 0xFF)) {
                PaseoContadores.CUMPLIDAS.incrementAndGet();
            }
            return pasos;
        } finally {
            // espejo de ChunkGenerationTask.releaseClaim: releases parejos con el create() de
            // ACADA; ⊘ con los nulls QUE EL LOADER NULL-SAFE almacena (diag12:
            // decreaseGenerationRefCount(null) NPE en cada beat).
            cache.forEach(g -> {
                if (g != null) {
                    this.cm.releaseGeneration(g);
                }
            });
        }
    }

    /** RADIO_GENEROSO doubles as the vanilla FULL-task radius (see law above). */

    private void escalar(long x, long z, ChunkStatus next, long clave) {
        int nivel = ChunkLevel.byStatus(next);
        java.util.List<Integer> misNiveles;
        synchronized (this.escaladas) {
            misNiveles = this.escaladas.computeIfAbsent(clave,
                    k -> new java.util.ArrayList<>(4));
            if (misNiveles.contains(nivel)) {
                return;
            }
            misNiveles.add(nivel);
        }
        this.dm.addTicket(PASEO_TICKET, new ChunkPos((int) x, (int) z), nivel, Unit.INSTANCE);
        PaseoContadores.ESCALADAS.incrementAndGet();
    }

    private void liberarEscaladas() {
        Map<Long, java.util.List<Integer>> copia;
        synchronized (this.escaladas) {
            copia = new HashMap<>(this.escaladas);
            this.escaladas.clear();
        }
        for (Map.Entry<Long, java.util.List<Integer>> en : copia.entrySet()) {
            // [DELTA] (2026-10-27) mismo scar: clave >> 32 es Z, no X. Con la transposicion se
            // RETIRABA el ticket de (z,x) y el de (x,z) quedaba HUERFANO en el DistanceManager.
            // (x_x)
            int x = ChunkPos.getX(en.getKey());
            int z = ChunkPos.getZ(en.getKey());
            for (int nivel : en.getValue()) {
                try {
                    this.dm.removeTicket(PASEO_TICKET, new ChunkPos(x, z), nivel, Unit.INSTANCE);
                } catch (Throwable t) {
                    LOGGER.warn("[paseo] no se pudo liberar ticket de ({},{}) nivel {}: {}",
                            x, z, nivel, t.toString());
                }
            }
        }
    }
}
