// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.storage;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.api.OrganelliumConstants;
import team.visceral.organellium.api.options.structure.OptionStorage;

public class MinecraftOptionsStorage implements OptionStorage<Options> {
    public static final MinecraftOptionsStorage INSTANCE = new MinecraftOptionsStorage();

    private static final Logger LOGGER = LoggerFactory.getLogger(OrganelliumConstants.MODNAME);

    private final Minecraft client;

    private MinecraftOptionsStorage() {
        this.client = Minecraft.getInstance();
    }

    @Override
    public Options getData() {
        return this.client.options;
    }

    @Override
    public void save() {
        this.getData().save();

        LOGGER.info("Flushed changes to Minecraft configuration");
    }
}
