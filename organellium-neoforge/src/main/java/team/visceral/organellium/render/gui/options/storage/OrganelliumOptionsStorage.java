// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gui.options.storage;

import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.api.options.structure.OptionStorage;
import team.visceral.organellium.render.gui.OrganelliumOptions;

import java.io.IOException;

public class OrganelliumOptionsStorage implements OptionStorage<OrganelliumOptions> {
    private final OrganelliumOptions options;

    public OrganelliumOptionsStorage() {
        this.options = Organellium.options();
    }

    @Override
    public OrganelliumOptions getData() {
        return this.options;
    }

    @Override
    public void save() {
        try {
            OrganelliumOptions.writeToDisk(this.options);
        } catch (IOException e) {
            throw new RuntimeException("Couldn't save configuration changes", e);
        }

        Organellium.logger().info("Flushed changes to Organellium configuration");
    }
}
