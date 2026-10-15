// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] LUX-1.G0 - procedencia de los enqueues de cielo: DE DONDE salen los ~20M
 * de nodos del BFS de sky por pregen. El dato decide el corte de LUX-1.2 (ADR 0013):
 * si la masa es de edges de SEEDING -> el corte es columnar en seeding+frontera;
 * si es del FLOOD interno (propagateIncrease) -> el corte es el spread grande;
 * si es de CHECK (ediciones/updateSources) -> runtime.
 *
 * <p>Mecanica: un ThreadLocal de CONTEXTO se pone en la entrada de cada callee de
 * SkyLightEngine (con save/restore para el anidamiento checkNode->updateSources y
 * flood->emptySections) y los contadores viven en los @Inject de
 * {@code LightEngine.enqueueIncrease/enqueueDecrease} (la base = todos los caminos,
 * incluido el block engine -> contexto 0 = other/block).</p>
 *
 * <p>Flags: gate {@code organellium.lux.skyProbe} (mixins) + salida dentro del reporte
 * {@code [LightStats]} (corrida G0 = stats + skyProbe). Sin armado: cero costo
 * (los mixins no se aplican).</p>
 */
public final class LightProvenance {

    public static final String FLAG = "organellium.lux.skyProbe";

    public static final int CTX_NONE = 0;   // block engine u otros (sin contexto sky)
    public static final int CTX_SEEDING = 1;
    public static final int CTX_FLOOD_INC = 2;
    public static final int CTX_FLOOD_DEC = 3;
    public static final int CTX_EMPTY_SECTIONS = 4;
    public static final int CTX_SOURCES = 5;
    public static final int CTX_CHECK = 6;
    public static final int CTX_COUNT = 7;

    private static final String[] CTX_NAMES = {
            "other/block", "seeding", "floodIncrease", "floodDecrease",
            "emptySections", "sources", "checkNode"
    };

    private static final ThreadLocal<int[]> CONTEXT = ThreadLocal.withInitial(() -> new int[1]);

    private static final LongAdder[] INC_CALLS = new LongAdder[CTX_COUNT];
    private static final LongAdder[] DEC_CALLS = new LongAdder[CTX_COUNT];

    static {
        for (int i = 0; i < CTX_COUNT; i++) {
            INC_CALLS[i] = new LongAdder();
            DEC_CALLS[i] = new LongAdder();
        }
    }

    private LightProvenance() {
    }

    public static boolean isEnabled() {
        return Boolean.getBoolean(FLAG);
    }

    /** Pone el contexto y devuelve el anterior (para restore en RETURN/ anidamiento). */
    public static int push(int ctx) {
        int[] c = CONTEXT.get();
        int prev = c[0];
        c[0] = ctx;
        return prev;
    }

    public static void pop(int prev) {
        CONTEXT.get()[0] = prev;
    }

    public static int current() {
        return CONTEXT.get()[0];
    }

    public static void recordIncrease() {
        int ctx = current();
        INC_CALLS[ctx >= 0 && ctx < CTX_COUNT ? ctx : CTX_NONE].increment();
    }

    public static void recordDecrease() {
        int ctx = current();
        DEC_CALLS[ctx >= 0 && ctx < CTX_COUNT ? ctx : CTX_NONE].increment();
    }

    public static void reset() {
        for (int i = 0; i < CTX_COUNT; i++) {
            INC_CALLS[i].reset();
            DEC_CALLS[i].reset();
        }
    }

    /** Lineas del reporte (van dentro de [LightStats]); vacio si no hay llamadas. */
    public static String report() {
        long skyTotal = 0L;
        long otherTotal = 0L;
        for (int i = 1; i < CTX_COUNT; i++) {
            skyTotal += INC_CALLS[i].sum() + DEC_CALLS[i].sum();
        }
        otherTotal = INC_CALLS[CTX_NONE].sum() + DEC_CALLS[CTX_NONE].sum();
        if (skyTotal == 0L && otherTotal == 0L) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("  PROVENANCE enqueues sky=").append(skyTotal)
                .append(" other/block=").append(otherTotal).append('\n');
        for (int i = 1; i < CTX_COUNT; i++) {
            long inc = INC_CALLS[i].sum();
            long dec = DEC_CALLS[i].sum();
            long total = inc + dec;
            sb.append(String.format(Locale.ROOT,
                    "    %-14s %10d (%5.1f%%) [inc=%d dec=%d]%n",
                    CTX_NAMES[i], total,
                    skyTotal > 0 ? 100.0 * total / skyTotal : 0.0, inc, dec));
        }
        return sb.toString();
    }

    // --- accesores para tests ---
    static long incCalls(int ctx) {
        return INC_CALLS[ctx].sum();
    }

    static long decCalls(int ctx) {
        return DEC_CALLS[ctx].sum();
    }
}
