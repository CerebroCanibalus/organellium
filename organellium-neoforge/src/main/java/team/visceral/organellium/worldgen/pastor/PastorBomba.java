// [DELTA] (2026-10-28) ADR-0021 v2 OLA POR CENTRO: N drains sobre la tarea de vanilla.
//
// POR QUE EXISTE (medido, ver docs/adr/0021-olas-por-centro.md):
//   `ChunkStatusTasks` ejecuta SURFACE, CARVERS y FEATURES **inline** (devuelve
//   `CompletableFuture.completedFuture`): el cuerpo corre en el hilo que llama a `applyStep`, y
//   vanilla llama a `runUntilWait()` desde UN solo hilo (el mailbox serial del sorter). Ese es el
//   cuello: parallelism 1,89 de 6 nucleos con miles de chunks parkados. No es orden, no es
//   demanda: es que el trabajo pesado es serial por construccion.
//
// QUE HACE: no reimplementa `scheduleLayer`. Reutiliza la tarea ENTERA de vanilla (su cache de
// radio 11, su barrera por capa, sus claims de generacion y su `releaseClaim`) y solo cambia el
// MEDIO: N hilos propios en vez del mailbox. La conjuncion que nunca se probo (ADR 0012 F1 tenia
// capas y UN hilo; el pastor tenia hilos y ninguna capa).
//
// SEGURIDAD (cada punto ya pagado en este repo):
//   1. La barrera por centro es de vanilla: S se programa entero antes de S+1 y S+1 espera los
//      futuros de S. Intacta.
//   2. `acquireStatusBump` es CAS desde el padre: un chunk no salta ni retrocede.
//   3. Dos tareas no ejecutan el mismo (chunk,status): el CAS decide, el futuro es compartido.
//   4. Una tarea no corre dos veces a la vez: una entrada por tarea en la cola.
//   5. `whenComplete` y NO `thenRun` (leccion 20/10: `thenRun` no corre si el future completa con
//      excepcion => la tarea se pierde y sus claims quedan huerfanos => el server no descarga).
//   6. Escrituras a vecinos: solo FEATURES tiene `blockStateWriteRadius == 1`. Su capa reclama
//      las (2r+1)^2 celdas del centro (claim todo-o-nada bajo un unico monitor => sin deadlock).
//      Las capas asincronas (BIOMES/NOISE/LUZ) escriben solo su propio chunk y su finalizacion la
//      garantiza el DAG de la tarea, asi que no necesitan claim extendido.
package team.visceral.organellium.worldgen.pastor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bomba de capas: N hilos que drenan {@link ChunkGenerationTask} de vanilla.
 *
 * <p>Contrato: {@code docs/adr/0021-olas-por-centro.md}. Con la bandera apagada no hay hilos, no
 * hay claims y el mixin no toca nada: vanilla exacto. (o_o)</p>
 */
public final class PastorBomba {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Bomba");

    /** Bandera de la campana. Se LEE VIGENTE en cada uso (landmine 18: nada de static final). */
    public static final String FLAG = "organellium.pastor.bomba";
    public static final String FLAG_HILOS = "organellium.pastor.bomba.hilos";

    /** Tope de cordura: mas de 32 hilos no compra nada y se come el pool del servidor. (o_-) */
    private static final int MAX_HILOS = 32;

    // ---------------------------------------------------------------- telemetria (regla 14)
    public static final AtomicLong ADMITIDAS = new AtomicLong();
    public static final AtomicLong REANUDADAS = new AtomicLong();
    public static final AtomicLong COMPLETADAS = new AtomicLong();
    public static final AtomicLong FALLOS = new AtomicLong();
    public static final AtomicLong CAPAS = new AtomicLong();
    public static final AtomicLong CLAIM_ESPERAS = new AtomicLong();
    /** Maximo de tareas ejecutando `runUntilWait` a la vez (la concurrencia REAL de la bomba). */
    public static final AtomicInteger MAX_EN_VUELO = new AtomicInteger();
    public static final AtomicInteger EN_VUELO = new AtomicInteger();
    private static final AtomicLong OCUPADO_NANOS = new AtomicLong();

    private static volatile PastorBomba viva;

    /** true si la campana esta encendida (lectura vigente, coste ~50 ns). (mu_mu) */
    public static boolean activa() {
        return Boolean.getBoolean(FLAG);
    }

    /** Hilos del drenaje: `organellium.pastor.bomba.hilos`, default APC-1, tope 32. (o_-) */
    public static int hilos() {
        int porDefecto = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        int n = Integer.getInteger(FLAG_HILOS, porDefecto);
        return Math.min(MAX_HILOS, Math.max(1, n));
    }

    /**
     * Admite el lote que el servidor acaba de sacar de `pendingGenerationTasks`. Idempotente: si
     * ya hay una bomba viva para el mismo mapa, solo encola. (o_O)
     */
    public static synchronized void admitir(Object mapaDueno, List<ChunkGenerationTask> lote) {
        if (!activa() || lote == null || lote.isEmpty()) {
            return;
        }
        PastorBomba b = viva;
        if (b == null || b.dueno != mapaDueno) {
            if (b != null) {
                b.parar("mundo nuevo");
            }
            b = new PastorBomba(mapaDueno);
            viva = b;
            b.arrancar();
            LOGGER.info("[bomba] arrancada hilos={} (flag {}=true)", b.hilos, FLAG);
        }
        b.drenaje.admitir(lote);
        ADMITIDAS.addAndGet(lote.size());
    }

    // ---------------------------------------------------------------------------------- estado
    private final Object dueno;
    private final int hilos;
    private final Drenaje<ChunkGenerationTask> drenaje;
    private final Celdas celdas = new Celdas();

    private PastorBomba(Object dueno) {
        this.dueno = dueno;
        this.hilos = hilos();
        this.drenaje = new Drenaje<>(this.hilos, "organellium-bomba", this::avanzar);
    }

    private void arrancar() {
        this.drenaje.arrancar();
    }

    /**
     * Una reanudacion de una tarea: `runUntilWait` ejecuta tanta capa como pueda (las inline
     * completan dentro) y devuelve el future en el que quedo parkada, o null si termino. (^o^)
     */
    private CompletableFuture<?> avanzar(ChunkGenerationTask t) {
        try {
            CompletableFuture<?> f = t.runUntilWait();
            if (f == null) {
                COMPLETADAS.incrementAndGet();
            } else {
                REANUDADAS.incrementAndGet();
            }
            return f;
        } catch (Throwable ex) {
            FALLOS.incrementAndGet();
            LOGGER.warn("[bomba] runUntilWait fallo ({} total): {}", FALLOS.get(), ex.toString());
            try {
                t.markForCancellation();
            } catch (Throwable ignorado) {
                // sin tarea que cancelar no hay nada que hacer (o_-)
            }
            return null;
        } finally {
            this.celdas.soltarBlindado(); // red: una excepcion pudo dejar el claim tomado
        }
    }

    private void parar(String motivo) {
        LOGGER.info("[bomba] parada ({}) {}", motivo, resumen());
        this.drenaje.parar();
        this.celdas.limpiar();
    }

    // ------------------------------------------------------- CAPA PARALELA (ley L16)
    /**
     * [DELTA] (2026-10-28) CAPA PARALELA. Las posiciones de una capa son independientes cuando el
     * step escribe solo su chunk (`blockStateWriteRadius <= 0`): despacharlas juntas da 8-16
     * unidades simultaneas CON UN SOLO CENTRO, que es lo que la GPU necesita (L14) y lo que no se
     * consigue con mas hilos (L16: 32 hilos => loteMedio 1,42). (o_O)
     */
    public static final String FLAG_CAPA = "organellium.pastor.bomba.capa";
    public static final String FLAG_CAPA_HILOS = "organellium.pastor.bomba.capa.hilos";

    /** true si la capa paralela esta encendida (lectura vigente). (mu_mu) */
    public static boolean capaParalela() {
        return Boolean.getBoolean(FLAG_CAPA);
    }

    /**
     * [DELTA] (2026-10-28) QUE capas se paralelizan. MEDIDO: paralelizar TODAS las de radio de
     * escritura 0 ahoga el pool con las grandes (EMPTY y SS son 529 posiciones cada una) y los
     * carvers esperan detras: `loteMedio` 1,1 y -28,6 % de tasa. Por defecto SOLO CARVERS, que es
     * la fase que necesita >=8 unidades por despacho (L14). (x_x)
     */
    public static boolean capaParaleliza(ChunkStatus status) {
        if (!capaParalela()) {
            return false;
        }
        String solo = System.getProperty("organellium.pastor.bomba.capa.estados", "carvers");
        String nombre = status.getName();
        for (String parte : solo.split(",")) {
            String p = parte.trim();
            if (!p.isEmpty() && nombre.contains(p)) {
                return true;
            }
        }
        return false;
    }

    public static int hilosCapa() {
        int porDefecto = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        return Math.min(MAX_HILOS, Math.max(1, Integer.getInteger(FLAG_CAPA_HILOS, porDefecto)));
    }

    /** Futuros pendientes de la capa + si alguna posicion fallo (hay que cancelar la tarea). (x_x) */
    public record ResultadoCapa(List<CompletableFuture<ChunkResult<ChunkAccess>>> pendientes,
                                boolean fallo) {
    }

    private static volatile ExecutorService poolCapa;

    private static ExecutorService poolCapa() {
        ExecutorService p = poolCapa;
        if (p == null) {
            synchronized (PastorBomba.class) {
                if (poolCapa == null) {
                    poolCapa = Executors.newFixedThreadPool(hilosCapa(), r -> {
                        Thread t = new Thread(r, "organellium-capa");
                        t.setDaemon(true);
                        return t;
                    });
                }
                p = poolCapa;
            }
        }
        return p;
    }

    /**
     * Despacha el cuerpo de UNA capa sobre sus posiciones. Mantiene el orden de `miembros` al
     * recoger los futuros (array por indice) y jamas lanza: devuelve `fallo` para que el llamador
     * cancele como haria vanilla. (^o^)
     */
    @SuppressWarnings("unchecked")
    public static ResultadoCapa enCapa(List<GenerationChunkHolder> miembros,
            Function<GenerationChunkHolder, CompletableFuture<ChunkResult<ChunkAccess>>> cuerpo) {
        int n = miembros.size();
        if (n == 0) {
            return new ResultadoCapa(List.of(), false);
        }
        if (!capaParalela() || n == 1) {
            List<CompletableFuture<ChunkResult<ChunkAccess>>> pendientes = new ArrayList<>(n);
            for (GenerationChunkHolder h : miembros) {
                try {
                    CompletableFuture<ChunkResult<ChunkAccess>> f = cuerpo.apply(h);
                    ChunkResult<ChunkAccess> ahora = f.getNow(null);
                    if (ahora == null) {
                        pendientes.add(f);
                    } else if (!ahora.isSuccess()) {
                        return new ResultadoCapa(List.of(), true);
                    }
                } catch (Throwable t) {
                    return new ResultadoCapa(List.of(), true);
                }
            }
            return new ResultadoCapa(pendientes, false);
        }
        CompletableFuture<ChunkResult<ChunkAccess>>[] arr = new CompletableFuture[n];
        AtomicBoolean fallo = new AtomicBoolean();
        CountDownLatch listo = new CountDownLatch(n);
        ExecutorService p = poolCapa();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            final GenerationChunkHolder h = miembros.get(i);
            p.execute(() -> {
                try {
                    CompletableFuture<ChunkResult<ChunkAccess>> f = cuerpo.apply(h);
                    ChunkResult<ChunkAccess> ahora = f.getNow(null);
                    if (ahora == null) {
                        arr[idx] = f;
                    } else if (!ahora.isSuccess()) {
                        fallo.set(true);
                    }
                } catch (Throwable t) {
                    fallo.set(true);
                } finally {
                    listo.countDown();
                }
            });
        }
        try {
            listo.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            fallo.set(true);
        }
        if (fallo.get()) {
            return new ResultadoCapa(List.of(), true);
        }
        List<CompletableFuture<ChunkResult<ChunkAccess>>> pendientes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (arr[i] != null) {
                pendientes.add(arr[i]);
            }
        }
        return new ResultadoCapa(pendientes, false);
    }


    // ------------------------------------------------------------------------------- claims
    /** Reclama las celdas de escritura de UNA capa antes de ejecutarla. (mu_mu) */
    public static void entrarCapa(ChunkGenerationTask t, ChunkStatus status) {
        PastorBomba b = viva;
        if (b == null || !activa()) {
            return;
        }
        int r = radioEscritura(status);
        ChunkPos centro = t.getCenter().getPos();
        b.celdas.bloquear(celdasDe(centro, r));
        CAPAS.incrementAndGet();
    }

    /** Suelta el claim de la capa actual (si hay). Idempotente. (o_-) */
    public static void salirCapa() {
        PastorBomba b = viva;
        if (b != null) {
            b.celdas.soltar();
        }
    }

    /** Celdas de escritura de un centro: (2r+1)^2. r=1 (FEATURES) = 9. (o_o) */
    static long[] celdasDe(ChunkPos centro, int r) {
        long[] salida = new long[(2 * r + 1) * (2 * r + 1)];
        int i = 0;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                salida[i++] = ChunkPos.asLong(centro.x + dx, centro.z + dz);
            }
        }
        return salida;
    }

    /**
     * Radio de escritura del paso. `blockStateWriteRadius` es -1 cuando el step no lo declara
     * (INIT_LIGHT/LIGHT/SPAWN/FULL/EMPTY/SS): se trata como 0 = solo su propio chunk. (o_-)
     */
    static int radioEscritura(ChunkStatus status) {
        try {
            int r = ChunkPyramid.GENERATION_PYRAMID.getStepTo(status).blockStateWriteRadius();
            return Math.max(0, Math.min(2, r));
        } catch (Throwable fuera) {
            return 0; // status fuera de la piramide de generacion: no reclama nada extra (o_-)
        }
    }

    /**
     * Celdas de escritura ocupadas. Todo-o-nada bajo un unico monitor: se toma el conjunto
     * completo o se espera (wait suelta el monitor), asi que no hay espera circular. (x_x)
     */
    static final class Celdas {
        private final Set<Long> ocupadas = new HashSet<>();
        private final Object candado = new Object();
        private final ThreadLocal<long[]> mia = new ThreadLocal<>();

        void bloquear(long[] claves) {
            soltarBlindado();
            synchronized (this.candado) {
                while (choca(claves)) {
                    CLAIM_ESPERAS.incrementAndGet();
                    try {
                        this.candado.wait(1L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return; // sin claim no se ejecuta; la tarea vuelve por la cola
                    }
                }
                for (long k : claves) {
                    this.ocupadas.add(k);
                }
            }
            this.mia.set(claves);
        }

        void soltar() {
            long[] claves = this.mia.get();
            if (claves == null) {
                return;
            }
            this.mia.remove();
            synchronized (this.candado) {
                for (long k : claves) {
                    this.ocupadas.remove(k);
                }
                this.candado.notifyAll();
            }
        }

        /** Suelta ignorando interrupciones/estado raro: se usa en `finally`. (o_-) */
        void soltarBlindado() {
            try {
                soltar();
            } catch (Throwable ignorado) {
                // el claim se pierde en el peor caso: prefiero perder un claim que un hilo (o_-)
            }
        }

        void limpiar() {
            synchronized (this.candado) {
                this.ocupadas.clear();
                this.candado.notifyAll();
            }
        }

        int tam() {
            synchronized (this.candado) {
                return this.ocupadas.size();
            }
        }

        private boolean choca(long[] claves) {
            for (long k : claves) {
                if (this.ocupadas.contains(k)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Drenaje generico: N hilos, una unidad por entrada, re-encolado al completar el future.
     * Separado del mundo para poder MEDIRLO en un test sin vanilla (la leccion L8: el aislado
     * acusa, no absuelve; pero aqui lo que se mide es la MECANICA, no la tasa). (o_o)
     */
    static final class Drenaje<T> {
        private final LinkedBlockingQueue<T> cola = new LinkedBlockingQueue<>();
        private final List<Thread> hilos = new ArrayList<>();
        private final Function<T, CompletableFuture<?>> cuerpo;
        private final int n;
        private final String prefijo;
        private final AtomicInteger enParalelo = new AtomicInteger();
        private final AtomicInteger maxParalelo = new AtomicInteger();
        private final AtomicLong servidas = new AtomicLong();
        private volatile boolean parado;

        Drenaje(int n, String prefijo, Function<T, CompletableFuture<?>> cuerpo) {
            this.n = Math.max(1, n);
            this.prefijo = prefijo;
            this.cuerpo = cuerpo;
        }

        void arrancar() {
            this.parado = false;
            for (int i = 0; i < this.n; i++) {
                Thread t = new Thread(this::bucle, this.prefijo + "-" + i);
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) -> LOGGER.error("[bomba] hilo {} murio: {}", th.getName(), ex.toString()));
                this.hilos.add(t);
                t.start();
            }
        }

        void admitir(List<T> lote) {
            this.cola.addAll(lote);
        }

        void admitir(T uno) {
            this.cola.add(uno);
        }

        void parar() {
            this.parado = true;
            for (Thread t : this.hilos) {
                t.interrupt();
            }
            this.hilos.clear();
            this.cola.clear();
        }

        int maxParalelo() {
            return this.maxParalelo.get();
        }

        long servidas() {
            return this.servidas.get();
        }

        int pendientes() {
            return this.cola.size();
        }

        private void bucle() {
            while (!this.parado) {
                T u;
                try {
                    u = this.cola.poll(2L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (u == null) {
                    continue;
                }
                int ahora = this.enParalelo.incrementAndGet();
                int previo;
                while (ahora > (previo = this.maxParalelo.get())
                        && !this.maxParalelo.compareAndSet(previo, ahora)) {
                    // CAS max de la sonda
                }
                int enVueloAhora = EN_VUELO.incrementAndGet();
                while (enVueloAhora > (previo = MAX_EN_VUELO.get())
                        && !MAX_EN_VUELO.compareAndSet(previo, enVueloAhora)) {
                    // CAS max global (fila de telemetria)
                }
                long t0 = System.nanoTime();
                try {
                    CompletableFuture<?> f = this.cuerpo.apply(u);
                    if (f != null) {
                        // whenComplete y NO thenRun (ver cabecera, punto 5). (T_T)
                        f.whenComplete((r, e) -> this.cola.add(u));
                    }
                } catch (Throwable ex) {
                    FALLOS.incrementAndGet();
                    LOGGER.warn("[bomba] unidad fallo: {}", ex.toString());
                } finally {
                    OCUPADO_NANOS.addAndGet(System.nanoTime() - t0);
                    this.servidas.incrementAndGet();
                    EN_VUELO.decrementAndGet();
                    this.enParalelo.decrementAndGet();
                }
            }
        }
    }

    // ------------------------------------------------------------------------------ resumen
    public static String resumen() {
        return "bomba admitidas=" + ADMITIDAS.get() + " reanudadas=" + REANUDADAS.get()
                + " completadas=" + COMPLETADAS.get() + " fallos=" + FALLOS.get()
                + " capas=" + CAPAS.get() + " enVuelo=" + EN_VUELO.get()
                + " maxEnVuelo=" + MAX_EN_VUELO.get() + " esperasClaim=" + CLAIM_ESPERAS.get()
                + " ocupadoMs=" + (OCUPADO_NANOS.get() / 1_000_000L)
                + " hilos=" + (viva == null ? 0 : viva.hilos) + " capa=" + (capaParalela() ? "ON" : "OFF");
    }
}