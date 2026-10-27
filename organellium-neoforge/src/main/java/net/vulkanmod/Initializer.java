// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.vulkanmod.config.Config;
import net.vulkanmod.config.Platform;
import net.vulkanmod.config.UpdateChecker;
import net.vulkanmod.config.gui.VOptionScreen;
import net.vulkanmod.config.video.VideoModeManager;
import net.vulkanmod.compat.CompatBootstrap;
import net.vulkanmod.compat.CompatReport;
import net.vulkanmod.compat.RuntimeOptions;
import net.vulkanmod.render.cit.CitModelRegistrar;
import net.vulkanmod.render.fusion.FusionModelLoader;
import net.vulkanmod.vulkan.MoltenVKConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.function.Supplier;

// [DELTA via vendor FASE-1] 2026-10-12: anotacion @Mod("vulkanmod") ELIMINADA - el renderer
// Vulkan vendorizado queda INERTE hasta que organellium lo active con el flag de backend
// (M2: organellium.render.backend=vulkan registra estos listeners desde nuestro mod).
// Motivo medido: FML dev escanea @Mod en classes/ y exigia mods.toml para "vulkanmod"
// (dangling_entrypoint crash). La clase sigue siendo el bootstrap callable para M2.
public class Initializer {
	public static final Logger LOGGER = LogManager.getLogger("Organellium-Vulkan");
	public static final String MOD_ID = "vulkanmod";

	private static String VERSION = "0.4.9-dev";
	public static Config CONFIG;

	static {

		try {
			Platform.init();
			// set MoltenVK config before its dylib loads
			MoltenVKConfig.apply();
			VideoModeManager.init();
			Path configPath = Path.of("config", "vulkanmod_settings.json");
			CONFIG = loadConfig(configPath);
		} catch (Exception e) {
			CONFIG = new Config();
		}
	}

	public Initializer(IEventBus modEventBus, ModContainer modContainer) {
		VERSION = modContainer.getModInfo().getVersion().toString();

		modEventBus.addListener(this::onInitializeClient);
		modEventBus.addListener(CitModelRegistrar::onRegisterAdditional);
		modEventBus.addListener((ModelEvent.RegisterGeometryLoaders event) ->
				event.register(ResourceLocation.fromNamespaceAndPath("fusion", "model"),
						FusionModelLoader.INSTANCE));

		modContainer.registerExtensionPoint(IConfigScreenFactory.class,
				(Supplier<IConfigScreenFactory>) () ->
						(container, parent) -> new VOptionScreen(Component.literal("Volcanic Settings"), parent));
	}

	private void onInitializeClient(FMLClientSetupEvent event) {
		LOGGER.info("== Volcanic ==");

		UpdateChecker.checkForUpdates();
		CompatBootstrap.init();
		if (RuntimeOptions.diagnosticsEnabled())
			CompatReport.logReport();

		CompatReport.logRuntimeHints();
	}

	private static Config loadConfig(Path path) {
		Config config = Config.load(path);

		if (config == null) {
			config = new Config();
			config.write();
		}

		return config;
	}

	public static String getVersion() {
		return VERSION;
	}
}
