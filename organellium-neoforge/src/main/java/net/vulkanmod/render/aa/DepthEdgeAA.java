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
    // [DELTA v15] El umbral del clasificador v5 se mide en BLOQUES y el General lo midio
    // en cliente: un escalon real de 1 bloque vale ~1.0 (y la arena voxel esta LLENA de
    // esos => con low=0.5..1.0 entraban = "rejilla"). La regla de oro prohibe aliasea r
    // bloques individuales: con 2.0 solo pasan los CUMULOS (>= 2 bloques). El detector
    // NUNCA estuvo roto; el umbral era el problema.
    public static final float DEFAULT_EDGE_BLOCKS_LOW = 2.0f;
    public static final float DEFAULT_EDGE_BLOCKS_HIGH = 3.0f;

    /** [DELTA v14] Rampa derivada cuando el usuario mueve SOLO edgeBlocksLow. */
    public static final float RAMP_FACTOR = 3.0f;

    /**
     * [DELTA v14] Margen (en DISTANCIA) del umbral de cielo sobre el borde real del
     * terreno. El terreno puede llegar EXACTAMENTE al render distance y sin margen su
     * depth cae justo en el umbral => el test de silueta parpadea por bloque ahi (rejilla
     * en el horizonte lejano). 1.25 => en depth son ~1e-5 (cientos de veces la
     * cuantizacion del depth en el borde) y sigue MUY por debajo del domo de cielo.
     */
    public static final float SKY_MARGIN_FACTOR = 1.25f;

    // [DELTA v13] Piso de ruido RELATIVO al gradiente local (ver curvRel()).
    public static final float CURV_REL_DEFAULT = 0.5f;

    /** GameRenderer.PROJECTION_Z_NEAR (1.21.1, verificado en build/_extract). */
    public static final float PROJECTION_NEAR = 0.05f;

    /**
     * [DELTA v5/2026-10-14] Piso de ruido del clasificador en el dominio de la ALTURA
     * VERTICAL (ver FIX #A en edgeDeltaBlocks: dh = |dt| * sin(theta)).
     *
     * En este dominio el ruido de cuantizacion D24 es ULP*t*sin(theta)/|B| y sin(theta)
     * ~ REF/t => el ruido es ~CONSTANTE (0.0015 bloques a t=400, 0.039 a t=10000) =>
     * BASTA un piso constante (en el dominio viejo crecia con z^2 e igual no cubria el
     * lejano). El valor 0.3 cubre ademas el redondeo de interpolacion entre quads
     * COPLANARES medido (~0.25) y deja pasar los escalones de 1 bloque (1.0 - 0.3 = 0.7
     * > 0, y ademas bien por debajo del umbral 2.0).
     */
    public static final float CURV_NOISE = 0.3f;

    /**
     * [FIX #A v3 2026-10-14] Cap de DISTANCIA del gate interior (bloques): mas alla de
     * esto un pixel abarca varios bloques de la escalera voxel y sus escalones de 1 bloque
     * se ALIASAN en saltos de 4+ bloques/pixele => indistinguibles de un cumulo real
     * (limite de INFORMACION, no de formula: medido en cliente - el rojo siguiendo las
     * colinas lejanas con la reconstruccion del mundo funcionando bien). El gate interior
     * solo es confiable donde los dientes voxel estan resueltos (campo cercano: a 1920px
     * FOV70 un pixel abarca ~1.5 bloques recien a t~1200 head-on, pero a una ladera de
     * 10 grados de oblicuidad ya a t~190). La SILUETA (horizonte) NO se limita: la decide
     * el vecino cielo, no este delta. Debe coincidir con el literal 200.0 del shader
     * msaa_select.fsh (no hay canal para compartirla).
     */
    public static final float MAX_GATE_DISTANCE = 200.0f;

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
    /** [DELTA v14] Muestra la depth cruda como rampa de distancia (prueba de vida del camino). */
    public static final int DEBUG_DEPTH = 4;
    /** [DELTA v14] Muestra el RANGO de las muestras MSAA en bloques (¿difieren entre si?). */
    public static final int DEBUG_SPREAD = 5;
    /**
     * [DELTA 2026-10-14] INTEGRIDAD del snapshot: |z_vivo(sample 0, el MISMO frame) -
     * z_snapshot| en bloques. Separa "los datos del snapshot no corresponden a lo que se
     * dibuja" (amarillo/rojo => stale/desfasado) de "los datos estan bien y el problema
     * es la matematica" (azul/cian). Nota: el sample 0 esta desplazado ~0.25px del centro
     * => en pendientes rasantes espera cian (~0.5), no azul puro.
     */
    public static final int DEBUG_INTEGRITY = 6;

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
        return "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "vulkan"));
    }

    /**
     * Gate unico de la feature: flag ON + backend vulkan (con gl = no-op, camino
     * vanilla). Se lee por frame (costo ~ns) y loguea one-shot al activar.
     */
    public static boolean active() {
        // [DELTA] AA unificado: los niveles 1..3 del menu son el MISMO AA guiado por depth
        // (intensidad creciente); el detector corre siempre dentro del pass.
        boolean on = flagOn() || AaOptions.mode() != AaOptions.OFF;
        boolean effective = on && backendVulkan();

        // [DELTA v6] El log one-shot latcheaba en el ARRANQUE (antes de que la config del
        // menu cargara) => imprimia "OFF" y NUNCA imprimia los umbrales reales. Ahora se
        // latchea cuando esta realmente activo (y el OFF aparte, para no perderlo).
        if (effective) {
            if (!logged) {
                logged = true;
                if (PlaneEdgeAA.enabled()) {
                    // [DELTA PlaneEdgeAA 2026-10-14] Evitar el log enganoso: con la mascara
                    // por IDENTIDAD DE PLANO activa, este clasificador por profundidad esta
                    // DORMIDO (el shader ni lo evalua). El resolve (MSAA) y la respuesta
                    // (GAA) son los mismos: lo unico que cambio es de donde sale la mascara.
                    LOGGER.info("[DepthEdgeAA] clasificador por PROFUNDIDAD DORMIDO: la mascara la da "
                            + "PlaneEdgeAA (identidad de plano). Kill-switch: -D{}=false",
                            PlaneEdgeAA.FLAG);
                    return effective;
                }
                float[] t = edgeBlocks();
                float[] k = kernel();
                LOGGER.info(
                        "[DepthEdgeAA] activo (nivel menu={} => {}): respuesta={} | gate de profundidad={} | rampa low={} .. high={} | kernel radio={}px sigma={}px | debug={}",
                        AaOptions.mode(), AaOptions.label(AaOptions.mode()) + " / " + AaOptions.technique(AaOptions.mode()),
                        responseSelect() ? "SELECCION (dither GAA)" : "PROMEDIO (suave)",
                        gateEnabled() ? "ON (default)" : "OFF (opt-out)",
                        t[0], t[1], k[0], k[1],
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
     * [DELTA v13] Piso de ruido del clasificador (unidades de 1/dist). Override de sesion
     * -Dorganellium.render.depthEdgeAA.curvNoise=N para CALIBRAR sin recompilar: el ruido
     * (diferencias de interpolacion entre quads COPLANARES adyacentes) se amplifica con z0^2
     * igual que el piso => un piso proporcional lo cancela a toda distancia.
     */
    public static float curvNoise() {
        return parseFloatOrDefault(System.getProperty(FLAG + ".curvNoise"), CURV_NOISE);
    }

    /**
     * [DELTA v13/2026-10-14] El piso RELATIVO al gradiente (curvRel, default 0.5) existe y
     * se usa en el clasificador del camino SSAA; en el camino MSAA quedo SIN USO porque el
     * estadistico que lo necesitaba (el ajuste de plano v14) se descarto: ver
     * docs/architecture/aa-gaussian.md 12 - con el clasificador v5 el piso que mata el ruido
     * (coplanar ~ gradiente) mata tambien la senal (el gradiente INCLUYE el escalon).
     * No existe flag propio del camino MSAA: el gate esta dormido (ver gateEnabled()).
     */
    public static float curvRel() {
        return parseFloatOrDefault(System.getProperty(FLAG + ".curvRel"), CURV_REL_DEFAULT);
    }

    /**
     * [DELTA v13/2026-10-14] Respuesta del resolve MSAA en un borde APROBADO por el gate:
     *  - PROMEDIO (DEFAULT): promedia las N muestras => es el AA clasico (suave). En los
     *    bordes alpha de las hojas (cutout) entrega el blend correcto del coverage.
     *  - SELECCION (opt-in): la tecnica GAA pura. Sin un downsample que la promedie deja
     *    un DITHER POR PIXEL ENTERO => medido por el General 2026-10-14: rejilla sobre los
     *    bloques y dientes de sierra dentro de las hojas. Solo tiene sentido donde algo
     *    promedia despues (el SSAA 2x downsamplea y ahi si se ve "casi perfecto").
     * Override: -Dorganellium.render.depthEdgeAA.response=select|average.
     */
    public static boolean responseSelect() {
        return "select".equalsIgnoreCase(System.getProperty(FLAG + ".response", "average"));
    }

    /**
     * [DELTA 2026-10-14] SKIP DE CIELO del promedio consciente del cielo (default FALSE).
     * MOTIVO (MEDIDO EN CLIENTE con debug=change): con el skip ON el resolve SALTEABA TODAS
     * las muestras (MsaaDepth se leia como cielo) => counted == 0 => el promedio devolvia la
     * muestra 0 => CERO AA en toda la pantalla (R=0 G=0 B>0 = pantalla AZUL en el debug),
     * aunque la mascara encienda y las muestras MSAA sean distintas entre si.
     * Default OFF => el promedio promedia las N muestras SIEMPRE (resolve MSAA clasico).
     * Override: -Dorganellium.render.depthEdgeAA.skySkip=true (restaura el skip, que evita
     * el halo claro en las siluetas SOLO si el umbral de cielo es correcto).
     */
    public static boolean skySkip() {
        return "true".equalsIgnoreCase(System.getProperty(FLAG + ".skySkip", "false"));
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
            case AaOptions.BAJO -> radius = 1.0f;         // Bajo  (disco 3x3 px)
            case AaOptions.ALTO -> radius = 3.0f;         // Alto  (disco 7x7 px)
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
        // [DELTA v14] FIX de calibracion (bug medido en cliente 2026-10-13): antes, low >= high
        // => AMBOS defaults. Con eso, pasar SOLO -D...edgeBlocksLow=2.0 (high queda en su default
        // 1.5 => 2.0 >= 1.5) se DESCARTABA EN SILENCIO: el log imprimia low=0.5 y el A/B medIa el
        // default. Ahora low manda (es LA perilla de calibracion) y la rampa se DERIVA de el.
        if (low >= high) {
            high = low * RAMP_FACTOR;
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
            case "depth" -> DEBUG_DEPTH;
            case "spread" -> DEBUG_SPREAD;
            case "integrity", "cmp" -> DEBUG_INTEGRITY;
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
     * [DELTA v5/2026-10-14] Clasificador puro (espejo del shader): paso de depth estimado
     * en BLOQUES DE ALTURA VERTICAL desde la profundidad cruda del centro + 4 vecinos.
     *
     * FIX #A (la rejilla): la metrica VIEJA (2da diferencia de 1/dist x z^2) media en
     * LONGITUD DE RAYO = dh/sin(theta) => crecia con la distancia (medido en cliente:
     * ~2 cerca, >=8 lejos) y un escalon de 1 bloque pasaba el umbral 2.0 SOLO a distancia
     * => rejilla en vistas rasantes. La nueva: dh = |t_vecino - t0| * sin(theta), donde
     * sinTheta = componente vertical del rayo (exacto, de la camara; el shader lo deriva
     * de FogInvMVPMat/FogCameraPos). Invariante a la distancia; un plano horizontal da 0
     * EXACTO. Devuelve 0 en superficies lisas y ~= dh real en un seam. El centro cielo
     * => 0 (sin AA en el cielo; la silueta se clasifica desde el lado terreno).
     *
     * Nota: la exclusion de vecinos CIELO usa isSky() (SKY_DEPTH) mientras el shader usa
     * el umbral marginal (DepthEdgeProj.w); difieren solo en la franja de borde, donde
     * manda la silueta. Validado por simulacion en DepthEdgeAAGrazingSimulationTest.
     */
    public static float edgeDeltaBlocks(float d0, float dL, float dR, float dU, float dD,
                                        float a, float b, float sinTheta) {
        if (isSky(d0)) {
            return 0.0f;
        }

        float z0 = depthToBlocks(d0, a, b);
        if (!(z0 > 0.0f)) {
            return 0.0f;
        }

        float stepH = 0.0f;
        if (!isSky(dL)) {
            stepH = Math.max(stepH, Math.abs(depthToBlocks(dL, a, b) - z0));
        }
        if (!isSky(dR)) {
            stepH = Math.max(stepH, Math.abs(depthToBlocks(dR, a, b) - z0));
        }
        if (!isSky(dU)) {
            stepH = Math.max(stepH, Math.abs(depthToBlocks(dU, a, b) - z0));
        }
        if (!isSky(dD)) {
            stepH = Math.max(stepH, Math.abs(depthToBlocks(dD, a, b) - z0));
        }

        float dh = Math.max(0.0f, stepH * Math.abs(sinTheta) - CURV_NOISE);
        // [FIX #A v3] Cap de distancia (espejo del shader): mas alla de MAX_GATE_DISTANCE
        // los escalones voxel se aliasan (un pixel abarca varios bloques) y el delta no
        // distingue un cumulo real => se apaga. La silueta es independiente (el shader la
        // calcula aparte con el vecino cielo).
        return z0 > MAX_GATE_DISTANCE ? 0.0f : dh;
    }

    /**
     * [DELTA 2026-10-14] Gate del clasificador de profundidad: **ON por defecto**.
     *
     * El gate decide DONDE aplicar la respuesta (PROMEDIO, suave) y donde dejar el pixel
     * INTACTO (sample 0, nitido). Sin gate:
     *  - el PROMEDIO deja una banda de medio valor en CADA escalon de 1 bloque del terreno
     *    voxel (el artefacto original: "el blend del MSAA en cada seam del mesher");
     *  - la SELECCION deja un dither a escala de PIXEL ENTERO (no hay downsample que lo
     *    promedie - en SSAA lo hace el present; en MSAA no hay; el javadoc v13 lo advertia)
     *    => rejilla en los bloques y dientes de sierra dentro de las hojas (medido por el
     *    General 2026-10-14).
     * Con gate: costuras coplanares y escalones de 1 bloque => NITIDOS (regla de oro);
     * silueta + escalones de 2+ bloques + bordes alpha (hojas) => PROMEDIADOS (suaves).
     *
     * Nota: flagOn() sigue en default false (alimenta active() para el Off del menu);
     * aca la ausencia del flag significa "gate activo".
     * Opt-out: -Dorganellium.render.depthEdgeAA=false. Los modos debug (mask|delta|blur|
     * depth|spread) fuerzan el gate porque pintan con el clasificador.
     */
    public static boolean gateEnabled() {
        // [DELTA 2026-10-14] El MSAA es SIEMPRE de resolve UNIFORME: la mascara crea una
        // frontera "promediado / no promediado" que se ve como rejilla en cada costura de
        // bloque. MEDIDO EN CLIENTE: con el resolve uniforme + sin jitter "se ve perfecto".
        if (net.vulkanmod.render.aa.AaOptions.msaa()) {
            return false;
        }
        String raw = System.getProperty(FLAG);
        boolean on = raw == null || !"false".equalsIgnoreCase(raw.trim());
        return on || parseDebugMode(System.getProperty(DEBUG_FLAG, "off")) != DEBUG_OFF;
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
                                     float a, float b, float sinTheta, float low, float high) {
        // [DELTA 2026-10-14] Espejo COMPLETO del shader: realEdge = silueta || delta >= low.
        // La silueta (centro TERRENO con vecino CIelo) dispara a tope sin rampa, igual que
        // en msaa_select.fsh; sin esto el espejo mentia sobre el caso de la silueta.
        boolean silhouette = !isSky(d0) && (isSky(dL) || isSky(dR) || isSky(dU) || isSky(dD));
        if (silhouette) {
            return 1.0f;
        }
        return edgeMask(edgeDeltaBlocks(d0, dL, dR, dU, dD, a, b, sinTheta), low, high);
    }

    /** Cielo: el pixel NO se toca (mask 0); la silueta la decide el lado terreno. */
    public static boolean isSky(float depth) {
        return depth >= SKY_DEPTH;
    }
}
