// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import team.visceral.organellium.compat.compatibility.environment.probe.GraphicsAdapterProbe;
import team.visceral.organellium.compat.compatibility.workarounds.OrganelliumWorkarounds;

public class OrganelliumPreLaunch {
    public static void onPreLaunch() {
        // Auto-config de motor: PRIMERA JUGADA -> escribe config/organellium-engine.properties;
        // luego solo LEE (nunca re-escribe = respeta ediciones del jugador). Antes que todo
        // el resto: los static final de flags (EngineConfig/FerrumiusConfig/CauceConfig) se
        // inicializen DESPUES y vean los system properties ya inyectados. Fail-soft interno.
        team.visceral.organellium.glue.config.EngineAutoConfig.run();

        // [DELTA] LUMINA (2026-10-21): la configuracion de ILUMINACION del jugador. PRIMERA JUGADA
        // -> escribe config/organellium-light.properties (las cuatro perillas, comentadas en los dos
        // idiomas); luego solo LEE (nunca re-escribe = respeta las ediciones del jugador).
        // ANTES que los static final de los flags de luz (LuminaConfig) se inicializen, para que
        // vean el archivo ya escrito. Fail-soft interno.
        team.visceral.organellium.glue.config.LuminaConfig.run();

        // [DELTA] CALMA (2026-12-19): las perillas de arranque suave (hilos y prioridad del pool de
        // fondo de vanilla). Solo publica sus valores en el log: el mixin `UtilCalmaMixin` es quien
        // los aplica cuando `Util` se inicializa. (o_-)
        team.visceral.organellium.glue.bootstrap.Calma.aplicar();

        if(FMLLoader.getDist() == Dist.CLIENT) {
            GraphicsAdapterProbe.findAdapters();
            OrganelliumWorkarounds.init();
        }
    }
}