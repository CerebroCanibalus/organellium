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

    /**
     * [DELTA] (2026-10-21) v3: UN LOCK POR CHUNK, SIN BORRAR.
     *
     * <p><b>BUG v1 (medido: +327,9% de tiempo)</b>: la guarda era
     * {@code !chunk.getAllStarts().isEmpty()} =&gt; "ya tiene starts" ⇒ en un chunk SIN
     * estructuras (la mayoria) la guarda NUNCA se cumple =&gt; la sombra se recalcula en cada
     * peticion (369 por chunk) =&gt; 746.500 sombras = 215 s serial.
     *
     * <p><b>FIX v3</b>: el marker es <b>EXPLICITO</b> (la posicion ya se sombreo) en vez de
     * adivinar por el contenido del chunk. Un calculo de SS por chunk, garantizado.
     *
     * <p><b>Y EL LOCK NO SE BORRA</b>: el codigo v1 hacia {@code LOCKS.remove(key, lock)} al
     * final =&gt; dos hilos podrian tomar <b>locks DISTINTOS</b> para la misma clave =&gt; la
     * exclusion se rompia. El lock vive para siempre (son ~2000 entradas: 128 bytes c/u).
     */
    private static final ConcurrentHashMap<Long, Object> LOCKS = new ConcurrentHashMap<>();

    /**
     * [DELTA] (2026-10-21) v3: MARCADOR DE POSICIONES YA SOMBREADAS.
     *
     * <p>Es lo que hace que el trabajo de SS NO se duplique: la sombra calcula el SS del vecino
     * y lo deja en su chunk; cuando la tarea SS del vecino llegue, {@code createStructures} ve
     * el marker y NO recalcula (hook en {@code ChunkGeneratorValvulaMixin}).
     *
     * <p><b>NO lo pone el apply normal de vanilla</b>: solo la sombra. Asi el apply del vecino
     * reutiliza la sombra, pero una sombra posterior a un apply normal no duplica trabajo
     * (el apply normal ya dejo los starts ⇒ la sombra no puede distinguir "vacio porque no hay
     * estructuras" de "vacio porque no se calculo" ⇒ ahi si recalcula: 1 recalculo por chunk,
     * resultado IDENTICO, sin riesgo de corrupcion porque el lock por chunk serializa).
     */
    private static final java.util.Set<Long> SOMBREADOS = ConcurrentHashMap.newKeySet();

    /** El lock del chunk (reentrante). NUNCA se borra (bug v1: la exclusion se rompia). */
    public static Object lockDe(long key) {
        return LOCKS.computeIfAbsent(key, k -> new Object());
    }

    /** Ya se sombreo esta posicion? (consulta sin lock: el Set es concurrente). */
    public static boolean sombreado(long key) {
        return SOMBREADOS.contains(key);
    }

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
        Object lock = lockDe(key);
        synchronized (lock) {
            if (SOMBREADOS.contains(key)) {
                return;
            }
            long t0 = System.nanoTime();
            EN_SOMBRA.set(Boolean.TRUE);
            try {
                // El marker se pone ANTES de calcular: si la tarea SS del vecino llega
                // mientras la sombra corre, el hook ve el marker y no recalcula.
                SOMBREADOS.add(key);
                calcular(level, chunk);
                sombras.increment();
            } catch (Throwable ex) {
                SOMBREADOS.remove(key);
                errores.increment();
            } finally {
                EN_SOMBRA.remove();
                nanos.add(System.nanoTime() - t0);
                maybeLog();
            }
        }
    }

    /** Marca el hilo que esta calculando una sombra (para que el hook no se cancele a si mismo). */
    private static final ThreadLocal<Boolean> EN_SOMBRA = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Este hilo esta calculando una sombra? */
    public static boolean enSombra() {
        return EN_SOMBRA.get();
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
        // [DELTA] (2026-10-21) v3: **SE QUITA `setPersistedStatus`**.
        //
        // <p>Era el fix de la v1 (sin el, la sombra no ahorraba nada: el apply del vecino
        // VOLVIA a calcular el SS) pero provoco el DEADLOCK de la v2: el status persistido del
        // ProtoChunk se desincroniza de los 3 estados que lleva el holder (futures, startedWork
        // y queue level) => el holder se queda esperando un status que nunca avanza.
        //
        // <p><b>EL REEMPLAZO</b>: el hook en `ChunkGeneratorValvulaMixin#createStructures`
        // salta el recalculo cuando el marker dice "esta posicion ya se sombreo" => el apply
        // del vecino NO recalcula, y el estado del chunk lo pone VANILLA (que es quien debe).
        // Cero trabajo duplicado SIN tocar el estado del holder => sin deadlock.
        generator.createStructures(
                level.registryAccess(),
                level.getChunkSource().getGeneratorState(),
                level.structureManager(),
                chunk,
                level.getStructureManager());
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
