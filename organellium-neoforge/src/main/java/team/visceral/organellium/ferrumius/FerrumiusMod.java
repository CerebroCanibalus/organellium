// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.ferrumius;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.ferrumius.FerrumiusBridge;
import team.visceral.organellium.ferrumius.FerrumiusConfig;

/**
 * Ferrumius - Compilador de surface rules a bytecode Rust.
 *
 * Fase 0: Setup basico, hello world.
 */
@Mod("ferrumius")
public class FerrumiusMod {
    private static final Logger LOGGER = LoggerFactory.getLogger("ferrumius");

    public FerrumiusMod(IEventBus modEventBus) {
        LOGGER.info("Ferrumius mod constructor called");

        modEventBus.addListener(this::commonSetup);
    }

    private void commonSetup(final FMLCommonSetupEvent event) {
        LOGGER.info("Ferrumius common setup starting");

        // Inicializar configuracion
        FerrumiusConfig.init();
        LOGGER.info("Ferrumius config: enabled={}, simd={}, cache={}, debug={}",
            FerrumiusConfig.ENABLED, FerrumiusConfig.SIMD_ENABLED,
            FerrumiusConfig.CACHE_ENABLED, FerrumiusConfig.DEBUG);

        // Fase 0: cargar libreria nativa y verificar hello.
        // catch (Throwable): sin --enable-preview las clases FFM lanzan
        // UnsupportedClassVersionError (un Error, ⊘Exception) al cargarse.
        try {
            FerrumiusBridge.loadLibrary();
            String hello = FerrumiusBridge.hello();
            String version = FerrumiusBridge.version();
            LOGGER.info("Ferrumius native library loaded: {} (version {})", hello, version);
        } catch (Throwable t) {
            LOGGER.error("Failed to load Ferrumius native library (fallback a vanilla)", t);
        }

        LOGGER.info("Ferrumius common setup complete");
    }
}
