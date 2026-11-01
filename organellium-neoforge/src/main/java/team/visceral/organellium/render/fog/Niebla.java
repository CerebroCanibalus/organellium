// [DELTA] (2026-10-30) - Module: neoforge
//
// EL DUENO UNICO DE LA NIEBLA. Ver docs/plans/niebla-gpu.md.
//
// QUE ES: la niebla del juego CON SUS NUMEROS, en un SOLO sitio. Antes habia TRES nieblas (el
// terreno, el LOD y el camino GL) con tres curvas, y la banda de vanilla (4..64 bloques) coexistia
// con la del LOD (0,60 x el borde de los chunks) => dos nieblas segun el estado del LOD.
//
// QUE PUBLICA (todo lo que el shader necesita, y nada mas):
//   - la BANDA:      `inicio` (donde empieza la niebla) y `fin` (donde acaba el mundo visible).
//   - la EXTINCION:  `sigma` (lo densa que es, 1/bloque).
//   - la ALTURA:     `H` (la escala de la caida por altura: el efecto "ominoso", los valles se
//                    llenan y las cimas asoman).
//   - el AIRE:       rgb (el color de la niebla: el de vanilla, oscurecido por el dial de ominouso).
//
// EL MODELO (el MISMO en el shader y en la sonda: dos formulas = dos sitios donde equivocarse):
//   factor(d) = 1 - exp(-sigma * max(0, d - inicio))
//   sigma(y)  = sigma * exp(-(y - yOjos) / H)
//
// POR QUE NO EL SMOOTHSTEP DE VANILLA: el suyo SATURA en 1 al final de la banda. Con el LOD
// delante (que llega mas alla de la vista de chunks) eso tapaba el LOD entero: la banda era
// [0,60Â·borde, fin_del_LOD] y el terreno se disolvia al 7 % en su borde => el corte se veia
// nitido. Este perfil NO satura: llega al 99 % en `fin` y sigue creciendo despues => el terreno
// se disuelve DE VERDAD y el LOD se ve (hundido en la bruma, no tapado).
//
// LA CAIDA POR ALTURA ES RELATIVA A LA CAMARA (no al terreno): es lo que produce el efecto
// "ominoso" sin necesitar el heightmap, y hace que al subir a un monte la niebla se adelgaze.
//
// DUENO: este archivo. Los consumidores (el evento, el LOD y el pase de pantalla completa) SOLO
// LEEN.
package team.visceral.organellium.render.fog;

import team.visceral.organellium.Organellium;

/**
 * [DELTA] (2026-10-30) El dueno unico de la niebla.
 *
 * <p>Se actualiza UNA vez por frame (desde {@code NieblaEvento}, en {@code AFTER_SKY}) y lo leen
 * los tres consumidores: el evento (la niebla por shader), el LOD (los uniforms) y el pase de
 * pantalla completa (la niebla en la GPU).</p>
 */
public final class Niebla {

    // ------------------------------------------------------------------ los dials

    /** La sonda: una linea por segundo con los numeros del frame. */
    public static final String FLAG_SONDA = "organellium.fog.sonda";

    /** El pase de pantalla completa (F2): la niebla evaluada en la GPU. */
    public static final String FLAG_PAS = "organellium.fog.pas";

    /**
     * [DELTA] (2026-10-30) Donde empieza la niebla, como fraccion de la distancia de vista.
     *
     * <p><b>0,70 ES LA COSTURA, NO UN GUSTO.</b> La banda tiene que empezar donde acaba el terreno
     * REAL (la frontera medida con `ChunkSource.hasChunk`, landmine 56) porque ahi es donde el LOD
     * toma el relevo: MEDIDO 31-10, `inicio = 0,7 x vista` = <b>179 bloques</b> contra una frontera
     * medida de <b>181-183</b>, y la captura (`a5g`) sale con el cerca limpio, el fondo disuelto y
     * <b>sin escalon de color en el borde</b>.</p>
     *
     * <p><b>POR QUE NO 0,18</b> (que es lo que habia): con la banda a 26 bloques la niebla se come
     * el paisaje entero y el LOD queda nitido al lado de unos chunks blanqueados, que es el corte
     * que se ve (`a5f`: "lava todo el paisaje"). Con 0,55 (el valor anterior a ese) la banda
     * empezaba al 55 % y a 8 chunks NO SE VEIA NADA.</p>
     *
     * <p><b>EL PRECIO</b>: con 0,70 no hay niebla cerca del jugador, asi que la LUZ que la niebla
     * irradia (N3-SIMPLE, peso `densidad x T`) solo se ve en la banda lejana. Es el intercambio
     * medido: o niebla cercana que lava el campo, o costura sin escalon. Hoy manda la costura
     * (landmine 70); el dial sigue ahi para volver. (o_-)</p>
     */
    private static final float DEFAULT_INICIO = 0.70f;

    /** La escala de la caida por altura, en bloques. 0 = sin caida. */
    private static final float DEFAULT_ALTURA = 16.0f;

    /** Cuanto de "ominoso" (0 = el aire de vanilla, 1 = muy oscuro y frio). */
    private static final float DEFAULT_OMINOSO = 0.35f;

    /** El factor que hace que la niebla llegue al 99 % justo en `fin`. */
    static final float ALFA = 4.6f;

    // ------------------------------------------------------------------ el estado

    private static volatile float vista;      // V: la distancia de vista, en bloques
    private static volatile float borde;      // donde empiezan los chunks reales (el borde del LOD)
    private static volatile float inicio;    // donde empieza la niebla
    private static volatile float fin;       // donde acaba el mundo visible
    private static volatile float sigma;     // la extincion (1/bloque)
    private static volatile float altura;    // H: la escala de la caida por altura
    private static volatile float ojos;      // la altura de la camara (el nivel del "aire")
    private static volatile float aireR = 1.0f;
    private static volatile float aireG = 1.0f;
    private static volatile float aireB = 1.0f;
    private static volatile boolean valida;

    private Niebla() {
    }

    // ------------------------------------------------------------------ la actualizaciÃ³n

    /**
     * [DELTA] (2026-10-30) Recalcula TODO. La llama el evento {@code AFTER_SKY}, una vez por frame.
     *
     * <p>Es el UNICO sitio donde se calculan los numeros: el evento, el LOD y el pase los leen.
     * Si otro calcula su propia banda, la costura vuelve (la trampa 39, la misma familia).</p>
     *
     * @param camY        la altura de la camara (el nivel del aire)
     * @param v           la distancia de vista, en bloques
     * @param bordeBloques donde empiezan los chunks reales (el borde del LOD); 0 = no hay LOD
     * @param finBloques  donde acaba el mundo visible (la extension real del LOD); 0 = no hay LOD
     * @param r,g,b       el color de niebla de vanilla del frame (el aire)
     */
    public static void actualizar(double camY, float v, float bordeBloques, float finBloques,
                                  float r, float g, float b) {
        float inicioFrac = dialInicio();
        float h = dialAltura();

        vista = v;
        ojos = (float) camY;
        borde = bordeBloques;

        float desde = v * inicioFrac;
        // El mundo acaba donde acaba la geometria. Sin LOD, un poco mas alla de la vista: si no,
        // la niebla termina en la misma linea que el terreno y se ve el corte.
        float finReal = finBloques > desde ? finBloques : v * 1.35f;
        if (finReal <= desde + 32.0f) {
            finReal = desde + 32.0f;
        }
        fin = finReal;
        inicio = desde;

        // La extincion: la que lleva la niebla al 99 % justo en `fin`. ASI la niebla y el LOD
        // mueren en el MISMO sitio (el borde exterior del LOD queda al 99 % de niebla: sin corte).
        sigma = ALFA / Math.max(1.0f, finReal - desde);

        altura = h;

        // El aire: el color de vanilla, oscurecido y enfriado por el dial de "ominoso".
        float om = dialOminoso();
        float k = 1.0f - 0.50f * om;
        aireR = r * k;
        aireG = g * k;
        aireB = b * (1.0f - 0.32f * om);

        valida = v > 0.0f;
    }

    /**
     * [DELTA] (2026-10-30) La banda del LOD mientras el motor de la niebla esta APAGADO.
     *
     * <p>Es la de antes (0,60 x el borde de los chunks): la banda tiene que CONTAINNER el corte
     * del terreno, si no el terreno se apaga con un corte nitido contra el LOD. Con el motor
     * encendido, la banda del LOD es INERTE (la aplica el pase de pantalla completa, que ya
     * cubre el LOD): si no, habria DOS nieblas.</p>
     */
    public static float bandaLodDesde() {
        if (pasActivo()) {
            // Banda inerte: el factor del shader tiene que salir 0 (y no un NaN de un smoothstep
            // con los bordes iguales: `writeFogUniforms` descarta los valores no validos).
            return 1.0e30f;
        }
        return borde * 0.60f;
    }

    /** La banda del LOD mientras el motor esta apagado (o INERTE si esta encendido). */
    public static float bandaLodHasta() {
        if (pasActivo()) {
            return 2.0e30f;
        }
        return fin;
    }

    // ------------------------------------------------------------------ el perfil

    /**
     * [DELTA] (2026-10-30) La profundidad optica acumulada desde la camara hasta una distancia
     * {@code L}, por un rayo cuya componente vertical es {@code dirY} (bloques por bloque).
     *
     * <p>ES LA MISMA FORMULA que la del shader ({@code niebla.fsh}, {@code tauHasta}): la integral
     * de {@code sigma(y) = sigma0·exp(-(y-y0)/H)} a lo largo del rayo. Dos formulas = dos sitios
     * donde equivocarse.</p>
     */
    private static double tauHasta(double l, double dirY) {
        if (l <= 0.0) {
            return 0.0;
        }
        double h = altura;
        double s = sigma;
        if (h <= 0.0) {
            return s * l;                                  // sin caida por altura
        }
        double k = dirY / h;
        if (Math.abs(k) < 1.0e-5) {
            return s * l;                                  // rayo horizontal
        }
        return s * (1.0 - Math.exp(-k * l)) / k;
    }

    /**
     * [DELTA] (2026-10-30) El factor de niebla en un punto (0 = nada de niebla, 1 = niebla
     * total). Es la MISMA formula que el shader: la sonda mide lo que se dibuja.
     *
     * @param distancia la distancia al punto, en bloques
     * @param dirY      la componente vertical de la direccion del rayo (0 = horizontal)
     */
    public static float perfil(float distancia, float dirY) {
        if (!valida) {
            return 0.0f;
        }
        double tau = tauHasta(distancia, dirY) - tauHasta(inicio, dirY);
        if (tau <= 0.0) {
            return 0.0f;
        }
        return (float) (1.0 - Math.exp(-tau));
    }

    /** El factor a la distancia de la vista, con un rayo horizontal (la silueta del terreno). */
    public static float perfilEnLaVista() {
        return perfil(vista, 0.0f);
    }

    // ------------------------------------------------------------------ los lectores

    public static float vista() {
        return vista;
    }

    public static float inicio() {
        return inicio;
    }

    public static float fin() {
        return fin;
    }

    public static float sigma() {
        return sigma;
    }

    public static float altura() {
        return altura;
    }

    public static float ojos() {
        return ojos;
    }

    public static float aireR() {
        return aireR;
    }

    public static float aireG() {
        return aireG;
    }

    public static float aireB() {
        return aireB;
    }

    public static boolean valida() {
        return valida;
    }

    /**
     * [DELTA] (2026-10-30) El motor de la niebla (el pase de pantalla completa) esta encendido?
     *
     * <p>El **system property PISA** la opcion del jugador (para el A/B y los gametests): si esta
     * presente, manda; si no, manda el menu. Con el motor apagado, la niebla es **la de vanilla,
     * exacta**.</p>
     *
     * <p><b>OJO: el pase es SOLO del backend VULKAN</b> (es un render pass de Vulkan). Con el
     * backend GL el motor NO puede encenderse: si se encendiera, la niebla por shader se apagaria
     * (el `RenderFog`) y el pase no correria => <b>el juego se quedaria SIN NIEBLA</b>. Por eso aqui
     * el backend decide.</p>
     */
    public static boolean pasActivo() {
        if (!backendVulkan()) {
            return false;
        }
        String sys = System.getProperty(FLAG_PAS);
        if (sys != null) {
            return !"false".equalsIgnoreCase(sys.trim());
        }
        try {
            return Organellium.options().quality.fogGpu;
        } catch (Throwable t) {
            return false;
        }
    }

    /** El backend efectivo (el mismo patron que `VulkanDynLightFeed`). */
    private static boolean backendVulkan() {
        return "vulkan".equalsIgnoreCase(
                System.getProperty("organellium.render.backend", "gl"));
    }

    /** La sonda esta encendida? (F0) */
    public static boolean sondaActiva() {
        return Boolean.getBoolean(FLAG_SONDA);
    }

    // ------------------------------------------------------------------ los dials (lectura)

    /**
     * [DELTA] (2026-10-30) Los dials: primero el system property (desarrollo y A/B), luego el
     * archivo del jugador ({@code organellium-options.json}), y si no hay ninguno, el default.
     *
     * <p>El try/catch del archivo NO es un adorno: {@code Organellium.options()} LEEl el archivo
     * del jugador y lo ESCRIBE si no existe, y en un test eso es un efecto lateral. Con el
     * default, la clase se puede testear sin tocar el disco del jugador.</p>
     */
    private static float dialInicio() {
        String v = System.getProperty("organellium.fog.inicio");
        if (v != null) {
            try {
                return clamp01(Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        try {
            return Organellium.options().quality.fogStart;
        } catch (Throwable t) {
            return DEFAULT_INICIO;
        }
    }

    private static float dialAltura() {
        String v = System.getProperty("organellium.fog.altura");
        if (v != null) {
            try {
                return Math.max(0.0f, Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        try {
            return Organellium.options().quality.fogHeight;
        } catch (Throwable t) {
            return DEFAULT_ALTURA;
        }
    }

    private static float dialOminoso() {
        String v = System.getProperty("organellium.fog.ominoso");
        if (v != null) {
            try {
                return clamp01(Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        try {
            return Organellium.options().quality.fogOminous;
        } catch (Throwable t) {
            return DEFAULT_OMINOSO;
        }
    }

    private static float clamp01(float v) {
        return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
    }

    // ------------------------------------------------------------------ la sonda (F0)

    private static long ultimoLog;

    /**
     * [DELTA] (2026-10-30) F0: la sonda. Una linea por segundo con los NUMEROS del frame.
     *
     * <p>Sin esto, "la niebla esta densa" es una opinion; con esto es un numero por frame. Y el
     * numero es el que decide la puerta de cada fase.</p>
     */
    public static void sondear() {
        if (!sondaActiva()) {
            return;
        }
        long ahora = System.currentTimeMillis();
        if (ahora - ultimoLog < 1000L) {
            return;
        }
        ultimoLog = ahora;
        Organellium.logger().info(
                "[niebla] vista={} inicio={} fin={} sigma={} altura={} factor@vista={} factor@fin={}"
                        + " aire=({}) pas={}",
                (int) vista, (int) inicio, (int) fin, sigma, altura,
                String.format("%.3f", perfilEnLaVista()),
                String.format("%.3f", perfil(fin, 0.0f)),
                String.format("%.2f/%.2f/%.2f", aireR, aireG, aireB),
                pasActivo());
    }

}
