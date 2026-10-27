// [DELTA] [PENDIENTE] Lenin F0 - el adaptador de Marx (2026-10-16).
package team.visceral.organellium.worldgen.engine;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.CompletableFuture;

/**
 * Marx: el motor de chunks de CPU, detras del contrato {@link ChunkSystem}.
 *
 * <p><b>Que es</b>: una envoltura de <b>delegacion pura</b> sobre el sistema de chunks de vanilla
 * ({@link ChunkMap} y su {@code DistanceManager} interno). <b>No cambia comportamiento.</b> Su
 * razon de ser es doble:
 * <ol>
 *   <li>fijar el <b>vocabulario</b> del contrato en codigo, no en prosa;</li>
 *   <li>ser el <b>grupo de control</b>: cuando Lenin exista, los dos corren en la MISMA sesion con
 *       el MISMO seed (ver {@code docs/architecture/lenin-harness.md}).</li>
 * </ol>
 *
 * <p><b>Acceso</b>: la auditoria ({@code docs/architecture/lenin-contrato.md} seccion 6) midio que
 * todo lo que necesita este adaptador es publico, <b>salvo {@code ChunkMap.updateChunkScheduling}</b>
 * (package-private) -> <b>una sola linea de AT</b> en {@code META-INF/accesstransformer.cfg}.
 * <b>Sin mixins</b> (AT = visibilidad, costo runtime cero; jerarquia del proyecto:
 * AT &gt; Evento &gt; Mixin &gt; Reflection).
 *
 * <p><b>Leccion heredada (P6, 2026-10-05)</b>: los holders se leen del mapa de <b>ACTUALIZACION</b>
 * ({@code getUpdatingChunkIfPresent}), <b>NO</b> del visible. El mapa visible recorta los
 * holders-border que SI existen y SI permiten el status que el anillo de cada step pide; leerlo
 * hacia que el pregen se trabara (medido: stall 3350/4225, sinHolder=135832). Usar el visible
 * reproduciria ese bug.
 */
public final class MarxChunkSystem implements ChunkSystem {

    /** Identidad del motor, para logs y para el harness A/B. */
    public static final String ID = "mars";

    private final ServerChunkCache chunkSource;
    private final ChunkMap chunkMap;
    private boolean started;

    public MarxChunkSystem(ServerChunkCache chunkSource) {
        this.chunkSource = chunkSource;
        // ServerChunkCache.chunkMap es `public final ChunkMap` -> sin AT.
        this.chunkMap = chunkSource.chunkMap;
    }

    @Override
    public void start() {
        // Nada que arrancar: Marx ES el camino vanilla (no tiene workers ni colas propias).
        this.started = true;
    }

    @Override
    public void stop() {
        this.started = false;
    }

    @Override
    public CompletableFuture<ChunkAccess> request(ChunkPos pos, FullChunkStatus target) {
        ChunkHolder holder = chunkMap.getUpdatingChunkIfPresent(pos.toLong());
        if (holder == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Marx: sin holder para " + pos + " (nivel no cargado)"));
        }
        // La generacion siempre apunta a FULL; los estados de ticking son PROMOCIONES posteriores
        // del holder (ChunkHolder.updateFutures), no pasos de generacion.
        //
        // OJO: la senal de completitud NO es el future de la task. ChunkGenerationTask.runUntilWait
        // devuelve un future POR CAPA y se re-encola sola (devuelve null al alcanzar targetStatus).
        // La senal real es el future del HOLDER.
        chunkMap.scheduleGenerationTask(ChunkStatus.FULL, pos);
        return futureFor(holder, target).thenApply(r -> (ChunkAccess) r.orElse(null));
    }

    @Override
    public void updateLevel(long pos, int level) {
        // Los 4 args son (pos, nivel NUEVO, holder existente, nivel VIEJO). Vanilla calcula el
        // viejo asi (DistanceManager, call site): `holder == null ? MAX_LEVEL : holder.getTicketLevel()`.
        // AT: updateChunkScheduling es package-private.
        ChunkHolder holder = chunkMap.getUpdatingChunkIfPresent(pos);
        int oldLevel = holder == null ? ChunkLevel.MAX_LEVEL : holder.getTicketLevel();
        chunkMap.updateChunkScheduling(pos, level, holder, oldLevel);
    }

    @Override
    public int levelOf(long pos) {
        ChunkHolder holder = chunkMap.getUpdatingChunkIfPresent(pos);
        return holder == null ? -1 : holder.getTicketLevel();
    }

    @Override
    public ChunkHolder holderAt(long pos) {
        return chunkMap.getUpdatingChunkIfPresent(pos);
    }

    @Override
    public boolean runUpdates() {
        // Equivale a ServerChunkCache.runDistanceManagerUpdates() (package-private):
        // `distanceManager.runAllUpdates(chunkMap)`. runAllUpdates es publico -> sin AT.
        return chunkMap.getDistanceManager().runAllUpdates(chunkMap);
    }

    @Override
    public int loadedCount() {
        return chunkSource.getLoadedChunksCount();
    }

    @Override
    public String describe() {
        return ID + (started ? " (activo)" : " (detenido)");
    }

    /**
     * El future del holder que corresponde al estado pedido.
     * Mapeo verificado leyendo {@code ChunkHolder.updateFutures} (no deducido):
     * {@code fullChunkFuture} = FULL, {@code tickingChunkFuture} = BLOCK_TICKING,
     * {@code entityTickingChunkFuture} = ENTITY_TICKING.
     */
    private static CompletableFuture<ChunkResult<LevelChunk>> futureFor(ChunkHolder holder, FullChunkStatus target) {
        return switch (target) {
            case ENTITY_TICKING -> holder.getEntityTickingChunkFuture();
            case BLOCK_TICKING -> holder.getTickingChunkFuture();
            default -> holder.getFullChunkFuture();
        };
    }
}
