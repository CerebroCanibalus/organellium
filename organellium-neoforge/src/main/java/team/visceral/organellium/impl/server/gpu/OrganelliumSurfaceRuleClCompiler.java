package team.visceral.organellium.impl.server.gpu;

import net.minecraft.world.level.block.state.BlockState;
import java.util.*;

/**
 * Compiles a SurfaceRules.RuleSource tree into OpenCL C kernel code.
 * 
 * The kernel evaluates surface rules for each (x, y, z) position and returns
 * a block state ID (or -1 for no change).
 * 
 * Input buffers:
 * - biomes[256]: biome ID per column (16×16, quart 4×4×4)
 * - stoneDepth[256]: stone depth below per column
 * - waterHeight[256]: water height per column
 * - surfaceDepth[256]: surface depth noise per column
 * - noiseValues[256]: surface noise secondary per column
 * 
 * Output:
 * - blockStates[4096]: block state ID per position (16×16×height), -1 = no change
 */
public class OrganelliumSurfaceRuleClCompiler {
    
    private final List<String> functions = new ArrayList<>();
    private final List<String> conditionFunctions = new ArrayList<>();
    private final Map<Object, String> nodeCache = new HashMap<>();
    private final Map<BlockState, Integer> stateToId = new HashMap<>();
    private int nextStateId = 0;
    private int funcCounter = 0;
    
    /**
     * Compile a SurfaceRules.RuleSource tree to OpenCL C kernel source.
     */
    public String compile(Object ruleSource, Map<BlockState, Integer> palette) {
        this.stateToId.putAll(palette);
        this.nextStateId = palette.size();
        
        StringBuilder kernel = new StringBuilder();
        
        // Emit state ID lookup function
        kernel.append("// Block state ID lookup\n");
        kernel.append("int state_id(global const int* palette, int idx) {\n");
        kernel.append("    return palette[idx];\n");
        kernel.append("}\n\n");
        
        // Emit condition functions
        kernel.append("// Condition evaluation functions\n");
        emitConditionFunctions(kernel);
        
        // Emit rule evaluation functions
        kernel.append("// Rule evaluation functions\n");
        emitRuleFunctions(kernel);
        
        // Emit main kernel
        kernel.append("// Main surface rule kernel\n");
        kernel.append("__kernel void evaluate_surface_rules(\n");
        kernel.append("    global const int* biomes,        // 256 entries (16×16)\n");
        kernel.append("    global const int* stoneDepth,    // 256 entries\n");
        kernel.append("    global const int* waterHeight,   // 256 entries\n");
        kernel.append("    global const float* surfaceDepth, // 256 entries\n");
        kernel.append("    global const float* noiseValues,  // 256 entries\n");
        kernel.append("    global const int* palette,        // block state ID palette\n");
        kernel.append("    global int* blockStates,          // 4096 output (16×16×height)\n");
        kernel.append("    const int height,                 // sections to evaluate\n");
        kernel.append("    const int minHeight,              // min build height\n");
        kernel.append("    const int stoneBlockId,           // ID for stone\n");
        kernel.append("    const int deepslateBlockId,       // ID for deepslate\n");
        kernel.append("    const int waterBlockId            // ID for water\n");
        kernel.append(") {\n");
        kernel.append("    int gid = get_global_id(0);\n");
        kernel.append("    int x = gid % 16;\n");
        kernel.append("    int z = (gid / 16) % 16;\n");
        kernel.append("    int colIdx = z * 16 + x;\n");
        kernel.append("    \n");
        kernel.append("    int biome = biomes[colIdx];\n");
        kernel.append("    int sDepth = stoneDepth[colIdx];\n");
        kernel.append("    int wHeight = waterHeight[colIdx];\n");
        kernel.append("    float sNoise = surfaceDepth[colIdx];\n");
        kernel.append("    float nValue = noiseValues[colIdx];\n");
        kernel.append("    \n");
        kernel.append("    for (int y = height - 1; y >= 0; y--) {\n");
        kernel.append("        int worldY = y + minHeight;\n");
        kernel.append("        int outIdx = y * 256 + z * 16 + x;\n");
        kernel.append("        \n");
        kernel.append("        // Evaluate rule tree\n");
        kernel.append("        int result = ");
        emitRuleCall(kernel, ruleSource, "x", "worldY", "z", "biome", "sDepth", "wHeight", "sNoise", "nValue");
        kernel.append(";\n");
        kernel.append("        \n");
        kernel.append("        if (result >= 0) {\n");
        kernel.append("            blockStates[outIdx] = result;\n");
        kernel.append("        } else {\n");
        kernel.append("            blockStates[outIdx] = -1; // no change\n");
        kernel.append("        }\n");
        kernel.append("    }\n");
        kernel.append("}\n");
        
        return kernel.toString();
    }
    
    private void emitConditionFunctions(StringBuilder sb) {
        for (String func : conditionFunctions) {
            sb.append(func).append("\n\n");
        }
    }
    
    private void emitRuleFunctions(StringBuilder sb) {
        for (String func : functions) {
            sb.append(func).append("\n\n");
        }
    }
    
    private void emitRuleCall(StringBuilder sb, Object ruleSource, 
                              String x, String y, String z,
                              String biome, String stoneDepth, String waterHeight,
                              String surfaceDepth, String noiseValue) {
        String key = ruleSource.getClass().getSimpleName() + "@" + System.identityHashCode(ruleSource);
        
        if (nodeCache.containsKey(key)) {
            sb.append(nodeCache.get(key)).append("(")
              .append(x).append(", ").append(y).append(", ").append(z).append(", ")
              .append(biome).append(", ").append(stoneDepth).append(", ").append(waterHeight).append(", ")
              .append(surfaceDepth).append(", ").append(noiseValue).append(")");
            return;
        }
        
        String funcName = "rule_" + funcCounter++;
        nodeCache.put(key, funcName);
        
        // Emit function based on node type
        String typeName = ruleSource.getClass().getSimpleName();
        
        switch (typeName) {
            case "BlockRuleSource" -> emitBlockRule(sb, ruleSource, funcName, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            case "SequenceRuleSource" -> emitSequenceRule(sb, ruleSource, funcName, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            case "TestRuleSource" -> emitTestRule(sb, ruleSource, funcName, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            case "Bandlands" -> emitBandlandsRule(sb, ruleSource, funcName, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            default -> {
                // Unknown rule type - return -1 (no change)
                sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
                sb.append("    return -1;\n");
                sb.append("}\n");
                functions.add(sb.toString());
                sb.setLength(0);
            }
        }
    }
    
    private void emitBlockRule(StringBuilder sb, Object ruleSource, String funcName,
                               String x, String y, String z,
                               String biome, String stoneDepth, String waterHeight,
                               String surfaceDepth, String noiseValue) {
        // Get the block state from the rule
        int stateId = getBlockStateId(ruleSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
        sb.append("    return ").append(stateId).append(";\n");
        sb.append("}\n");
        functions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitSequenceRule(StringBuilder sb, Object ruleSource, String funcName,
                                  String x, String y, String z,
                                  String biome, String stoneDepth, String waterHeight,
                                  String surfaceDepth, String noiseValue) {
        // Get the list of rules from the sequence
        List<Object> rules = getSequenceRules(ruleSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
        
        for (int i = rules.size() - 1; i >= 0; i--) {
            String childFunc = "rule_" + funcCounter++;
            nodeCache.put(rules.get(i).getClass().getSimpleName() + "@" + System.identityHashCode(rules.get(i)), childFunc);
            
            sb.append("    int result").append(i).append(" = ");
            emitRuleCallInternal(sb, rules.get(i), childFunc, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            sb.append(";\n");
            sb.append("    if (result").append(i).append(" >= 0) return result").append(i).append(";\n");
        }
        
        sb.append("    return -1;\n");
        sb.append("}\n");
        functions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitTestRule(StringBuilder sb, Object ruleSource, String funcName,
                              String x, String y, String z,
                              String biome, String stoneDepth, String waterHeight,
                              String surfaceDepth, String noiseValue) {
        // Get the condition and rule from the test
        Object condition = getTestCondition(ruleSource);
        Object rule = getTestRule(ruleSource);
        
        String condFunc = "cond_" + funcCounter++;
        String ruleFunc = "rule_" + funcCounter++;
        
        nodeCache.put(condition.getClass().getSimpleName() + "@" + System.identityHashCode(condition), condFunc);
        nodeCache.put(rule.getClass().getSimpleName() + "@" + System.identityHashCode(rule), ruleFunc);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
        sb.append("    if (");
        emitConditionCallInternal(sb, condition, condFunc, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
        sb.append(") {\n");
        sb.append("        return ");
        emitRuleCallInternal(sb, rule, ruleFunc, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
        sb.append(";\n");
        sb.append("    }\n");
        sb.append("    return -1;\n");
        sb.append("}\n");
        functions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitBandlandsRule(StringBuilder sb, Object ruleSource, String funcName,
                                   String x, String y, String z,
                                   String biome, String stoneDepth, String waterHeight,
                                   String surfaceDepth, String noiseValue) {
        // Bandlands returns a special value that indicates band processing
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
        sb.append("    // Bandlands: return -2 to indicate band processing needed\n");
        sb.append("    return -2;\n");
        sb.append("}\n");
        functions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitConditionCallInternal(StringBuilder sb, Object conditionSource, String funcName,
                                           String x, String y, String z,
                                           String biome, String stoneDepth, String waterHeight,
                                           String surfaceDepth, String noiseValue) {
        // Emit condition evaluation based on type
        String typeName = conditionSource.getClass().getSimpleName();
        
        switch (typeName) {
            case "BiomeConditionSource" -> emitBiomeCondition(sb, conditionSource, funcName, x, y, z, biome);
            case "YConditionSource" -> emitYCondition(sb, conditionSource, funcName, x, y, z);
            case "WaterConditionSource" -> emitWaterCondition(sb, conditionSource, funcName, x, y, z, waterHeight);
            case "StoneDepthCheck" -> emitStoneDepthCondition(sb, conditionSource, funcName, x, y, z, stoneDepth);
            case "NoiseThresholdConditionSource" -> emitNoiseCondition(sb, conditionSource, funcName, x, y, z, noiseValue);
            case "AbovePreliminarySurface" -> emitAbovePreliminaryCondition(sb, conditionSource, funcName, x, y, z);
            case "Hole" -> emitHoleCondition(sb, conditionSource, funcName, x, y, z);
            case "Steep" -> emitSteepCondition(sb, conditionSource, funcName, x, y, z);
            case "NotConditionSource" -> emitNotCondition(sb, conditionSource, funcName, x, y, z, biome, stoneDepth, waterHeight, surfaceDepth, noiseValue);
            case "VerticalGradientConditionSource" -> emitVerticalGradientCondition(sb, conditionSource, funcName, x, y, z);
            default -> {
                // Unknown condition - always false
                sb.append("0");
            }
        }
    }
    
    private void emitBiomeCondition(StringBuilder sb, Object conditionSource, String funcName,
                                    String x, String y, String z, String biome) {
        // Get biome IDs from the condition
        Set<Integer> biomeIds = getBiomeIds(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome) {\n");
        sb.append("    // Check if biome matches any of: ").append(biomeIds).append("\n");
        sb.append("    return ");
        
        if (biomeIds.size() == 1) {
            sb.append("biome == ").append(biomeIds.iterator().next());
        } else {
            sb.append("(");
            boolean first = true;
            for (int id : biomeIds) {
                if (!first) sb.append(" || ");
                sb.append("biome == ").append(id);
                first = false;
            }
            sb.append(")");
        }
        sb.append(";\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitYCondition(StringBuilder sb, Object conditionSource, String funcName,
                                String x, String y, String z) {
        // Get Y threshold from the condition
        int threshold = getYThreshold(conditionSource);
        boolean isStart = isYStart(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z) {\n");
        if (isStart) {
            sb.append("    return y >= ").append(threshold).append(";\n");
        } else {
            sb.append("    return y >= ").append(threshold).append(";\n");
        }
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitWaterCondition(StringBuilder sb, Object conditionSource, String funcName,
                                    String x, String y, String z, String waterHeight) {
        int minDepth = getWaterMinDepth(conditionSource);
        int maxDepth = getWaterMaxDepth(conditionSource);
        boolean isStart = isWaterStart(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int waterHeight) {\n");
        if (isStart) {
            sb.append("    return waterHeight >= ").append(minDepth).append(";\n");
        } else {
            sb.append("    return waterHeight >= ").append(minDepth).append(" && waterHeight <= ").append(maxDepth).append(";\n");
        }
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitStoneDepthCondition(StringBuilder sb, Object conditionSource, String funcName,
                                         String x, String y, String z, String stoneDepth) {
        int minDepth = getStoneMinDepth(conditionSource);
        boolean addDepth = hasStoneAddDepth(conditionSource);
        int surfaceType = getStoneSurfaceType(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int stoneDepth) {\n");
        if (addDepth) {
            sb.append("    return stoneDepth >= ").append(minDepth).append(";\n");
        } else {
            sb.append("    return stoneDepth == ").append(minDepth).append(";\n");
        }
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitNoiseCondition(StringBuilder sb, Object conditionSource, String funcName,
                                    String x, String y, String z, String noiseValue) {
        double min = getNoiseMin(conditionSource);
        double max = getNoiseMax(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, float noiseValue) {\n");
        sb.append("    return noiseValue >= ").append(min).append("f && noiseValue <= ").append(max).append("f;\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitAbovePreliminaryCondition(StringBuilder sb, Object conditionSource, String funcName,
                                               String x, String y, String z) {
        sb.append("int ").append(funcName).append("(int x, int y, int z) {\n");
        sb.append("    // Above preliminary surface: y > surface_depth - 8\n");
        sb.append("    return 1; // placeholder - needs surface depth input\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitHoleCondition(StringBuilder sb, Object conditionSource, String funcName,
                                   String x, String y, String z) {
        sb.append("int ").append(funcName).append("(int x, int y, int z) {\n");
        sb.append("    // Hole condition: simplified - returns 0\n");
        sb.append("    return 0;\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitSteepCondition(StringBuilder sb, Object conditionSource, String funcName,
                                    String x, String y, String z) {
        sb.append("int ").append(funcName).append("(int x, int y, int z) {\n");
        sb.append("    // Steep condition: needs neighbor heights\n");
        sb.append("    return 0; // placeholder\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitNotCondition(StringBuilder sb, Object conditionSource, String funcName,
                                  String x, String y, String z,
                                  String biome, String stoneDepth, String waterHeight,
                                  String surfaceDepth, String noiseValue) {
        Object innerCondition = getNotCondition(conditionSource);
        String innerFunc = "cond_" + funcCounter++;
        nodeCache.put(innerCondition.getClass().getSimpleName() + "@" + System.identityHashCode(innerCondition), innerFunc);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z, int biome, int stoneDepth, int waterHeight, float surfaceDepth, float noiseValue) {\n");
        sb.append("    return !").append(innerFunc).append("(x, y, z, biome);\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitVerticalGradientCondition(StringBuilder sb, Object conditionSource, String funcName,
                                               String x, String y, String z) {
        int falseAtY = getVerticalGradientFalseAtY(conditionSource);
        int trueAtY = getVerticalGradientTrueAtY(conditionSource);
        
        sb.append("int ").append(funcName).append("(int x, int y, int z) {\n");
        sb.append("    // Vertical gradient: lerp between trueAtY and falseAtY\n");
        sb.append("    if (y >= ").append(trueAtY).append(") return 1;\n");
        sb.append("    if (y <= ").append(falseAtY).append(") return 0;\n");
        sb.append("    float t = (float)(y - ").append(falseAtY).append(") / (float)(").append(trueAtY).append(" - ").append(falseAtY).append(");\n");
        sb.append("    return t > 0.5f ? 1 : 0;\n");
        sb.append("}\n");
        conditionFunctions.add(sb.toString());
        sb.setLength(0);
    }
    
    private void emitRuleCallInternal(StringBuilder sb, Object ruleSource, String funcName,
                                      String x, String y, String z,
                                      String biome, String stoneDepth, String waterHeight,
                                      String surfaceDepth, String noiseValue) {
        sb.append(funcName).append("(")
          .append(x).append(", ").append(y).append(", ").append(z).append(", ")
          .append(biome).append(", ").append(stoneDepth).append(", ").append(waterHeight).append(", ")
          .append(surfaceDepth).append(", ").append(noiseValue).append(")");
    }
    
    // Helper methods to extract data from rule sources
    private int getBlockStateId(Object ruleSource) {
        try {
            var stateField = ruleSource.getClass().getDeclaredField("resultState");
            stateField.setAccessible(true);
            BlockState state = (BlockState) stateField.get(ruleSource);
            return stateToId.getOrDefault(state, 0);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private List<Object> getSequenceRules(Object ruleSource) {
        try {
            var rulesField = ruleSource.getClass().getDeclaredField("rules");
            rulesField.setAccessible(true);
            return (List<Object>) rulesField.get(ruleSource);
        } catch (Exception e) {
            return List.of();
        }
    }
    
    private Object getTestCondition(Object ruleSource) {
        try {
            var condField = ruleSource.getClass().getDeclaredField("ifTrue");
            condField.setAccessible(true);
            return condField.get(ruleSource);
        } catch (Exception e) {
            return null;
        }
    }
    
    private Object getTestRule(Object ruleSource) {
        try {
            var ruleField = ruleSource.getClass().getDeclaredField("thenRun");
            ruleField.setAccessible(true);
            return ruleField.get(ruleSource);
        } catch (Exception e) {
            return null;
        }
    }
    
    private Set<Integer> getBiomeIds(Object conditionSource) {
        try {
            var biomesField = conditionSource.getClass().getDeclaredField("biomes");
            biomesField.setAccessible(true);
            List<?> biomes = (List<?>) biomesField.get(conditionSource);
            // Convert ResourceKey to integer IDs
            Set<Integer> ids = new HashSet<>();
            for (Object biome : biomes) {
                // For now, use hash code as placeholder
                ids.add(biome.hashCode() & 0xFFFF);
            }
            return ids;
        } catch (Exception e) {
            return Set.of();
        }
    }
    
    private int getYThreshold(Object conditionSource) {
        try {
            var offsetField = conditionSource.getClass().getDeclaredField("minOffset");
            offsetField.setAccessible(true);
            return offsetField.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private boolean isYStart(Object conditionSource) {
        try {
            var startField = conditionSource.getClass().getDeclaredField("clampType");
            startField.setAccessible(true);
            return startField.get(conditionSource).toString().contains("START");
        } catch (Exception e) {
            return false;
        }
    }
    
    private int getWaterMinDepth(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("minWaterDepth");
            field.setAccessible(true);
            return field.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private int getWaterMaxDepth(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("maxWaterDepth");
            field.setAccessible(true);
            return field.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private boolean isWaterStart(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("clampType");
            field.setAccessible(true);
            return field.get(conditionSource).toString().contains("START");
        } catch (Exception e) {
            return false;
        }
    }
    
    private int getStoneMinDepth(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("minDepth");
            field.setAccessible(true);
            return field.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private boolean hasStoneAddDepth(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("addDepth");
            field.setAccessible(true);
            return field.getBoolean(conditionSource);
        } catch (Exception e) {
            return false;
        }
    }
    
    private int getStoneSurfaceType(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("surfaceType");
            field.setAccessible(true);
            Object surfaceType = field.get(conditionSource);
            return surfaceType.toString().contains("FLOOR") ? 0 : 1;
        } catch (Exception e) {
            return 0;
        }
    }
    
    private double getNoiseMin(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("minThreshold");
            field.setAccessible(true);
            return field.getDouble(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private double getNoiseMax(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("maxThreshold");
            field.setAccessible(true);
            return field.getDouble(conditionSource);
        } catch (Exception e) {
            return Double.MAX_VALUE;
        }
    }
    
    private int getVerticalGradientFalseAtY(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("falseAtY");
            field.setAccessible(true);
            return field.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private int getVerticalGradientTrueAtY(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("trueAtY");
            field.setAccessible(true);
            return field.getInt(conditionSource);
        } catch (Exception e) {
            return 0;
        }
    }
    
    private Object getNotCondition(Object conditionSource) {
        try {
            var field = conditionSource.getClass().getDeclaredField("inverse");
            field.setAccessible(true);
            return field.get(conditionSource);
        } catch (Exception e) {
            return null;
        }
    }
}
