package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.parity.ParityProfile;
import team.visceral.organellium.engine.parity.ParityRegistry;
import team.visceral.organellium.impl.server.bridge.ParityDimensionBridge;

import java.util.ArrayList;
import java.util.List;

/**
 * F8.3b — parity gametest extended to ANY dimension: iterates the
 * {@link ParityRegistry} profiles (vanilla overworld/nether/end by default,
 * modded dimensions via {@code -Dorganellium.engine.parity.dimensions}) and
 * compares the engine's pure aquifer against the REAL vanilla aquifer on the
 * same seed, block by block, for each supported dimension.
 *
 * <p>Supported = the dimension has a {@code LevelStem} whose generator is a
 * {@code NoiseBasedChunkGenerator}. Flat/debug/modded-non-noise dimensions are
 * skipped and reported. The previous {@code testAquiferParity} (96/96 on the
 * overworld only) is now the overworld profile of this iteration.</p>
 */
// [DELTA] — F8.3b: gametest de paridad multi-dimensión (registry + bridge).
public class EngineParityGameTest {

    private static final Logger LOGGER = LoggerFactory.getLogger("EngineParityGameTest");

    @GameTest
    public static void testAquiferParity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ParityRegistry registry = ParityRegistry.getInstance();
        registry.applyConfigCsv(
            System.getProperty("organellium.engine.parity.dimensions"));

        List<ParityProfile> active = registry.activeProfiles();
        List<String> failures = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int totalMismatches = 0;
        int totalChecked = 0;

        for (ParityProfile profile : active) {
            if (!ParityDimensionBridge.isSupported(level, profile.dimensionKey())) {
                skipped.add(profile.dimensionKey());
                LOGGER.info("[Parity] dim={} SKIPPED (generator no soportado)",
                    profile.dimensionKey());
                continue;
            }
            int mismatches = ParityDimensionBridge.runParity(level, profile);
            // The bridge reports details; here we just aggregate.
            totalMismatches += Math.max(0, mismatches);
            totalChecked++; // one column per active supported profile
            if (mismatches != 0) {
                failures.add(profile.dimensionKey() + " (" + mismatches + ")");
            }
        }

        LOGGER.info("[Parity] profiles={} supported={} skipped={} failures={} mismatches={}",
            active.size(), totalChecked, skipped.size(), failures, totalMismatches);
        helper.assertTrue(failures.isEmpty(),
            "Parity broken in " + failures.size() + " dimension(s): " + failures
                + " | skipped: " + skipped);
        helper.succeed();
    }
}
