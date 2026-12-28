package team.visceral.vectorsbaseline;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

@Mod("vectorsbaseline")
public class VectorsBaselineMod {
    public VectorsBaselineMod(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(VectorsPerfilBenchmark.getInstance());
    }
}