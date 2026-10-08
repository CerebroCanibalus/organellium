// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import team.visceral.organellium.impl.compatibility.environment.probe.GraphicsAdapterProbe;
import team.visceral.organellium.impl.compatibility.workarounds.OrganelliumWorkarounds;

public class OrganelliumPreLaunch {
    public static void onPreLaunch() {
        // Auto-config de motor: PRIMERA JUGADA -> escribe config/organellium-engine.properties;
        // luego solo LEE (nunca re-escribe = respeta ediciones del jugador). Antes que todo
        // el resto: los static final de flags (EngineConfig/FerrumiusConfig/CauceConfig) se
        // inicializen DESPUES y vean los system properties ya inyectados. Fail-soft interno.
        team.visceral.organellium.impl.config.EngineAutoConfig.run();

        if(FMLLoader.getDist() == Dist.CLIENT) {
            GraphicsAdapterProbe.findAdapters();
            OrganelliumWorkarounds.init();
        }
    }
}