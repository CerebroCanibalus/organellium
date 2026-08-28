// [DELTA] Organellium (2026-08-28) - Module: neoforge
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

    private static final String SIG = "int x, int y, int z, int b, int sd, int wh, int sy, float sn, float nv";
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
        kernel.append("    global const int* surfaceYArr,\n");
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
        kernel.append("    int sy = surfaceYArr[colIdx]; // OCEAN_FLOOR heightmap per column\n");
        kernel.append("    int wh = waterHeight[colIdx];\n");
        kernel.append("    float sn = surfaceDepth[colIdx];\n");
        kernel.append("    float nv = noiseValues[colIdx];\n");
        kernel.append("    for (int y = height - 1; y >= 0; y--) {\n");
        kernel.append("        int worldY = y + minHeight;\n");
        kernel.append("        int sd = (height - 1) - y; // iteration counter from top (vanilla: stoneDepthAbove)\n");
        kernel.append("        int outIdx = y * 256 + colIdx;\n");
        kernel.append("        int result = ").append(rootFunc).append("(x, worldY, z, b, sd, wh, sy, sn, nv);\n");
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
            // Vanilla: blockY >= getMinSurfaceLevel() (= preliminarySurfaceCache + surfaceDepth - 8)
            // Approximation: blockY >= surfaceY - 8 (where surfaceY = OCEAN_FLOOR heightmap)
            String funcName = "cond_" + funcCounter++;
            StringBuilder sb = new StringBuilder();
            sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
            sb.append("    return y >= sy - 8;\n");
            sb.append("}");
            allFunctions.add(sb.toString());
            result = funcName;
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
        // BiomeConditionSource has field 'biomes': List<ResourceKey<Biome>>
        // We need to extract the ResourceLocation hashes and check against the biome parameter
        @SuppressWarnings("unchecked")
        List<Object> biomes = getRecordFieldSingle(node, "biomes");
        if (biomes == null || biomes.isEmpty()) {
            return emitConstantCond(1); // fallback: always match
        }
        
        // Build a set of biome hashes from ResourceKey.location().hashCode()
        Set<Integer> biomeHashes = new HashSet<>();
        for (Object resourceKey : biomes) {
            try {
                // ResourceKey.location() returns ResourceLocation
                var locMethod = resourceKey.getClass().getMethod("location");
                Object location = locMethod.invoke(resourceKey);
                // ResourceLocation.toString() returns "minecraft:plains" etc
                int hash = location.toString().hashCode() & 0xFFFF;
                biomeHashes.add(hash);
            } catch (Exception e) {
                System.out.println("[SurfaceRuleCompiler] biome hash FAILED: " + e.getMessage());
            }
        }
        
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    // Check biome hashes: ").append(biomeHashes).append("\n");
        if (biomeHashes.size() == 1) {
            sb.append("    return b == ").append(biomeHashes.iterator().next()).append(";\n");
        } else {
            sb.append("    return ");
            boolean first = true;
            for (int h : biomeHashes) {
                if (!first) sb.append(" || ");
                sb.append("b == ").append(h);
                first = false;
            }
            sb.append(";\n");
        }
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileYCondition(Object node) {
        // YConditionSource(anchor: VerticalAnchor, surfaceDepthMultiplier: int, addStoneDepth: boolean)
        // Formula: blockY + (addStoneDepth ? stoneDepth : 0) >= anchor.resolveY(ctx) + surfaceDepth * multiplier
        Object anchor = getRecordFieldSingle(node, "anchor");
        int multiplier = getRecordFieldOrDefault(node, "surfaceDepthMultiplier", 0);
        boolean addStoneDepth = getRecordFieldBooleanOrDefault(node, "addStoneDepth", false);
        int anchorY = resolveVerticalAnchor(anchor);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        if (addStoneDepth) {
            sb.append("    int left = y + sd;\n");
        } else {
            sb.append("    int left = y;\n");
        }
        if (multiplier != 0) {
            sb.append("    int right = ").append(anchorY).append(" + (int)(sn * ").append(multiplier).append(".0f);\n");
        } else {
            sb.append("    int right = ").append(anchorY).append(";\n");
        }
        sb.append("    return left >= right;\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileWaterCondition(Object node) {
        // WaterConditionSource(offset: int, surfaceDepthMultiplier: int, addStoneDepth: boolean)
        // Vanilla: waterHeight == Integer.MIN_VALUE || y + (addStone ? stone : 0) >= waterHeight + offset + sn * multiplier
        int offset = getRecordFieldOrDefault(node, "offset", 0);
        int multiplier = getRecordFieldOrDefault(node, "surfaceDepthMultiplier", 0);
        boolean addStoneDepth = getRecordFieldBooleanOrDefault(node, "addStoneDepth", false);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        // Vanilla special case: MIN_VALUE means "no water found" → always true
        sb.append("    if (wh == -2147483648) return 1;\n");
        if (addStoneDepth) {
            sb.append("    int left = y + sd;\n");
        } else {
            sb.append("    int left = y;\n");
        }
        sb.append("    int right = wh + ").append(offset);
        if (multiplier != 0) {
            sb.append(" + (int)(sn * ").append(multiplier).append(".0f)");
        }
        sb.append(";\n");
        sb.append("    return left >= right;\n");
        sb.append("}");
        allFunctions.add(sb.toString());
        return funcName;
    }

    private String compileStoneDepthCondition(Object node) {
        // StoneDepthCheck(offset: int, addSurfaceDepth: boolean, secondaryDepthRange: int, surfaceType: CaveSurface)
        // Formula: stoneDepth <= 1 + offset + (addSurfaceDepth ? surfaceDepth : 0) + secondaryMapped
        int offset = getRecordFieldOrDefault(node, "offset", 0);
        boolean addSurfaceDepth = getRecordFieldBooleanOrDefault(node, "addSurfaceDepth", false);
        int secondaryRange = getRecordFieldOrDefault(node, "secondaryDepthRange", 0);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    int threshold = 1 + ").append(offset);
        if (addSurfaceDepth) {
            sb.append(" + (int)sn");
        }
        if (secondaryRange > 0) {
            // Mth.map(noise, -1, 1, 0, range) ≈ (noise + 1) * range / 2
            sb.append(" + (int)((nv + 1.0f) * ").append(secondaryRange).append(".0f * 0.5f)");
        }
        sb.append(";\n");
        sb.append("    return sd <= threshold;\n");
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
        // VerticalGradientConditionSource(ResourceLocation randomName, VerticalAnchor trueAtAndBelow, VerticalAnchor falseAtAndAbove)
        // Wiki: "true_at_and_below: succeeds if y <= this value" → Y <= trueY → true (use that block)
        // Wiki: "false_at_and_above: fails if y >= this value" → Y >= falseY → false
        Object trueAnchor = getRecordFieldSingle(node, "trueAtAndBelow");
        Object falseAnchor = getRecordFieldSingle(node, "falseAtAndAbove");
        int trueY = resolveVerticalAnchor(trueAnchor);
        int falseY = resolveVerticalAnchor(falseAnchor);
        String funcName = "cond_" + funcCounter++;
        StringBuilder sb = new StringBuilder();
        sb.append("int ").append(funcName).append("(").append(SIG).append(") {\n");
        sb.append("    if (y <= ").append(trueY).append(") return 1;\n");
        sb.append("    if (y >= ").append(falseY).append(") return 0;\n");
        sb.append("    return 0; // gradient lerp approximation\n");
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

    // === VERTICAL ANCHOR RESOLVER ===
    
    private static final int OVERWORLD_MIN_Y = -64;
    private static final int OVERWORLD_MAX_Y = 320;
    
    /**
     * Resolve a VerticalAnchor to an absolute Y value at compile time.
     * Handles Absolute, AboveBottom, and BelowTop.
     */
    private int resolveVerticalAnchor(Object anchor) {
        if (anchor == null) return 0;
        String typeName = anchor.getClass().getSimpleName();
        
        if (typeName.equals("Absolute")) {
            // Absolute record: field 'y' is the absolute Y
            return getRecordFieldOrDefault(anchor, "y", 0);
        } else if (typeName.equals("AboveBottom")) {
            // AboveBottom record: field 'offset' 
            int offset = getRecordFieldOrDefault(anchor, "offset", 0);
            return OVERWORLD_MIN_Y + offset;
        } else if (typeName.equals("BelowTop")) {
            // BelowTop record: field 'offset'
            int offset = getRecordFieldOrDefault(anchor, "offset", 0);
            return OVERWORLD_MAX_Y - offset;
        }
        
        System.out.println("[SurfaceRuleCompiler] Unknown VerticalAnchor type: " + typeName);
        return 0;
    }

    // === REFLECTION HELPERS ===

    @SuppressWarnings("unchecked")
    private <T> T getRecordFieldSingle(Object record, String fieldName) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return (T) f.get(record);
        } catch (Exception e) {
            System.out.println("[SurfaceRuleCompiler] getRecordFieldSingle(" + fieldName + ") FAILED on " + record.getClass().getName() + ": " + e.getMessage());
            // dump all fields
            for (var f : record.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                try { System.out.println("[SurfaceRuleCompiler]   field: " + f.getName() + " = " + f.get(record)); } catch (Exception ex) {}
            }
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
            // Try all fields to find the list
            for (var f : record.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                try {
                    Object val = f.get(record);
                    if (val instanceof List<?> list) {
                        System.out.println("[SurfaceRuleCompiler] getRecordField found list in field '" + f.getName() + "' size=" + list.size());
                        return (List<T>) list;
                    }
                } catch (Exception ex) {}
            }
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

    private boolean getRecordFieldBooleanOrDefault(Object record, String fieldName, boolean defaultVal) {
        try {
            var f = record.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getBoolean(record);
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
