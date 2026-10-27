// [DELTA] [PENDIENTE] Lenin F0 - el contrato: una interfaz, dos implementaciones (2026-10-16).
package team.visceral.organellium.worldgen.engine;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;

import java.util.concurrent.CompletableFuture;

/**
 * El contrato de un motor de chunks. **Marx y Lenin lo implementan.**
 *
 * <p><b>Por que una interfaz y no dos motores</b> (ver {@code docs/architecture/motores.md}
 * seccion 2): sin un contrato comun, un reemplazo total no se puede medir -- no hay grupo de
 * control. Con el, Marx y Lenin corren en la MISMA sesion con el MISMO seed y se comparan como
 * gemelos.
 *
 * <p><b>Alcance</b>: esta interfaz es DELIBERADAMENTE minima. Solo declara las operaciones que la
 * auditoria de accesibilidad ({@code docs/architecture/lenin-contrato.md} seccion 6) confirma
 * implementables desde fuera de {@code net.minecraft.*}: o por API publica (~75%), o via las
 * entradas de {@code META-INF/accesstransformer.cfg} que ya existen / se agregaran.
 *
 * <p><b>Invariantes</b> (lo que NINGUNA implementacion puede cambiar; violarlos es la causa
 * documentada de cada fracaso previo):
 * <ul>
 *   <li>la <b>admision</b> (que esta permitido despachar) -- P6 murio por esto;</li>
 *   <li>el <b>comparador de prioridad</b> -- F1.6.B murio por esto;</li>
 *   <li>la <b>readiness</b> (cuando esta listo un chunk).</li>
 * </ul>
 * El contrato gobierna <b>como se despacha</b>, nunca <b>que se puede despachar</b>.
 *
 * <p><b>Estado</b>: {@code [PENDIENTE]} -- nada la implementa todavia. Se agrega ahora para fijar
 * el vocabulario y probar que el contrato es EXPRESABLE antes de escribir el adaptador.
 */
public interface ChunkSystem {

    /** Arranque: registra listeners y arranca workers. Idempotente. */
    void start();

    /** Apagado ordenado. Idempotente. */
    void stop();

    /**
     * Demanda: "quiero este chunk en este estado".
     *
     * <p><b>Por que {@link FullChunkStatus} y no {@code ChunkStatus}</b>: vanilla NO expone un
     * future por {@code ChunkStatus} arbitrario. Los 3 futuros publicos del {@code ChunkHolder}
     * corresponden a estados OBSERVABLES, y el mapeo esta verificado en
     * {@code ChunkHolder.updateFutures}: {@code fullChunkFuture} = {@code FULL},
     * {@code tickingChunkFuture} = {@code BLOCK_TICKING},
     * {@code entityTickingChunkFuture} = {@code ENTITY_TICKING}.
     *
     * <p>La generacion en si siempre apunta a {@code ChunkStatus.FULL}; los estados de ticking son
     * <b>promociones posteriores</b> del holder, no pasos de generacion.
     *
     * @return un future que completa cuando el chunk alcanza {@code target}; el valor puede ser
     *         {@code null} si el holder fallo (mismo contrato que
     *         {@code ChunkHolder.getTickingChunk()})
     */
    CompletableFuture<ChunkAccess> request(ChunkPos pos, FullChunkStatus target);

    /**
     * Cambio de nivel de un chunk (lo que hoy hace {@code ChunkMap.updateChunkScheduling}).
     *
     * <p>El nivel viene del sistema de tickets; aca solo se APLICA. El contrato no decide niveles.
     */
    void updateLevel(long pos, int level);

    /** Nivel actual de un chunk, o -1 si no hay holder. */
    int levelOf(long pos);

    /** El holder de un chunk, o null. Lo consumen los futuros publicos del juego. */
    ChunkHolder holderAt(long pos);

    /**
     * Drena las actualizaciones pendientes de este tick.
     *
     * <p>Hoy son dos cosas separadas: {@code DistanceManager.runAllUpdates} (propagacion) y
     * {@code ServerChunkCache.runDistanceManagerUpdates}. El contrato las unifica.
     *
     * @return true si hubo cambios
     */
    boolean runUpdates();

    /** Cuantos chunks sostiene la implementacion. */
    int loadedCount();

    /** Identidad para logs y para el harness A/B (p.ej. {@code "mars"}). */
    String describe();
}
