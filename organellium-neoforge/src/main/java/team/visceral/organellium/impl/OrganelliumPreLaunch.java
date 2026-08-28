// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import team.visceral.organellium.impl.compatibility.environment.probe.GraphicsAdapterProbe;
import team.visceral.organellium.impl.compatibility.workarounds.OrganelliumWorkarounds;

public class OrganelliumPreLaunch {
    public static void onPreLaunch() {
        if(FMLLoader.getDist() == Dist.CLIENT) {
            GraphicsAdapterProbe.findAdapters();
            OrganelliumWorkarounds.init();
        }
    }
}