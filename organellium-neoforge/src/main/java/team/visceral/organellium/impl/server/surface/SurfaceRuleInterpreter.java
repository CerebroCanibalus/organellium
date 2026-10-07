// [DELTA]
package team.visceral.organellium.impl.server.surface;

import java.util.function.Predicate;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Interprete de bytecode de reglas de superficie (ARBOL FUENTE compilado).
 *
 * <p>Ejecuta el bytecode con un loop {@code while} + {@code switch} ajustado.
 * Sin dispatch virtual, sin allocaciones, sin {@code Suppliers.memoize}, sin
 * {@code LazyCondition} (Bug 2 del ADR 0007: recomputar siempre da el MISMO
 * resultado que el cache de vanilla para las condiciones vanilla - el cache es
 * solo rendimiento).</p>
 *
 * <p><b>ISA R1.a</b> (ver SurfaceRuleCompiler): SEQ_START/END = no-ops (las
 * secuencias van aplanadas: el primer BLOCK que matchea retorna), TESTP pone
 * el acumulador, JZ salta el followup si {@code !acc}, BLOCK retorna el estado.</p>
 *
 * <p><b>Fail-loud</b>: condiciones cuya semantica exacta aun no esta portada
 * (R1.b) lanzan {@link UnsupportedOperationException} - NUNCA devuelven false
 * silencioso (terreno incorrecto sin aviso). El flag
 * {@code organellium.surface.compiledRules} sigue OFF hasta R2, asi que en
 * produccion esto es inalcanzable.</p>
 *
 * <p>Ver ADR 0007 para el diseno completo.</p>
 */
public final class SurfaceRuleInterpreter {

    private SurfaceRuleInterpreter() {}

    /**
     * Ejecuta el bytecode compilado para un bloque dado.
     *
     * @return el estado de bloque resultante, o {@code null} si ninguna regla aplica
     */
    public static BlockState execute(
        int[] bytecode, BlockState[] blockStates, Object[] constants,
        int x, int y, int z,
        SurfaceEvalContext ctx
    ) {
        int pc = 0;
        int len = bytecode.length;
        boolean acc = false;
        // Sincronizar posicion en el contexto (vanilla: context.blockY por
        // posicion; los callers "clasicos" seteaban los campos a mano, pero
        // tryApply(x,y,z) debe ser autocontenido).
        ctx.blockX = x;
        ctx.blockY = y;
        ctx.blockZ = z;

        while (pc < len) {
            int instr = bytecode[pc];
            int opcode = (instr >> 24) & 0xFF;
            int arg1 = (instr >> 12) & 0xFFF;
            int arg2 = instr & 0xFFF;

            switch (opcode) {
                case SurfaceRuleCompiler.OP_SEQ_START:
                case SurfaceRuleCompiler.OP_SEQ_END: {
                    // Marcadores: las secuencias se aplanan inline.
                    pc++;
                    break;
                }
                case SurfaceRuleCompiler.OP_TESTP: {
                    int condId = arg1 >> 1;
                    int invert = arg1 & 1;
                    boolean raw = evaluateCondition(condId, arg2, constants, x, y, z, ctx);
                    acc = invert == 1 ? !raw : raw;
                    pc++;
                    break;
                }
                case SurfaceRuleCompiler.OP_JZ: {
                    if (acc) {
                        pc++;
                    } else {
                        pc += arg2 + 1;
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
                    throw new UnsupportedOperationException(
                            "I1 R1.b: OP_BANDLANDS sin implementar (eval)");
                }
                default: {
                    throw new UnsupportedOperationException(
                            "I1: opcode desconocido " + opcode + " en pc=" + pc);
                }
            }
        }

        // Fin de programa sin match = ninguna regla aplica (como vanilla).
        return null;
    }

    private static boolean evaluateCondition(
        int condId, int poolIdx, Object[] constants,
        int x, int y, int z, SurfaceEvalContext ctx
    ) {
        switch (condId) {
            case SurfaceRuleCompiler.OP_BIOME: {
                @SuppressWarnings("unchecked")
                Predicate<ResourceKey<Biome>> pred =
                        (Predicate<ResourceKey<Biome>>) constants[poolIdx];
                var key = ctx.getBiome().unwrapKey();
                return key.isPresent() && pred.test(key.get());
            }
            case SurfaceRuleCompiler.OP_STONE_DEPTH: {
                // Extract StoneDepthCheck.compute (exacto, 2026-10-07):
                // i = ceiling ? stoneDepthBelow : stoneDepthAbove
                // j = addSurfaceDepth ? surfaceDepth : 0
                // k = range==0 ? 0 : Mth.map(surfaceSecondary, -1, 1, 0, range)
                // return i <= 1 + offset + j + k
                Object[] p = (Object[]) constants[poolIdx];
                int offset = (Integer) p[0];
                boolean addSurfaceDepth = (Boolean) p[1];
                int range = (Integer) p[2];
                net.minecraft.world.level.levelgen.placement.CaveSurface surfaceType =
                        (net.minecraft.world.level.levelgen.placement.CaveSurface) p[3];
                int i = surfaceType == net.minecraft.world.level.levelgen.placement.CaveSurface.CEILING
                        ? ctx.stoneDepthBelow : ctx.stoneDepthAbove;
                int j = addSurfaceDepth ? ctx.surfaceDepth : 0;
                int k = range == 0 ? 0
                        : (int) net.minecraft.util.Mth.map(ctx.surfaceSecondary,
                                -1.0, 1.0, 0.0, (double) range);
                return i <= 1 + offset + j + k;
            }
            case SurfaceRuleCompiler.OP_WATER: {
                // Extract WaterConditionSource.compute (exacto, 2026-10-07).
                Object[] p = (Object[]) constants[poolIdx];
                int offset = (Integer) p[0];
                int mult = (Integer) p[1];
                boolean add = (Boolean) p[2];
                return ctx.waterHeight == Integer.MIN_VALUE
                        || y + (add ? ctx.stoneDepthAbove : 0)
                                >= ctx.waterHeight + offset + ctx.surfaceDepth * mult;
            }
            case SurfaceRuleCompiler.OP_YCHECK: {
                // Extract YConditionSource.compute (exacto, 2026-10-07).
                Object[] p = (Object[]) constants[poolIdx];
                net.minecraft.world.level.levelgen.VerticalAnchor anchor =
                        (net.minecraft.world.level.levelgen.VerticalAnchor) p[0];
                int mult = (Integer) p[1];
                boolean add = (Boolean) p[2];
                return y + (add ? ctx.stoneDepthAbove : 0)
                        >= ctx.resolveAnchorY(anchor) + ctx.surfaceDepth * mult;
            }
            case SurfaceRuleCompiler.OP_HOLE: {
                // TODO R1.b: Hole.apply -> context.hole (compute vive en
                // Context; verificar contra el setup de SurfaceSystem).
                return ctx.surfaceDepth <= 0;
            }
            case SurfaceRuleCompiler.OP_ABOVE_PRELIM: {
                // TODO R1.b: AbovePreliminarySurface.apply ->
                // context.abovePreliminarySurface (compute vive en Context).
                return y >= ctx.minSurfaceLevel;
            }
            case SurfaceRuleCompiler.OP_NOISE:
            case SurfaceRuleCompiler.OP_VGRAD:
            case SurfaceRuleCompiler.OP_STEEP:
            case SurfaceRuleCompiler.OP_TEMP: {
                throw new UnsupportedOperationException(
                        "I1 R1.b: condicion id=" + condId + " sin portar (fail-loud)");
            }
            default: {
                throw new UnsupportedOperationException(
                        "I1: cond id desconocida " + condId);
            }
        }
    }
}
