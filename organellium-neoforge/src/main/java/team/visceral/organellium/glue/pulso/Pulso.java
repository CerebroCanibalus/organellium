// [DELTA] PUNTUAL (2026-12-19) - Module: neoforge
//
// EL PUNTUAL: las interacciones con entidades dejan de llegar 1-3 ticks tarde (MC-297196).
//
// POR QUE EXISTE: desde 1.14 el tracker de entidades (`ChunkMap.tick()`) se ejecuta dentro de
// `ServerChunkCache.tick()`, ANTES de que las entidades se muevan en `ServerLevel.tick()`. El
// cliente recibe posiciones del tick anterior => al atacar/interactuar con un mob hay un retraso
// arbitrario de 1-3 ticks incluso en singleplayer con todo local. La idea (tomada como REFERENCIA
// de Enttick, sin copiar codigo ni marca) es devolver el tracker a su sitio original: al FINAL del
// tick del nivel, despues de entidades y block entities. Para nosotros: interruptor propio
// (`organellium.pulso`, kill-switch con -D...=false que ni siquiera aplica los mixins), linea de
// log una sola vez y contador de ticks movidos. (o_-)
//
// ASCII puro. (o_-)
package team.visceral.organellium.glue.pulso;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] PUNTUAL (2026-12-19) Interruptor y sonda del orden del tracker de entidades. (o_-)
 */
public final class Pulso {

    /** Kill-switch (default ON): false = mixins fuera y vanilla exacto. (o_-) */
    public static final String CLAVE = "organellium.pulso";

    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(CLAVE, true);
    private static final Logger LOGGER = LogManager.getLogger("Organellium");
    private static volatile boolean avisado;

    private Pulso() {
    }

    /** El reorden del tracker esta encendido? (o_-) */
    public static boolean activo() {
        return ACTIVO;
    }

    /** Marca un tick movido; la primera vez publica la linea (L9: el valor que decide en el log). (o_-) */
    public static void tickMovido() {
        if (!avisado) {
            avisado = true;
            LOGGER.info("[pulso] tracker de entidades movido al final del tick del nivel (MC-297196); kill-switch {}=false", CLAVE);
        }
    }
}
