// [DELTA] PlaneEdgeAA (2026-10-14): mascara de borde por IDENTIDAD DE PLANO.
// Diseno completo: docs/architecture/aa-plane-edge.md.
//
// REEMPLAZA la FUENTE de la mascara de DepthEdgeAA (que inferia la geometria del depth
// D24 y por eso tenia techo de informacion: piso de ruido, cap de distancia por aliasing
// de los dientes voxel). Aca la identidad la ESCRIBE el rasterizador:
//   terrain.fsh -> 2o attachment (RGBA16F, ya existente) = vec4(normal geometrica PLANA,
//   constante de plano exacta = dot(worldPos, normal)).
// El resolve (msaa_select.fsh) compara el plano de cada pixel con el de sus vecinos:
//   mismo plano  => costura coplanar => NO es borde => pixel INTACTO (regla de oro);
//   escalon/perp/silueta => borde real => AA.
//
// NO usa la profundidad en ningun punto: sin reconstruccion, sin cuantizacion, sin cap.
// El resolve (MSAA) y la respuesta (GAA) NO se tocan: esto es solo la mascara.
//
// La POLITICA vive en Cytoplasm (team.visceral.cytoplasm.voxel.PlaneEdgePolicy): pura,
// sin MC/GL, testeada con JUnit offline. Esta clase es el puente: flags de sesion +
// log one-shot + espejo Java para los tests del shader.
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.cytoplasm.voxel.PlaneEdgePolicy;
import team.visceral.cytoplasm.voxel.PlaneId;

public final class PlaneEdgeAA {

    /** Kill-switch BOTH-WAYS: true (default) = mascara por plano; false = clasificador
     *  de profundidad de DepthEdgeAA, intacto. */
    public static final String FLAG = "organellium.render.planeEdgeAA";

    /** Umbral de escalon en BLOQUES (mismo eje). 1.5 => el escalon de 1 bloque queda
     *  NITIDO y el de 2+ recibe AA. 0.5 lo convierte en borde real. */
    public static final String STEP_FLAG = FLAG + ".stepThreshold";

    /** Los bordes tapa/lateral (perpendiculares, ambos axis-aligned) reciben AA?
     *  Default FALSE (regla de oro: el escalon de 1 bloque queda nitido; el borde de las
     *  hojas va por su propia clase y siempre recibe AA). */
    public static final String PERP_FLAG = FLAG + ".perpendicularAA";

    /** "off" | "mask" | "axis" | "plane" | "info" | "verdict". */
    public static final String DEBUG_FLAG = FLAG + ".debug";

    public static final int DEBUG_OFF = 0;
    /** Rojo donde el gate PROMEDIA (mismo lenguaje visual que DepthEdgeAA). */
    public static final int DEBUG_MASK = 1;
    /** [PRUEBA DE VIDA] pinta el EJE del plano: 3 colores planos. Si el terreno muestra
     *  un patron POR BLOQUE, el colapso coplanar NO esta ocurriendo. */
    public static final int DEBUG_AXIS = 7;
    /** Rampa por la constante de plano (verifica que es estable y entera). */
    public static final int DEBUG_PLANE = 8;
    /** Pinta donde HAY identidad de plano (terreno) vs centinela (cielo/entidades). */
    public static final int DEBUG_INFO = 9;
    /**
     * [DIAGNOSTICO DECISIVO] pinta el VEREDICTO de cada pixel: dice POR QUE un pixel es
     * (o no es) borde. Responde de una sola mirada si una costura visible es el gate
     * disparando o la costura del propio render (el debug muestra el sample 0, no el color
     * promediado). Colores: negro sin info / azul coplanar / cian escalon menor / verde
     * escalon con AA / amarillo perpendicular (nitido por defecto) / magenta follaje /
     * rojo silueta.
     */
    public static final int DEBUG_VERDICT = 10;
    /**
     * [PRUEBA DE VIDA DEL MSAA] Diferencia de COLOR entre las muestras. Si sale negro en
     * todo el cuadro, las muestras son identicas y el promedio no tiene material que
     * mezclar (promedio == muestra 0) => "no se ve el AA" aunque la mascara encienda.
     */
    public static final int DEBUG_SPREAD_COLOR = 11;
    /**
     * [SALUD DEL AA] Las 3 senales de la cadena en un solo cuadro (una corrida, no varias):
     *   R = CAMBIO del resolve |resolvePixel - muestra0| x4 (negro => el AA no cambia nada);
     *   G = MUESTRAS contadas por el promedio / 4 (negro => el promedio las saltea como
     *       cielo y devuelve la muestra 0: el sospechoso principal);
     *   B = SPREAD de color entre muestras x4 (negro => las muestras son identicas: falla
     *       del MSAA, no de la mascara).
     */
    public static final int DEBUG_CHANGE = 12;

    /**
     * Cap de DISTANCIA (en bloques) SOLO para el veredicto STEP. A partir de aca un pixel
     * abarca varios bloques de la escalera voxel, el escalonado de 1-2 bloques entra por
     * encima del umbral y el STEP dispararia sobre terreno lejano (medido en cliente:
     * "aumenta con la distancia"). Los otros veredictos NO se limitan.
     *
     * <p>DEBE coincidir con el literal {@code PLANE_STEP_MAX_DISTANCE} de msaa_select.fsh:
     * no hay canal para compartirla entre Java y GLSL (mismo criterio que el cap viejo de
     * DepthEdgeAA.MAX_GATE_DISTANCE).</p>
     */
    public static final float STEP_MAX_DISTANCE = 160.0f;

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");
    private static volatile boolean logged;
    private static volatile boolean loggedOff;
    private static volatile boolean loggedMissingBuffer;

    private PlaneEdgeAA() {
    }

    /** Parse del flag de sesion (true sin importar mayusculas ni espacios). */
    public static boolean parseFlag(String raw) {
        return "true".equalsIgnoreCase(raw == null ? "" : raw.trim());
    }

    /**
     * Mascara por plano habilitada? DEFAULT FALSE (era TRUE).
     *
     * [DELTA 2026-10-15] MEDIDO EN CLIENTE con un A/B de UNA SOLA variable (mismo nivel Alto,
     * 4 muestras, respuesta PROMEDIO; lo unico distinto la mascara): con la mascara ON
     * reaparece la RENDIJA en cada costura de bloque; con OFF desaparece. Causa: el
     * clasificador marca como "borde real" costuras COPLANARES (falso positivo) => esos
     * pixeles reciben el PROMEDIO => el color del bloque vecino se cuela = linea de 1px por
     * costura. El estado validado por el General como "se ve perfecto" es el resolve UNIFORME
     * (ver AaOptions.msaa), asi que la mascara queda como OPT-IN hasta que el clasificador no
     * de falsos positivos en coplanares.
     */
    public static boolean enabled() {
        String raw = System.getProperty(FLAG);
        return raw != null && parseFlag(raw);
    }

    /** Umbral efectivo en bloques (flag -> default de Cytoplasm, validado). */
    public static float stepThreshold() {
        String raw = System.getProperty(STEP_FLAG);
        if (raw != null) {
            try {
                float v = Float.parseFloat(raw.trim());
                if (v >= 0.0f && !Float.isNaN(v)) {
                    return v;
                }
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        return PlaneEdgePolicy.DEFAULT_STEP_THRESHOLD_BLOCKS;
    }

    /** Los bordes perpendiculares (tapa/lateral) reciben AA? (default false). */
    public static boolean perpendicularAA() {
        String raw = System.getProperty(PERP_FLAG);
        if (raw == null) {
            return PlaneEdgePolicy.DEFAULT_PERPENDICULAR_AA;
        }
        return parseFlag(raw);
    }

    public static int parseDebugMode(String raw) {
        if (raw == null) {
            return DEBUG_OFF;
        }
        return switch (raw.trim().toLowerCase()) {
            case "mask" -> DEBUG_MASK;
            case "axis" -> DEBUG_AXIS;
            case "plane" -> DEBUG_PLANE;
            case "info" -> DEBUG_INFO;
            case "verdict" -> DEBUG_VERDICT;
            case "spread" -> DEBUG_SPREAD_COLOR;
            case "change" -> DEBUG_CHANGE;
            default -> DEBUG_OFF;
        };
    }

    public static boolean backendVulkan() {
        return "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "vulkan"));
    }

    /**
     * Gate de la feature: mascara por plano pedida + backend vulkan + AA encendido en el
     * menu. Se lee por frame (~ns) y loguea one-shot al activar/apagar.
     */
    public static boolean active() {
        boolean on = enabled() && AaOptions.mode() != AaOptions.OFF;
        boolean effective = on && backendVulkan();

        if (effective) {
            if (!logged) {
                logged = true;
                LOGGER.info(
                        "[PlaneEdgeAA] mascara por IDENTIDAD DE PLANO activa (nivel menu={} => {}): "
                                + "umbral de escalon={} bloques | perpendiculares AA={} | debug={}",
                        AaOptions.mode(), AaOptions.label(AaOptions.mode()) + " / " + AaOptions.technique(AaOptions.mode()),
                        stepThreshold(), perpendicularAA() ? "si" : "no",
                        parseDebugMode(System.getProperty(DEBUG_FLAG, "off")));
            }
        } else if (enabled() && !loggedOff && AaOptions.mode() == AaOptions.OFF) {
            loggedOff = true;
            LOGGER.info("[PlaneEdgeAA] inactivo (nivel del menu = Off) -> camino vanilla");
        }
        return effective;
    }

    /** One-shot: el 2o attachment (identidad de plano) no esta disponible. */
    public static void logMissingBuffer() {
        if (loggedMissingBuffer) {
            return;
        }
        loggedMissingBuffer = true;
        LOGGER.warn("[PlaneEdgeAA] pedido pero el 2o attachment de color (identidad de plano) "
                + "no existe -> se cae al clasificador de profundidad");
    }

    // ------------------------------------------------------------------
    // Espejo Java de la politica (misma tabla que el shader; fuente: Cytoplasm).
    // Lo usan los tests: la politica se verifica OFFLINE, sin lanzar el cliente.
    // ------------------------------------------------------------------

    /** Veredicto entre el pixel y un vecino, desde lo que escribe el shader. */
    public static PlaneEdgePolicy.Verdict classify(float cnx, float cny, float cnz, float cc,
                                                   float nnx, float nny, float nnz, float nc) {
        return PlaneEdgePolicy.classify(PlaneId.Face.of(cnx, cny, cnz, cc),
                PlaneId.Face.of(nnx, nny, nnz, nc));
    }

    /** Respuesta de producto para ese veredicto con los parametros de sesion actuales. */
    public static boolean appliesAA(PlaneEdgePolicy.Verdict verdict, float stepBlocks) {
        return PlaneEdgePolicy.appliesAA(verdict, stepBlocks, stepThreshold(), perpendicularAA());
    }
}
