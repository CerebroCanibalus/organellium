// [DELTA] CULLING 2.0 (2026-12-20) - F0: los flags del subsistema de visibilidad en un solo sitio.
package net.vulkanmod.render.culling;

import net.vulkanmod.Initializer;
import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Flags del subsistema de culling.
 *
 * <p>Todos se leen de `-D` o del archivo del jugador via {@link OrganelliumFlags}: lo explicito
 * manda. El valor efectivo se publica UNA vez en el log con {@link #logEffective()} para que un
 * brazo de A/B se distinga por lo que DICE el log y no por lo que uno recuerda (L9). (o_O)</p>
 */
public final class CullFlags {

    /** Sonda `[cull]` (una linea cada ~3 s). Sin coste con false: rama doblada por el JIT. (o_-) */
    public static final boolean LOG =
            OrganelliumFlags.getBoolean("organellium.cull.log", true);

    /** F1: una seccion SIN DATO (UNCOMPILED o sin visibilidad) pasa todas las caras. (^_^) */
    public static final boolean UNKNOWN_OPEN =
            OrganelliumFlags.getBoolean("organellium.cull.unknownOpen", true);

    /** F1: tope de cambios de direccion del BFS. 0 = SIN TOPE (no corta pasillos en L). (o_o) */
    public static final int DIRECTION_LIMIT =
            Math.max(0, OrganelliumFlags.getInt("organellium.cull.directions.limit", 0));

    /** F2: BFS del grafo fuera del hilo de render (snapshot + worker + doble generacion). (o_-) */
    public static final boolean GRAPH_ASYNC =
            OrganelliumFlags.getBoolean("organellium.cull.graph.async", true);

    /** F2: hilos del worker del grafo (1 por defecto; el worker es unico y reusa su hilo). (o_-) */
    public static final int GRAPH_THREADS =
            Math.max(1, OrganelliumFlags.getInt("organellium.cull.graph.threads", 1));

    /** F3: cull en compute / dibujo desde la tabla (TableDraw). Kill-switch -> camino CPU. (o_o) */
    public static final boolean GPU_CULL =
            OrganelliumFlags.getBoolean("organellium.cull.gpu", true);

    /** F3: Hi-Z y snapshot de profundidad por frame (no uno de cada 4). (o_-) */
    public static final boolean HIZ_PER_FRAME =
            OrganelliumFlags.getBoolean("organellium.cull.hiz.perFrame", true);

    /** F3: fuerza la oclusion CPU con el readback (solo para A/B de cache/oclusion; default OFF). (o_-) */
    public static final boolean CPU_OCCLUSION =
            OrganelliumFlags.getBoolean("organellium.cull.cpuOcclusion", false);

    /** F4: cull de entidades contra VisibilityState (frustum + seccion + Hi-Z del frame). (^_^) */
    public static final boolean ENTITIES =
            OrganelliumFlags.getBoolean("organellium.cull.entities", true);

    /** F4: cull de block entities contra VisibilityState y tope derivado de la vista. (o_-) */
    public static final boolean BE =
            OrganelliumFlags.getBoolean("organellium.cull.be", true);

    /** F4: factor del tope de distancia de BE respecto a la vista (0 = distancia fija vieja). (o_-) */
    public static final float BE_VIEW_FACTOR =
            Math.max(0.0f, OrganelliumFlags.getFloat("organellium.cull.be.factor", 1.0f));

    /** F4: casters de sombra filtrados por el frustum de SU cascada. (o_-) */
    public static final boolean SHADOWS =
            OrganelliumFlags.getBoolean("organellium.cull.shadows", true);

    /** F5: cull por frame de particulas; false = camino viejo (descarte al add). (o_-) */
    public static final boolean PARTICLES =
            OrganelliumFlags.getBoolean("organellium.cull.particles", true);

    /** F5: presupuesto de dibujo por frame (0 = sin presupuesto). (o_o) */
    public static final int PARTICLE_BUDGET =
            Math.max(0, OrganelliumFlags.getInt("organellium.cull.particles.budget", 8192));

    /** F5: tope de simulacion al add (0 = sin tope; nunca por camara). (o_-) */
    public static final int PARTICLE_SIM_CAP =
            Math.max(0, OrganelliumFlags.getInt("organellium.cull.particles.simCap", 0));

    /** F6: politica conservadora con shaderpack/radiance/escala distinta (solo grafo+frustum). (o_-) */
    public static final boolean SHADERPACK_CONSERVATIVE =
            OrganelliumFlags.getBoolean("organellium.cull.shaderpack", true);

    private static boolean logged;

    private CullFlags() {
    }

    /** Modo conservador: sin Hi-Z ni cull GPU; solo grafo + frustum. (o_-) */
    public static boolean conservadorPorShader(boolean shaderpackActivo, boolean postShaderActivo,
                                               boolean escalaDistinta) {
        if (!SHADERPACK_CONSERVATIVE) {
            return false;
        }
        return shaderpackActivo || (postShaderActivo && escalaDistinta);
    }

    /** Publica el valor efectivo de cada flag una sola vez. (o_O) */
    public static void logEffective() {
        if (logged) {
            return;
        }
        logged = true;
        Initializer.LOGGER.info(
                "[cull] flags log={} unknownOpen={} directions={} graphAsync={} graphThreads={} "
                        + "gpu={} hizPerFrame={} cpuOcclusion={} entities={} be={} beFactor={} shadows={} "
                        + "particles={} particleBudget={} particleSimCap={} shaderpack={}",
                LOG, UNKNOWN_OPEN, DIRECTION_LIMIT == 0 ? "off" : DIRECTION_LIMIT,
                GRAPH_ASYNC, GRAPH_THREADS, GPU_CULL, HIZ_PER_FRAME, CPU_OCCLUSION, ENTITIES, BE, BE_VIEW_FACTOR,
                SHADOWS, PARTICLES, PARTICLE_BUDGET, PARTICLE_SIM_CAP,
                SHADERPACK_CONSERVATIVE ? "conservador" : "off");
    }
}
