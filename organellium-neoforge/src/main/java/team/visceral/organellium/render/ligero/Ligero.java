// [DELTA] LIGERO (2026-12-19) - Module: neoforge
//
// LIGERO: la carga de recursos deja de repetir la misma busqueda miles de veces.
//
// LA IDEA (referencia LightLoad; adaptacion nuestra, sin su agente ni sus caches de disco): en
// una recarga, `FallbackResourceManager.getResource(loc)` recorre TODA la pila de packs (de arriba
// a abajo) en cada consulta. Las consultas que NO existen (modelos, blockstates, lang, sonidos que
// un pack de mods busca y no estan en los packs de abajo) y las que ya se resolvieron antes se
// pagan enteras otra vez. LIGERO pone una MEMO por instancia del manager (vive solo lo que dura
// una recarga, sin tocar disco ni sobrevivir a cambios de packs): sabe QUE pack respondio cada
// `ResourceLocation` (o que ninguno). En el acierto solo se pide el `IoSupplier` al pack ganador
// y se arma el `Resource` con el MISMO `createResource`/`createStackMetadataFinder` de vanilla
// (mismo metadata, misma pila); en el fallo cacheado se devuelve `Optional.empty()` sin recorrer
// packs. La lista de packs de un manager es FIJA durante su vida => la memo no puede quedar
// obsoleta. (o_-)
//
// SONDAS: contadores de consultas/aciertos/fallos; `logResumen()` publica una linea por recarga
// cuando hubo actividad. Kill-switch: `organellium.ligero=false` (mixins fuera, vanilla exacto).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.ligero;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] LIGERO (2026-12-19) Interruptor y contadores de la memo de busquedas de recursos. (o_-)
 */
public final class Ligero {

    /** Kill-switch (default ON): false = `FallbackResourceManager` vanilla exacto. (o_-) */
    public static final String CLAVE = "organellium.ligero";

    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(CLAVE, true);
    private static final Logger LOGGER = LogManager.getLogger("Organellium");
    private static final LongAdder CONSULTAS = new LongAdder();
    private static final LongAdder ACIERTOS = new LongAdder();
    private static final LongAdder FALLOS = new LongAdder();
    private static final java.util.concurrent.atomic.AtomicBoolean AVISADO =
            new java.util.concurrent.atomic.AtomicBoolean(false); // (o_-)

    private Ligero() {
    }

    /** La memo esta encendida? (o_-) */
    public static boolean activo() {
        return ACTIVO;
    }

    /** Una consulta a `getResource`. (o_-) */
    public static void consulta() {
        CONSULTAS.increment();
    }

    /** La consulta se sirvio de la memo (sin recorrer packs). (o_-) */
    public static void acierto() {
        ACIERTOS.increment();
        if (AVISADO.compareAndSet(false, true)) {
            LOGGER.info("[ligero] memo de recursos activa: primera busqueda servida sin recorrer la pila de packs");
        }
    }

    /** La consulta no estaba en la memo (primera vez; se resolvio por vanilla). (o_-) */
    public static void fallo() {
        FALLOS.increment();
    }

    /** Publica y reinicia los contadores de la recarga anterior (si hubo consultas). (o_-) */
    public static void logResumen() {
        long c = CONSULTAS.sumThenReset();
        long a = ACIERTOS.sumThenReset();
        long f = FALLOS.sumThenReset();
        if (c <= 0) {
            return;
        }
        LOGGER.info("[ligero] getResource: consultas={} en memo={} ({}%) misses={}", c, a,
                c == 0 ? 0L : (a * 100L / c), f);
    }
}
