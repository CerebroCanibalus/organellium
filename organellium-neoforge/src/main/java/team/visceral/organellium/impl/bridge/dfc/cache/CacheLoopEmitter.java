package team.visceral.organellium.impl.bridge.dfc.cache;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.BIPUSH;
import static org.objectweb.asm.Opcodes.CHECKCAST;
import static org.objectweb.asm.Opcodes.DLOAD;
import static org.objectweb.asm.Opcodes.DSTORE;
import static org.objectweb.asm.Opcodes.DUP;
import static org.objectweb.asm.Opcodes.GETFIELD;
import static org.objectweb.asm.Opcodes.GOTO;
import static org.objectweb.asm.Opcodes.I2L;
import static org.objectweb.asm.Opcodes.IFNONNULL;
import static org.objectweb.asm.Opcodes.INVOKEINTERFACE;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.INVOKEVIRTUAL;
import static org.objectweb.asm.Opcodes.LAND;
import static org.objectweb.asm.Opcodes.LLOAD;
import static org.objectweb.asm.Opcodes.LOR;
import static org.objectweb.asm.Opcodes.LSHL;
import static org.objectweb.asm.Opcodes.LSTORE;
import static org.objectweb.asm.Opcodes.POP;

/**
 * F8.4.D.11 — Emits the per-iteration cache lookup/store bytecode inside
 * the generated fillArray() loop. Paired with {@link CacheFieldInitializer}:
 * the field is declared once, but the lookup/store is emitted ONCE per
 * iteration of the fillArray loop.
 *
 * <p><b>Emitted code for {@link CacheStrategy#HASHMAP_XZ}</b> (input:
 * the engine's {@code FunctionContext ctx} is in local 5, matching the
 * fillArray layout used by {@code BytecodeGenerator}):
 * <pre>{@code
 * // pack x,z -> key
 * long key = ((long) ctx.blockX() << 32) | (ctx.blockZ() & 0xFFFFFFFFL);
 *
 * // lookup
 * Double cached = this.loopCache.get(key);
 * if (cached != null) {
 *     // HIT path: stack has double value, jump to hitLabel
 *     // (caller has emitted array-store + loop continue there)
 * } else {
 *     // MISS path: jump to missLabel
 *     // (caller emits compute() + array-store + cache put + loop continue)
 * }
 *
 * // ... caller emits compute() and writes result to array[i] ...
 *
 * // store (only on miss path):
 * this.loopCache.put(key, Double.valueOf(result));
 * }</pre>
 *
 * <p>The "compute and write to array[i]" steps are NOT emitted here — they
 * are emitted by the caller between {@link #emitLookupWithLabels} and
 * {@link #emitStore}. This separation keeps the loop emission simple and
 * makes the bytecode easy to audit.</p>
 */
// [DELTA] — F8.4.D.11: emit per-iteration cache lookup/store bytecode.
public final class CacheLoopEmitter {

    /**
     * The internal name of the engine's FunctionContext interface,
     * used by some loop emission paths.
     */
    public static final String ENGINE_CTX =
        "team/visceral/organellium/engine/func/DensityFunction$FunctionContext";

    /**
     * Local slot index where the packed (x, z) key is stored.
     * Must be unused by the rest of the fillArray method.
     */
    public static final int KEY_LOCAL = 11;

    /**
     * Local slot index where the temporary double result is stored
     * during cache put emission.
     */
    public static final int RESULT_LOCAL = 12;

    private CacheLoopEmitter() {}

    /**
     * Emit the lookup code at the top of each fillArray iteration.
     *
     * <p><b>Output</b>:
     * <ul>
     *   <li>On hit: stack has the cached double value; execution jumps to
     *       {@code hitLabel}.</li>
     *   <li>On miss: stack is empty; execution falls through to the
     *       {@code missLabel} (caller's compute + array-store code).</li>
     * </ul>
     *
     * <p>After the miss-path code runs, the caller MUST emit the
     * {@link #emitStore} call to write the result back to the cache.</p>
     *
     * @param mv            the MethodVisitor for the fillArray method
     * @param missLabel     the Label that marks the cache miss path
     *                      (caller emits compute+store code there)
     * @param hitLabel      the Label that marks the cache hit path
     *                      (caller emits array-store + loop-continue there)
     * @param classInternal the internal class name for GETFIELD
     */
    public static void emitLookupWithLabels(MethodVisitor mv,
                                             Label missLabel, Label hitLabel,
                                             String classInternal) {
        // Compute key = packXZ(blockX, blockZ) — pack the two ints into a long
        // ctx.blockX()
        mv.visitVarInsn(ALOAD, 5); // ctx
        mv.visitMethodInsn(INVOKEINTERFACE, ENGINE_CTX, "blockX", "()I", true);
        mv.visitInsn(I2L);
        mv.visitIntInsn(BIPUSH, 32);
        mv.visitInsn(LSHL);

        // ctx.blockZ()
        mv.visitVarInsn(ALOAD, 5);
        mv.visitMethodInsn(INVOKEINTERFACE, ENGINE_CTX, "blockZ", "()I", true);
        mv.visitLdcInsn(0xFFFFFFFFL);
        mv.visitInsn(LAND);
        mv.visitInsn(LOR);
        // Stack: long key

        mv.visitVarInsn(LSTORE, KEY_LOCAL); // save key

        // Lookup: cached = this.loopCache.get(key)
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, classInternal,
            CacheFieldInitializer.LOOP_CACHE_FIELD,
            CacheFieldInitializer.LOOP_CACHE_DESCRIPTOR);
        mv.visitVarInsn(LLOAD, KEY_LOCAL);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/util/HashMap",
            "get", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        // Stack: Object (may be null)

        // if (cached != null) goto hit
        mv.visitInsn(DUP);
        Label notNull = new Label();
        mv.visitJumpInsn(IFNONNULL, notNull);
        // miss: pop the null, goto missLabel
        mv.visitInsn(POP);
        mv.visitJumpInsn(GOTO, missLabel);

        // hit: unbox Double to double, goto hitLabel
        mv.visitLabel(notNull);
        mv.visitTypeInsn(CHECKCAST, "java/lang/Double");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Double",
            "doubleValue", "()D", false);
        mv.visitJumpInsn(GOTO, hitLabel);
    }

    /**
     * Emit the store code that runs after a successful compute() in the
     * fillArray loop. Stores the double result on top of the stack into
     * {@code this.loopCache.put(key, Double.valueOf(result))}.
     *
     * <p><b>Input stack</b>: [..., double result]. The key (long) MUST be
     * stored in {@link #KEY_LOCAL} (matching {@link #emitLookupWithLabels}).</p>
     *
     * <p><b>Output stack</b>: [..., double result] (unchanged — the
     * caller still needs the result for array[i] = result).</p>
     *
     * @param mv            the MethodVisitor
     * @param classInternal the internal class name
     */
    public static void emitStore(MethodVisitor mv, String classInternal) {
        // Stack: [..., double result]
        // After the put: [..., double result] (unchanged).
        // Strategy: store result to temp local, do the put, restore result.

        // Save result to a temp local
        mv.visitVarInsn(DSTORE, RESULT_LOCAL);

        // this.loopCache.put(key, Double.valueOf(result))
        mv.visitVarInsn(ALOAD, 0);                    // this
        mv.visitFieldInsn(GETFIELD, classInternal,
            CacheFieldInitializer.LOOP_CACHE_FIELD,
            CacheFieldInitializer.LOOP_CACHE_DESCRIPTOR);
        mv.visitVarInsn(LLOAD, KEY_LOCAL);             // key
        mv.visitVarInsn(DLOAD, RESULT_LOCAL);          // result
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double",
            "valueOf", "(D)Ljava/lang/Double;", false);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/util/HashMap",
            "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitInsn(POP);                            // discard old value from put
        mv.visitVarInsn(DLOAD, RESULT_LOCAL);          // restore result on stack
    }
}