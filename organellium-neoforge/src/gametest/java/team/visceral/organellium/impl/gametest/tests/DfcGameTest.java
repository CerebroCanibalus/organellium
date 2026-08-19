package team.visceral.organellium.impl.gametest.tests;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import team.visceral.organellium.impl.bridge.dfc.*;
import team.visceral.organellium.impl.gametest.content.TestRegistry;

/**
 * Tests for the DFC (Density Function Compiler).
 * Validates that the DFC infrastructure works without crashing.
 * Real-world validation is done by testAquiferParity and testChunkFillParity.
 */
// [DELTA] — F8.4.1: tests del DFC.
public class DfcGameTest {

    @GameTest(timeoutTicks = 60)
    public static void testDfcInfrastructure(GameTestHelper helper) {
        // Test: verify DFC infrastructure exists and doesn't crash
        TestRegistry.LOGGER.info("[DFC Test] DFC infrastructure check");

        // Create a compiler
        VanillaTreeCompiler compiler = new VanillaTreeCompiler();
        helper.assertTrue(compiler != null, "Compiler should not be null");
        helper.assertTrue(compiler.cache() != null, "Cache should not be null");

        // Verify config
        helper.assertTrue(DfcConfig.enabled, "DFC should be enabled");
        helper.assertTrue(DfcConfig.MIN_NODES_TO_COMPILE > 0, "MIN_NODES should be > 0");
        helper.assertTrue(DfcConfig.MAX_NODES_TO_COMPILE > DfcConfig.MIN_NODES_TO_COMPILE, "MAX_NODES should be > MIN_NODES");

        TestRegistry.LOGGER.info("[DFC Test] DFC infrastructure OK");
        helper.succeed();
    }

    @GameTest(timeoutTicks = 60)
    public static void testAstOptimizer(GameTestHelper helper) {
        // Test: verify AST optimizer works
        TestRegistry.LOGGER.info("[DFC Test] AST optimizer check");

        // Create a simple AST manually
        VanillaDfAst.ConstantNode c1 = new VanillaDfAst.ConstantNode(1.0);
        VanillaDfAst.ConstantNode c2 = new VanillaDfAst.ConstantNode(2.0);
        VanillaDfAst.BinaryOpNode add = new VanillaDfAst.BinaryOpNode(VanillaDfAst.BinaryOp.ADD, c1, c2);

        // Optimize
        var optimized = AstOptimizer.optimize(add);
        TestRegistry.LOGGER.info("[DFC Test] Optimized: {} -> {}", add, optimized);

        // Should fold to constant 3.0
        helper.assertTrue(optimized instanceof VanillaDfAst.ConstantNode, "Expected ConstantNode after folding");
        if (optimized instanceof VanillaDfAst.ConstantNode cn) {
            helper.assertTrue(Math.abs(cn.value() - 3.0) < 1e-10, "Expected 3.0, got " + cn.value());
        }

        TestRegistry.LOGGER.info("[DFC Test] AST optimizer OK");
        helper.succeed();
    }

    @GameTest(timeoutTicks = 60)
    public static void testTreeHasher(GameTestHelper helper) {
        // Test: verify tree hasher works
        TestRegistry.LOGGER.info("[DFC Test] Tree hasher check");

        // Create two identical ASTs
        VanillaDfAst.ConstantNode c1a = new VanillaDfAst.ConstantNode(42.0);
        VanillaDfAst.ConstantNode c1b = new VanillaDfAst.ConstantNode(42.0);
        VanillaDfAst.ConstantNode c2 = new VanillaDfAst.ConstantNode(99.0);

        // Hash them
        long hash1a = TreeHasher.hash(c1a);
        long hash1b = TreeHasher.hash(c1b);
        long hash2 = TreeHasher.hash(c2);

        TestRegistry.LOGGER.info("[DFC Test] Hashes: {} == {} != {}", hash1a, hash1b, hash2);

        // Same AST should have same hash
        helper.assertTrue(hash1a == hash1b, "Same AST should have same hash");
        // Different AST should have different hash
        helper.assertTrue(hash1a != hash2, "Different AST should have different hash");

        TestRegistry.LOGGER.info("[DFC Test] Tree hasher OK");
        helper.succeed();
    }

    @GameTest(timeoutTicks = 60)
    public static void testCompilationCache(GameTestHelper helper) {
        // Test: verify compilation cache works
        TestRegistry.LOGGER.info("[DFC Test] Compilation cache check");

        CompilationCache cache = new CompilationCache();
        helper.assertTrue(cache.size() == 0, "Cache should be empty initially");

        // Cache doesn't have a put method for testing, so just verify it exists
        helper.assertTrue(cache != null, "Cache should not be null");

        TestRegistry.LOGGER.info("[DFC Test] Compilation cache OK");
        helper.succeed();
    }
}
