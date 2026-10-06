// [DELTA]
package team.visceral.organellium.impl.server.surface;

import net.minecraft.world.level.block.state.BlockState;

/**
 * Interprete de bytecode de reglas de superficie.
 *
 * <p>Ejecuta el bytecode compilado con un loop {@code while} + {@code switch}
 * ajustado. Sin dispatch virtual, sin allocaciones, sin {@code Suppliers.memoize},
 * sin {@code LazyCondition}.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
public final class SurfaceRuleInterpreter {

    private SurfaceRuleInterpreter() {}

    /**
     * Ejecuta el bytecode compilado para un bloque dado.
     *
     * @param bytecode el bytecode compilado
     * @param blockStates tabla de estados de bloque
     * @param x coordenada X del bloque
     * @param y coordenada Y del bloque
     * @param z coordenada Z del bloque
     * @param ctx contexto de evaluacion
     * @return el estado de bloque resultante, o {@code null} si ninguna regla aplica
     */
    public static BlockState execute(
        int[] bytecode, BlockState[] blockStates,
        int x, int y, int z,
        SurfaceEvalContext ctx
    ) {
        int pc = 0;
        int len = bytecode.length;

        while (pc < len) {
            int instr = bytecode[pc];
            int opcode = (instr >> 24) & 0xFF;
            int arg1 = (instr >> 12) & 0xFFF;
            int arg2 = instr & 0xFFF;

            switch (opcode) {
                case SurfaceRuleCompiler.OP_SEQ_START: {
                    pc++;
                    break;
                }
                case SurfaceRuleCompiler.OP_SEQ_END: {
                    return null;
                }
                case SurfaceRuleCompiler.OP_TEST: {
                    boolean cond = evaluateCondition(arg1, arg2, 0, x, y, z, ctx);
                    if (!cond) {
                        pc += arg2;
                    } else {
                        pc++;
                    }
                    break;
                }
                case SurfaceRuleCompiler.OP_BLOCK: {
                    if (arg1 >= 0 && arg1 < blockStates.length) {
                        return blockStates[arg1];
                    }
                    return null;
                }
                case SurfaceRuleCompiler.OP_BANDLANDS: {
                    return evaluateBandlands(x, y, z, ctx);
                }
                default: {
                    return evaluateFallback(opcode, arg1, arg2, x, y, z, ctx);
                }
            }
        }

        return null;
    }

    private static boolean evaluateCondition(int conditionId, int arg1, int arg2, int x, int y, int z, SurfaceEvalContext ctx) {
        switch (conditionId) {
            case SurfaceRuleCompiler.OP_BIOME: {
                return ctx.getBiome().is(ctx.systemRef.getBiome(x, y, z).unwrapKey().get());
            }
            case SurfaceRuleCompiler.OP_NOISE: {
                return false;
            }
            case SurfaceRuleCompiler.OP_VGRAD: {
                return false;
            }
            case SurfaceRuleCompiler.OP_YCHECK: {
                int threshold = ctx.minSurfaceLevel + ctx.surfaceDepth * arg2;
                return y + (arg1 != 0 ? ctx.stoneDepthAbove : 0) >= threshold;
            }
            case SurfaceRuleCompiler.OP_WATER: {
                if (ctx.waterHeight == Integer.MIN_VALUE) {
                    return true;
                }
                int waterThreshold = ctx.waterHeight + arg1 + ctx.surfaceDepth * arg2;
                return y + (arg1 != 0 ? ctx.stoneDepthAbove : 0) >= waterThreshold;
            }
            case SurfaceRuleCompiler.OP_STONE_DEPTH: {
                int depth = ctx.stoneDepthAbove;
                int threshold = 1 + (int) ctx.surfaceSecondary;
                return depth <= threshold;
            }
            case SurfaceRuleCompiler.OP_NOT: {
                return !evaluateCondition(arg1, 0, 0, x, y, z, ctx);
            }
            case SurfaceRuleCompiler.OP_STEEP: {
                return false;
            }
            case SurfaceRuleCompiler.OP_HOLE: {
                return ctx.surfaceDepth <= 0;
            }
            case SurfaceRuleCompiler.OP_ABOVE_PRELIM: {
                return y >= ctx.minSurfaceLevel;
            }
            case SurfaceRuleCompiler.OP_TEMP: {
                return false;
            }
            default: {
                return false;
            }
        }
    }

    private static BlockState evaluateBandlands(int x, int y, int z, SurfaceEvalContext ctx) {
        return null;
    }

    private static BlockState evaluateFallback(
        int opcode, int arg1, int arg2,
        int x, int y, int z,
        SurfaceEvalContext ctx
    ) {
        return null;
    }
}
