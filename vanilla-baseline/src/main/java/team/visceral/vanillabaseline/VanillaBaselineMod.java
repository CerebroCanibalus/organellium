package team.visceral.vanillabaseline;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

/**
 * [BENCHMARK-AGENT] — Vanilla baseline bench mod.
 *
 * <p>Loads ONLY the benchmark agent (spectator autopilot + FPS sampler). No renderer, no
 * chunk pipeline, no Organellium code. Its single purpose is producing a parseable FPS CSV
 * equivalent to Organellium's, so the A/B harness can compare them fairly.</p>
 */
@Mod(VanillaBaselineMod.MODID)
public final class VanillaBaselineMod {
    public static final String MODID = "vanillabaseline";

    public VanillaBaselineMod(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(VanillaBaselineBenchmark.getInstance());
    }
}