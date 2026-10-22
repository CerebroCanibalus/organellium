// [DELTA] Organellium (2026-10-22) - Modificado sobre Volcanic (vendor net/vulkanmod): el icono de la
// entrada del motor es NUESTRO logo. La entrada la retira OrganelliumVendorMenu, pero si esa retirada
// fallase (p.ej. el vendor renombra la entrada), al menos la marca que el jugador ve sigue siendo la
// nuestra. (^-^)
package net.vulkanmod.config.gui;

import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.option.Options;

import java.util.Set;

public class ModSettingsRegistry {

    public static final ModSettingsRegistry INSTANCE = new ModSettingsRegistry();

    private final Set<ModSettingsEntry> modEntries = new ObjectArraySet<>();

    ModSettingsRegistry() {
        ModSettingsEntry vulkanModSettings = new ModSettingsEntry(Component.literal("Volcanic").withStyle(ChatFormatting.DARK_RED),
                                                                  () -> ResourceLocation.fromNamespaceAndPath("organellium", "textures/organellium/gui/logo.png"),
                                                                  Options::getOptionPages,
                                                                  () -> Initializer.CONFIG.write());
        this.addModEntry(vulkanModSettings);
    }

    public void addModEntry(ModSettingsEntry entry) {
        this.modEntries.add(entry);
    }

    public Set<ModSettingsEntry> getModEntries() {
        return modEntries;
    }
}
