// [DELTA] (2026-11-13) - Module: neoforge
//
// LA SONDA DEL PLAN POR PASO: cuenta si `indice` de `setFeatureSeed` indexa la MISMA lista que
// `biome.getGenerationSettings().features().get(paso)`.
//
// POR QUE ESTO Y NO EL PLAN: el plan por paso (1 despacho por chunk en vez de 9,4) depende de una
// sola suposicion, y si es falsa el plan daria las venas de OTRA feature y el mundo saldria
// distinto. Comprobarla cuesta una corrida; escribir el plan cuesta un dia. (o_o)
//
// Kill switch: `-Dorganellium.menas.plan.sonda=true`. Con la bandera apagada los mixins NI SE
// APLICAN y no cuesta nada.
package team.visceral.organellium.worldgen.features;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MenasPlanSonda {

    /** El interruptor. Con OFF los dos mixins de la sonda no se aplican. (o_-) */
    public static final boolean ON = Boolean.getBoolean("organellium.menas.plan.sonda");

    private static final Logger LOG = LoggerFactory.getLogger("Organellium/Menas");

    /** Lo deja `WorldgenRandom.setFeatureSeed`: {semilla, indice, paso}. */
    private static final ThreadLocal<long[]> SEMILLA = new ThreadLocal<>();

    private static final AtomicLong OK = new AtomicLong();
    private static final AtomicLong KO = new AtomicLong();
    private static final AtomicLong SIN_SEMILLA = new AtomicLong();
    private static final AtomicLong RANGO = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static volatile String primeraKo;

    private MenasPlanSonda() {
    }

    /** [DELTA] Lo llama el mixin de `setFeatureSeed`. (o_-) */
    public static void semillaDeFeature(long seed, int index, int step) {
        if (!ON) {
            return;
        }
        long[] s = SEMILLA.get();
        if (s == null) {
            s = new long[3];
            SEMILLA.set(s);
        }
        s[0] = seed;
        s[1] = index;
        s[2] = step;
    }

    /** [DELTA] El trio capturado, o null si esta feature no paso por `setFeatureSeed`. (o_-) */
    public static long[] semilla() {
        return SEMILLA.get();
    }

    public static void sinSemilla() {
        SIN_SEMILLA.incrementAndGet();
    }

    public static void fueraDeRango(int indice, int tam) {
        RANGO.incrementAndGet();
        if (RANGO.get() <= 3L) {
            LOG.warn("[menas] PLAN sonda: el indice {} se sale de la lista (tam={})", indice, tam);
        }
    }

    public static void fallo(String que) {
        FALLOS.incrementAndGet();
        if (FALLOS.get() <= 3L) {
            LOG.warn("[menas] PLAN sonda: fallo ({})", que);
        }
    }

    /**
     * [DELTA] (2026-11-13) El veredicto: `coincide` dice si la MISMA lista del bioma sirve de indice.
     * Se cuentan las dos caras; con 0 fallos en miles de muestras, el plan por paso es viable. (^o^)
     */
    public static void comparar(boolean coincide, int paso, int indice, int tam, String clase) {
        if (coincide) {
            OK.incrementAndGet();
        } else {
            KO.incrementAndGet();
            if (primeraKo == null) {
                primeraKo = "paso=" + paso + " indice=" + indice + " tam=" + tam
                        + " colocando=" + clase;
                LOG.warn("[menas] PLAN sonda KO: {}", primeraKo);
            }
        }
    }

    /** [DELTA] El veredicto, para el log del pregen. (o_-) */
    public static String resumen() {
        if (!ON) {
            return "planSonda=off";
        }
        return String.format(Locale.ROOT,
                "planSonda=on coinciden=%d NO=%d sinSemilla=%d fueraDeRango=%d fallos=%d%s",
                OK.get(), KO.get(), SIN_SEMILLA.get(), RANGO.get(), FALLOS.get(),
                primeraKo == null ? "" : " primera[" + primeraKo + "]");
    }
}
