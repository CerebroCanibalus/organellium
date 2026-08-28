// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

import net.minecraft.world.level.block.state.BlockState;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds and caches OpenCL kernels for surface rules.
 * 
 * Uses the SurfaceRuleClCompiler to generate kernel source from the rule tree,
 * then compiles and caches the resulting programs.
 */
public class OrganelliumSurfaceRuleKernels {
    
    private static final Map<String, OrganelliumGpuDfKernels.ClProgram> kernelCache = new ConcurrentHashMap<>();
    private static final OrganelliumSurfaceRuleClCompiler compiler = new OrganelliumSurfaceRuleClCompiler();
    
    /**
     * Get or compile a kernel for the given surface rules.
     * 
     * @param ruleSource The surface rules to compile
     * @param palette The block state palette mapping states to IDs
     * @return Compiled kernel ready for dispatch
     */
    public static OrganelliumGpuDfKernels.ClProgram getKernel(Object ruleSource, Map<BlockState, Integer> palette) {
        // Generate cache key from rule source identity
        String key = ruleSource.getClass().getSimpleName() + "@" + System.identityHashCode(ruleSource);
        
        return kernelCache.computeIfAbsent(key, k -> {
            // Compile the rule tree to CL source
            String source = compiler.compile(ruleSource, palette);
            
            // Dump kernel to file for debugging
            try {
                java.nio.file.Files.writeString(
                    java.nio.file.Path.of("build/surface_rule_kernel.cl"),
                    source
                );
                System.out.println("[SurfaceRuleKernel] Dumped to build/surface_rule_kernel.cl");
            } catch (Exception e) {
                System.out.println("[SurfaceRuleKernel] Dump failed: " + e.getMessage());
            }
            
            // Log the generated kernel
            System.out.println("[SurfaceRuleKernel] Generated " + source.length() + " chars of CL source");
            
            // Build the program
            return OrganelliumGpuDfKernels.buildProgramFromSource(source);
        });
    }
    
    /**
     * Evaluate surface rules for a chunk on the GPU.
     * 
     * @param ruleSource The surface rules to evaluate
     * @param palette Block state palette
     * @param biomes Biome IDs per column (16×16)
     * @param stoneDepth Stone depth below per column
     * @param waterHeight Water height per column
     * @param surfaceDepth Surface depth noise per column
     * @param noiseValues Surface noise secondary per column
     * @param height Number of Y sections to evaluate
     * @param minHeight Minimum build height
     * @return Block state IDs per position, or null if GPU unavailable
     */
    public static int[] evaluate(Object ruleSource, Map<BlockState, Integer> palette,
                                 int[] biomes, int[] stoneDepth, int[] waterHeight,
                                 float[] surfaceDepth, float[] noiseValues,
                                 int height, int minHeight) {
        OrganelliumGpuDfKernels.ClProgram program = getKernel(ruleSource, palette);
        if (program == null) {
            return null; // GPU unavailable
        }
        
        // Get block state IDs for common blocks
        int stoneId = palette.getOrDefault(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), 0);
        int deepslateId = palette.getOrDefault(net.minecraft.world.level.block.Blocks.DEEPSLATE.defaultBlockState(), 0);
        int waterId = palette.getOrDefault(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(), 0);
        
        // Build palette buffer
        int[] paletteArray = new int[palette.size()];
        for (Map.Entry<BlockState, Integer> entry : palette.entrySet()) {
            paletteArray[entry.getValue()] = entry.getValue();
        }
        
        // Allocate output buffer
        int[] blockStates = new int[16 * 16 * height];
        Arrays.fill(blockStates, -1);
        
        // Dispatch kernel
        long startTime = System.nanoTime();
        
        OrganelliumGpuDfKernels.evalSurfaceRules(
            program,
            biomes, stoneDepth, waterHeight, surfaceDepth, noiseValues,
            paletteArray, blockStates,
            height, minHeight, stoneId, deepslateId, waterId
        );
        
        long elapsed = System.nanoTime() - startTime;
        System.out.println("[SurfaceRuleKernel] Dispatched in " + (elapsed / 1000000.0) + "ms");
        
        return blockStates;
    }
    
    /**
     * Clear the kernel cache.
     */
    public static void clearCache() {
        kernelCache.clear();
    }
}
