// [DELTA] (2026-10-27) ADR-0020 P2/P3 MOTOR (test): doble de GeneratingChunkMap.
// Implementa la interfaz VANILLA COMPLETA (5 metodos, leidos del vendor):
//   acquireGeneration(long), releaseGeneration(GenerationChunkHolder),
//   applyStep(GenerationChunkHolder, ChunkStep, StaticCache2D), scheduleGenerationTask, runGenerationTasks
// Los holders viven en un HashMap (ConcurrentHashMap: el test de 4 hilos lo lee desde varios).
// applyStep es el DOBLE DE PRUEBA: cuenta (clave, status) ejecutado - el punto exacto donde se
// demuestra que dos hilos jamas ejecutan el mismo par - y devuelve el futuro segun el guion del
// chunk (exito inmediato de valor null, pendiente que el test completa a mano, o explosion).
// El bump CAS y el completeFuture NO se falsean: los pone GenerationChunkHolder de vanilla. (o_o)
package team.visceral.organellium.worldgen.pastor.fake;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

public final class CmFalso implements GeneratingChunkMap {

    /** Guion de ejecucion por chunk (^-^). */
    public enum Modo {
        /** Futuro ya completo, valor null: exito in-situ. */
        EXITO,
        /** La PRIMERA llamada de ese chunk queda pendiente; el resto, exito in-situ. */
        PENDIENTE_UNA,
        /** applyStep lanza RuntimeException (explosion del cuerpo). */
        EXPLOTA,
        /** Devuelve un ProtoChunk REAL: el camino del producto exige padre ProtoChunk (no exito de
         *  valor null, que `getChunkIfPresentUnchecked` traduce a null). (o_-) */
        PROTO
    }

    /** Clave de conteo: (chunk, status) exacto; NADA de promedios (mu_mu). */
    public record Par(long clave, int status) {
    }

    private final Map<Long, GenerationChunkHolder> holders = new ConcurrentHashMap<>();
    private final Map<Par, AtomicInteger> ejecuciones = new ConcurrentHashMap<>();
    private final Map<Long, Modo> modos = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<ChunkAccess>> pendientes = new ConcurrentHashMap<>();
    private final List<Long> secuencia = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger desequilibrios = new AtomicInteger();

    /** Crea (y publica) un holder falso en esa posicion (o_o). */
    public HolderFalso crear(int x, int z) {
        HolderFalso h = new HolderFalso(x, z);
        this.holders.put(ChunkPos.asLong(x, z), h);
        return h;
    }

    /** La costura que el motor usa en produccion (ChunkMap.getUpdatingChunkIfPresent) (o_-). */
    public GenerationChunkHolder buscar(long clave) {
        return this.holders.get(clave);
    }

    /**
     * Paga un status en UNA posicion (crea el holder si falta). Es la COBERTURA que el guardia
     * 5-bis exige: WorldGenRegion lee vecinos por anillo y lanza si falta uno. (o_o)
     */
    public CmFalso pagar(long clave, ChunkStatus status) {
        HolderFalso holder = (HolderFalso) this.holders.computeIfAbsent(clave,
                k -> new HolderFalso(ChunkPos.getX(k), ChunkPos.getZ(k)));
        holder.hecho(status);
        return this;
    }

    public CmFalso modo(int x, int z, Modo modo) {
        this.modos.put(ChunkPos.asLong(x, z), modo);
        return this;
    }

    /** Completa a mano el futuro pendiente del chunk (lo que haria el cuerpo real) (^-^). */
    public boolean completar(int x, int z) {
        CompletableFuture<ChunkAccess> f = this.pendientes.remove(ChunkPos.asLong(x, z));
        return f != null && f.complete(null);
    }

    public boolean hayPendiente(int x, int z) {
        return this.pendientes.containsKey(ChunkPos.asLong(x, z));
    }

    public int ejecuciones(int x, int z, ChunkStatus status) {
        AtomicInteger n = this.ejecuciones.get(new Par(ChunkPos.asLong(x, z), status.getIndex()));
        return n == null ? 0 : n.get();
    }

    public int totalEjecuciones() {
        int total = 0;
        for (AtomicInteger n : this.ejecuciones.values()) {
            total += n.get();
        }
        return total;
    }

    /** Maximo de ejecuciones de un mismo (chunk, status): 1 = exclusion perfecta (o_O). */
    public int maxEjecucionesMismoPar() {
        int max = 0;
        for (AtomicInteger n : this.ejecuciones.values()) {
            max = Math.max(max, n.get());
        }
        return max;
    }

    public int paresEjecutados() {
        return this.ejecuciones.size();
    }

    /** Orden real de las ejecuciones (una entrada por applyStep) (mu_mu). */
    public long[] secuencia() {
        synchronized (this.secuencia) {
            long[] salida = new long[this.secuencia.size()];
            for (int i = 0; i < salida.length; i++) {
                salida[i] = this.secuencia.get(i);
            }
            return salida;
        }
    }

    /** Releases sin claim (o claims sin release): tiene que quedar en 0 (x_x). */
    public int desequilibrios() {
        return this.desequilibrios.get();
    }

    /**
     * Refcounts de generacion VIVOS sumados de todos los holders: el espejo exacto de los
     * increaseGenerationRefCount que hace el loader del cache. 0 al cerrar = releases parejos
     * (un leak de release dejaria el contador por encima; soltar de mas lo caza desequilibrios). (x_x)
     */
    public int refsVivos() {
        int total = 0;
        for (GenerationChunkHolder holder : this.holders.values()) {
            total += holder.getGenerationRefCount();
        }
        return total;
    }

    // ------------------------------------------------------------------ GeneratingChunkMap

    @Override
    public GenerationChunkHolder acquireGeneration(long clave) {
        // Fiel a ChunkMap.acquireGeneration (L~): si el holder existe, se REFCOUNTEA. Antes
        // devolvia sin incrementar y el release del cancel path (releaseClaim) descuadraba. (o_O)
        GenerationChunkHolder holder = this.holders.get(clave);
        if (holder != null) {
            holder.increaseGenerationRefCount();
        }
        return holder;
    }

    @Override
    public void releaseGeneration(GenerationChunkHolder holder) {
        if (holder == null) {
            // Una celda VACIA del cache no es un descuadre: es lo que hay cuando un paso aun no
            // ha tocado ese vecino (vanilla recorre esas celdas y NPEaria; nosotros las ignoramos).
            // El descuadre REAL -release de un holder sin claim- se sigue contando abajo. (o_O)
            return;
        }
        try {
            holder.decreaseGenerationRefCount();
        } catch (IllegalStateException sinClaim) {
            this.desequilibrios.incrementAndGet();
        }
    }

    @Override
    public CompletableFuture<ChunkAccess> applyStep(GenerationChunkHolder holder,
            ChunkStep paso, StaticCache2D<GenerationChunkHolder> cache) {
        long clave = ChunkPos.asLong(holder.getPos().x, holder.getPos().z);
        ChunkStatus objetivo = paso.targetStatus();
        this.ejecuciones.computeIfAbsent(new Par(clave, objetivo.getIndex()),
                k -> new AtomicInteger()).incrementAndGet();
        this.secuencia.add(clave);

        Modo modo = this.modos.getOrDefault(clave, Modo.EXITO);
        if (modo == Modo.EXPLOTA) {
            throw new IllegalStateException("explosion de prueba en (" + holder.getPos().x
                    + "," + holder.getPos().z + ") status=" + objetivo);
        }
        if (modo == Modo.PROTO) {
            return CompletableFuture.completedFuture(protoDe(holder.getPos()));
        }
        if (modo == Modo.PENDIENTE_UNA
                && this.modos.replace(clave, Modo.PENDIENTE_UNA, Modo.EXITO)) {
            CompletableFuture<ChunkAccess> futuro = new CompletableFuture<>();
            this.pendientes.put(clave, futuro);
            return futuro;
        }
        return CompletableFuture.completedFuture(null);
    }

    /** ProtoChunk de ALTURA CERO: sin secciones no hace falta Registry&lt;Biome&gt;. (o_O) */
    private static ChunkAccess protoDe(ChunkPos pos) {
        return new net.minecraft.world.level.chunk.ProtoChunk(pos,
                net.minecraft.world.level.chunk.UpgradeData.EMPTY,
                net.minecraft.world.level.LevelHeightAccessor.create(0, 0), null, null);
    }

    @Override
    public ChunkGenerationTask scheduleGenerationTask(ChunkStatus status, ChunkPos pos) {
        // El pastor NO crea tareas de vanilla: si alguien las pide aqui, el test lo vera (o_-).
        return null;
    }

    @Override
    public void runGenerationTasks() {
        // Sin mailbox ni sorter: no hay nada que drenar (^-^).
    }
}