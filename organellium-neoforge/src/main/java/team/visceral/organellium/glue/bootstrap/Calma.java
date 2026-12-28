// [DELTA] CALMA (2026-12-19) - Module: neoforge
//
// LA CALMA: el arranque de Minecraft deja de comerse todos los nucleos mientras carga la pantalla
// de titulo. Adicion chica y propia de Organellium, inspirada en la idea de "arranque suave" (no
// codigo, no marca). Vive en `glue/bootstrap` porque ES una perilla de ARRANQUE (se decide antes
// de que arranque el juego), no del renderer ni del worldgen.
//
// QUE HACE: vanilla crea su pool de fondo (`Util.makeExecutor`) con `availableProcessors() - 1`
// hilos de prioridad normal. En un equipo de 4-8 hilos eso satura la CPU durante la carga. La
// Calma expone dos perillas que el mixin `UtilCalmaMixin` aplica EN `net.minecraft.Util`:
//   - `organellium.calma.hilos`      (int, default 0 = no tocar) tope de hilos del pool de fondo
//                                    (1..255; vanilla ya lo limita ademas a nucleos-1).
//   - `organellium.calma.prioridad`  (int, default 0 = no tocar) prioridad (1..10) de los hilos
//                                    que crea ese pool: bajarla (p.ej. 3) deja respirar al
//                                    sistema y al cursor.
// El `-Dmax.bg.threads=N` explicito de vanilla SIEMPRE manda (contrato de flags de la casa).
//
// NO HACE: no crea hilos, no toca los pools de IO ni el del servidor, y con las dos perillas a 0
// (default) el comportamiento es EXACTAMENTE el de vanilla. (o_-)
//
// ASCII puro. (o_-)
package team.visceral.organellium.glue.bootstrap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] CALMA (2026-12-19) Las perillas de arranque suave (hilos y prioridad del pool de fondo).
 * (o_-)
 */
public final class Calma {

    public static final String CLAVE_HILOS = "organellium.calma.hilos";
    public static final String CLAVE_PRIORIDAD = "organellium.calma.prioridad";

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    private Calma() {
    }

    /**
     * El techo de hilos que ve `Util.getMaxThreads()`: primero el `-Dmax.bg.threads` explicito
     * (1..255, como vanilla), luego `organellium.calma.hilos` si es > 0, y si no 255 (vanilla).
     * Tras un valor invalido de `max.bg.threads` devuelve 255 como vanilla (que ademas avisa).
     * (o_-)
     */
    public static int hilosMax() {
        String explicito = System.getProperty("max.bg.threads");
        if (explicito != null) {
            try {
                int i = Integer.parseInt(explicito.trim());
                if (i >= 1 && i <= 255) {
                    return i;
                }
            } catch (NumberFormatException ignored) {
                // vanilla avisa de esto; el resultado es el mismo: 255
            }
            return 255;
        }
        int nuestro = OrganelliumFlags.getInt(CLAVE_HILOS, 0);
        if (nuestro > 0) {
            return Math.min(255, Math.max(1, nuestro));
        }
        return 255;
    }

    /** La prioridad (1..10) de los hilos del pool de fondo; 0 = no tocarlos (vanilla). (o_-) */
    public static int prioridad() {
        if (System.getProperty("max.bg.threads") != null) {
            // el contrato de flags: un -D explicito de vanilla manda; si el jugador puso prioridad
            // de todos modos, se respeta (son perillas distintas).
        }
        int p = OrganelliumFlags.getInt(CLAVE_PRIORIDAD, 0);
        if (p <= 0) {
            return 0;
        }
        return Math.min(Thread.MAX_PRIORITY, Math.max(Thread.MIN_PRIORITY, p));
    }

    /**
     * Publica la linea de arranque (L9: el valor que decide tiene que estar en el log). Se llama
     * desde `OrganelliumPreLaunch.onPreLaunch()` DESPUES de las auto-configs (asi lee el archivo
     * del jugador). Fail-soft: esto nunca puede tumbar el arranque. (o_-)
     */
    public static void aplicar() {
        try {
            int hilos = hilosMax();
            int prio = prioridad();
            LOGGER.info("[calma] arranque: hilosMax={} (organellium.calma.hilos={} max.bg.threads={}) prioridad={} (organellium.calma.prioridad={})",
                    hilos, OrganelliumFlags.get(CLAVE_HILOS), System.getProperty("max.bg.threads"), prio,
                    OrganelliumFlags.get(CLAVE_PRIORIDAD));
        } catch (Throwable t) {
            LOGGER.warn("[calma] no se pudieron leer las perillas de arranque: {}", t.toString());
        }
    }
}
