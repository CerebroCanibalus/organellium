// [DELTA] Organellium (2026-10-18) - Module: worldgen
//
// DRENAJE MID-TICK (gate `organellium.midtick.drain`, default FALSE).
//
// ORIGEN: C2ME (RelativityMC / ishland) via el port Forge `FastChunkGen` (Misanthropy), ambos MIT.
// Metodo original: `opts/scheduling/mixin/mid_tick_chunk_tasks/` (`midTickChunkTasksInterval`,
// default 100 us). Ver docs/plans/post-noche-memoria.md F1b.16.
//
// QUE PROBLEMA ATACA (nuestro, medido): el hilo server queda OCIOSO y espera futuros que SU PROPIA
// cola tiene que completar. Verificado en el extract, `ServerChunkCache`:
//
//     this.mainThreadProcessor.managedBlock(completablefuture::isDone);   // <-- PARKEA (lineas 159 y 216)
//     ...
//     public boolean pollTask() { return this.mainThreadProcessor.pollTask(); }   // linea 275
//
// `managedBlock` bloquea el hilo server esperando que un futuro se complete, y ese futuro lo
// completa una tarea que vive en `mainThreadProcessor` -- la MISMA cola que el tick drena al
// final. Resultado: mientras espera, nadie corre esa tarea. Drenar UNA tarea cada ~100 us
// DENTRO del tick rompe ese ciclo sin tocar la correccion de nada.
//
// NO usa AT ni reflexion: `ServerChunkCache.pollTask()` es PUBLICO en 1.21.1.
// Solo corre en el hilo del server (`isSameThread`), asi que no hay races de tickets (^o^)
package team.visceral.organellium.worldgen;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MidTickDrain {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/MidTickDrain");

    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.midtick.drain", "false"));

    /** Nanosegundos entre drenajes. 100 us = el default de C2ME. */
    private static final long INTERVAL_NS =
            Math.max(0L, Long.getLong("organellium.midtick.interval", 100_000L));

    /** Intervalo del reporte de telemetria. 3 s: una corrida corta (pregen radio chico) tiene que
     *  alcanzar a reportar al menos una vez -- con 10 s no reportaba nunca y "no hay linea" se
     *  confundia con "no se ejecuto" (leccion del capitulo AA). */
    private static final long REPORT_INTERVAL_NS = 3_000_000_000L;

    private static long lastRun = System.nanoTime();
    private static long lastReport = System.nanoTime();
    private static long checks;
    private static long polls;
    private static long drained;
    private static long empty;

    private MidTickDrain() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /**
     * Un intento de drenaje. Se llama desde el loop de chunks del tick (una vez por chunk), asi
     * que el intervalo de 100 us hace que solo una fraccion de las llamadas pollee de verdad.
     */
    public static void drain(ServerLevel level) {
        // [DELTA] F1b.21: log de PRIMERA llamada. Sin esto, "el mixin no se aplico" y "se aplico
        // pero la guarda corta" son indistinguibles -- y eso fue exactamente el caso: el gate decia
        // APLICADO pero no aparecia ninguna linea del reporte (la leccion del capitulo AA: un log
        // que no aparece puede probar que el codigo NO SE EJECUTO).
        checks++;
        if (checks == 1) {
            // [DELTA] F1b.21: el instrumento se delata. Sin esto, "no hay linea de reporte" puede
            // significar tres cosas distintas (no se ejecuta / la guarda corta / la condicion
            // temporal nunca se cumple) y ya perdi tres corridas deduciendo cual.
            LOGGER.info("[MidTickDrain] config: enabled={} intervalNs={} reportNs={}",
                    ENABLED, INTERVAL_NS, REPORT_INTERVAL_NS);
        }
        if (!ENABLED || level == null) {
            return;
        }
        // LANDMINE: solo el hilo server. Los tickets y el ChunkHolder no son thread-safe.
        if (!level.getServer().isSameThread()) {
            return;
        }
        final long now = System.nanoTime();
        if (now - lastRun < INTERVAL_NS) {
            return;
        }
        lastRun = now;

        final ServerChunkCache cache = level.getChunkSource();
        polls++;
        if (cache.pollTask()) {
            drained++;
        } else {
            empty++;
        }

        // Reporte por CONTEO (determinista) ademas del temporal: una corrida corta tiene que poder
        // reportar aunque no llegue a los 3 s de reloj.
        if (now - lastReport >= REPORT_INTERVAL_NS || polls % 500 == 0) {
            lastReport = now;
            LOGGER.info("{}", report());
        }
    }

    /** Linea de maquina: sin esto, "no polleo" y "polleo y no habia nada" son indistinguibles. */
    public static String report() {
        if (!ENABLED) {
            return "[MidTickDrain] OFF";
        }
        return String.format(java.util.Locale.ROOT,
                "[MidTickDrain] enabled intervalo=%dns checks=%d polls=%d drenadas=%d vacias=%d",
                INTERVAL_NS, checks, polls, drained, empty);
    }
}
