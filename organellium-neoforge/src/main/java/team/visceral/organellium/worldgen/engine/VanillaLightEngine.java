// [DELTA]
// [PENDIENTE] ADR 0008: adaptador MC<->engine SIN INSTANCIAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.worldgen.engine;

import team.visceral.organellium.worldgen.api.LightEngine;

/**
 * Implementacion de LightEngine que delega a vanilla.
 *
 * <p>Esta es la implementacion por defecto. No hace nada especial — solo
 * delega a vanilla. Las implementaciones optimizadas pueden reemplazar
 * esta clase.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaLightEngine implements LightEngine {

    @Override
    public boolean calculateLight(long chunkId) {
        // Delegar a vanilla: no hacer nada, vanilla ya calcula la luz
        return true;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }
}
