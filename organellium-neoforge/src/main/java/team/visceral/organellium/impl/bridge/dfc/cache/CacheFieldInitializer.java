package team.visceral.organellium.impl.bridge.dfc.cache;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * F8.4.D.11 — Emits the bytecode for declaring and initializing the
 * inline cache field on the generated CompiledDF class. Isolated from
 * {@code BytecodeGenerator} so that adding a new cache strategy only
 * requires extending this class + the corresponding {@link CacheLoopEmitter}.
 *
 * <p><b>Current strategies</b>:
 * <ul>
 *   <li>{@link CacheStrategy#NONE}: emits no field, no init.</li>
 *   <li>{@link CacheStrategy#HASHMAP_XZ}: emits one private field
 *       {@code loopCache} of type {@code HashMap<Long, Double>} +
 *       init in constructor ({@code loopCache = new HashMap<>();}).</li>
 * </ul>
 */
// [DELTA] — F8.4.D.11: localize cache field declaration + init.
public final class CacheFieldInitializer {

    /**
     * The name of the inline cache field for {@link CacheStrategy#HASHMAP_XZ}.
     */
    public static final String LOOP_CACHE_FIELD = "loopCache";

    /**
     * Internal-name descriptor for the inline cache field.
     * {@code HashMap<Long, Double>} → {@code Ljava/util/HashMap;}.
     */
    public static final String LOOP_CACHE_DESCRIPTOR = "Ljava/util/HashMap;";

    private CacheFieldInitializer() {}

    /**
     * Emit the field declaration(s) for the chosen strategy.
     *
     * @param cw       the ClassWriter
     * @param strategy the cache strategy
     */
    public static void emitField(ClassWriter cw, CacheStrategy strategy) {
        switch (strategy) {
            case NONE -> {
                // no-op
            }
            case HASHMAP_XZ -> {
                cw.visitField(Opcodes.ACC_PRIVATE, LOOP_CACHE_FIELD,
                    LOOP_CACHE_DESCRIPTOR, null, null).visitEnd();
            }
            case ARRAY_CELL -> throw new UnsupportedOperationException(
                "ARRAY_CELL strategy not yet implemented");
        }
    }

    /**
     * Emit the field initialization code in the constructor body.
     *
     * <p><b>Contract</b>: must be called AFTER the super/this initialization
     * (super()) and the field assignments for {@code vanillaRoot}, {@code hash},
     * and {@code ref_i}. Appends init statements; does not emit RETURN.</p>
     *
     * @param mv            the MethodVisitor for the constructor
     * @param classInternal the internal class name (e.g. "team/visceral/.../CompiledDF_v5_abc")
     * @param strategy      the cache strategy
     */
    public static void emitInit(MethodVisitor mv, String classInternal, CacheStrategy strategy) {
        switch (strategy) {
            case NONE -> {
                // no-op
            }
            case HASHMAP_XZ -> {
                mv.visitVarInsn(Opcodes.ALOAD, 0);                    // this
                mv.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "java/util/HashMap", "<init>", "()V", false);
                mv.visitFieldInsn(Opcodes.PUTFIELD, classInternal,
                    LOOP_CACHE_FIELD, LOOP_CACHE_DESCRIPTOR);
            }
            case ARRAY_CELL -> throw new UnsupportedOperationException(
                "ARRAY_CELL strategy not yet implemented");
        }
    }
}