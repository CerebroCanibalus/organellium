// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Reflector para acceder al arbol de reglas interno de vanilla.
 *
 * <p>Usa reflection para acceder a los fields de los records y clases internas
 * de {@link SurfaceRules}. Esto permite compilar el arbol a bytecode sin
 * necesidad de AT o mixins en cada nodo.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
public final class SurfaceRuleReflector {

    private SurfaceRuleReflector() {}

    /**
     * Obtiene las reglas hijas de un {@link SurfaceRules.SequenceRule}.
     */
    public static List<?> getSequenceRules(Object rule) {
        try {
            Field field = rule.getClass().getDeclaredField("rules");
            field.setAccessible(true);
            return (List<?>) field.get(rule);
        } catch (Exception e) {
            throw new RuntimeException("Failed to access SequenceRule.rules", e);
        }
    }

    /**
     * Obtiene la condicion de un {@link SurfaceRules.TestRule}.
     */
    public static Object getTestCondition(Object rule) {
        try {
            Field field = rule.getClass().getDeclaredField("condition");
            field.setAccessible(true);
            return field.get(rule);
        } catch (Exception e) {
            throw new RuntimeException("Failed to access TestRule.condition", e);
        }
    }

    /**
     * Obtiene la regla followup de un {@link SurfaceRules.TestRule}.
     */
    public static Object getTestFollowup(Object rule) {
        try {
            Field field = rule.getClass().getDeclaredField("followup");
            field.setAccessible(true);
            return field.get(rule);
        } catch (Exception e) {
            throw new RuntimeException("Failed to access TestRule.followup", e);
        }
    }

    /**
     * Obtiene el estado de bloque de un {@link SurfaceRules.StateRule}.
     */
    public static BlockState getStateRuleState(Object rule) {
        try {
            Field field = rule.getClass().getDeclaredField("state");
            field.setAccessible(true);
            return (BlockState) field.get(rule);
        } catch (Exception e) {
            throw new RuntimeException("Failed to access StateRule.state", e);
        }
    }

    /**
     * Obtiene el nombre de la clase de una condicion.
     */
    public static String getConditionClassName(Object condition) {
        return condition.getClass().getSimpleName();
    }

    /**
     * Verifica si una condicion es de un tipo dado.
     */
    public static boolean isConditionType(Object condition, String typeName) {
        return condition.getClass().getSimpleName().equals(typeName);
    }
}
