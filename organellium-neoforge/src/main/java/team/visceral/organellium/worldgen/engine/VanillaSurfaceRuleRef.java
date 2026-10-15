// [DELTA]
// [PENDIENTE] ADR 0008: adaptador MC<->engine SIN INSTANCIAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.worldgen.engine;

import net.minecraft.world.level.block.state.BlockState;
import team.visceral.organellium.worldgen.api.BlockStateRef;
import team.visceral.organellium.worldgen.api.SurfaceRuleRef;

/**
 * Implementacion de SurfaceRuleRef que delega a vanilla.
 *
 * <p>Usa Object en vez de SurfaceRules.SurfaceRule para evitar acoplamiento
 * a la estructura interna de vanilla.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaSurfaceRuleRef implements SurfaceRuleRef {

    private final Object rule;

    public VanillaSurfaceRuleRef(Object rule) {
        this.rule = rule;
    }

    @Override
    public BlockStateRef tryApply(int x, int y, int z) {
        // Delegar a vanilla: usar reflection para llamar tryApply
        // Esto evita acoplamiento a SurfaceRules.SurfaceRule
        try {
            java.lang.reflect.Method method = rule.getClass().getMethod("tryApply", int.class, int.class, int.class);
            BlockState state = (BlockState) method.invoke(rule, x, y, z);
            return state != null ? new VanillaBlockStateRef(state) : null;
        } catch (Exception e) {
            throw new RuntimeException("Failed to apply surface rule", e);
        }
    }
}
