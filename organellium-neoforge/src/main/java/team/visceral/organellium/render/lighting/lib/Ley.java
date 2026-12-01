// [DELTA] LUMINA 2.0 (2026-11-17) - lib: LA LEY DE VANILLA, EN UN SOLO SITIO.
//
// POR QUE EXISTE: la ley estaba TRIPLICADA (`PaseLuz`, `organellium_field.glsl` y la tabla del horneado) y
// cada desajuste entre las tres copias ha costado una noche. Aqui esta UNA vez, en Java puro, con la
// fuente al lado: `build/_extract/net/minecraft/client/renderer/LightTexture.java`.
//
// LO QUE ESTE FICHERO DESCUBRIO (2026-11-17, al escribirlo leyendo la fuente): la composicion del shader
//   Color*skyTerm + max(0, full - skyTerm)
// NO es la ley de vanilla: es una INVERSION CON PERDIDAS de ella. Vanilla no resta en ningun sitio.
// RECALCULA el color desde LOS DOS NIVELES (`skyLevel`, `blockLevel`), que ya vienen empaquetados en el
// `Position.a` del vertice. Restar no puede recuperar
//   (a) el AMBAR de la luz de bloque: `LightTexture:116` pone `(b, b*(...), b*(...))`, o sea que la luz de
//       bloque de vanilla NO es blanca (a media intensidad es naranja),
//   (b) el `+0,04` hacia gris de `LightTexture:124` y `:154`,
//   (c) el ambiente de la dimension, que entra dentro de `getBrightness`.
// Con la resta: bajo un techo se pierde el ambiente (-69 % medido el 17-11) y al sol se suma dos veces
// (+35 % medido el mismo dia). Esos dos numeros anomalos eran ESTO. (o_-)
package team.visceral.organellium.render.lighting.lib;

public final class Ley {

    /** Niveles de luz de Minecraft. (o_-) */
    public static final int NIVEL_MAX = 15;

    /**
     * La ganancia de vanilla (`LightTexture:107`, `f7 = blockLightRedFlicker + 1.5F`). El parpadeo es un
     * paseo aleatorio de MEDIA CERO, asi que la ganancia estable es 1,5 y no 2,0. (o_-)
     */
    public static final float GANANCIA = 1.5f;

    /** Los DOS `lerp(0.75, 0.04)` de vanilla (`LightTexture:124` y `:154`). (o_-) */
    public static final float DESATURACION = 0.04f;

    /**
     * [DELTA] LUMINA 2.0 (2026-11-18): **LA OPCION DE BRILLO DEL JUGADOR** (`LightTexture:151`), con su
     * valor por defecto (0,5: el juego arranca en el centro del deslizador).
     *
     * <p><b>POR QUE ESTA AQUI Y NO FUERA</b>: durante un dia esta constante no existio -"notGamma es la
     * opcion de gamma, no la ley"- y el resultado fue medir un factor 3. Vanilla NO entrega la tabla
     * pura al shader: entrega la tabla <b>acabada</b>, y ese acabado incluye
     * {@code lerp(c, notGamma(c), brillo)}. Medido en la escena {@code sala} con la GI apagada: a 10
     * bloques de una antorcha de nivel 14 vanilla renderiza 0,408 y nuestro campo daba 0,139.</p>
     *
     * <p><b>LIMITE DECLARADO</b>: es una constante, no el valor vivo de la opcion (no hay uniform libre
     * y anadir uno obliga a tocar las 14 pipelines). Nuestro termino, dentro de su cobertura, se queda
     * con el brillo del DEFAULT; fuera de la cobertura manda el lightmap y el deslizador si funciona.</p>
     */
    public static final float BRILLO = 0.5f;

    /** {@code notGamma(x) = 1-(1-x)^4} (`LightTexture:175`): la curva de la opcion de BRILLO. (o_-) */
    public static float noGamma(float x) {
        float f = 1.0f - clamp01(x);
        return 1.0f - f * f * f * f;
    }

    /**
     * EL ACABADO COMPLETO DE UN CANAL, EN EL ORDEN DE VANILLA (`LightTexture:124`, `:148`, `:152`, `:154`):
     * paso a gris, clamp, <b>opcion de brillo</b>, paso a gris, clamp.
     *
     * <p>El orden no es un detalle: con la opcion de brillo AL FINAL el suelo sale 0,1371 en vez de
     * 0,0995 y los niveles medios un 3 % de mas. Se comprobo contra la fuente. (o_-)</p>
     */
    public static float acabadoCanal(float x) {
        float c = clamp01(x);
        c = c + (0.75f - c) * DESATURACION;
        c = clamp01(c);
        c = c + (noGamma(c) - c) * BRILLO;
        c = c + (0.75f - c) * DESATURACION;
        return clamp01(c);
    }

    /**
     * El SUELO del acabado, o sea el valor del texel con CERO luz (`orgLey_SUELO` en el GLSL).
     *
     * <p>0,0588 tras los dos pasos a gris y <b>0,0995</b> (25/255) con la opcion de brillo: es lo que vanilla
     * deja en el sitio mas oscuro del mundo. Nuestro aporte lo RESTA porque el suelo ya viaja en el
     * termino de cielo del lightmap; sin la resta se contaria dos veces y la sombra no seria negra. (o_-)</p>
     */
    public static float sueloAcabado() {
        return acabadoCanal(0.0f);
    }

    /**
     * Sube cuando cambia la LEY (no cuando cambia un comentario). Es la mitad de la huella del cache:
     * la otra mitad es el hash del texto del shader SIN comentarios. (o_-)
     */
    public static final int LEY_VERSION = 2;   // 2: entro la opcion de brillo en el acabado (18-11)

    private Ley() {
    }

    /**
     * La curva de nivel de vanilla: `f / (4 - 3f)` (`LightTexture.getBrightness`).
     *
     * <p>OJO CON EL NOMBRE: esto NO es `notGamma`. `notGamma(x) = 1 - (1-x)^4` es la curva de la
     * <b>opcion de gamma</b> (`LightTexture:152`), no de la ley: se aplica mezclada con el deslizador de
     * brillo y por eso no entra en un horneado. Llamarla `notGamma` fue el error de origen. (x_x)</p>
     */
    public static float curvaNivel(float x) {
        float f = x < 0.0f ? 0.0f : (x > 1.0f ? 1.0f : x);
        return f / (4.0f - 3.0f * f);
    }

    /**
     * `LightTexture.getBrightness(dimensionType, nivel)`:
     * {@code lerp(ambiente, curvaNivel(nivel/15), 1) = ambiente + curva * (1 - ambiente)}.
     *
     * <p>El ambiente es `DimensionType.ambientLight()`: 0 en el Overworld, 0,1 en el Nether, 0 en el End.
     * Entra AQUI y por eso no hay que sumarlo aparte (sumarlo dos veces es el error clasico). (o_-)</p>
     */
    public static float brilloDeNivel(int nivel, float ambiente) {
        int n = nivel < 0 ? 0 : (nivel > NIVEL_MAX ? NIVEL_MAX : nivel);
        float a = ambiente < 0.0f ? 0.0f : (ambiente > 1.0f ? 1.0f : ambiente);
        float c = curvaNivel((float) n / (float) NIVEL_MAX);
        return a + c * (1.0f - a);
    }

    /**
     * **El AMBAR de vanilla** (`LightTexture:114-116`). La luz de bloque NO es blanca: a media intensidad
     * `g` y `b` caen muy por debajo de `r`, y de ahi el naranja de una antorcha. Cualquier "tono" nuestro
     * tiene que ser RELATIVO a esto, no un color absoluto, o el mundo entero cambia de matiz. (o_-)
     */
    public static void colorBloque(float b, float[] salida) {
        salida[0] = bloqueR(b);
        salida[1] = bloqueG(b);
        salida[2] = bloqueB(b);
    }

    private static float bloqueR(float b) {
        return b < 0.0f ? 0.0f : b;
    }

    private static float bloqueG(float b) {
        float v = bloqueR(b);
        return v * ((v * 0.6f + 0.4f) * 0.6f + 0.4f);
    }

    private static float bloqueB(float b) {
        float v = bloqueR(b);
        return v * (v * v * 0.6f + 0.4f);
    }

    /**
     * El color del cielo: `lerp((f,f,1), (1,1,1), 0.35) * s` (`LightTexture:106` y `:122`), con
     * `f = skyDarken` y `s = brilloDeNivel(cielo) * factorDeSol`. Es AZULADO a proposito. (o_-)
     */
    public static void colorCielo(float skyDarken, float s, float[] salida) {
        float f = skyDarken < 0.0f ? 0.0f : (skyDarken > 1.0f ? 1.0f : skyDarken);
        float v = f + 0.35f * (1.0f - f);
        salida[0] = v * s;
        salida[1] = v * s;
        salida[2] = 1.0f * s;
    }

    /**
     * El factor que multiplica al cielo (`LightTexture:86-91`): con un rayo en curso vale 1, si no
     * `skyDarken * 0,95 + 0,05`. (o_-)
     */
    public static float factorDeSol(float skyDarken, boolean rayo) {
        return rayo ? 1.0f : skyDarken * 0.95f + 0.05f;
    }

    /**
     * LA COMPOSICION COMPLETA de un vertice, con NUESTRA oclusion aplicada SOLO al termino de bloque y
     * ANTES de la rampa ambar (una antorcha tenue sigue siendo naranja).
     *
     * <p>Igual que vanilla salvo la oclusion: los dos `lerp` a gris y el clamp estan porque estan en la
     * fuente, no porque hagan falta. (o_-)</p>
     *
     * @param bloque    nivel de bloque 0..15 (el que trae `Position.a`)
     * @param cielo     nivel de cielo 0..15 (el mismo paquete)
     * @param ambiente  `DimensionType.ambientLight()`
     * @param skyDarken `Level.getSkyDarken(1)`
     * @param rayo      `level.getSkyFlashTime() > 0`
     * @param oclusion  0 = tapado por completo, 1 = linea de vista libre (lo nuestro)
     */
    public static void luzDeNiveles(int bloque, int cielo, float ambiente, float skyDarken, boolean rayo,
            float oclusion, float[] salida) {
        float f9 = brilloDeNivel(bloque, ambiente) * GANANCIA * clamp01(oclusion);
        float f8 = brilloDeNivel(cielo, ambiente) * factorDeSol(skyDarken, rayo);
        // El cielo primero EN la salida y el bloque SUMADO encima: cero allocaciones en el camino caliente.
        colorCielo(skyDarken, f8, salida);
        salida[0] += bloqueR(f9);
        salida[1] += bloqueG(f9);
        salida[2] += bloqueB(f9);
        // [DELTA] LUMINA 2.0 (2026-11-18): EL ACABADO, EN EL ORDEN DE LA FUENTE
        // (`LightTexture:124`, `:148`, `:152`, `:154`): gris -> clamp -> OPCION DE BRILLO -> gris ->
        // clamp. Antes faltaba la opcion de brillo y la ley terminaba dos pasos antes que el lightmap.
        desaturar(salida);
        clamps(salida);
        for (int i = 0; i < 3; i++) {
            salida[i] = salida[i] + (noGamma(salida[i]) - salida[i]) * BRILLO;
        }
        desaturar(salida);
        clamps(salida);
    }

    /** `vector.lerp((0.75,0.75,0.75), 0.04)`: el paso hacia gris que vanilla aplica dos veces. (o_-) */
    public static void desaturar(float[] c) {
        for (int i = 0; i < 3; i++) {
            c[i] = c[i] + (0.75f - c[i]) * DESATURACION;
        }
    }

    /** `clampColor`: recorte a 0..1 por canal. (o_-) */
    public static void clamps(float[] c) {
        for (int i = 0; i < 3; i++) {
            c[i] = c[i] < 0.0f ? 0.0f : (c[i] > 1.0f ? 1.0f : c[i]);
        }
    }

    /** El radio (en bloques) donde el nivel de un emisor llega a cero: es su alcance. (o_-) */
    /**
     * [DELTA] LUMINA 2.0 P5 (2026-11-18): **EL DIFUSO POR CARA DE UNA ENTIDAD CONTRA SU EMISOR.**
     *
     * <p>El campo es la IRRADIANCIA de la entidad y la irradiancia es plana: la cara que mira a la
     * antorcha y la que le da la espalda recibian el mismo numero (el mob parecia de plastico). La
     * direccion sale del GRADIENTE del campo (exacto, sin un fetch de mas) y esto es el `N.L`.</p>
     *
     * <p>ESPEJO de `orgDifusoEntidad` en `organellium_field.glsl` (0,55 de ambiente + 0,45
     * direccional). <b>Solo puede REDUCIR</b>: con `ndl = 1` devuelve exactamente 1,0, asi que la cara
     * que mira a la fuente no se toca y ninguna cara supera el 100 % (G8: el charco no supera a la
     * fuente). Con `ndl = -1` la cara de espaldas se queda al 10 %.</p>
     */
    public static final float DIFUSO_AMBIENTE = 0.55f;

    /** El peso de la parte direccional del difuso (0,45: el resto es ambiente). (o_-) */
    public static final float DIFUSO_DIRECTO = 0.45f;

    /** El difuso de una cara: `clamp(ambiente + directo * N.L, 0, 1)`. (o_-) */
    public static float difusoEntidad(float nDotL) {
        float v = DIFUSO_AMBIENTE + DIFUSO_DIRECTO * nDotL;
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    public static float radioDeNivel(float nivelEmisor) {
        return nivelEmisor < 0.0f ? 0.0f : nivelEmisor;
    }

    /** El nivel de bloque que corresponde a un brillo (la inversa de `brilloDeNivel`). (o_-) */
    public static float nivelDeBrillo(float brillo, float ambiente) {
        float a = clamp01(ambiente);
        float b = clamp01(brillo);
        if (a >= 1.0f) {
            return 0.0f;
        }
        float c = (b - a) / (1.0f - a);
        float f = 4.0f * c / (1.0f + 3.0f * c);
        return f * NIVEL_MAX;
    }

    private static float clamp01(float v) {
        return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
    }
}
