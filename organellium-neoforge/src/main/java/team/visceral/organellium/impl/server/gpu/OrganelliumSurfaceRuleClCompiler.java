package team.visceral.organellium.impl.server.gpu;

import net.minecraft.world.level.block.state.BlockState;
import java.util.*;

/**
 * Compiles a SurfaceRules.RuleSource tree into OpenCL C kernel code.
 * 
 * Two-phase recursive walker:
 * 1. compileRule(node) → emits function body, returns function name
 * 2. compileCondition(node) → emits condition function, returns function name
 */
public class OrganelliumSurfaceRuleClCompiler {

    private final List<String> allFunctions = new ArrayList<>();
    private final Map<Object, String> ruleCache = new HashMap<>();
    private final Map<Object, String> condCache = new HashMap<>();
    private final Map<BlockState, Integer> stateToId = new HashMap<>();
    private int funcCounter = 0;

    private static final String SIG = "int x, int y, int z, int b, int sd, int wh, float sn, float nv";
    private static final String CALL = "x,y,z,b,sd,wh,sn,nv";

    public String compile(Object ruleSource, Map<BlockState, Integer> palette) {
        this.stateToId.putAll(palette);
        this.allFunctions.clear();
        this.ruleCache.clear();
        this.condCache.clear();
        this.funcCounter = 0;

        // Phase 1: recursively compile all rule nodes
        String rootFunc = compileRule(ruleSource);

        // Phase 2: build kernel with forward declarations
        StringBuilder kernel = new StringBuilder();
        
        // Forward declarations for all functions
        kernel.append("// Forward declarations\n");
        for (String f : allFunctions) {
            // Extract just the signature line: "int funcname(...)"
            String sigLine = f.substring(0, f.indexOf('{')).trim() + ";";
            kernel.append(sigLine).append("\n");
        }
        kernel.append("\n// Function bodies\n");
        
        for (String f : allFunctions) {
            kernel.append(f).append("\n\n");
        }

        kernel.append("__kernel void evaluate_surface_rules(\n");
        kernel.append("    global const int* biomes,\n");
        kernel.append("    global const int* stoneDepth,\n");
        kernel.append("    global const int* waterHeight,\n");
        kernel.append("    global const float* surfaceDepth,\n");
        kernel.append("    global const float* noiseValues,\n");
        kernel.append("    global const int* palette,\n");
        kernel.append("    global int* blockStates,\n");
        kernel.append("    const int height,\n");
        kernel.append("    const int minHeight,\n");
        kernel.append("    const int stoneBlockId,\n");
        kernel.append("    const int deepslateBlockId,\n");
        kernel.append("    const int waterBlockId\n");
        kernel.append(") {\n");
        kernel.append("    int gid = get_global_id(0);\n");
        kernel.append("    int colIdx = gid; // 0..255\n");
        kernel.append("    int x = gid % 16;\n");
        kernel.append("    int z = gid / 16;\n");
        kernel.append("    int b = biomes[colIdx];\n");
        kernel.append("    int sd = stoneDepth[colIdx];\n");
        kernel.append("    int wh = waterHeight[colIdx];\n");
        kernel.append("    float sn = surfaceDepth[colIdx];\n");
        kernel.append("    float nv = noiseValues[colIdx];\n");
        kernel.append("    for (int y = height - 1; y >= 0; y--) {\n");
        kernel.append("        int worldY = y + minHeight;\n");
        kernel.append("        int outIdx = y * 256 + colIdx;\n");
        kernel.append("        int result = ").append(rootFunc).append("(x, worldY, z, b, sd, wh, sn, nv);\n");
        kernel.append("        blockStates[outIdx] = result;\n");
        kernel.append("    }\n");
        kernel.append("}\n");

        return kernel.toString();
    }

    // === RULE COMPILER (returns function name) ===

    private String compileRule(Object node) {
        if (node == null) return emitConstantRule(-1);

        String key = "R@" + System.identityHashCode(node);
        if (ruleCache.containsKey(key)) return ruleCache.get(key);

        String typeName = node.getClass().getSimpleName();
        String result;

        if (typeName.equals("SequenceRuleSource")) {
            result = compileSequenceRule(node);
        } else if (typeName.equals("TestRuleSource")) {
            result = compileTestRule(node);
        } else if (typeName.equals("BlockRuleSource")) {
            result = compileBlockRule(node);
        } else if (typeName.equals("Bandlands")) {
            result = emitConstantRule(-2);
        } else {
            System.out.println("[SurfaceRuleCompiler] Unknown rule: " + typeName);
            result = emitConstantRule(-1);
        }

        ruleCache.put(key, result);
        return result;
    }

    private String compileSequenceRule(Object node) {
        List<Object> rules = getRecordField(node, "sequence");
        if (rules == null || rules.isEmpty()) return emitConstantRule(-1);

        String funcName = "rule_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");

        for (int i = 0; i < rules.size(); i++) {
            String childFunc = compileRule(rules.get(i));
            String var = "r" + i;
            sb.append("    int ").append(var).append(" = ").append(childFunc).append("(x,y,z,b,sd,wh,sn,nv);\n");
            sb.append("    if (").append(var).append(" >= 0) return ").append(var).append(";\n");
        }

        sb.append("    return -1;\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileTestRule(Object node) {
        Object condition = getRecordFieldSingle(node, "ifTrue");
        Object rule = getRecordFieldSingle(node, "thenRun");

        String condFunc = compileCondition(condition);
        String ruleFunc = compileRule(rule);

        String funcName = "rule_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    if (").append(condFunc).append("(x,y,z,b,sd,wh,sn,nv)) {\n");
        sb.append("        return ").append(ruleFunc).append("(x,y,z,b,sd,wh,sn,nv);\n");
        sb.append("    }\n");
        sb.append("    return -1;\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileBlockRule(Object node) {
        BlockState state = getRecordFieldSingle(node, "resultState");
        int id = stateToId.getOrDefault(state, 0);
        return emitConstantRule(id);
    }

    private String emitConstantRule(int value) {
        String funcName = "const_rule_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return ").append(value).append(";\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    // === CONDITION COMPILER (returns function name) ===

    private String compileCondition(Object node) {
        if (node == null) return emitConstantCond(0);

        String key = "C@" + System.identityHashCode(node);
        if (condCache.containsKey(key)) return condCache.get(key);

        String typeName = node.getClass().getSimpleName();
        String result;

        if (typeName.equals("BiomeConditionSource")) {
            result = compileBiomeCondition(node);
        } else if (typeName.equals("YConditionSource")) {
            result = compileYCondition(node);
        } else if (typeName.equals("WaterConditionSource")) {
            result = compileWaterCondition(node);
        } else if (typeName.equals("StoneDepthCheck")) {
            result = compileStoneDepthCondition(node);
        } else if (typeName.equals("NoiseThresholdConditionSource")) {
            result = compileNoiseCondition(node);
        } else if (typeName.equals("AbovePreliminarySurface")) {
            result = emitConstantCond(1); // placeholder
        } else if (typeName.equals("Hole")) {
            result = emitConstantCond(0);
        } else if (typeName.equals("Steep")) {
            result = emitConstantCond(0);
        } else if (typeName.equals("NotConditionSource")) {
            result = compileNotCondition(node);
        } else if (typeName.equals("VerticalGradientConditionSource")) {
            result = compileVerticalGradientCondition(node);
        } else if (typeName.equals("Temperature")) {
            result = emitConstantCond(0);
        } else {
            System.out.println("[SurfaceRuleCompiler] Unknown condition: " + typeName);
            result = emitConstantCond(0);
        }

        condCache.put(key, result);
        return result;
    }

    private String compileBiomeCondition(Object node) {
        // BiomeConditionSource is a record: record BiomeConditionSource(List<ResourceKey<Biome>> biomes)
        // We check biome == 0 placeholder for now
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return 1; // biome check placeholder\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileYCondition(Object node) {
        // YConditionSource is a record: record YConditionSource(VerticalAnchor value, int minOffset, boolean clampType)
        int offset = getRecordFieldOrDefault(node, "minOffset", 0);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return y >= ").append(offset).append(";\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileWaterCondition(Object node) {
        int minDepth = getRecordFieldOrDefault(node, "minWaterDepth", 0);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return wh >= ").append(minDepth).append(";\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileStoneDepthCondition(Object node) {
        int offset = getRecordFieldOrDefault(node, "offset", 0);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return sd >= ").append(offset).append(";\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileNoiseCondition(Object node) {
        // NoiseThresholdConditionSource record: (ResourceKey noise, double minThreshold, double maxThreshold)
        double min = getRecordFieldDoubleOrDefault(node, "minThreshold", 0);
        double max = getRecordFieldDoubleOrDefault(node, "maxThreshold", Double.MAX_VALUE);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return (nv >= ").append(min).append("f && nv <= ").append(max).append("f) ? 1 : 0;\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileNotCondition(Object node) {
        Object inner = getRecordFieldSingle(node, "target");
        String innerFunc = compileCondition(inner);

        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return !").append(innerFunc).append("(x,y,z,b,sd,wh,sn,nv);\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileVerticalGradientCondition(Object node) {
        // VerticalGradientConditionSource record: (ResourceLocation randomName, VerticalAnchor trueAtAndBelow, VerticalAnchor falseAtAndAbove)
        // The actual Y values are inside the VerticalAnchor records
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return 1; // vertical gradient placeholder\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String emitConstantCond(int value) {
        String funcName = "const_cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    return ").append(value).append(";\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    // === REFLECTION HELPERS ===

    @SuppressWarnings("unchecked")
    private <T> T getRecordFieldSingle(Object record, String fieldName) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return (T) f.get(record);
        } catch (Exception e) {
            System.out.println("[SurfaceRuleCompiler] getRecordFieldSingle(" + fieldName + ") FAILED on " + record.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private <T> List<T> getRecordField(Object record, String fieldName) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return (List<T>) f.get(record);
        } catch (Exception e) {
            System.out.println("[SurfaceRuleCompiler] getRecordField(" + fieldName + ") FAILED on " + record.getClass().getSimpleName() + ": " + e.getMessage());
            return List.of();
        }
    }

    private int getRecordFieldOrDefault(Object record, String fieldName, int defaultVal) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getInt(record);
        } catch (Exception e) {
            return defaultVal;
        }
    }

    private double getRecordFieldDoubleOrDefault(Object record, String fieldName, double defaultVal) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getDouble(record);
        } catch (Exception e) {
            return defaultVal;
        }
    }
}
