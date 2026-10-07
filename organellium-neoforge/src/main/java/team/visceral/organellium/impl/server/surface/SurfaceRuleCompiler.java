// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Compila el ARBOL FUENTE de reglas de superficie a bytecode plano.
 * (Reactivado 2026-10-07: ver ADR 0007 - el arbol fuente es declarativo y NO
 * toca {@code SurfaceRules.Context}, asi que el dead-end del dummy context
 * (Bug 3) queda bypasseado: NUNCA se aplica el RuleSource.)
 *
 * <p>El bytecode es un array de int: {@code (opcode << 24) | (arg1 << 12) | arg2}.
 * ISA R1.a:</p>
 * <ul>
 *   <li>{@code OP_SEQ_START/OP_SEQ_END} - marcadores (no-ops; las secuencias
 *       se aplanan inline: el primer BLOCK que matchea hace return).</li>
 *   <li>{@code OP_TESTP(condId, poolIdx)} - evalua la condicion (parametros en
 *       {@code constants[poolIdx]}) en el acumulador {@code acc}.</li>
 *   <li>{@code OP_JZ(offset)} - si {@code !acc} salta {@code offset} instrs
 *       despues del JZ; si acc cae al siguiente. Patch:
 *       {@code offset = code.size() - (jzIdx + 1)}.</li>
 *   <li>{@code OP_BLOCK(stateId)} - devuelve {@code blockStates[stateId]}.</li>
 *   <li>{@code OP_BANDLANDS} - reservado (eval = R1.b).</li>
 * </ul>
 *
 * <p><b>FAIL-CLOSED</b>: cualquier nodo/condicion desconocido (mods) aborta la
 * compilacion y {@link #compile} retorna {@code null} -> el caller usa el arbol
 * vanilla completo. Jamas se emite un placeholder silencioso (el placeholder
 * viejo produciria terreno MALO).</p>
 *
 * <p>Ver ADR 0007 para el diseno completo.</p>
 */
public final class SurfaceRuleCompiler {

    // ---- ISA: opcodes de estructura ----
    static final int OP_SEQ_START = 0;
    static final int OP_SEQ_END = 1;
    static final int OP_TESTP = 16;   // nuevo: TEST con pool (reemplaza a OP_TEST)
    static final int OP_JZ = 17;       // nuevo: salto condicional sobre el acumulador
    static final int OP_BLOCK = 3;
    static final int OP_BANDLANDS = 4;

    // ---- IDs de condiciones ( espacio existente, compartido con el AB bench ) ----
    static final int OP_BIOME = 5;
    static final int OP_NOISE = 6;
    static final int OP_VGRAD = 7;
    static final int OP_YCHECK = 8;
    static final int OP_WATER = 9;
    static final int OP_STONE_DEPTH = 10;
    static final int OP_NOT = 11;      // ahora se pliega en el bit de invert de OP_TESTP
    static final int OP_STEEP = 12;
    static final int OP_HOLE = 13;
    static final int OP_ABOVE_PRELIM = 14;
    static final int OP_TEMP = 15;

    // Retirados de la ISA (kept por tests legacy hasta migrarlos):
    static final int OP_TEST = 2;

    /** Señal interna: fuente no soportada -> compile() retorna null. */
    private static final class UnsupportedSource extends RuntimeException {
        UnsupportedSource(String msg) {
            super(msg, null, false, false);
        }
    }

    private SurfaceRuleCompiler() {}

    // Estado de compilacion (una instancia por compile()).
    private final List<BlockState> blockStates = new ArrayList<>();
    private final Map<BlockState, Integer> blockStateIndex = new IdentityHashMap<>();
    private final List<Object> constants = new ArrayList<>();
    private final Map<Object, Integer> constantIndex = new IdentityHashMap<>();

    /**
     * Compila un RuleSource FUENTE a bytecode. Retorna {@code null} si hay
     * nodos/condiciones desconocidos (fail-closed = arbol vanilla en runtime).
     */
    public static CompiledSurfaceRule compile(SurfaceRules.RuleSource source) {
        SurfaceRuleCompiler c = new SurfaceRuleCompiler();
        try {
            List<Integer> code = new ArrayList<>();
            c.compileRule(source, code);
            int[] bytecode = new int[code.size()];
            for (int i = 0; i < code.size(); i++) {
                bytecode[i] = code.get(i);
            }
            return new CompiledSurfaceRule(bytecode, c.blockStates, c.constants);
        } catch (UnsupportedSource e) {
            // Fail-closed: caller (R2) cae al arbol vanilla completo.
            System.getLogger("SurfaceRuleCompiler")
                    .log(System.Logger.Level.INFO, "I1 compile skip: " + e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Lado RULE
    // ------------------------------------------------------------------

    private void compileRule(SurfaceRules.RuleSource source, List<Integer> code) {
        String name = source.getClass().getSimpleName();
        switch (name) {
            case "SequenceRuleSource": {
                code.add(instr(OP_SEQ_START));
                for (Object child : (List<?>) get(source, "sequence")) {
                    compileRule((SurfaceRules.RuleSource) child, code);
                }
                code.add(instr(OP_SEQ_END));
                break;
            }
            case "TestRuleSource": {
                SurfaceRules.ConditionSource cond =
                        (SurfaceRules.ConditionSource) get(source, "ifTrue");
                SurfaceRules.RuleSource followup =
                        (SurfaceRules.RuleSource) get(source, "thenRun");
                int jzIdx = compileConditionTest(cond, code);
                compileRule(followup, code);
                // Parchear EL JZ de ESTE test (por indice: el followup puede
                // contener JZs internos ya parcheados - scanar seria wrong).
                code.set(jzIdx, instr(OP_JZ, 0, code.size() - (jzIdx + 1)));
                break;
            }
            case "BlockRuleSource": {
                // record BlockRuleSource(BlockState resultState, StateRule rule)
                BlockState state = (BlockState) get(source, "resultState");
                code.add(instr(OP_BLOCK, blockStateId(state)));
                break;
            }
            case "Bandlands": {
                code.add(instr(OP_BANDLANDS));
                break;
            }
            default:
                throw new UnsupportedSource("rule source desconocida: " + name);
        }
    }

    /** Emite OP_TESTP + OP_JZ placeholder. @return indice del JZ a parchear. */
    private int compileConditionTest(SurfaceRules.ConditionSource cond, List<Integer> code) {
        int[] leaf = compileCondition(cond); // {condId, invert, poolIdx}
        int condId = leaf[0];
        int invert = leaf[1];
        code.add(instr(OP_TESTP, (condId << 1) | invert, leaf[2]));
        int jzIdx = code.size();
        code.add(instr(OP_JZ, 0, 0)); // placeholder
        return jzIdx;
    }

    // ------------------------------------------------------------------
    // Lado CONDITION (hoja + cadena de NOTs plegada al bit invert)
    // ------------------------------------------------------------------

    /** @return {condId, invert, poolIdx} */
    private int[] compileCondition(SurfaceRules.ConditionSource cond) {
        int invert = 0;
        while (cond.getClass().getSimpleName().equals("NotConditionSource")) {
            invert ^= 1;
            cond = (SurfaceRules.ConditionSource) get(cond, "target");
        }
        String name = cond.getClass().getSimpleName();
        switch (name) {
            case "BiomeConditionSource": {
                // predicate<ResourceKey<Biome>> construido en el source.
                Object pred = get(cond, "biomeNameTest");
                return new int[]{OP_BIOME, invert, constId(pred)};
            }
            case "YConditionSource": {
                Object[] p = {get(cond, "anchor"), get(cond, "surfaceDepthMultiplier"),
                        get(cond, "addStoneDepth")};
                return new int[]{OP_YCHECK, invert, constId(p)};
            }
            case "WaterConditionSource": {
                Object[] p = {get(cond, "offset"), get(cond, "surfaceDepthMultiplier"),
                        get(cond, "addStoneDepth")};
                return new int[]{OP_WATER, invert, constId(p)};
            }
            case "StoneDepthCheck": {
                Object[] p = {get(cond, "offset"), get(cond, "addSurfaceDepth"),
                        get(cond, "secondaryDepthRange"), get(cond, "surfaceType")};
                return new int[]{OP_STONE_DEPTH, invert, constId(p)};
            }
            case "NoiseThresholdConditionSource": {
                Object[] p = {get(cond, "noise"), get(cond, "minThreshold"),
                        get(cond, "maxThreshold")};
                return new int[]{OP_NOISE, invert, constId(p)};
            }
            case "VerticalGradientConditionSource": {
                Object[] p = {get(cond, "randomName"), get(cond, "trueAtAndBelow"),
                        get(cond, "falseAtAndAbove")};
                return new int[]{OP_VGRAD, invert, constId(p)};
            }
            case "AbovePreliminarySurface":
                return new int[]{OP_ABOVE_PRELIM, invert, 0};
            case "Hole":
                return new int[]{OP_HOLE, invert, 0};
            case "Steep":
                return new int[]{OP_STEEP, invert, 0};
            case "Temperature":
                return new int[]{OP_TEMP, invert, 0};
            default:
                throw new UnsupportedSource("condition source desconocida: " + name);
        }
    }

    // ------------------------------------------------------------------
    // Pools
    // ------------------------------------------------------------------

    private int blockStateId(BlockState state) {
        Integer idx = blockStateIndex.get(state);
        if (idx == null) {
            idx = blockStates.size();
            blockStates.add(state);
            blockStateIndex.put(state, idx);
        }
        return idx;
    }

    private int constId(Object o) {
        Integer idx = constantIndex.get(o);
        if (idx == null) {
            idx = constants.size();
            constants.add(o);
            constantIndex.put(o, idx);
        }
        return idx;
    }

    // ------------------------------------------------------------------
    // Reflect de campos (records = componentes con mismo nombre; una vez por
    // compile es irrelevante para el costo).
    // ------------------------------------------------------------------

    private static Object get(Object target, String field) {
        try {
            Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new UnsupportedSource(
                    target.getClass().getSimpleName() + "." + field + " inaccesible");
        }
    }

    private static int instr(int op, int a1, int a2) {
        return (op << 24) | ((a1 & 0xFFF) << 12) | (a2 & 0xFFF);
    }

    private static int instr(int op, int a1) {
        return instr(op, a1, 0);
    }

    private static int instr(int op) {
        return instr(op, 0, 0);
    }
}
