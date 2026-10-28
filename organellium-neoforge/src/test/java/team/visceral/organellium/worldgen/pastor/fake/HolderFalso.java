// [DELTA] (2026-10-27) ADR-0020 P2/P3 MOTOR (test): doble de GenerationChunkHolder.
// Es un holder VANILLA de verdad (mismo startedWork, mismo futures, mismo completeFuture) para
// que el camino bajo prueba sea el real: el bump CAS, el handle y el completeFuture de
// GenerationChunkHolder no se reimplementan aqui. Solo se falsean las dos cosas que el motor
// pregunta y que en vanilla dependen de un ChunkMap/Mundo que un test no tiene:
//  * isStatusDisallowed (vanilla lo deriva de highestAllowedStatus, que pone ChunkMap via
//    updateHighestAllowedStatus - no AT'd): aqui es un techo de indice explicito.
//  * applyStep: por defecto delega en el de vanilla (y por tanto en el CmFalso); solo el modo
//    "fallo" devuelve el futuro UNLOADED sin tocar el bump (para el camino !isSuccess). (o_o)
package team.visceral.organellium.worldgen.pastor.fake;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

public final class HolderFalso extends GenerationChunkHolder {

    private final AtomicInteger nivel = new AtomicInteger(33);
    private volatile int indiceTecho;
    private volatile boolean fallo;

    public HolderFalso(int x, int z) {
        super(new ChunkPos(x, z));
        // Por defecto TODO permitido: el indice del ultimo status de la escalera (^-^).
        this.indiceTecho = ChunkStatus.getStatusList().size() - 1;
    }

    @Override
    public int getTicketLevel() {
        return this.nivel.get();
    }

    @Override
    public int getQueueLevel() {
        return 0;
    }

    @Override
    public boolean isStatusDisallowed(ChunkStatus status) {
        return status.getIndex() > this.indiceTecho;
    }

    @Override
    public CompletableFuture<ChunkResult<ChunkAccess>> applyStep(ChunkStep paso,
            GeneratingChunkMap cm, StaticCache2D<GenerationChunkHolder> cache) {
        if (this.fallo) {
            // Fallo SIN bump: el motor ve el futuro Fail tal cual (camino !isSuccess) (x_x).
            return UNLOADED_CHUNK_FUTURE;
        }
        return super.applyStep(paso, cm, cache);
    }

    /** Techo de permisos: los status con indice mayor quedan prohibidos (o_-). */
    public HolderFalso techo(ChunkStatus status) {
        this.indiceTecho = status.getIndex();
        return this;
    }

    public HolderFalso sinTecho() {
        this.indiceTecho = ChunkStatus.getStatusList().size() - 1;
        return this;
    }

    /** Fuerza el camino de futuro fallido en el proximo paso (x_x). */
    public HolderFalso fallo(boolean valor) {
        this.fallo = valor;
        return this;
    }

    public HolderFalso nivel(int valor) {
        this.nivel.set(valor);
        return this;
    }

    /** Marca un status como YA pagado (futuro completado con exito de valor null) (^-^). */
    public HolderFalso hecho(ChunkStatus status) {
        this.futures.set(status.getIndex(),
                CompletableFuture.completedFuture(ChunkResult.of(null)));
        return this;
    }

    /** startedWork visible para las aserciones (mu_mu). */
    public ChunkStatus iniciado() {
        return this.startedWork.get();
    }

    /**
     * [DELTA] (2026-10-27) P5: fuerza startedWork (simula que OTRO ya gano el bump de ese status
     * sin pagar el futuro: el caso del perdedor de la carrera). (o_-)
     */
    public HolderFalso iniciar(ChunkStatus status) {
        this.startedWork.set(status);
        return this;
    }

    /**
     * [DELTA] (2026-10-27) P5: paga un status CON un chunk de verdad (el padre ProtoChunk que el
     * producto necesita para servir). `hecho` de arriba paga con valor null, que sirve para el
     * motor pero NO para `getChunkIfPresentUnchecked`. (o_O)
     */
    public HolderFalso pagar(ChunkStatus status, ChunkAccess chunk) {
        this.futures.set(status.getIndex(),
                CompletableFuture.completedFuture(ChunkResult.of(chunk)));
        return this;
    }

    /** [DELTA] (2026-10-27) P5: el futuro de ese status esta completo con exito (o_-). */
    public boolean pagado(ChunkStatus status) {
        CompletableFuture<ChunkResult<ChunkAccess>> f = this.futures.get(status.getIndex());
        if (f == null) {
            return false;
        }
        try {
            ChunkResult<ChunkAccess> r = f.getNow(null);
            return r != null && r.isSuccess();
        } catch (Throwable t) {
            return false;
        }
    }
}