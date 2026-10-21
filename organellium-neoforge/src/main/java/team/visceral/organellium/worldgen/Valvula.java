// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * LA VALVULA (F1 del Corazon, 2026-10-21): <b>EL SS EN SOMBRA</b>.
 *
 * <p><b>EL PROBLEMA (medido sobre el codigo de vanilla 1.21.1)</b>: el status
 * STRUCTURE_REFERENCES exige los STRUCTURE_STARTS de un cuadrado de <b>radio 8</b> (17x17 = 289
 * chunks). El radio 8 es un <b>literal</b> en {@code ChunkGenerator.createReferences}. La tarea del
 * chunk central programa la capa SS de los 289 y <b>espera al mas lento</b> => el
 * <i>head-of-line blocking</i> de 289 => <b>LA OLA</b> (medida: p95 server-side = 11,6 s).</p>
 *
 * <p><b>LA FECHAS</b>: el SS de un chunk es una <b>funcion PURA</b> de sus coords (el estado del
 * generador + la fuente de biomas + el seed + el chunk propio). NO toca el {@code StructureCheck}
 * global (el {@code checkStart} vive en la API de <i>locate</i>, no en {@code createStructures}) y
 * las referencias viven en el CHUNK. => se puede calcular <b>en sombra</b>, en el chunk del
 * vecino, <b>sin esperar a que su holder llegue a SS</b>.</p>
 *
 * <p><b>POR QUE NO HAY TRABAJO DUPLICADO</b>: el SS en sombra se escribe <b>en el chunk del
 * vecino</b> => cuando la tarea del vecino llegue a su SS, {@code createStructures} lo encuentra
 * ya hecho y <b>no recalcula</b> => el trabajo total de SS es el MISMO.</p>
 *
 * <p><b>POR QUE NO ROMPE EL DETERMINISMO</b>: el SS es puro y las referencias son per-chunk => el
 * resultado es identico al de vanilla. El gate es el volcado de paridad.</p>
 *
 * <p>Kill switch: {@code organellium.corazon.valvula} (default OFF).</p>
 *
 * @see docs/plans/valvula-ss.md
 */
public final class Valvula {

    /** Kill switch (default OFF). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.corazon.valvula");

    /** Un lock por chunk: dos tareas podrian pedir el mismo vecino en sombra a la vez. */
    private static final ConcurrentHashMap<Long, Object> LOCKS = new ConcurrentHashMap<>();

    /** Telemetria: cuantos SS se calcularon en sombra. */
    public static final LongAdder sombras = new LongAdder();
    /** Telemetria: nanos gastados en las sombras. */
    public static final LongAdder nanos = new LongAdder();
    /** Telemetria: sombras que fallaron (=> se cae al camino de vanilla). */
    public static final LongAdder errores = new LongAdder();

    /** Log periodico (cada 500 sombras) para que el A/B pueda PROBAR que la sombra se disparo. */
    private static final java.util.concurrent.atomic.AtomicInteger LOGGED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/Valvula");

    private Valvula() {
    }

    /**
     * Calcula (en sombra) los structure starts de un chunk vecino y los deja EN SU CHUNK.
     *
     * <p>Si el chunk ya tiene starts, no hace nada (el trabajo ya lo hizo quien toque).
     * Si el calculo falla, se traga la excepcion y deja el chunk como estaba => el llamador cae
     * al camino de vanilla (el `getChunk` normal, que puede lanzar).</p>
     */
    public static void asegurarStarts(ServerLevel level, ChunkAccess chunk) {
        long key = chunk.getPos().toLong();
        Object lock = LOCKS.computeIfAbsent(key, k -> new Object());
        try {
            synchronized (lock) {
                if (!chunk.getAllStarts().isEmpty()) {
                    // Ya lo tiene: no recalculamos (el trabajo se comparte).
                    return;
                }
                long t0 = System.nanoTime();
                try {
                    calcular(level, chunk);
                    sombras.increment();
                } catch (Throwable ex) {
                    errores.increment();
                } finally {
                    nanos.add(System.nanoTime() - t0);
                    maybeLog();
                }
            }
        } finally {
            // El lock es por chunk y el mapa vive para siempre => lo soltamos (el chunk ya
            // tiene los starts, o el fallo ya no se va a repetir).
            LOCKS.remove(key, lock);
        }
    }

    /** La llamada EXACTA que hace la tarea SS de vanilla (`ChunkStatusTasks.generateStructureStarts`). */
    private static void calcular(ServerLevel level, ChunkAccess chunk) {
        // [DELTA] 2026-10-21 - RESPETA EL MISMO GUARD que vanilla: si el mundo tiene
        // `generateStructures()=false`, vanilla NO crea starts => la sombra tampoco (si no,
        // inventariamos estructuras que vanilla no tendria => PARIDAD ROTA).
        if (!level.getServer().getWorldData().worldGenOptions().generateStructures()) {
            return;
        }
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        generator.createStructures(
                level.registryAccess(),
                level.getChunkSource().getGeneratorState(),
                level.structureManager(),
                chunk,
                level.getStructureManager());
        // [DELTA] 2026-10-21 - **EL FIX DE LA V1**: sin esto, la sombra NO ahorraba nada:
        // `ChunkStep.apply` mira `chunk.getPersistedStatus().isBefore(SS)` y, como el status
        // seguia en EMPTY, la tarea del vecino VOLVIA A CALCULAR el SS => el trabajo se
        // duplicaba (y con la cola 289 => x4 de tiempo, medido en el A/B `valvula_3x3`).
        // Marcando el status, el apply del vecino salta el trabajo (el `createStructures`
        // tambien saltaria: el chunk ya tiene los starts) => **el SS se calcula UNA vez**.
        // [DELTA] 2026-10-21 - `setPersistedStatus` solo existe en `ProtoChunk` (no en
        // `ChunkAccess`). Si el chunk viene del disco (un `LevelChunk`), ya tiene sus starts
        // (no llegamos aqui) => la guarda es solo por seguridad.
        if (chunk instanceof net.minecraft.world.level.chunk.ProtoChunk proto) {
            proto.setPersistedStatus(ChunkStatus.STRUCTURE_STARTS);
        }
    }

    /** Log periodico: el A/B usa esta linea para PROBAR que la sombra se disparo (gate G1). */
    private static void maybeLog() {
        long s = sombras.sum();
        if (s > 0 && s % 500 == 0 && LOGGED.getAndSet((int) s) != (int) s) {
            LOGGER.info("[Valvula] sombras={} errores={} msTotales={} usPorSombra={}",
                    s, errores.sum(), nanos.sum() / 1_000_000L, nanos.sum() / s / 1000L);
        }
    }
}
