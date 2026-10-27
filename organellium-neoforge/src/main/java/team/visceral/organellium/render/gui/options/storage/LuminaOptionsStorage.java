// [DELTA]
package team.visceral.organellium.render.gui.options.storage;

import team.visceral.organellium.api.options.structure.OptionStorage;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.LuminaSettings;

/**
 * [DELTA] LUMINA (2026-10-21): Storage de la seccion de iluminacion del menu de opciones.
 *
 * <p>Los cambios viven en memoria hasta Apply -&gt; save() -&gt; organellium-light.properties.
 * El motor los lee en el PROXIMO arranque (los flags se leen en static final; la UI avisa con
 * OptionFlag.REQUIRES_GAME_RESTART).</p>
 */
public class LuminaOptionsStorage implements OptionStorage<LuminaSettings> {
    private final LuminaSettings options;

    public LuminaOptionsStorage() {
        this.options = LuminaSettings.load();
    }

    @Override
    public LuminaSettings getData() {
        return this.options;
    }

    @Override
    public void save() {
        this.options.persist();
        Organellium.logger().info("Flushed changes to organellium-light.properties (se aplican al reiniciar)");
    }
}
