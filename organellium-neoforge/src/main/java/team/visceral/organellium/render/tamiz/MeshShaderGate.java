// [DELTA] TAMIZ T2 (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.tamiz;

/**
 * [DELTA] TAMIZ T2 (2026-12-25): LA DECISION DE PEDIR `VK_EXT_mesh_shader`, PURA Y TESTEABLE.
 *
 * <p>El probe del device no puede pedir una extension/feature que el driver no declara: pedir una
 * feature ausente hace fallar `vkCreateDevice` y el cliente ni arranca. Por eso la regla vive en
 * una funcion sin estado: el flag `organellium.mesher.tamiz.mesh` (OFF por defecto) manda; solo
 * con el flag encendido Y la extension + `taskShader` + `meshShader` presentes Y los minimos que
 * la spec garantiza (`maxMeshOutputVertices >= 64`, `maxMeshOutputPrimitives >= 128`) se pide.
 * Cualquier otro caso cae al camino T1 (tabla + cull compute + indirect actual). (o_-)</p>
 */
public final class MeshShaderGate {

    /** Minimos que la spec de `VK_EXT_mesh_shader` garantiza; si no se cumplen no sirve el camino. (o_-) */
    public static final int MIN_OUTPUT_VERTICES = 64;
    public static final int MIN_OUTPUT_PRIMITIVES = 128;

    private MeshShaderGate() {
    }

    /**
     * Devuelve null si se puede pedir la feature (peticion legal), o el motivo textual del no.
     * Orden: flag -> extension -> features -> minimos. (o_-)
     */
    public static String motivoRechazo(boolean flag, boolean extension, boolean taskShader,
                                       boolean meshShader, int maxOutputVertices,
                                       int maxOutputPrimitives) {
        if (!flag) {
            return "flag_off";
        }
        if (!extension) {
            return "sin_extension";
        }
        if (!meshShader) {
            return "sin_mesh_shader";
        }
        if (!taskShader) {
            return "sin_task_shader";
        }
        if (maxOutputVertices < MIN_OUTPUT_VERTICES) {
            return "max_output_vertices";
        }
        if (maxOutputPrimitives < MIN_OUTPUT_PRIMITIVES) {
            return "max_output_primitives";
        }
        return null; // (^-^)
    }

    /** true si la feature se pide y se enciende en `vkCreateDevice`. (o_-) */
    public static boolean habilitar(boolean flag, boolean extension, boolean taskShader,
                                    boolean meshShader, int maxOutputVertices,
                                    int maxOutputPrimitives) {
        return motivoRechazo(flag, extension, taskShader, meshShader, maxOutputVertices,
                maxOutputPrimitives) == null;
    }
}
