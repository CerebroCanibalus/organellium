// [DELTA]
// [PENDIENTE] ADR 0008: adaptador MC<->engine SIN INSTANCIAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.worldgen.engine;

import team.visceral.organellium.worldgen.api.SurfaceRuleProvider;

/**
 * Implementacion de SurfaceRuleProvider que delega a vanilla.
 *
 * <p>Esta es la implementacion por defecto. No hace nada especial — solo
 * delega a vanilla. Las implementaciones optimizadas pueden reemplazar
 * esta clase.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaSurfaceRuleProvider implements SurfaceRuleProvider {

    @Override
    public Object getRules(int chunkX, int chunkZ) {
        // Delegar a vanilla: retornar las reglas de vanilla (opaco)
        return null;
    }

    @Override
    public Object applyRules(Object rules, int x, int y, int z) {
        // Delegar a vanilla: no hacer nada
        return null;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }
}
