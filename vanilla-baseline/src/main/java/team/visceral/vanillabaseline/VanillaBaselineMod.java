// [DELTA] Organellium (2026-10-15) - Module: vanilla-baseline

package team.visceral.vanillabaseline;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

/**
 * [BENCHMARK-AGENT] ??? Vanilla baseline bench mod.
 *
 * <p>Loads ONLY the benchmark agent (spectator autopilot + FPS sampler) and server telemetry.
 * No renderer, no chunk pipeline, no Organellium code. Its single purpose is producing
 * parseable FPS/TPS/chunk metrics equivalent to Organellium's, so the A/B harness can
 * compare them fairly.</p>
 * 
 * <p><b>IMPORTANT</b>: This mod loads Embeddium 1.0.15 as the renderer baseline, NOT pure
 * vanilla Minecraft. We measure Organellium vs Embeddium (the upstream we forked from),
 * not vs unmodded Minecraft.</p>
 */
@Mod(VanillaBaselineMod.MODID)
public final class VanillaBaselineMod {
    public static final String MODID = "vanillabaseline";

    public VanillaBaselineMod(IEventBus modEventBus) {
        // Register benchmark autopilot (client-side FPS sampling + movement)
        NeoForge.EVENT_BUS.register(VanillaBaselineBenchmark.getInstance());

        // [DELTA] 2026-12-20: modo `perfil` (orbita + histograma de frame) para el A/B vs Sodium.
        NeoForge.EVENT_BUS.register(VanillaPerfilBenchmark.getInstance());
        
        // Register server telemetry harness (TPS/MSPT/chunk metrics)
        NeoForge.EVENT_BUS.register(VanillaServerHarness.getInstance());
    }
}