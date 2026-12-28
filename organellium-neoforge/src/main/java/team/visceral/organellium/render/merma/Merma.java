// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// MERMA: degradador geometrico dinamico. Este fichero es la POLITICA (sin clases de cliente ni
// de servidor) para que lo lean los dos lados: el cliente (DistanciaVista/gestor) y el servidor
// integrado (IntegratedServer/PlayerList). Las reglas:
//   - un solo mundo: el terreno lejano sale del MISMO generador (campo de densidad) a paso s
//   - el servidor solo carga el anillo cercano (`organellium.merma.cerca` chunks); el resto lo
//     dibuja MERMA en el cliente hasta la distancia pedida
//   - por defecto `auto`: MERMA se enciende cuando la vista pedida supera 32 chunks (asi las
//     medidas de vista <= 32 siguen siendo el camino de siempre). (o_-)
package team.visceral.organellium.render.merma;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.glue.config.OrganelliumFlags;

public final class Merma {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium");

    /** Lado en bloques de una tesela de MERMA (8x8 chunks). (o_-) */
    public static final int LADO = 128;
    /** Tope duro de la vista con MERMA (1024 chunks = 16384 bloques). (o_-) */
    public static final int VISTA_MAX = 1024;
    /** Vista vanilla: por debajo de este umbral manda el camino de siempre. (o_-) */
    public static final int VISTA_VANILLA = 32;
    /** Umbral de AVISO de alto consumo: por encima de 512 chunks se avisa (VRAM/CPU enormes). (o_-) */
    public static final int VISTA_AVISO = 512;

    private static final String MODO = leerModo();
    private static final boolean MODO_ON = "true".equals(MODO) || "1".equals(MODO) || "on".equals(MODO);
    private static final boolean MODO_AUTO = MODO.isBlank() || "auto".equals(MODO);

    private static final int CERCA = Math.max(4, Math.min(32,
            OrganelliumFlags.getInt("organellium.merma.cerca", 16)));

    private static volatile int solicitada = 0;
    private static volatile boolean activa = MODO_ON;
    private static volatile boolean avisado = false;
    private static volatile boolean avisadoAlto = false;

    private Merma() {
    }

    private static String leerModo() {
        try {
            String v = OrganelliumFlags.get("organellium.merma");
            if (v == null) {
                return "";
            }
            return v.trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Actualiza la vista pedida por el cliente y re-evalua si MERMA esta activo. Se llama desde
     * DistanciaVista.forzar y DistanciaVistaTick (una vez por tick). (o_-)
     */
    public static void actualizarSolicitada(int chunks) {
        actualizarSolicitada(chunks, true);
    }

    /**
     * [DELTA] MERMA (2026-12-23) OPCIONES: `mundoLocal` es false cuando el cliente esta conectado
     * a un servidor remoto. En multijugador MANDA EL SERVIDOR: la opcion del cliente no enciende
     * MERMA (asi el paquete de informacion del cliente no se recorta al anillo cercano y la vista
     * que llega es la que el servidor decida servir). (o_-)
     */
    public static void actualizarSolicitada(int chunks, boolean mundoLocal) {
        int v = Math.max(0, chunks);
        solicitada = v;
        boolean nueva = debeActivar(mundoLocal, MODO_AUTO, MODO_ON, v);
        if (nueva != activa) {
            activa = nueva;
        }
        if (activa && !avisado) {
            avisado = true;
            LOGGER.info("[merma] activo modo={} vista_solicitada={} cerca={} chunks lado={} bloques",
                    MODO.isBlank() ? "auto" : MODO, v, CERCA, LADO);
        }
        // [DELTA] MERMA (2026-12-23) item 1024: AVISO al pasar el umbral de 512 chunks. (o_-)
        if (!activa) {
            avisadoAlto = false;
        } else if (v > VISTA_AVISO && !avisadoAlto) {
            avisadoAlto = true;
            LOGGER.warn("[merma] vista {} chunks supera {}: el terreno lejano puede consumir "
                    + "muchisimos recursos (memoria, CPU y VRAM)", v, VISTA_AVISO);
        }
    }

    /**
     * [DELTA] MERMA (2026-12-23) OPCIONES: regla PURA de encendido (para el menu y sus pruebas):
     * sin mundo local (servidor remoto) nunca se enciende; en mundo local manda el modo (`on` o
     * `auto` con vista > 32 chunks). (o_-)
     */
    public static boolean debeActivar(boolean mundoLocal, boolean modoAuto, boolean modoOn, int chunks) {
        return mundoLocal && (modoOn || (modoAuto && chunks > VISTA_VANILLA));
    }

    /** true si MERMA debe dibujar el terreno lejano. (o_-) */
    public static boolean activa() {
        return activa;
    }

    /** Vista pedida por el cliente en chunks (la que forzo DistanciaVista/harness). (o_-) */
    public static int solicitada() {
        return solicitada;
    }

    /** Radio en chunks que el servidor integrado carga con MERMA activo. (o_-) */
    public static int cerca() {
        return CERCA;
    }

    /**
     * [DELTA] MERMA (2026-12-23) HOTFIX: true si una vista pedida pertenece al camino de MERMA
     * (modo on, o auto con vista > 32), SIN depender de `activa()`. `activa` solo se enciende
     * cuando ya hay jugador dentro del mundo, y el servidor integrado lee la vista en su PRIMER
     * tick (antes del login). Medido 23-12 en SKLauncher: con `render.distancia=124` aplicado en
     * el menu, el servidor arranco con vista 124 durante 5 s, `ChunkTaskPriorityQueue.submit`
     * revento 18.704 veces (Index 55/56 fuera de 46 = PRIORITY_LEVEL_COUNT), log de 41 MB y la
     * maquina se colgo. (x_x)
     */
    public static boolean lejos(int pedido) {
        return debeActivar(true, MODO_AUTO, MODO_ON, pedido);
    }

    /**
     * Clamp del lado servidor: con MERMA el servidor NO carga 128 chunks (eso seria el heap de
     * vanilla otra vez); carga solo el anillo cercano y el resto lo pone el cliente. Usa `lejos`
     * (intencion) y no `activa()` (ver HOTFIX arriba). (o_-)
     */
    public static int limitarServidor(int pedido) {
        if (!lejos(pedido)) {
            return pedido;
        }
        return Math.max(2, Math.min(pedido, CERCA));
    }

    /**
     * Paso inmediatamente mas fino de `paso` (4->2, 8->4, 16->8, 32->16, 64->32, 128->64), o -1
     * si no tiene. Lo usa la transicion espacial entre bandas: la tesela gruesa guarda/dibuja
     * tambien su malla fina mientras intersecta la banda de mezcla. (o_-)
     */
    public static int pasoAnterior(int paso) {
        switch (paso) {
            case 4 -> {
                return 2;
            }
            case 8 -> {
                return 4;
            }
            case 16 -> {
                return 8;
            }
            case 32 -> {
                return 16;
            }
            case 64 -> {
                return 32;
            }
            case 128 -> {
                return 64;
            }
            default -> {
                return -1;
            }
        }
    }

    /**
     * Umbral de salida (bloques) de un paso: distancia a la que `pasoPara` deja de mantener
     * `paso` al alejarse (el techo de la histeresis: 384/768/1280/2560/5120/10240 x 1.12).
     * -1 si no tiene siguiente paso. Lo usa el crossfade entre bandas del gestor. (o_-)
     */
    public static double umbralSalida(int paso) {
        switch (paso) {
            case 2 -> {
                return 384.0 * 1.12;
            }
            case 4 -> {
                return 768.0 * 1.12;
            }
            case 8 -> {
                return 1280.0 * 1.12;
            }
            case 16 -> {
                return 2560.0 * 1.12;
            }
            case 32 -> {
                return 5120.0 * 1.12;
            }
            case 64 -> {
                return 10240.0 * 1.12;
            }
            default -> {
                return -1.0;
            }
        }
    }

    /** Distancia efectiva para la niebla/proyeccion del cliente (chunks). (o_-) */
    public static int distanciaCliente(int efectiva, int pedida) {
        if (!activa()) {
            return efectiva;
        }
        return Math.max(efectiva, Math.min(VISTA_MAX, Math.max(0, pedida)));
    }

    /**
     * Paso geometrico s (bloques por celda) segun la distancia al centro de la tesela. Bandas:
     * <=384 s=2, <=768 s=4, <=1280 s=8, <=2560 s=16, <=5120 s=32, <=10240 s=64, resto s=128.
     * Las bandas 32/64/128 son las que sostienen la vista de hasta 1024 chunks (16.384 bloques)
     * sin inflar la arena. Con histeresis: si el paso actual sigue siendo valido con +-12 % de
     * margen, no se regenera la tesela. (o_-)
     */
    public static int pasoPara(double distancia, int pasoActual) {
        int natural;
        if (distancia <= 384.0) {
            natural = 2;
        } else if (distancia <= 768.0) {
            natural = 4;
        } else if (distancia <= 1280.0) {
            natural = 8;
        } else if (distancia <= 2560.0) {
            natural = 16;
        } else if (distancia <= 5120.0) {
            natural = 32;
        } else if (distancia <= 10240.0) {
            natural = 64;
        } else {
            natural = 128;
        }
        if (pasoActual <= 0 || pasoActual == natural) {
            return natural;
        }
        double piso;
        double techo;
        switch (pasoActual) {
            case 2 -> {
                piso = 0.0;
                techo = 384.0 * 1.12;
            }
            case 4 -> {
                piso = 384.0 * 0.88;
                techo = 768.0 * 1.12;
            }
            case 8 -> {
                piso = 768.0 * 0.88;
                techo = 1280.0 * 1.12;
            }
            case 16 -> {
                piso = 1280.0 * 0.88;
                techo = 2560.0 * 1.12;
            }
            case 32 -> {
                piso = 2560.0 * 0.88;
                techo = 5120.0 * 1.12;
            }
            case 64 -> {
                piso = 5120.0 * 0.88;
                techo = 10240.0 * 1.12;
            }
            case 128 -> {
                piso = 10240.0 * 0.88;
                techo = Double.MAX_VALUE;
            }
            default -> {
                return natural;
            }
        }
        if (distancia >= piso && distancia <= techo) {
            return pasoActual;
        }
        return natural;
    }

    /**
     * Ancho (bloques) de la banda de fade-out de la malla de la banda anterior. La banda empieza
     * EXACTAMENTE en el umbral de salida (donde el gestor cambia de paso), asi que la fraccion
     * desvanecida vale 0 en el instante del cambio (antes la banda arrancaba 24 bloques antes y
     * al cambiar de paso se descartaba de golpe ~30 % de los fragmentos: pop).
     * [DELTA] MERMA (2026-12-24): 56 -> 96. La tesela mide 128 bloques (radio ~90): con una banda
     * mas corta que ese radio, al cambiar una tesela de paso sus fragmentos lejanos ya estaban
     * fuera del fade mientras la tesela vecina (aun fina) seguia mostrando detalle => costura
     * visible en la frontera de teselas. Con 96 (>= radio) el desvanecido cubre todo el ancho de
     * la tesela y la costura desaparece. (o_-)
     */
    public static final double BANDA_FADE_VIEJO = 96.0;

    /**
     * [DELTA] MERMA (2026-12-24) LAGAZOS: decide si toca (re)hacer la foto del anillo cercano.
     * Se saca aqui para poder probarla sin cliente. Primera vez: espera a que la carga de chunks
     * se calme (>= 3 muestras estables de 16 frames y > 64 chunks) en vez de fotografiar los
     * primeros 4 chunks; por crecimiento: solo si el conteo sube >= 25 %, la carga lleva >= 6
     * muestras estable y ha pasado el cooldown (240 frames). Medido al entrar (23-12, cerca=24):
     * antes v=1, 2 y 4 en 10 s, cada una con `marcarCostura` y teselas rehechas; ahora una. (o_-)
     */
    public static boolean tocaFoto(boolean hayMapa, boolean movido, int estableConteo,
                                   int ultimoConteo, int conteoSnapshot, long framesUltima) {
        if (movido) {
            return true;
        }
        if (!hayMapa) {
            return estableConteo >= 3 && ultimoConteo >= 64;
        }
        return estableConteo >= 6 && conteoSnapshot > 0
                && ultimoConteo >= conteoSnapshot * 5 / 4 && framesUltima >= 240;
    }

    /**
     * Fraccion (0..1) de fragmentos que se descartan por dither de la malla vieja a `dist`
     * bloques, con umbral de cambio `umbral`: smoothstep(umbral, umbral + BANDA_FADE_VIEJO, dist).
     * Espejo exacto del shader (`lod_tex.fsh`, banda invertida). (o_-)
     */
    public static double fraccionFadeViejo(double umbral, double dist) {
        double t = (dist - umbral) / BANDA_FADE_VIEJO;
        if (t <= 0.0) {
            return 0.0;
        }
        if (t >= 1.0) {
            return 1.0;
        }
        return t * t * (3.0 - 2.0 * t); // (o_-)
    }

    /**
     * [DELTA] MERMA (2026-12-24) APARICION: duracion del fade-in con dither de una tesela nueva.
     * Espejo de `RenderSection.FADE_DURATION_NANOS` (400 ms): los chunks vanilla aparecen con
     * el mismo patron (Bayer 4x4, `terrain_fade.fsh`) y asi MERMA se ve igual que ellos. (o_-)
     */
    public static final long FADE_APARICION_NS = 400_000_000L;

    /**
     * Alpha de aparicion (0..1) de una tesela recien subida a `edadNs` de su subida. 0 = ya
     * visible sin animacion (edad <= 0 o >= duracion). El shader descarta si el alpha <= el
     * umbral Bayer de la pantalla (mismo contrato que el fade de chunks de vanilla). (o_-)
     */
    public static float alphaAparicion(long edadNs) {
        if (edadNs <= 0L || edadNs >= FADE_APARICION_NS) {
            return 0.0f; // (o_-)
        }
        return Math.max(0.004f, (float) edadNs / (float) FADE_APARICION_NS); // (o_-)
    }

    /**
     * [DELTA] MERMA (2026-12-24) ZOOM: la "lupa" del catalejo. El FOV del catalejo es 0.1x, asi
     * que el paso geometrico que valia a 800 bloques se queda grueso con el zoom: dentro del cono
     * de vision (frustum actual) y hasta ZOOM_ALCANCE bloques se teje con el paso que toca a la
     * distancia dividida por el factor. Fuera del cono/alcance manda la politica normal. (o_-)
     */
    public static final double ZOOM_FACTOR = 8.0;
    /** Factor crudo (fovBase/fovEfectivo) a partir del cual se enciende la lupa. (o_-) */
    public static final double ZOOM_ENTRADA = 1.8;
    /** Factor crudo por debajo del cual se apaga (histeresis; el tickFov de vanilla tarda ~5 ticks). (o_-) */
    public static final double ZOOM_SALIDA = 1.35;
    /** Radio en bloques de la lupa: mas alla el cono estrecho costaria cuadratico en teselas. (o_-) */
    public static final double ZOOM_ALCANCE = 1024.0;

    /** Factor de zoom crudo (fovBase / fovEfectivo), acotado a [1, 16]. (o_-) */
    public static double factorCrudo(double fovBase, double fovEfectivo) {
        if (fovBase <= 0.0 || fovEfectivo <= 0.01) {
            return 1.0; // (o_-)
        }
        return Math.max(1.0, Math.min(16.0, fovBase / fovEfectivo)); // (o_-)
    }

    /**
     * Escalon de zoom con histeresis: ZOOM_FACTOR mientras esta encendido, 1.0 si no. Un solo
     * escalon (no potencias de 2) para no encadenar re-tejidos mientras el tickFov de vanilla
     * interpola al apretar/soltar el catalejo. (o_-)
     */
    public static double factorZoom(boolean estabaEnZoom, double crudo) {
        boolean ahora = estabaEnZoom ? crudo >= ZOOM_SALIDA : crudo >= ZOOM_ENTRADA;
        return ahora ? ZOOM_FACTOR : 1.0; // (o_-)
    }

    /** Paso afinado por zoom: `pasoPara` a la distancia reducida; -1 si no hay zoom. (o_-) */
    public static int pasoParaZoom(double distancia, double factorZoom) {
        if (factorZoom <= 1.0) {
            return -1; // (o_-)
        }
        return pasoPara(distancia / factorZoom, 0); // (o_-)
    }

    /**
     * [DELTA] MERMA (2026-12-24) NIVEL INTERMEDIO: paso provisional (mas grueso, barato) para
     * tapar una tesela SIN malla mientras se teje el paso de calidad: 2 -> 4 y 4 -> 8 (4x menos
     * celdas y 4x menos geometria => ~25-50 ms en vez de 100-200 ms). -1 si el paso no es de
     * calidad (los lejanos ya tienen el degradado normal al lado). (o_-)
     */
    public static int pasoProvisional(int paso) {
        return switch (paso) {
            case 2 -> 4;
            case 4 -> 8;
            default -> -1; // (o_-)
        };
    }

    /**
     * [DELTA] MERMA (2026-12-24) ORDEN: prioridad de una solicitud en la cola del trabajador
     * (menor = antes). Primero lo que esta en el frustum, luego lo mas cercano a la camara: asi
     * la vista se llena de dentro hacia fuera y no se gasta el unico hilo en lo que no se ve.
     * La distancia va en centimetros y ocupa los bits bajos. (o_-)
     */
    public static long prioridad(boolean enFrustum, double distCentro) {
        long d = (long) (Math.min(Math.max(distCentro, 0.0), 1.0e9) * 100.0);
        return (enFrustum ? 0L : (1L << 40)) + d; // (o_-)
    }

    /** Clave estable de tesela (la misma que usa el gestor y la cobertura del culling). (o_-) */
    public static long claveTesela(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }
}
