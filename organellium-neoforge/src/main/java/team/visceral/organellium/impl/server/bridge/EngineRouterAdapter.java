package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import team.visceral.organellium.engine.func.node.Marker;
import team.visceral.organellium.impl.bridge.dfc.DfcConfig;
import team.visceral.organellium.impl.bridge.dfc.VanillaTreeCompiler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the engine's pure {@link team.visceral.organellium.engine.router.NoiseRouter}
 * from the REAL vanilla router (F8.3a puente de paridad).
 *
 * <p>INNOVACIÓN: the vanilla router (composed by {@code NoiseRouterData},
 * 600+ lines of DFs) is NOT ported — the bridge wraps each of the 15 real
 * DFs in a {@link MinecraftDensityFunctionAdapter}. The engine then consumes
 * the exact same functions vanilla uses, so parity is meaningful.</p>
 *
 * <p><b>F8.4.1 DFC integration</b>: after wrapping, the bridge attempts to
 * compile each adapter's vanilla DF tree into optimized bytecode. This is
 * a best-effort optimization — compilation failures are silently ignored.</p>
 */
// [DELTA] — F8.3a: adaptador del router real de MC al engine. F8.4.1: DFC integration.
public final class EngineRouterAdapter {

    private static final VanillaTreeCompiler compiler = new VanillaTreeCompiler();

    private EngineRouterAdapter() {
    }

    /** Wraps {@code RandomState.router()} into an engine NoiseRouter. */
    public static team.visceral.organellium.engine.router.NoiseRouter fromRandomState(RandomState randomState) {
        return fromVanilla(randomState.router());
    }

    /**
     * Wraps a vanilla {@link NoiseRouter} (15 DFs) into the engine record.
     * Each DF is wrapped with the cache marker that matches vanilla's strategy:
     * finalDensity → INTERPOLATED (per-cell trilinear), aquifer DFs → CACHE_2D
     * (per-column), others → CACHE_2D (safe default for biome/noise DFs).
     *
     * <p>After wrapping, attempts DFC compilation on each adapter (best-effort).</p>
     */
    public static team.visceral.organellium.engine.router.NoiseRouter fromVanilla(NoiseRouter vanilla) {
        team.visceral.organellium.engine.router.NoiseRouter router = new team.visceral.organellium.engine.router.NoiseRouter(
            wrap(vanilla.barrierNoise(), Marker.Type.Cache2D),
            wrap(vanilla.fluidLevelFloodednessNoise(), Marker.Type.Cache2D),
            wrap(vanilla.fluidLevelSpreadNoise(), Marker.Type.Cache2D),
            wrap(vanilla.lavaNoise(), Marker.Type.Cache2D),
            wrap(vanilla.temperature(), Marker.Type.Cache2D),
            wrap(vanilla.vegetation(), Marker.Type.Cache2D),
            wrap(vanilla.continents(), Marker.Type.Cache2D),
            wrap(vanilla.erosion(), Marker.Type.Cache2D),
            wrap(vanilla.depth(), Marker.Type.Cache2D),
            wrap(vanilla.ridges(), Marker.Type.Cache2D),
            wrap(vanilla.initialDensityWithoutJaggedness(), Marker.Type.Interpolated),
            wrap(vanilla.finalDensity(), Marker.Type.Interpolated),
            wrap(vanilla.veinToggle(), Marker.Type.Cache2D),
            wrap(vanilla.veinRidged(), Marker.Type.Cache2D),
            wrap(vanilla.veinGap(), Marker.Type.Cache2D)
        );

        // DFC: attempt to compile each adapter (best-effort)
        if (DfcConfig.enabled) {
            compileAdapters(router);
        }

        return router;
    }

    /**
     * Wraps a single vanilla DF into the engine with a specific cache marker.
     * The marker tells the engine's {@code NoiseChunk.wrapNew} which cache
     * strategy to apply — same as vanilla's {@code NoiseChunk.wrapNew}.
     */
    private static team.visceral.organellium.engine.func.DensityFunction wrap(DensityFunction df, Marker.Type markerType) {
        MinecraftDensityFunctionAdapter adapter = new MinecraftDensityFunctionAdapter(df);
        return new Marker(markerType, adapter);
    }

    /**
     * Extracts the 15 wrapped adapters from an engine NoiseRouter, keyed by the
     * vanilla router field name. Used by both DFC compilation and benchmarking
     * so the field list lives in exactly one place.
     */
    public static LinkedHashMap<String, MinecraftDensityFunctionAdapter> allAdapters(
            team.visceral.organellium.engine.router.NoiseRouter router) {
        LinkedHashMap<String, MinecraftDensityFunctionAdapter> result = new LinkedHashMap<>();
        add(result, "barrierNoise", router.barrierNoise());
        add(result, "fluidLevelFloodednessNoise", router.fluidLevelFloodednessNoise());
        add(result, "fluidLevelSpreadNoise", router.fluidLevelSpreadNoise());
        add(result, "lavaNoise", router.lavaNoise());
        add(result, "temperature", router.temperature());
        add(result, "vegetation", router.vegetation());
        add(result, "continents", router.continents());
        add(result, "erosion", router.erosion());
        add(result, "depth", router.depth());
        add(result, "ridges", router.ridges());
        add(result, "initialDensityWithoutJaggedness", router.initialDensityWithoutJaggedness());
        add(result, "finalDensity", router.finalDensity());
        add(result, "veinToggle", router.veinToggle());
        add(result, "veinRidged", router.veinRidged());
        add(result, "veinGap", router.veinGap());
        return result;
    }

    private static void add(LinkedHashMap<String, MinecraftDensityFunctionAdapter> map,
                            String name,
                            team.visceral.organellium.engine.func.DensityFunction field) {
        if (field instanceof Marker marker && marker.wrapped() instanceof MinecraftDensityFunctionAdapter adapter) {
            map.put(name, adapter);
        }
    }

    /**
     * Attempt to compile all adapters in the router via DFC.
     * This is best-effort — compilation failures are silently ignored.
     */
    private static void compileAdapters(team.visceral.organellium.engine.router.NoiseRouter router) {
        int compiled = 0;
        int total = 0;
        for (MinecraftDensityFunctionAdapter adapter : allAdapters(router).values()) {
            total++;
            if (adapter.tryCompile(compiler)) {
                compiled++;
            }
        }

        if (DfcConfig.logCompilation && total > 0) {
            System.out.println("[DFC] Compiled " + compiled + "/" + total + " adapters in router");
        }
    }
}
