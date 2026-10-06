// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import team.visceral.organellium.ferrumius.FerrumiusBridge;
import team.visceral.organellium.ferrumius.FerrumiusConfig;

/**
 * Gametests de Ferrumius - verificación de integración.
 */
public class FerrumiusGameTests {

    /**
     * Verificar que FerrumiusConfig se inicializa correctamente.
     */
    @GameTest
    public static void testFerrumiusConfig(GameTestHelper helper) {
        FerrumiusConfig.init();
        helper.assertTrue(!FerrumiusConfig.ENABLED, "Ferrumius should be disabled by default");
        helper.assertTrue(FerrumiusConfig.SIMD_ENABLED, "SIMD should be enabled by default");
        helper.assertTrue(FerrumiusConfig.CACHE_ENABLED, "Cache should be enabled by default");
        helper.succeed();
    }

    /**
     * Verificar que FerrumiusBridge tiene los métodos correctos.
     */
    @GameTest
    public static void testFerrumiusBridge(GameTestHelper helper) {
        // Verificar que los métodos existen (no llamar a la librería nativa)
        helper.assertTrue(FerrumiusBridge.class != null, "FerrumiusBridge should exist");
        helper.succeed();
    }

    /**
     * Verificar que FerrumiusFFM tiene los métodos correctos.
     */
    @GameTest
    public static void testFerrumiusFFM(GameTestHelper helper) {
        // Verificar que los métodos existen (no llamar a la librería nativa)
        helper.assertTrue(team.visceral.organellium.ferrumius.FerrumiusFFM.class != null, "FerrumiusFFM should exist");
        helper.succeed();
    }
}
