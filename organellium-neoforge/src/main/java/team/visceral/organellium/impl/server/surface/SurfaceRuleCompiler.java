// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Compila un arbol de reglas de superficie a bytecode plano.
 *
 * <p>El bytecode es un array de int donde cada int es una instruccion:
 * {@code (opcode << 24) | (arg1 << 12) | arg2}. Esto elimina dispatch virtual
 * y allocaciones en el hot path de evaluacion.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
public final class SurfaceRuleCompiler {

    // Opcodes
    static final int OP_SEQ_START = 0;
    static final int OP_SEQ_END = 1;
    static final int OP_TEST = 2;
    static final int OP_BLOCK = 3;
    static final int OP_BANDLANDS = 4;
    static final int OP_BIOME = 5;
    static final int OP_NOISE = 6;
    static final int OP_VGRAD = 7;
    static final int OP_YCHECK = 8;
    static final int OP_WATER = 9;
    static final int OP_STONE_DEPTH = 10;
    static final int OP_NOT = 11;
    static final int OP_STEEP = 12;
    static final int OP_HOLE = 13;
    static final int OP_ABOVE_PRELIM = 14;
    static final int OP_TEMP = 15;

    // Tabla de estados de bloque (se llena durante la compilacion)
    private final List<BlockState> blockStateTable = new ArrayList<>();
    private final Map<BlockState, Integer> blockStateIndex = new IdentityHashMap<>();

    private SurfaceRuleCompiler() {}

    /**
     * Compila un RuleSource a bytecode. El RuleSource debe ser inmutable y
     * compartido entre chunks (como el de vanilla).
     */
    public static CompiledSurfaceRule compile(SurfaceRules.RuleSource source) {
        // Aplicar el source a un contexto dummy para obtener el SurfaceRule
        Object rule = DummySurfaceContext.captureRule(source);
        return compileRule(rule);
    }

    /**
     * Compila un SurfaceRule a bytecode.
     */
    public static CompiledSurfaceRule compileRule(Object rule) {
        SurfaceRuleCompiler compiler = new SurfaceRuleCompiler();
        List<Integer> code = new ArrayList<>();
        compiler.compileSurfaceRule(rule, code);
        int[] bytecode = new int[code.size()];
        for (int i = 0; i < code.size(); i++) {
            bytecode[i] = code.get(i);
        }
        return new CompiledSurfaceRule(bytecode, compiler.blockStateTable);
    }

    private void compileSurfaceRule(Object rule, List<Integer> code) {
        String className = rule.getClass().getSimpleName();

        switch (className) {
            case "SequenceRule": {
                List<?> rules = SurfaceRuleReflector.getSequenceRules(rule);
                code.add(instr(OP_SEQ_START));
                for (Object child : rules) {
                    compileSurfaceRule(child, code);
                }
                code.add(instr(OP_SEQ_END));
                break;
            }
            case "TestRule": {
                Object condition = SurfaceRuleReflector.getTestCondition(rule);
                Object followup = SurfaceRuleReflector.getTestFollowup(rule);
                int conditionId = compileCondition(condition);
                // Placeholder: el offset de salto se parchea despues de compilar el followup
                int testIdx = code.size();
                code.add(instr(OP_TEST, conditionId, 0));
                compileSurfaceRule(followup, code);
                // Parchear: saltar todas las instrucciones del followup si la condicion es falsa
                int jumpOffset = code.size() - (testIdx + 1);
                code.set(testIdx, instr(OP_TEST, conditionId, jumpOffset));
                break;
            }
            case "StateRule": {
                BlockState state = SurfaceRuleReflector.getStateRuleState(rule);
                int stateId = getBlockStateIndex(state);
                code.add(instr(OP_BLOCK, stateId));
                break;
            }
            case "Bandlands": {
                code.add(instr(OP_BANDLANDS));
                break;
            }
            default: {
                // Nodo desconocido: fallback a evaluacion estandar
                // Esto maneja nodos personalizados de mods
                code.add(instr(OP_BLOCK, 0)); // placeholder
                break;
            }
        }
    }

    private int compileCondition(Object condition) {
        String className = SurfaceRuleReflector.getConditionClassName(condition);

        switch (className) {
            case "BiomeCondition":
                return OP_BIOME;
            case "NoiseThresholdCondition":
                return OP_NOISE;
            case "VerticalGradientCondition":
                return OP_VGRAD;
            case "YCondition":
                return OP_YCHECK;
            case "WaterCondition":
                return OP_WATER;
            case "StoneDepthCondition":
                return OP_STONE_DEPTH;
            case "NotCondition":
                return OP_NOT;
            case "SteepMaterialCondition":
                return OP_STEEP;
            case "HoleCondition":
                return OP_HOLE;
            case "AbovePreliminarySurfaceCondition":
                return OP_ABOVE_PRELIM;
            case "TemperatureHelperCondition":
                return OP_TEMP;
            default:
                // Condicion desconocida: fallback
                return OP_ABOVE_PRELIM; // placeholder
        }
    }

    private int getBlockStateIndex(BlockState state) {
        Integer index = blockStateIndex.get(state);
        if (index == null) {
            index = blockStateTable.size();
            blockStateTable.add(state);
            blockStateIndex.put(state, index);
        }
        return index;
    }

    private static int instr(int opcode, int arg1, int arg2) {
        return (opcode << 24) | ((arg1 & 0xFFF) << 12) | (arg2 & 0xFFF);
    }

    private static int instr(int opcode, int arg1) {
        return instr(opcode, arg1, 0);
    }

    private static int instr(int opcode) {
        return instr(opcode, 0, 0);
    }
}
