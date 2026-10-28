// [DELTA] (2026-10-28) ADR-0021 OLEADAS: el scheduler por CAPAS (barrera global) hasta FULL.
//
// POR QUE: el waitset del 28/10 midio parallelism 1,89 de 6 cores con miles de chunks aparcados
// esperando PRODUCCION. La causa no es el aviso (el nudge fue neutral): es que el pipeline avanza
// pocos chunks a la vez. Vanilla lo hace por centro (scheduleLayer aplica un status a TODA la corona
// del centro y espera); aqui se hace GLOBAL: para cada status S, se aplica S a TODAS las posiciones
// del area que lo necesitan y se espera a todas antes de pasar a S+1.
//
// CONSECUENCIAS (las que buscamos):
//   1. La barrera implica las dependencias: cuando se aplica S+1, todo el vecindario esta en S.
//      No hace falta el guardia 5-bis por anillo... pero SE MANTIENE como red (barato).
//   2. Concurrencia masiva: |area| tareas por capa (ley L14). Es lo unico que daria a CARVERS los
//      8-16 concurrentes que la GPU necesita para amortizar el despacho.
//   3. Determinismo por capa: el area se procesa ordenada y cada chunk conserva el orden de su
//      propia cadena (EMPTY..FULL), que es lo que exige el guardado de chunks.
//
// Coste conocido y aceptado: el chunk mas lento de la capa frena a todos (stragglers). Las capas
// son homogeneas en coste, asi que el precio es bajo; y se mide.
package team.visceral.organellium.worldgen.pastor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

public final class PastorOleada {

    /** Contadores de la oleada (fila propia en el DONE). (o_-) */
    public static final AtomicLong CAPAS = new AtomicLong();
    public static final AtomicLong APLICADOS = new AtomicLong();
    public static final AtomicLong SALTADOS_NIVEL = new AtomicLong();
    public static final AtomicLong PERDIDOS_CLAIM = new AtomicLong();
    public static final AtomicLong EXPLOSIONES = new AtomicLong();

    private final GeneratingChunkMap cm;
    private final PastorAvanza.Buscador buscador;
    private final PastorEstado estado;
    private final ExecutorService pool;
    private final int radioCache;

    public PastorOleada(GeneratingChunkMap cm, PastorAvanza.Buscador buscador, PastorEstado estado,
                        ExecutorService pool, int radioCache) {
        this.cm = cm;
        this.buscador = buscador;
        this.estado = estado;
        this.pool = pool;
        this.radioCache = Math.max(8, radioCache);
    }

    /**
     * Corre la cadena EMPTY..objetivo por capas sobre `posiciones` (claves de ChunkPos). Bloquea al
     * llamador hasta terminar (debe llamarse desde un hilo propio, NO del servidor ni del pool).
     * (o_O)
     */
    /**
     * Una pasada de capas. LANDMINE 20 EN VIVO (28/10): aplicar la capa SOLO al area produjo
     * `Requested chunk unavailable during world generation` (ReportedException) porque el cuerpo de
     * un paso lee vecinos a radio r y esos vecinos no estaban en la capa. Vanilla lo resuelve
     * aplicando el status a TODA LA CORONA del centro (`scheduleLayer`), tenga el vecino el objetivo
     * que tenga. Aqui igual: cada capa se aplica al area INFLADA por RADIO_DE_DEPENDENCIA[status]
     * (SS -> 8, BIOMES -> 1, resto -> 0), y la escalera de tickets ya permite exactamente esa
     * profundidad a esa distancia. (x_x)
     */
    public void correr(long[] posiciones, int objetivo) {
        correrInterno(inflar(posiciones, RADIO_CORONA), objetivo);
    }

    /** Radio maximo de dependencia de la piramide (8 en 1.21.1: SS). (o_-) */
    private static final int RADIO_CORONA = 8;

    private void correrInterno(long[] capaPosiciones, int objetivo) {
        List<ChunkStatus> escalera = ChunkStatus.getStatusList();
        for (int s = 0; s <= Math.min(objetivo, escalera.size() - 1); s++) {
            ChunkStatus status = escalera.get(s);
            // CORONA CONSTANTE (x2): inflar SOLO por r(status) dejaba a la corona sin las capas
            // anteriores (la capa SS toca a +8, pero esos chunks no habian hecho EMPTY: en vanilla
            // EMPTY es la CARGA y la hace el sistema de tickets antes de la tarea). Con inflado
            // constante al radio maximo, toda la corona recorre EMPTY..FULL y el NIVEL la corta
            // donde toca (a +8 el nivel 41 solo permite SS). (x_x)
            List<CompletableFuture<?>> capa = new ArrayList<>(capaPosiciones.length);
            for (long clave : capaPosiciones) {
                final long k = clave;
                capa.add(CompletableFuture.runAsync(() -> aplicar(k, status), this.pool));
            }
            CompletableFuture.allOf(capa.toArray(new CompletableFuture<?>[0])).join();
            CAPAS.incrementAndGet();
        }
    }

    /** Corona: todas las claves a distancia Chebyshev <= r de alguna posicion del area. (o_O) */
    private static long[] inflar(long[] posiciones, int r) {
        java.util.HashSet<Long> set = new java.util.HashSet<>(posiciones.length * 4);
        for (long k : posiciones) {
            int cx = ChunkPos.getX(k);
            int cz = ChunkPos.getZ(k);
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    set.add(ChunkPos.asLong(cx + dx, cz + dz));
                }
            }
        }
        long[] salida = new long[set.size()];
        int i = 0;
        for (Long v : set) {
            salida[i++] = v;
        }
        java.util.Arrays.sort(salida); // determinismo
        return salida;
    }

    /** Aplica UN status a UN chunk dentro de la capa. Nunca avanza de capa: eso lo hace el allOf. (o_-) */
    private void aplicar(long clave, ChunkStatus status) {
        try {
            GenerationChunkHolder holder;
            try {
                holder = this.buscador.buscar(clave);
            } catch (RuntimeException rehash) {
                return;
            }
            if (holder == null) {
                return;
            }
            // El NIVEL manda: si su escalera no permite este status, la posicion no participa.
            ChunkStatus techo = ChunkLevel.generationStatus(holder.getTicketLevel());
            if (techo == null || status.isAfter(techo)) {
                SALTADOS_NIVEL.incrementAndGet();
                return;
            }
            if (this.estado.status(clave) >= status.getIndex()) {
                return; // ya estaba (vanilla o una capa anterior) (o_-)
            }
            if (!this.estado.reclamar(clave, status.getIndex())) {
                PERDIDOS_CLAIM.incrementAndGet();
                return;
            }
            // UNICO DRIVER: un barrier GLOBAL por capas es incompatible con que otra cosa avance
            // statuses del mismo chunk (vanilla o el co-driver). Se calla su tarea aqui. Medido
            // 28/10: sin esto, la capa SS encontraba vecinos avanzados por vanilla y lanzaba
            // "Requested chunk unavailable". (x_x)
            try {
                java.util.concurrent.atomic.AtomicReference<net.minecraft.server.level.ChunkGenerationTask> ref =
                        holder.task;
                if (ref != null) {
                    net.minecraft.server.level.ChunkGenerationTask t = ref.get();
                    if (t != null) {
                        t.markForCancellation();
                    }
                }
            } catch (Throwable ignorado) {
                // sin tarea no hay nada que callar (o_-)
            }
            StaticCache2D<GenerationChunkHolder> cache = null;
            CompletableFuture<ChunkResult<ChunkAccess>> futuro = null;
            try {
                cache = StaticCache2D.create(ChunkPos.getX(clave), ChunkPos.getZ(clave), this.radioCache,
                        (x, z) -> {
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
                ChunkStep paso = ChunkPyramid.GENERATION_PYRAMID.getStepTo(status);
                futuro = holder.applyStep(paso, this.cm, cache);
            } catch (Throwable explosivo) {
                EXPLOSIONES.incrementAndGet();
                this.estado.caido(clave, status.getIndex());
                return;
            } finally {
                if (cache != null) {
                    cache.forEach(g -> {
                        if (g != null) {
                            try {
                                this.cm.releaseGeneration(g);
                            } catch (Throwable t) {
                                // se ignora: el refcount ya se conto en otro sitio (o_-)
                            }
                        }
                    });
                }
            }
            if (futuro == null) {
                this.estado.caido(clave, status.getIndex());
                return;
            }
            // La CAPA espera este futuro (allOf en `correr`): asi la barrera es real.
            futuro.orTimeout(120L, java.util.concurrent.TimeUnit.SECONDS).whenComplete((res, err) -> {
                if (err != null || res == null || !res.isSuccess()) {
                    this.estado.caido(clave, status.getIndex());
                } else {
                    this.estado.completado(clave, status.getIndex());
                    APLICADOS.incrementAndGet();
                }
            });
        } catch (Throwable t) {
            EXPLOSIONES.incrementAndGet();
            this.estado.caido(clave, status.getIndex());
        }
    }


    /**
     * Repite las capas hasta que TODAS las posiciones con holder lleguen al objetivo (o se agote el
     * tiempo). Es lo que hace re-entrante la oleada: un chunk que se admite tarde entra en la
     * pasada siguiente, y las posiciones ya hechas se saltan en O(1) por `estado.status`. (o_-)
     */
    public void correrHasta(long[] posiciones, int objetivo, long timeoutMs) {
        long limite = System.nanoTime() + Math.max(1L, timeoutMs) * 1_000_000L;
        int pasadas = 0;
        while (System.nanoTime() < limite && pasadas < 64) {
            correr(posiciones, objetivo);
            pasadas++;
            if (todasListas(posiciones, objetivo)) {
                return;
            }
        }
    }

    /** true si toda posicion CON HOLDER ya alcanzo el objetivo (las sin holder no cuentan). (mu_mu) */
    private boolean todasListas(long[] posiciones, int objetivo) {
        for (long k : posiciones) {
            GenerationChunkHolder h;
            try {
                h = this.buscador.buscar(k);
            } catch (RuntimeException rehash) {
                return false;
            }
            if (h != null && this.estado.status(k) < objetivo) {
                return false;
            }
        }
        return true;
    }

    public static String resumen() {
        return "oleada capas=" + CAPAS.get() + " aplicados=" + APLICADOS.get() + " saltadosNivel="
                + SALTADOS_NIVEL.get() + " perdidosClaim=" + PERDIDOS_CLAIM.get() + " explosiones="
                + EXPLOSIONES.get();
    }
}