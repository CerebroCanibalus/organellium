// [DELTA] D0 (2026-11-24) LOS NIVELES DE OSCURIDAD: UN PARAMETRO DE NUESTRA LEY, NO UN SEGUNDO LIGHTMAP.
//
// QUE ES: el equivalente honesto de "True Darkness" (Sodium Extras) con OTRA arquitectura. La version
// facil seria un mixin sobre el lightmap de vanilla, y eso es exactamente la clase que R2 elimino: una
// SEGUNDA ley que hay que hacer coincidir con la primera en cada borde. Aqui la oscuridad es un
// parametro de la ley que ya manda (LUMINA), aplicado UNA vez en el punto donde el pixel sale.
//
// LAS TRES PERILLAS (plan `docs/plans/luz-estado-unico.md` 9.2):
//
//   noche  : la parte de CIELO de la noche se multiplica por `noche`     (0 = noche negra, 1 = vanilla)
//   cuevas : el FONDO del ambiente (lo que ninguna fuente ilumina) se lleva a `cuevas` (0 = negro)
//   gamma  : la curva del extremo OSCURO (1 = identidad; >1 hunde la penumbra)
//
// DOS REGLAS DE DISENO QUE MANDAN SOBRE EL RESTO (las pidio el General el 24-11):
//
//  (a) LA AMBIENTACION DE DIA NO SE TOCA. Ni con `extrema`. Por eso `noche` escala solo la parte de
//      cielo y el detector de "hay sol" es la PROPIA luz de cielo: con el sol arriba `skyTerm` vale
//      ~1 y el factor es 1,0 exacto, sin depender de ningun preset. Y `gamma` se mezcla con la
//      identidad en el extremo BRILLANTE (ver `luzDe`), asi que el charco de una antorcha y el dia
//      no se reescalan: la oscuridad solo aparece donde no hay fuente.
//
//  (b) CADA DIMENSION MANDA EN SU AMBIENTACION. El Nether no tiene ciclo solar y el End no tiene
//      cielo diurno: una sola perilla global los aplanaria. La clave es el `ResourceLocation` de la
//      dimension y NO HAY LISTA CABLEADA (un datapack anade dimensiones): sin entrada, hereda el
//      global. La dimension se lee del NIVEL REAL (`Minecraft.level.dimension()`), no del `Level`
//      que llegue a un evento (landmine 152: un detector por pieza deja el Nether con el sello del
//      Overworld).
//
// QUE NO CUBRE (declarado, no escondido): las ENTIDADES y las particulas. Su luz sale de los
// `rendertype_*`, que son la fase R3 del plan. Hoy un mob en una cueva con `extrema` se ve con la luz
// de siempre mientras el suelo esta a negro: es el desacuerdo que R3 cierra. (x_x)
package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.util.MappedBuffer;
import team.visceral.organellium.glue.config.LuminaConfig;

import java.util.Map;

/**
 * Las perillas de oscuridad y el arbitraje por dimension.
 *
 * <p>Todo lo que decide la FORMA es estatico y puro ({@link #preset}, {@link #resolver},
 * {@link #luzDe}) para que se pueda medir en JUnit sin cliente, y lo unico que toca el juego es
 * {@link #params()} (el supplier del uniform) y la lectura de configuracion, que ocurre UNA vez por
 * dimension. (o_-)</p>
 */
public final class Oscuridad {

    /** `vanilla|suave|dura|extrema` (o `personalizado`: identidad + las tres claves numericas). */
    public static final String KEY_PRESET = LuminaConfig.KEY_OSCURIDAD;
    /** Escala de la luz de CIELO nocturna. 0 = noche negra, 1 = vanilla, >1 mas suave. */
    public static final String KEY_NOCHE = LuminaConfig.KEY_OSCURIDAD_NOCHE;
    /** Fondo del ambiente donde no hay fuente. 0 = negro puro, 1 = vanilla. */
    public static final String KEY_CUEVAS = LuminaConfig.KEY_OSCURIDAD_CUEVAS;
    /** Curva del extremo oscuro. 1 = identidad. */
    public static final String KEY_GAMMA = LuminaConfig.KEY_GAMMA;

    /** El preset por defecto: identidad. La oscuridad se ENCIENDE, no se hereda de una version. */
    public static final String PRESET_POR_DEFECTO = "vanilla";

    /** Limites de las perillas (los que documenta el plan 9.7). Fuera de rango se RECORTA. (o_-) */
    static final float NOCHE_MIN = 0.0f;
    static final float NOCHE_MAX = 1.5f;
    static final float CUEVAS_MIN = 0.0f;
    static final float CUEVAS_MAX = 1.0f;
    static final float GAMMA_MIN = 0.7f;
    static final float GAMMA_MAX = 1.6f;

    /** `vanilla` (identidad), `suave`, `dura`, `extrema`: la tabla de arranque del plan 9.3. (o_-) */
    private static final float[] T_VANILLA = {1.00f, 1.00f, 1.00f};
    private static final float[] T_SUAVE = {1.25f, 0.50f, 0.95f};
    private static final float[] T_DURA = {0.60f, 0.15f, 1.15f};
    private static final float[] T_EXTREMA = {0.20f, 0.00f, 1.30f};

    /** Los cuatro floats que viajan al shader (noche, cuevas, gamma, habilitado). Se crea al pedirlo. */
    private static MappedBuffer params;

    /** El ultimo `preset=` que se publico en el log, para no repetirlo cada frame. (o_-) */
    private static String ultimaTraza;

    private Oscuridad() {
    }

    // ==============================================================================================
    // LA FORMA (pura, espejo del shader)
    // ==============================================================================================

    /**
     * La tabla de presets. Desconocido => {@code vanilla}: un nombre mal escrito no puede dejar el
     * mundo a negro sin avisar (y avisa en el log, ver {@link #params}). (o_-)
     */
    static float[] preset(String nombre) {
        String n = nombre == null ? "" : nombre.trim().toLowerCase(java.util.Locale.ROOT);
        switch (n) {
            case "suave":
                return T_SUAVE.clone();
            case "dura":
                return T_DURA.clone();
            case "extrema":
                return T_EXTREMA.clone();
            case "vanilla":
            case "personalizado":
            case "":
                return T_VANILLA.clone();
            default:
                return T_VANILLA.clone();
        }
    }

    /** El preset es conocido (para poder avisar en el log en vez de tragarse una errata). (o_-) */
    static boolean presetConocido(String nombre) {
        String n = nombre == null ? "" : nombre.trim().toLowerCase(java.util.Locale.ROOT);
        return n.equals("vanilla") || n.equals("suave") || n.equals("dura")
                || n.equals("extrema") || n.equals("personalizado") || n.isEmpty();
    }

    /**
     * EL ARBITRAJE POR DIMENSION, sin E/S: parte del global y, para las claves que EXISTAN con el
     * sufijo de esa dimension, las aplica. Sin entrada => HEREDA (nunca un default cableado por
     * dimension). Se recorta a los limites de cada perilla. (o_-)
     *
     * @param dim    el id de la dimension (`minecraft:overworld`); vacio = solo el global
     * @param claves los valores crudos (clave -> texto) del archivo de configuracion
     * @param global las tres perillas globales
     */
    static float[] resolver(String dim, Map<String, String> claves, float[] global) {
        float noche = global[0];
        float cuevas = global[1];
        float gamma = global[2];
        if (dim != null && !dim.isEmpty()) {
            noche = numero(claves.get(KEY_NOCHE + "." + dim), noche);
            cuevas = numero(claves.get(KEY_CUEVAS + "." + dim), cuevas);
            gamma = numero(claves.get(KEY_GAMMA + "." + dim), gamma);
        }
        return new float[] {
            recorta(noche, NOCHE_MIN, NOCHE_MAX),
            recorta(cuevas, CUEVAS_MIN, CUEVAS_MAX),
            recorta(gamma, GAMMA_MIN, GAMMA_MAX)
        };
    }

    /**
     * LA LEY, EN UNA LINEA DE ARITMETICA (espejo exacto de lo que hace `terrain.vsh`).
     *
     * <p>{@code sol} es la EXPOSICION DE CIELO (0..1): con el sol arriba vale 1 y los TRES factores
     * valen 1,0 exacto (noche por su compuerta, cuevas y gamma por `dia = max(fuente, sol)`), asi que
     * la ley devuelve `cielo + bloque` bit a bit. {@code fuente} es la luma de la luz de bloque
     * entregada: donde hay fuente (charco, lampara) el factor de cuevas es 1,0 exacto y la fuente NO se
     * reescala.</p>
     *
     * <p>El exponente `gamma` se mezcla con la identidad en el extremo BRILLANTE: con `total` cerca
     * de 1 (dia, centro del charco) devuelve `total` sin tocarlo, que es lo que hace que la puerta
     * "de dia identico" pase con CUALQUIER preset.</p>
     */
    static double luzDe(float noche, float cuevas, float gamma, double cielo, double bloque, double sol) {
        double fSol = suave(0.55, 0.95, sol);
        double fNoche = mezcla(noche, 1.0, fSol);
        double fuente = suave(0.0, 0.35, bloque);
        // [DELTA] D0-fix (2026-11-24): `cuevas` y `gamma` tambien se apagan con el sol. Sin esto, con
        // la aritmetica vieja y `extrema`, a mediodia (sol = 1): el anillo de un charco (bloque 0,1,
        // factor 0,198) perdia 20,4/255 y `gamma` curvaba los medios tonos del cielo compuesto
        // (0,6 -> 0,5429, -14,6/255). La compuerta es la MISMA para las tres: `max(fuente, fSol)`. (x_x)
        double dia = Math.max(fuente, fSol);
        double fCuevas = mezcla(cuevas, 1.0, dia);
        double total = Math.max(cielo * fNoche + bloque * fCuevas, 0.0);
        double curvo = Math.pow(total, gamma);
        return mezcla(curvo, total, Math.max(suave(0.35, 1.0, total), fSol));
    }

    /** Identidad EXACTA: es el preset `vanilla` y con el el shader ni entra en la rama. (o_-) */
    static boolean esIdentidad(float noche, float cuevas, float gamma) {
        return noche == 1.0f && cuevas == 1.0f && gamma == 1.0f;
    }

    /** `mix(x, y, a)` de GLSL (sin el redondeo de `Math.fma`). (o_-) */
    static double mezcla(double x, double y, double a) {
        return x * (1.0 - a) + y * a;
    }

    /** `smoothstep(a, b, x)` de GLSL, con la guarda de `b == a`. (o_-) */
    static double suave(double a, double b, double x) {
        if (b <= a) {
            return x < a ? 0.0 : 1.0;
        }
        double t = Math.max(0.0, Math.min(1.0, (x - a) / (b - a)));
        return t * t * (3.0 - 2.0 * t);
    }

    private static float recorta(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float numero(String texto, float porDefecto) {
        if (texto == null) {
            return porDefecto;
        }
        try {
            return Float.parseFloat(texto.trim());
        } catch (NumberFormatException e) {
            return porDefecto;
        }
    }

    // ==============================================================================================
    // EL UNIFORM (lo unico que corre en el juego)
    // ==============================================================================================

    /**
     * Los cuatro floats del shader. Se recalcula SOLO cuando cambia la dimension (la configuracion se
     * lee una vez por dimension, no por frame: leer el archivo 4 veces por frame a 60 fps serian 240
     * lecturas de disco por segundo). (o_-)
     */
    public static MappedBuffer params() {
        if (params == null) {
            params = new MappedBuffer(4 * Float.BYTES);
        }
        String dim = dimensionActual();
        if (!dim.equals(dimResuelta)) {
            aplicar(dim);
        }
        return params;
    }

    private static String dimResuelta = "\u0000";
    private static Object nivelVisto;
    private static String dimensionVista = "";

    /**
     * La dimension REAL del nivel del cliente. Fail-soft: sin nivel (menu, arranque, servidor
     * dedicado sin cliente) devuelve vacio y manda el global. (o_-)
     */
    private static String dimensionActual() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            net.minecraft.world.level.Level nivel = mc == null ? null : mc.level;
            if (nivel == null) {
                nivelVisto = null;
                dimensionVista = "";
                return "";
            }
            if (nivel != nivelVisto) {
                nivelVisto = nivel;
                dimensionVista = nivel.dimension().location().toString();
            }
            return dimensionVista;
        } catch (Throwable t) {
            return "";
        }
    }

    /** Lee la configuracion de esa dimension y deja los cuatro floats en el buffer. (o_-) */
    private static void aplicar(String dim) {
        dimResuelta = dim;
        // [DELTA] D0 (2026-11-24): si la clave no esta, el preset EFECTIVO es el default y el log tiene
        // que decir eso (`preset=vanilla`), no `preset=null` (medido el 24-11: el log publicaba null y
        // eso hace dudar de que la clave se haya leido). (o_-)
        String nombrePreset = LuminaConfig.value(new String[] {KEY_PRESET});
        if (nombrePreset == null) {
            nombrePreset = PRESET_POR_DEFECTO;
        }
        float[] global = preset(nombrePreset);
        // Las tres claves numericas mandan sobre el preset (asi `personalizado` sirve de verdad). (o_-)
        global[0] = numero(LuminaConfig.value(new String[] {KEY_NOCHE}), global[0]);
        global[1] = numero(LuminaConfig.value(new String[] {KEY_CUEVAS}), global[1]);
        global[2] = numero(LuminaConfig.value(new String[] {KEY_GAMMA}), global[2]);
        float[] p = resolver(dim, clavesDeLaDimension(dim), global);
        boolean on = !esIdentidad(p[0], p[1], p[2]);
        params.putFloat(0, p[0]);
        params.putFloat(4, p[1]);
        params.putFloat(8, p[2]);
        params.putFloat(12, on ? 1.0f : 0.0f);
        traza(nombrePreset, dim, p, on);
    }

    /** Las claves crudas de esa dimension (vacio si no hay ninguna: hereda). (o_-) */
    private static Map<String, String> clavesDeLaDimension(String dim) {
        Map<String, String> m = new java.util.HashMap<>();
        if (dim == null || dim.isEmpty()) {
            return m;
        }
        for (String base : new String[] {KEY_NOCHE, KEY_CUEVAS, KEY_GAMMA}) {
            String v = LuminaConfig.value(new String[] {base + "." + dim});
            if (v != null) {
                m.put(base + "." + dim, v);
            }
        }
        return m;
    }

    /**
     * Una linea por CAMBIO (preset o dimension), no por frame, y con el valor EFECTIVO: un A/B cuyo
     * flag no aparece en el log es humo (landmine 131). (o_-)
     */
    private static void traza(String preset, String dim, float[] p, boolean on) {
        String clave = preset + "|" + dim + "|" + p[0] + "|" + p[1] + "|" + p[2];
        if (clave.equals(ultimaTraza)) {
            return;
        }
        ultimaTraza = clave;
        String aviso = presetConocido(preset) ? "" : " OJO: preset desconocido `" + preset + "` => vanilla";
        net.vulkanmod.Initializer.LOGGER.info(
                "[oscuridad] preset={} dim={} noche={} cuevas={} gamma={} {}",
                preset, dim.isEmpty() ? "(global)" : dim, p[0], p[1], p[2],
                on ? "ON" : "OFF (identidad: el shader ni entra)" + aviso);
    }

}
