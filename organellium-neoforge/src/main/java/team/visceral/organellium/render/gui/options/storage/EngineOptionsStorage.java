// [DELTA]
package team.visceral.organellium.render.gui.options.storage;

import team.visceral.organellium.api.options.structure.OptionStorage;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.config.EngineSettings;

/**
 * Storage de la seccion Worldgen del menu de opciones (2026-10-08).
 * Los cambios viven en memoria hasta Apply -> save() -> organellium-engine.properties.
 * El motor los lee en el PROXIMO arranque (flags en static final; la UI avisa
 * con OptionFlag.REQUIRES_GAME_RESTART).
 */
public class EngineOptionsStorage implements OptionStorage<EngineSettings> {
    private final EngineSettings options;

    public EngineOptionsStorage() {
        this.options = EngineSettings.load();
    }

    @Override
    public EngineSettings getData() {
        return this.options;
    }

    @Override
    public void save() {
        this.options.persist();
        Organellium.logger().info("Flushed changes to organellium-engine.properties (se aplican al reiniciar)");
    }
}
