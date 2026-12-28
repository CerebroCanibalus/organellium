// [DELTA] VITRINA (2026-12-19) - Module: neoforge
//
// LA VITRINA: la politica de dibujo de BLOCK ENTITIES del renderer Vulkan. Adicion grafica chica
// y propia de Organellium, inspirada en la idea de "block entities optimizadas" (no codigo, no
// marca): los BE se dibujan con el renderer de siempre (asi NO se pierden animaciones: cofres,
// shulkers, carteles y campanas siguen siendo su renderer real), pero se recortan MEJOR.
//
// QUE HACE, EN TRES PIEZAS:
//   1. CAJA FINA: el frustum test usa la caja REAL del renderer (`getRenderBoundingBox`, via el
//      hook de NeoForge `ClientHooks.isBlockEntityRendererVisible`) en vez del cubo +-1 alrededor
//      del bloque. Un cofre doble o una cama no gastan draw cuando su caja no esta en pantalla.
//   2. DISTANCIA PROPIA: el tope de distancia deja de ser el 96 cableado y es una perilla
//      (`organellium.render.be.distancia`, 16..512 bloques, default 96). El default no cambia.
//   3. SIN DUPLICADOS: los BE que piden render OFF-SCREEN (baliza, portal del End, gateway) los
//      dibuja el bucle GLOBAL de vanilla (su `globalBlockEntities`, que alimenta el mismo
//      `RenderSection.updateGlobalBlockEntities`); nuestro bucle los saltaba... al contrario: los
//      dibujaba TAMBIEN, asi que el haz de una baliza se pintaba dos veces. Ahora se saltan aqui.
//      Kill-switch: `organellium.render.be.globales=false` (vuelve al comportamiento viejo).
//
// FLAGS (archivo del jugador o -D; lo explicito manda):
//   organellium.render.be.distancia  (int, default 96; se clampa a 16..512)
//   organellium.render.be.caja       (bool, default true: caja real del renderer)
//   organellium.render.be.globales   (bool, default true: saltar los globales en nuestro bucle)
//   organellium.render.be.cache      (bool, default true: malla estatica de cofres cerrados en
//                                     VertexBuffer persistente por seccion; false = camino vivo)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.be;

import net.vulkanmod.render.culling.CullFlags;
import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] VITRINA (2026-12-19) La politica de culling de block entities del renderer Vulkan. (^_^)
 */
public final class Vitrina {

    public static final String CLAVE_DISTANCIA = "organellium.render.be.distancia";
    public static final String CLAVE_CAJA = "organellium.render.be.caja";
    public static final String CLAVE_GLOBALES = "organellium.render.be.globales";
    public static final String CLAVE_CACHE = "organellium.render.be.cache";

    /** El tope de antes (96 bloques = 16 chunks). Es el default para no cambiar nada por defecto. (o_-) */
    public static final int DISTANCIA_DEFECTO = 96;
    public static final int DISTANCIA_MIN = 16;
    public static final int DISTANCIA_MAX = 512;

    private static final int DISTANCIA = clampDistancia(OrganelliumFlags.getInt(CLAVE_DISTANCIA, DISTANCIA_DEFECTO));
    private static final boolean CAJA_FINA = OrganelliumFlags.getBoolean(CLAVE_CAJA, true);
    private static final boolean SALTAR_GLOBALES = OrganelliumFlags.getBoolean(CLAVE_GLOBALES, true);
    private static final boolean CACHE = OrganelliumFlags.getBoolean(CLAVE_CACHE, true);

    private Vitrina() {
    }

    /** La distancia de dibujo de BE en bloques (ya clampeada). (o_-) */
    public static int distancia() {
        return DISTANCIA;
    }

    /** El cuadrado de la distancia (para no hacer sqrt por block entity). (o_-) */
    public static double distanciaCuadrada() {
        // [DELTA] CULLING 2.0 F4 (2026-12-20): si hay renderer, la distancia efectiva sale de la vista. (o_-)
        int d = distanciaActual();
        return (double) d * (double) d;
    }

    /**
     * [DELTA] CULLING 2.0 F4 (2026-12-20): tope efectivo de BE derivado de la vista: factor *
     * vista en bloques, con suelo 96 y techo 512; factor <= 0 vuelve al tope fijo viejo. (o_-)
     */
    public static int distanciaEfectiva(int vistaChunks, int configurada, float factor) {
        if (factor <= 0.0f) {
            return clampDistancia(configurada);
        }
        int derivada = Math.round(vistaChunks * 16.0f * factor);
        derivada = Math.max(DISTANCIA_DEFECTO, Math.min(DISTANCIA_MAX, derivada));
        return clampDistancia(Math.max(configurada, derivada));
    }

    /** Distancia efectiva con la vista actual del renderer (o la fija si no hay renderer). (o_-) */
    public static int distanciaActual() {
        int vista = 0;
        try {
            net.vulkanmod.render.chunk.WorldRenderer wr =
                    net.vulkanmod.render.chunk.WorldRenderer.getInstance();
            if (wr != null) {
                vista = wr.getRenderDistance();
            }
        } catch (Throwable ignored) {
            vista = 0;
        }
        if (vista <= 0) {
            return distancia();
        }
        return distanciaEfectiva(vista, DISTANCIA, CullFlags.BE_VIEW_FACTOR);
    }

    /** Cuadrado del tope efectivo para la vista dada. (o_-) */
    public static double distanciaCuadrada(int vistaChunks) {
        int d = vistaChunks <= 0 ? distancia() : distanciaEfectiva(vistaChunks, DISTANCIA, CullFlags.BE_VIEW_FACTOR);
        return (double) d * (double) d;
    }

    /** Se usa la caja real del renderer para el frustum? (o_-) */
    public static boolean cajaFina() {
        return CAJA_FINA;
    }

    /** Se saltan los BE de render off-screen (los dibuja el bucle global de vanilla)? (o_-) */
    public static boolean saltarGlobales() {
        return SALTAR_GLOBALES;
    }

    /** El cache estatico de cofres cerrados esta encendido? (o_-) */
    public static boolean cacheActiva() {
        return CACHE;
    }

    /** Clampa la distancia a [16, 512]; un valor invalido cae al default. (o_-) */
    public static int clampDistancia(int v) {
        if (v <= 0) {
            return DISTANCIA_DEFECTO;
        }
        return Math.max(DISTANCIA_MIN, Math.min(DISTANCIA_MAX, v));
    }

    /**
     * El bloque esta dentro del tope de distancia? Se mide del CENTRO del bloque (+0.5) a la
     * camara, igual que hacia el codigo viejo. Funcion pura (testeable sin cliente). (o_-)
     */
    public static boolean enDistancia(double dx, double dy, double dz, int distancia) {
        double d = Math.max(1, distancia);
        return dx * dx + dy * dy + dz * dz <= d * d;
    }
}
