// [DELTA] DepthEdgeAA v5 (2026-10-12): post-pass de AA SELECTIVO guiado por
// profundidad en el present fullscreen (flag organellium.render.depthEdgeAA,
// default OFF, solo backend=vulkan). La depth RESUELTA 1x del target offscreen
// clasifica bordes en UNIDADES DE BLOQUE (delta de distancia linealizada) y el
// shader depth_edge_present suaviza SOLO bordes de GRUPOS (>= edgeBlocksLow);
// los escalones internos de 1 bloque quedan NITIDOS. Decision del General: el
// MSAA 4x suaviza el blend en CADA seam de bloque (mesher de Volcanic emite una
// cara por bloque => el "artefacto" ES el blend del MSAA en costuras de 1 bloque)
// => el raster NO puede discriminar, el post SI. MSAA queda OFF en este modo.
//
// Linealizacion (VERIFICADA en el codigo, ver comentario de projectionTerms):
//   depth(d) = A + B/dist  =>  dist = B/(d - A)   [A ~= 1.00005, B ~= -0.025]
// con near/far de GameRenderer 1.21.1 (PROJECTION_Z_NEAR=0.05,
// getDepthFar=renderDistance*16*4) - ver build/_extract/.../GameRenderer.java.
//
// Clasificador (espejo exacto en depth_edge_present.fsh):
//   paso en bloques = |2da diferencia de 1/dist| * max(z0*zVecino)
// 1/dist es AFINE en screen space para cualquier superficie plana a cualquier
// angulo (vision rasante incluida) => su2da diferencia ~0 en planos (sin AA en
// el suelo lejano, el falso positivo de la primera diferencia del spec) y ~= 
// paso/(z1*z2) en un seam; multiplicar por el producto de las distancias
// recupera el paso en BLOQUES exacto (no hay sesgo por distancia). Politica:
//   delta < edgeBlocksLow (1.5) => sin blend (escalones de 1 bloque nitidos)
//   delta >= edgeBlocksLow      => blend (grupo), rampa smoothstep(low, high)
//   centro sky => mask 0 (nunca se toca el cielo); centro TERRENO con vecino
//   sky (delta enorme) => SI se mezcla (silueta vs cielo = guard invertido) y
//   los taps tangentes que caen en sky reemplazan su color por center (no se
//   mezcla HACIA el fondo => sin halo).
//
// Todo lo de aca es puro (sin Vulkan, sin LWJGL) para testearlo en DepthEdgeAATest.
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class DepthEdgeAA {

    public static final String FLAG = "organellium.render.depthEdgeAA";

    /** [DELTA v5] reemplazan a los viejos t0/t1 (ratio adimensional): ahora el */
    /** clasificador mide el paso en UNIDADES DE BLOQUE sobre depth linealizada. */
    public static final String EDGE_BLOCKS_LOW_FLAG = FLAG + ".edgeBlocksLow";
    public static final String EDGE_BLOCKS_HIGH_FLAG = FLAG + ".edgeBlocksHigh";

    /** [DELTA v5] modo debug: "off" | "mask" | "delta" (pintan la mascara / el */
    /** delta en bloques para diagnosticar umbrales en cliente sin adivinar). */
    public static final String DEBUG_FLAG = FLAG + ".debug";

    // [DELTA] AA v6: los defaults BAJAN. Observacion en cliente: "los mismos dientes de
    // sierra en todos los niveles". Los dientes de sierra de un mundo voxel SON los
    // escalones de 1 bloque: con low=1.5 les dabamos mask 0 (nítidos) => el AA quedaba
    // mudo en la mayoria de la escena. Con low=0.5/high=1.5 un escalon de 1 bloque
    // (delta ~= 1.0 bloque) => mask ~= 0.5 y >= 2 bloques => mask 1.
    // Los flags EDGE_BLOCKS_LOW/HIGH siguen mandando si estan seteados en la sesion.
    public static final float DEFAULT_EDGE_BLOCKS_LOW = 0.5f;
    public static final float DEFAULT_EDGE_BLOCKS_HIGH = 1.5f;

    /** GameRenderer.PROJECTION_Z_NEAR (1.21.1, verificado en build/_extract). */
    public static final float PROJECTION_NEAR = 0.05f;

    /**
     * [DELTA v5] Piso de ruido del clasificador en el dominio del paso: la
     * cuantizacion D32 de la depth en [0.5,1] da error de distancia
     * |dz/dd| ~= z^2/|B| ~= 40*z^2 por ULP (~2.4e-6*z^2 con |B| ~= 0.025); la 2da
     * diferencia combina 4 muestras => ruido ~= 4.8e-6*z^2 bloques. delta -=
     * CURV_NOISE * (factor de escala) descarta caras planas sin mascara (costo:
     * las medidas quedan sesgadas -0.05 bloques a z=100, -0.8 a z=400).
     */
    public static final float CURV_NOISE = 5.0e-6f;

    /**
     * Cielo: el clear depth es exactamente 1.0f (VRenderSystem.DEFAULT_DEPTH_VALUE)
     * y sin MSAA no hay resolve que lo altere. Cualquier geometry dentro del
     * render distance queda por debajo (en 256 bloques, d ~= 0.99995 con far=512).
     */
    public static final float SKY_DEPTH = 0.9999999f;

    public static final int DEBUG_OFF = 0;
    public static final int DEBUG_MASK = 1;
    public static final int DEBUG_DELTA = 2;
    /** [DELTA v7] Fuerza el kernel en TODO el cuadro (verifica el mecanismo del blend). */
    public static final int DEBUG_BLUR = 3;

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");
    private static volatile boolean logged;
    private static volatile boolean loggedOff;
    private static volatile boolean loggedPath;
    private static volatile boolean loggedFailure;
    private static volatile boolean loggedPresent;
    private static volatile boolean loggedMissingDepth;

    private DepthEdgeAA() {
    }

    /** Parse del flag de sesion (acepta true sin importar mayusculas ni espacios). */
    public static boolean parseFlag(String raw) {
        return "true".equalsIgnoreCase(raw == null ? "" : raw.trim());
    }

    public static boolean flagOn() {
        return parseFlag(System.getProperty(FLAG, "false"));
    }

    public static boolean backendVulkan() {
        return "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "gl"));
    }

    /**
     * Gate unico de la feature: flag ON + backend vulkan (con gl = no-op, camino
     * vanilla). Se lee por frame (costo ~ns) y loguea one-shot al activar.
     */
    public static boolean active() {
        // [DELTA] AA unificado: los niveles 1..3 del menu son el MISMO AA guiado por depth
        // (intensidad creciente); el detector corre siempre dentro del pass.
        boolean on = flagOn() || AaOptions.mode() >= AaOptions.DEPTH_EDGE;
        boolean effective = on && backendVulkan();

        // [DELTA v6] El log one-shot latcheaba en el ARRANQUE (antes de que la config del
        // menu cargara) => imprimia "OFF" y NUNCA imprimia los umbrales reales. Ahora se
        // latchea cuando esta realmente activo (y el OFF aparte, para no perderlo).
        if (effective) {
            if (!logged) {
                logged = true;
                float[] t = edgeBlocks();
                float[] k = kernel();
                LOGGER.info(
                        "[DepthEdgeAA] activo (AA guiado por depth, nivel menu={}): escalon de 1 bloque => mask~0.5, rampa low={} .. high={}; kernel radio={}px sigma={}px; debug={}",
                        AaOptions.mode(), t[0], t[1], k[0], k[1],
                        parseDebugMode(System.getProperty(DEBUG_FLAG, "off")));
            }
        } else if (!loggedOff) {
            loggedOff = true;
            LOGGER.info("[DepthEdgeAA] inactivo (nivel del menu = Off) -> camino vanilla byte-identico");
        }
        return effective;
    }

    /** One-shot: el flag forzo el path offscreen aunque renderScale==100. */
    public static void logPathForced(int scale) {
        if (loggedPath) {
            return;
        }
        loggedPath = true;
        LOGGER.info("[DepthEdgeAA] path offscreen forzado (renderScale={} -> scaledFramebuffer + present con depth resuelta)",
                scale);
    }

    /**
     * [DELTA v6] One-shot de EVIDENCIA: el present SI corre el shader con la depth
     * resuelta => el AA es efectivo. Si el radio sale 0 o esto no aparece (y si
     * aparece logPresentMissingDepth), el problema es el pipeline/snapshot, no los
     * umbrales. Permite diagnosticar sin depender de una captura del cliente.
     */
    public static void logPresentActive(float radius, float sigma) {
        if (loggedPresent) {
            return;
        }
        loggedPresent = true;
        LOGGER.info("[DepthEdgeAA] present CON depth resuelta -> AA efectivo (kernel radio={}px sigma={}px)",
                radius, sigma);
    }

    /** [DELTA v6] One-shot: AA activo pero SIN snapshot de depth => el present no suaviza. */
    public static void logPresentMissingDepth() {
        if (loggedMissingDepth) {
            return;
        }
        loggedMissingDepth = true;
        LOGGER.warn("[DepthEdgeAA] AA ACTIVO pero depthEdgeWorldDepth==null -> el present NO suaviza (revisar onDepthClear/snapshot)");
    }

    /** One-shot: fallo al construir depth_edge_present -> fallback al blit normal. */
    public static void logPipelineFailure(Throwable t) {
        if (loggedFailure) {
            return;
        }
        loggedFailure = true;
        LOGGER.error("[DepthEdgeAA] no se pudo construir el pipeline depth_edge_present ({}); fallback a render_scale_blit",
                t.toString());
    }

    /** {low, high} efectivos (flag -> default, con validacion y orden). */
    public static float[] edgeBlocks() {
        return resolveEdgeBlocks(System.getProperty(EDGE_BLOCKS_LOW_FLAG),
                System.getProperty(EDGE_BLOCKS_HIGH_FLAG));
    }

    /**
     * [DELTA] AA v6 guiado por depth: kernel gaussiano tangencial segun el NIVEL del
     * menu (Off/Bajo/Medio/Alto). El detector decide DONDE suavizar; estos valores
     * deciden CUANTO. Devuelve {radioPx, sigma, strength, reservado}. Radios elegidos
     * para ser VISIBLES (2/3/5 px) y sigma ~0.7*radio (gaussiana bien concentrada). Un
     * flag de sesion (FLAG + ".radius") permite override para pruebas. Puro/testeable.
     */
    public static float[] kernel() {
        int level = AaOptions.mode();
        float radius;
        switch (level) {
            case AaOptions.DEPTH_EDGE -> radius = 1.0f;   // 1 = Bajo  (disco 3x3 px)
            case AaOptions.MSAA2 -> radius = 2.0f;        // 2 = Medio (disco 5x5 px, valor del enum reusado)
            case AaOptions.MSAA4 -> radius = 3.0f;        // 3 = Alto  (disco 7x7 px)
            default -> radius = 2.0f;                     // flag legacy sin nivel
        }

        String raw = System.getProperty(FLAG + ".radius");
        if (raw != null) {
            radius = parseFloatOrDefault(raw, radius);
        }
        radius = Math.max(0.5f, Math.min(16.0f, radius));

        float sigma = Math.max(0.6f, radius * 0.7f);
        return new float[]{radius, sigma, 1.0f, 0.0f};
    }

    /**
     * [DELTA v5] Resuelve los umbrales en bloques a partir de los crudos del
     * sistema: parse fallido o <= 0 => default; low >= high (rampa invalida) =>
     * ambos defaults. Puro para poder testearlo sin JVM de juego.
     */
    public static float[] resolveEdgeBlocks(String rawLow, String rawHigh) {
        float low = parseFloatOrDefault(rawLow, DEFAULT_EDGE_BLOCKS_LOW);
        float high = parseFloatOrDefault(rawHigh, DEFAULT_EDGE_BLOCKS_HIGH);

        if (!(low > 0.0f)) {
            low = DEFAULT_EDGE_BLOCKS_LOW;
        }
        if (!(high > 0.0f)) {
            high = DEFAULT_EDGE_BLOCKS_HIGH;
        }
        if (low >= high) {
            low = DEFAULT_EDGE_BLOCKS_LOW;
            high = DEFAULT_EDGE_BLOCKS_HIGH;
        }

        return new float[]{low, high};
    }

    /** [DELTA v5] Modo debug desde el flag: "off"|"mask"|"delta"|"blur" (default off). */
    public static int parseDebugMode(String raw) {
        if (raw == null) {
            return DEBUG_OFF;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "mask" -> DEBUG_MASK;
            case "delta" -> DEBUG_DELTA;
            case "blur" -> DEBUG_BLUR;
            default -> DEBUG_OFF;
        };
    }

    private static float parseFloatOrDefault(String raw, float def) {
        if (raw == null) {
            return def;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * Far del mundo en bloques: GameRenderer.getDepthFar() = renderDistance*4 con
     * renderDistance = getEffectiveRenderDistance()*16 (bloques) => chunks*64.
     */
    public static float farDistance(int effectiveRenderDistanceChunks) {
        int rd = Math.max(effectiveRenderDistanceChunks, 2);
        return rd * 64.0f;
    }

    /**
     * [DELTA v5] {A, B} de la linea de depth del target offscreen, con la matriz
     * REAL del frame. Verificado en el codigo:
     *   - Matrix4fM (vulkanmod.mixins.json) fuerza zZeroToOne=true en
     *     Matrix4f.perspective => near->0, far->1;
     *   - VRenderSystem.applyProjectionMatrix aplica encima el remapeo GL->VK
     *     z' = 0.5*(z+w) => el rango final es [0.5, 1.0] (near->0.5, far->1.0).
     * Resultado: depth(dist) = A + B/dist con A = (2f-n)/(2(f-n)) ~= 1.00005 y
     * B = -f*n/(2(f-n)) ~= -n/2 = -0.025. Invertir: dist = B/(d - A).
     */
    public static float[] projectionTerms(float near, float far) {
        float denom = 2.0f * (far - near);
        return new float[]{(2.0f * far - near) / denom, -(far * near) / denom};
    }

    /**
     * [DELTA v5] Distancia en bloques desde una depth del target offscreen
     * (espejo del shader: distBlocks = B/(d - A); cielo d=1.0 -> dist = far).
     */
    public static float depthToBlocks(float depth, float a, float b) {
        return b / (depth - a);
    }

    /**
     * [DELTA v5] Clasificador puro (espejo del shader): paso de depth estimado en
     * BLOQUES desde la profundidad cruda del centro + 4 vecinos. Devuelve 0 en
     * superficies lisas a cualquier angulo (2da diferencia de 1/dist ~= 0 en
     * planos) y ~= paso real en un seam. El centro cielo => 0 (sin AA en el cielo;
     * la silueta se clasifica desde el lado terreno).
     */
    public static float edgeDeltaBlocks(float d0, float dL, float dR, float dU, float dD, float a, float b) {
        if (isSky(d0)) {
            return 0.0f;
        }

        float z0 = depthToBlocks(d0, a, b);
        if (!(z0 > 0.0f)) {
            return 0.0f;
        }

        // 1/dist afin en screen space: la 2da diferencia mide el paso/(z1*z2);
        // multiplicar por max(z0*zVecino) recupera el paso en bloques (exacto en
        // steps de un solo lado y en steps simetricos).
        float id0 = 1.0f / z0;
        float idL = (dL - a) / b;
        float idR = (dR - a) / b;
        float idU = (dU - a) / b;
        float idD = (dD - a) / b;

        float zL = b / (dL - a);
        float zR = b / (dR - a);
        float zU = b / (dU - a);
        float zD = b / (dD - a);

        float mx = Math.max(z0 * zL, z0 * zR);
        float my = Math.max(z0 * zU, z0 * zD);

        float stepX = Math.abs(idL + idR - 2.0f * id0) * mx - CURV_NOISE * mx;
        float stepY = Math.abs(idU + idD - 2.0f * id0) * my - CURV_NOISE * my;

        return Math.max(0.0f, Math.max(stepX, stepY));
    }

    /**
     * [DELTA v7] Decide si un depth clear debe disparar la copia de la depth del
     * mundo para el present (DepthEdgeAA).
     *
     * CRITICO: el frame 1.21.1 hace VARIOS clears depth-only (GameRenderer):
     *   1276 (pre-MANO, justo tras renderLevel)  -> depth = TERRENO   <- el que sirve
     *   1038 (pre-GUI) / 1074 (post-GUI)         -> depth ya sin terreno (mano/vacia)
     * Copiar en TODOS = quedarse con el ULTIMO (sin terreno) => el present leia todo
     * "cielo" (d0 >= skyDepth) => return center en cada pixel => CERO AA sin importar
     * el nivel. Por eso se copia solo el PRIMERO de la ventana: wantWorldDepth se
     * re-arma una vez por frame, en el present. Nunca con post-shader (ese dueño tiene
     * su propio capturedWorldDepth). Puro para testearlo.
     */
    public static boolean shouldSnapshotWorldDepth(boolean depthEdgeActive, boolean postShaderActive,
                                                   boolean colorClear, boolean wantWorldDepth) {
        return depthEdgeActive && !postShaderActive && !colorClear && wantWorldDepth;
    }

    /** smoothstep(low, high, deltaBloques) puro (espejo del shader). */
    public static float edgeMask(float deltaBlocks, float low, float high) {
        if (!(low < high)) {
            return 0.0f;
        }
        float t = (deltaBlocks - low) / (high - low);
        if (!(t > 0.0f)) {
            return 0.0f;
        }
        if (t >= 1.0f) {
            return 1.0f;
        }
        return t * t * (3.0f - 2.0f * t);
    }

    /**
     * [DELTA v5] Mascara completa del pass (espejo de la rama no-debug del
     * shader): centro sky => 0; si no smoothstep del paso en bloques.
     */
    public static float classifyMask(float d0, float dL, float dR, float dU, float dD,
                                     float a, float b, float low, float high) {
        return edgeMask(edgeDeltaBlocks(d0, dL, dR, dU, dD, a, b), low, high);
    }

    /** Cielo: el pixel NO se toca (mask 0); la silueta la decide el lado terreno. */
    public static boolean isSky(float depth) {
        return depth >= SKY_DEPTH;
    }
}
