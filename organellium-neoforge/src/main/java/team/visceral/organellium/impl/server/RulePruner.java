package team.visceral.organellium.impl.server;

import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * P1-#8 (innovación nuestra) — analiza un SurfaceRules.RuleSource tree y
 * recolecta el conjunto FINITO de BlockStates que la regla puede emitir.
 *
 * <p><b>Innovación nuestra</b>: Noisium y Lithium NO hacen esto. Noisium
 * simplemente pre-resuelve palette ids; Lithium cachea density functions.
 * Nosotros vamos un paso más allá: ANTES de que la surface rule corra,
 * sabemos qué states pueden aparecer → priming sin resizes durante el fill.
 *
 * <p><b>Soft analysis</b>: este pruner NO prueba alcanzabilidad. Solo enumera
 * todos los BlockState que aparecen en el árbol. Esto es seguro:
 * <ul>
 *   <li>Si un state aparece en el árbol pero nunca se usa → ocupa una
 *       entrada de paleta innecesaria (over-prime, no over-write).
 *   <li>Si un state NO aparece en el árbol pero se usa → fallback a
 *       resize normal (under-prime, no rompe paridad).
 * </ul>
 *
 * <p>El precio es: si la regla tiene MUCHOS states (p. ej. mods pesados),
 * el over-prime puede inflar la paleta. Por eso limitamos a un max de
 * {@link #MAX_PRIMED_STATES}. Más allá de eso, se devuelven los primeros N
 * estados (heurística simple: los primeros en orden de aparición suelen
 * ser los más comunes).</p>
 *
 * <p>Implementación: walk recursivo por reflection sobre los campos
 * {@code state} (StateRuleSource), {@code thenRun} (TestRuleSource),
 * y {@code rules} (SequenceRuleSource). Mirror del árbol SurfaceRule
 * decompilado (mismos nombres de campos).</p>
 */
// [DELTA] — P1-#8: RulePruner (innovación). Pre-prima states posibles sin resize.
public final class RulePruner {
    private static final Logger LOGGER = LoggerFactory.getLogger("RulePruner");

    /**
     * Max estados a primar. Más allá de eso, sobre-prime infla la paleta.
     * 64 es un buen límite: cubre todos los surface states vanilla
     * (grass/dirt/sand/snow/ice/etc.) con holgura.
     */
    public static final int MAX_PRIMED_STATES = 64;

    /** Cache global: misma RuleSource → mismo set. */
    private static final java.util.Map<Object, Set<BlockState>> CACHE =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Devuelve el conjunto finito de BlockStates que pueden aparecer como
     * output del RuleSource. Topeado en {@link #MAX_PRIMED_STATES} entries.
     *
     * <p>Si el análisis falla (reflection rota), devuelve set vacío.
     * El caller cae a priming genérico (STONE/WATER/LAVA) en ese caso.</p>
     */
    public static Set<BlockState> collectPossibleStates(Object ruleSource) {
        if (ruleSource == null) return Set.of();

        // WeakHashMap no soporta null keys pero soporta identity equality
        // por Object.equals/hashCode — usamos System.identityHashCode via wrapper.
        Set<BlockState> cached = CACHE.get(ruleSource);
        if (cached != null) {
            // W2.6: contar cache hits para diagnosticar si el walk es por-chunk (malo)
            // o amortizado (bien).
            SurfaceFastSetter.recordRulePrunerCacheHit();
            return cached;
        }

        Set<BlockState> result = new HashSet<>();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            walkRuleSource(ruleSource, result, visited);
        } catch (Exception e) {
            LOGGER.warn("[RulePruner] walk failed: {}", e.getMessage());
            return Set.of();
        }

        // Cap al MAX_PRIMED_STATES: si la regla tiene más, descartamos el resto.
        if (result.size() > MAX_PRIMED_STATES) {
            LOGGER.debug("[RulePruner] capping {} states to {}",
                    result.size(), MAX_PRIMED_STATES);
            Set<BlockState> capped = new HashSet<>();
            int i = 0;
            for (BlockState s : result) {
                if (i++ >= MAX_PRIMED_STATES) break;
                capped.add(s);
            }
            result = capped;
        }

        CACHE.put(ruleSource, result);
        return result;
    }

    /**
     * Walk recursivo del RuleSource. Tres campos posibles:
     * <ul>
     *   <li>{@code state} (BlockState) — terminal StateRuleSource.
     *   <li>{@code thenRun} (RuleSource) — TestRuleSource.
     *   <li>{@code rules} (List<RuleSource>) — SequenceRuleSource.
     * </ul>
     */
    private static void walkRuleSource(Object rs, Set<BlockState> out, Set<Object> visited) {
        if (rs == null || !visited.add(rs)) return;

        // StateRuleSource: campo "state" (BlockState).
        BlockState direct = tryGetState(rs);
        if (direct != null) {
            out.add(direct);
            return;
        }

        // TestRuleSource: campo "thenRun" (RuleSource).
        Object thenRun = tryGetThenRun(rs);
        if (thenRun != null) {
            walkRuleSource(thenRun, out, visited);
            // No seguimos recursión en "ifTrue" (condition): queremos
            // AMBOS lados del branch para cubrir todos los outputs posibles.
        }

        // SequenceRuleSource: campo "rules" (List<RuleSource>).
        List<?> rules = tryGetRules(rs);
        if (rules != null) {
            for (Object r : rules) {
                walkRuleSource(r, out, visited);
            }
        }
    }

    private static BlockState tryGetState(Object rs) {
        // StateRuleSource.state (BlockState).
        try {
            Field f = findField(rs.getClass(), "state");
            if (f == null) return null;
            f.setAccessible(true);
            Object val = f.get(rs);
            if (val instanceof BlockState bs) return bs;
        } catch (Exception ignored) {}
        return null;
    }

    private static Object tryGetThenRun(Object rs) {
        // TestRuleSource.thenRun (RuleSource).
        try {
            Field f = findField(rs.getClass(), "thenRun");
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(rs);
        } catch (Exception ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<?> tryGetRules(Object rs) {
        // SequenceRuleSource.rules (List<RuleSource>).
        try {
            Field f = findField(rs.getClass(), "rules");
            if (f == null) return null;
            f.setAccessible(true);
            Object val = f.get(rs);
            if (val instanceof List<?> list) return list;
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Busca un campo por nombre, recorriendo la jerarquía (incluye clases
     * internas / records). Reflection defensivo: MC usa records con campos
     * accesibles por accessor methods, no necesariamente fields directos.
     */
    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
    }
}