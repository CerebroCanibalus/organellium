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

import team.visceral.organellium.common.util.Backend;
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

    /**
     * [DELTA] (2026-11-01) EL PERFIL DEL CIELO: el seno de la elevacion al que el cielo queda
     * limpio. 0,5 = el cielo se ve limpio a unos 30 grados (el look del FOG_SKY de vanilla).
     */
    private static final float DEFAULT_CIELO = 1.0f;

    /** [DELTA] (2026-11-01) El perfil del cielo (lo que escribe `dialCielo`). */
    private static float cielo = DEFAULT_CIELO;

    /**
     * [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS (fase 2). 0 = el perfil viejo.
     * El default de D1 es el de la niebla de altura: con la camara 20 bloques por encima del suelo
     * (H = 16) el factor en la camara es exp2(-1,25) = 0,42 => en la banda [79,144] la niebla
     * extra es 0,42 * 0,01 * 65 = 0,27 de profundidad optica (T = 0,83): un velo, no un muro.
     */
    private static final float DEFAULT_DENSIDAD = 0.05f;
    private static final float DEFAULT_DENSIDAD2 = 0.0f;

    /** [DELTA] (2026-11-01) La densidad de la capa de la CAPA (la base = el suelo). */
    private static float densidad = DEFAULT_DENSIDAD;

    /** [DELTA] (2026-11-01) La densidad de la capa del OJO (la base = la camara). */
    private static float densidad2 = DEFAULT_DENSIDAD2;

    /** Cuanto de "ominoso" (0 = el aire de vanilla, 1 = muy oscuro y frio). */
    private static final float DEFAULT_OMINOSO = 0.35f;

    /**
     * [DELTA] (2026-10-30) La referencia de la caida por altura: false = el OJO (el muro de niebla
     * sale al borde de la vista: el look de 1.6), true = la CAPA (el mar de niebla en el valle).
     *
     * <p>**DEFAULT = la CAPA** (decision del General, 30-10: "mar de niebla quedaria interesante").
     * El ojo queda como la otra variante (el dial), no como el default.</p>
     */
    private static final boolean DEFAULT_CAPA = true;

    /** El factor que hace que la niebla llegue al 99 % justo en `fin`. */
    static final float ALFA = 4.6f;

    // ------------------------------------------------------------------ el estado

    private static volatile float vista;      // V: la distancia de vista, en bloques
    private static volatile float borde;      // donde empiezan los chunks reales (el borde del LOD)
    private static volatile float inicio;    // donde empieza la niebla
    private static volatile float fin;       // donde acaba el mundo visible
    private static volatile float sigma;     // la extincion (1/bloque) EN EL OJO (la que ve el shader)
    private static volatile float altura;    // H: la escala de la caida por altura
    private static volatile float ojos;      // la altura de la camara (el nivel del "aire")
    /**
     * [DELTA] (2026-10-30) LA CAPA DE NIEBLA: la ALTITUD DEL MUNDO donde la niebla es densa (el
     * suelo bajo la camara). NO es el ojo: con la referencia en el ojo, la caida por altura era un
     * artefacto de la altura de la camara y no una capa (ver `actualizar`).
     */
    private static volatile double capa;
    /**
     * [DELTA] (2026-10-30) LA REFERENCIA DE LA CAIDA POR ALTURA: el OJO (la niebla te sigue a ti)
     * o la CAPA (el suelo: una capa de niebla en el valle). Son dos looks distintos (ver el dial).
     */
    private static volatile float ref;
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
                                  double suelo, float r, float g, float b) {
        float inicioFrac = dialInicio();
        float h = dialAltura();
        // [DELTA] (2026-11-01) EL PERFIL DEL CIELO (el dial del corte del horizonte).
        cielo = dialCielo();
        // [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS (fase 2): 0 = el perfil viejo.
        densidad = dialDensidad("organellium.fog.densidad", DEFAULT_DENSIDAD);
        densidad2 = dialDensidad("organellium.fog.densidad2", DEFAULT_DENSIDAD2);

        // [DELTA] (2026-11-01) FASE 3: EL SOL (el del motor: `SunDirectional`, el mismo que usa
        // el terreno => la niebla brilla hacia EL sol). Sin cliente (los tests) => mediodia.
        long dia = 6000L;
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                dia = mc.level.getDayTime();
            }
        } catch (Throwable ignored) {
            // sin cliente => el mediodia de ejemplo
        }
        float angSol = team.visceral.organellium.render.chunk.shader.SunDirectional.angleRad(dia);
        team.visceral.organellium.render.chunk.shader.SunDirectional.dir(angSol, SOL_DIR);
        team.visceral.organellium.render.chunk.shader.SunDirectional.color(angSol, SOL_COL);
        fuerzaSol = team.visceral.organellium.render.chunk.shader.SunDirectional.strength(angSol) * dialSol();

        vista = v;
        ojos = (float) camY;
        borde = bordeBloques;

        // [DELTA] (2026-11-01) LA BANDA: **[f*V, V]**, con **UNA SOLA CANTIDAD V = la vista**.
        //
        // POR QUE V Y NO EL FIN DEL LOD (el General: "si activas LOD, empieza desde el final del
        // LOD; si desactivas LOD, desde los chunks visibles"): el final del LOD SOLO vale si el
        // LOD esta DIBUJANDO (su geometria sigue hasta alla). MEDIDO 01-11 con el LOD en rewrite
        // (`[lod] ... verts=0 ... (nada que dibujar)`): el LOD no dibujaba nada pero su fin seguia
        // valiendo 512 => la banda caia en [282, 512] => **donde no hay geometria** => con el view
        // distance bajo **no se veia NADA de niebla** (lo reporto el General). La niebla tiene que
        // depender de la geometria que EXISTE, no de la que deberia existir.
        //
        // Y EL BORDE DEL LOD lo tapa SU PROPIA niebla (`LodRenderer.nieblaDesde/nieblaHasta`), que
        // es de otro subsistema (el LOD se dibuja aparte). La solucion de verdad seria dibujar el
        // LOD DESPUES de la niebla (el escalon 2-3 del plan multipass).
        float finGeo = v;
        float desde = finGeo * inicioFrac;
        float finReal = finGeo;
        if (finReal <= desde + 1.0f) {
            finReal = desde + 1.0f;
        }
        fin = finReal;
        inicio = desde;

        // [DELTA] (2026-10-30) LA CAPA DE NIEBLA (el cambio de fondo del perfil).
        //
        // MEDIDO 30-10: con la referencia de altura en el OJO, la "caida por altura" no era una
        // capa: era un artefacto de la altura de la camara. Con la camara 20 blocks por encima
        // del suelo (H=16) el terreno salia 3,5x mas denso que el aire de la camara y el paisaje
        // se convertia en un MURO BLANCO a 100 blocks (tau=2,55 => 92 % de niebla), mientras la
        // sonda decia 0,925 (calculaba el factor con un rayo HORIZONTAL: el caso MENOS niebloso).
        // Un instrumento que no coincide con la foto es peor que no tener ninguno.
        //
        // AHORA: la referencia es una ALTITUD DEL MUNDO (el suelo bajo la camara) => la niebla es
        // una CAPA de verdad: densa en el valle, limpia en las cimas, y el espejismo NO depende de
        // donde este la camara (si subes, la capa se queda donde esta).
        //
        // EL SHADER NO CAMBIA: su integral es `sigma0 * (1-exp(-dirY*L/H))/dirY`, que es la
        // integral de `sigma0 * exp(-dirY*t/H)` => la densidad en t=0 (el ojo) es `sigma0`. Subiendo
        // la densidad EN EL OJO (sigma0 * exp(-(ojos-capa)/H)) la misma integral da la capa.
        capa = Double.isFinite(suelo) ? suelo : camY;
        // La referencia que usa la caida por altura (ver el dial).
        ref = dialCapa() ? (float) capa : (float) camY;

        // [DELTA] (2026-10-30) YA NO HAY EXTINCION: el perfil es el del plan (un smoothstep) y la
        // caida por altura es un factor multiplicativo. La integral fisica se queda para el
        // VOLUMEN (N3, la luz dentro de la niebla), que es donde importa.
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
        // [DELTA] (2026-10-30) EL PERFIL DEL PLAN (6.1): `smoothstep(inicio, fin, d)` por la caida
        // por altura. Es la MISMA formula que la del shader (`niebla.fsh`): dos formulas = dos
        // sitios donde equivocarse.
        float banda = smoothstep(inicio, fin, distancia);
        if (banda <= 0.0f) {
            return 0.0f;
        }
        // La altura del punto (la del shader: `mundo.y`), y la capa de niebla (el suelo).
        float y = ojos + dirY * distancia;
        return banda * alturaEn(y);
    }

    /**
     * [DELTA] (2026-10-30) La caida por altura: 1 en la capa y por DEBAJO, menos arriba.
     *
     * <p>El `min(1, ...)` es lo que hace que el valle sea denso (la densidad de diseno) sin que el
     * valle se vuelva un muro: por DEBAJO de la capa la niebla no puede ser mas densa que la de
     * diseno (si lo fuera, `T` saldria negativo y el terreno de abajo desapareceria).</p>
     */
    public static float alturaEn(float y) {
        if (altura <= 0.0f) {
            return 1.0f;
        }
        double a = Math.exp(-(y - ref) / altura);
        if (a > 1.0) {
            return 1.0f;
        }
        return (float) (a < 0.0 ? 0.0 : a);
    }

    /** El smoothstep del GLSL (el mismo: `t*t*(3-2t)`), para que la sonda sea espejo del shader. */
    public static float smoothstep(float e0, float e1, float x) {
        if (e1 <= e0) {
            return x < e0 ? 0.0f : 1.0f;
        }
        float t = (x - e0) / (e1 - e0);
        if (t < 0.0f) {
            t = 0.0f;
        } else if (t > 1.0f) {
            t = 1.0f;
        }
        return t * t * (3.0f - 2.0f * t);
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

    /**
     * [DELTA] (2026-11-01) EL PERFIL DEL CIELO (el seno de la elevacion al que queda limpio).
     * Lo escribe el UBO en el `.w` de `NieblaAB` (el hueco que quedaba).
     */
    public static float cielo() {
        return cielo;
    }

    /**
     * [DELTA] (2026-11-01) La densidad de la capa de la CAPA (fase 2). 0 = el perfil viejo.
     * Va en el `.z` de `NieblaLuz` (el N3 solo usa `.x` e `.y`).
     */
    public static float densidad() {
        return densidad;
    }

    /**
     * [DELTA] (2026-11-01) La densidad de la capa del OJO (fase 2). Va en el `.w` de `NieblaLuz`.
     */
    public static float densidad2() {
        return densidad2;
    }

    // ------------------------------------------------------------------ FASE 3: EL SOL

    /**
     * [DELTA] (2026-11-01) LA DISPERSION SOLAR (Henyey-Greenstein, fase 3).
     *
     * <p>EL SOL ES EL DEL MOTOR: `SunDirectional` (el mismo que usa el terreno para su luz
     * direccional) =&gt; la niebla brilla hacia EL sol, no hacia un sol inventado. Con el cliente
     * vivo, la direccion y el color salen de la hora del dia; de noche, la fuerza es 0.</p>
     */
    private static final float[] SOL_DIR = new float[3];
    private static final float[] SOL_COL = new float[3];
    private static float fuerzaSol = 0.0f;

    /** La anisotropia de la fase HG (0 = isotropo; 1 = solo hacia delante). */
    private static final float SOL_ANISOTROPIA = 0.6f;

    /** [DELTA] (2026-11-01) La fuerza de la dispersion solar (fase 3). */
    private static final float DEFAULT_SOL = 0.3f;

    /** La direccion AL sol (mundo, Y arriba), en el array del modulo (sin alloc). */
    public static float[] solDireccion() {
        return SOL_DIR;
    }

    /** El color del sol (rgb), en el array del modulo (sin alloc). */
    public static float[] solColor() {
        return SOL_COL;
    }

    /** La anisotropia de la fase HG. */
    public static float solAnisotropia() {
        return SOL_ANISOTROPIA;
    }

    /** La fuerza de la dispersion solar (0 = apagada; de noche es 0). */
    public static float solFuerza() {
        return fuerzaSol;
    }

    /**
     * [DELTA] (2026-11-01) EL DIAL DE LA DISPERSION SOLAR (`organellium.fog.sol`): 0 = apagada.
     */
    private static float dialSol() {
        String v = System.getProperty("organellium.fog.sol");
        if (v != null) {
            try {
                return Math.max(0.0f, Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        return DEFAULT_SOL;
    }

    public static float ojos() {
        return ojos;
    }

    /**
     * [DELTA] (2026-10-30) La altitud de la CAPA de niebla (el suelo bajo la camara).
     *
     * <p>No es el ojo: con la referencia en el ojo la caida por altura era un artefacto de la
     * altura de la camara, no una capa (ver {@code actualizar}).</p>
     */
    public static double capa() {
        return capa;
    }

    /** [DELTA] (2026-10-30) La referencia que usa la caida por altura (el ojo o la capa). */
    public static float ref() {
        return ref;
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
            // [DELTA] (2026-10-31) EL LECTOR CANONICO ("1"/"true"/"yes" = ON; el resto = OFF).
            // El `!"false".equalsIgnoreCase` anterior trataba el "0" como ON (landmine 72: el
            // flag del banco es "0"/"1", no "false"/"true").
            String t = sys.trim();
            if (!t.isEmpty()) {
                return "true".equalsIgnoreCase(t) || "1".equals(t) || "yes".equalsIgnoreCase(t);
            }
        }
        try {
            return Organellium.options().quality.fogGpu;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * [DELTA] (2026-10-30) EL COLOR DE LA NIEBLA PARA LOS SHADERS DEL VENDOR: con la nuestra
     * encendida, la de vanilla se APAGA (alfa 0) =&gt; la nuestra la REEMPLAZA y no se suman.
     *
     * <p><b>POR QUE NO EL EVENTO DE NEOFORGE</b>: el `ViewportEvent.RenderFog` lo dispara el
     * `FogRenderer.setupFog` de vanilla, y el pipeline Vulkan <b>no lo llama</b> (en todo el vendor
     * solo hay nuestro mixin, que se inyecta ahi) =&gt; el evento nunca se dispara =&gt; la niebla de
     * vanilla seguia viva y se sumaba a la nuestra (lo reporto el General: "no reemplaza la
     * vanilla"). MEDIDO 30-10.</p>
     *
     * <p><b>POR QUE EL ALFA</b>: en TODOS los shaders del vendor la niebla es
     * `mix(color, fogColor, smoothstep(fogStart, fogEnd, dist) * fogColor.a)` =&gt; con el alfa en 0
     * no hay niebla de vanilla. El rgb se conserva (por si algun shader lo usa sin el alfa).</p>
     *
     * <p><b>DENTRO DEL AGUA NO</b>: ahi la niebla es la del fluido (la azul de vanilla) y la nuestra
     * no la sustituye.</p>
     */
    public static net.vulkanmod.vulkan.util.MappedBuffer fogColorVendor() {
        var vivo = net.vulkanmod.vulkan.VRenderSystem.getShaderFogColor();
        if (!pasActivo() || dentroDeFluido()) {
            return vivo;
        }
        FOG_SIN_NIEBLA.putFloat(0, vivo.getFloat(0));
        FOG_SIN_NIEBLA.putFloat(4, vivo.getFloat(4));
        FOG_SIN_NIEBLA.putFloat(8, vivo.getFloat(8));
        FOG_SIN_NIEBLA.putFloat(12, 0.0f);
        return FOG_SIN_NIEBLA;
    }

    /** El buffer con el color de la niebla de vanilla y el ALFA en 0 (la niebla apagada). */
    private static final net.vulkanmod.vulkan.util.MappedBuffer FOG_SIN_NIEBLA =
            new net.vulkanmod.vulkan.util.MappedBuffer(4 * Float.BYTES);

    /** La camara esta dentro de un fluido (agua/lava)? Entonces la niebla es la del fluido. */
    private static boolean dentroDeFluido() {
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var cam = mc.gameRenderer.getMainCamera();
            return cam.getFluidInCamera() != net.minecraft.world.level.material.FogType.NONE;
        } catch (Throwable t) {
            return false;
        }
    }

    /** El backend efectivo (el mismo patron que `VulkanDynLightFeed`). Default vulkan. */
    private static boolean backendVulkan() {
        return Backend.esVulkan();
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

    /**
     * [DELTA] (2026-11-01) LAS DENSIDADES DE LAS CAPAS DE NIEBLA (docs/plans/niebla-gpu.md 5c,
     * fase 2): el modelo de Community Shaders (dos capas exponenciales integradas en forma cerrada).
     *
     * <p><b>D1</b> = la capa con la base en la REFERENCIA (el suelo bajo la camara: el mar de
     * niebla en el valle). <b>D2</b> = la capa con la base en el OJO (la niebla que te sigue). Las
     * dos van en <b>densidad por bloque</b> (la profundidad optica por bloque de rayo).</p>
     *
     * <p><b>EL DEFAULT (0,05)</b>: MEDIDO 01-11, con 0,01 la perspectiva aerea era de un 11 % a 40
     * bloques => **imperceptible** (el General: "a view distance bajisimo no veo nada"). Con 0,05
     * son ~34 % a 40 bloques y ~60 % a 100: se ve sin ser un velo.</p>
     *
     * <p>Con D1 = 0 (y D2 = 0) => el perfil VIEJO (el smoothstep por la caida por altura) => el
     * dial es el interruptor del A/B.</p>
     */
    private static float dialDensidad(String flag, float defecto) {
        String v = System.getProperty(flag);
        if (v != null) {
            try {
                return Math.max(0.0f, Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        return defecto;
    }

    /**
     * [DELTA] (2026-11-01) EL PERFIL DEL CIELO: la escala del degradado (el seno de la elevacion a
     * la que el cielo queda limpio). 1 = el cielo se limpia en el cenit (el degradado continuo de
     * vanilla, que es cilindrico); 0,5 = se limpia a los 30 grados (mas niebla, menos cielo).
     *
     * <p><b>POR QUE EXISTE</b> (MEDIDO 01-11, docs/plans/niebla-gpu.md 5b): el cielo no tiene
     * geometria => su profundidad es 1.0 => el shader reconstruye su punto al plano lejano, muy por
     * debajo del suelo => el factor de altura se satura a 1 para los rayos hacia abajo y cae a 0
     * para los hacia arriba => <b>la densidad salta de 1 a 0 justo en el horizonte</b> => un corte
     * duro (el cielo (126,165,252) contra la banda de niebla (148,171,226)). Con este dial el
     * cielo lleva su propio perfil (como el FOG_SKY de vanilla): 1 en el horizonte (continuo con
     * el terreno ya velado) -> 0 en el cenit.</p>
     *
     * <p>El system property manda (el A/B), luego el default.</p>
     */
    private static float dialCielo() {
        String v = System.getProperty("organellium.fog.cielo");
        if (v != null) {
            try {
                return Math.max(0.0f, Math.min(1.0f, Float.parseFloat(v.trim())));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        return DEFAULT_CIELO;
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

    /**
     * [DELTA] (2026-10-30) El dial de la referencia: 0 = el ojo (la niebla te sigue), 1 = la capa
     * (el suelo: el mar de niebla en el valle). El system property manda (el A/B), luego el
     * archivo del jugador, luego el default.
     */
    /**
     * [DELTA] (2026-10-30) N3-SIMPLE: LA FUERZA DE LA LUZ QUE IRRADIA LA NIEBLA (0 = apagada).
     *
     * <p>Es un dial con su PROPIA bandera (`organellium.fog.luz`), no un parametro del perfil: la
     * luz es una capa distinta (la del motor) y tiene que poder apagarse sin tocar la niebla. Con
     * 0 la niebla sale EXACTAMENTE como sin luz (el termino es un color, no una densidad).</p>
     */
    public static float fuerzaLuz() {
        String v = System.getProperty("organellium.fog.luz");
        if (v != null) {
            try {
                return Math.max(0.0f, Float.parseFloat(v.trim()));
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        // [DELTA] (2026-10-30) 8.0: calibrado con capturas (MEDIDO 30-10, noche + una antorcha a 8
        // bloques, el campo en la camara = (0,85, 0,45, 0,13)):
        //   fuerza 1 => el tinte no se ve; 3 => 2,88 % de pixeles (sutil); 8 => la niebla del valle
        //   y la banda del horizonte se ven AMBAR (iluminadas por la antorcha) y el CIELO sigue
        //   negro con las estrellas (el tinte no toca el cielo: la densidad ahi es 0).
        // El dial existe (organellium.fog.luz) para bajarlo si hay una fuente muy cerca.
        return 8.0f;
    }

    /**
     * [DELTA] (2026-10-30) N3-SIMPLE: el alcance de la luz que irradia la niebla, en bloques.
     *
     * <p>Corto a proposito: la idea es que la niebla que te ENVUELVE se vea iluminada, no que el
     * horizonte entero se pinte de naranja.</p>
     */
    public static float alcanceLuz() {
        String v = System.getProperty("organellium.fog.luz.alcance");
        if (v != null) {
            try {
                float f = Float.parseFloat(v.trim());
                if (f > 0.0f) {
                    return f;
                }
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        return 24.0f;
    }

    private static boolean dialCapa() {
        String v = System.getProperty("organellium.fog.capa");
        if (v != null) {
            try {
                return Float.parseFloat(v.trim()) > 0.5f;
            } catch (NumberFormatException ignored) {
                // cae al default
            }
        }
        try {
            return Organellium.options().quality.fogCapa;
        } catch (Throwable t) {
            return DEFAULT_CAPA;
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
        // [DELTA] (2026-10-30) LA SONDA MENTIA: `factor@vista` se calculaba con un rayo HORIZONTAL
        // (dirY=0), que es el caso MENOS niebloso: con la camara 20 blocks sobre el suelo, el terreno
        // esta 3,5x mas denso (exp(20/H)) y el log decia 0,925 mientras la foto salia a 99,9 %.
        // MEDIDO 30-10: hay que publicar el factor en las DOS direcciones (la silueta del terreno y
        // el suelo que se mira) y en la mitad de la vista. Un instrumento que no coincide con la
        // foto es peor que no tener ninguno (L5).
        Organellium.logger().info(
                "[niebla] vista={} inicio={} fin={} sigma={} altura={} ojos={} capa={} ref={}"
                        + " f(vista,horiz)={} f(vista,abajo)={} f(1/2,abajo)={} f(1/4,abajo)={}"
                        + " aire=({}) pas={}",
                (int) vista, (int) inicio, (int) fin, sigma, altura, (int) ojos, (int) capa, (int) ref,
                String.format("%.3f", perfil(vista, 0.0f)),
                String.format("%.3f", perfil(vista, -0.25f)),
                String.format("%.3f", perfil(vista * 0.5f, -0.25f)),
                String.format("%.3f", perfil(vista * 0.25f, -0.25f)),
                String.format("%.2f/%.2f/%.2f", aireR, aireG, aireB),
                pasActivo());
    }

}
