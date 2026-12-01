// [DELTA] (2026-11-16) - Module: neoforge
//
// LA LEY DE LA LUZ DE LUMINA, EN DOS PIEZAS: **NUCLEO + COLA**.
//
// POR QUE DOS PIEZAS (esto es lo que costo cinco arquitecturas):
//
//   El error de tratar la luz lejana con una rejilla gruesa es el error ESPACIAL de esa rejilla. Con una
//   sola magnitud -la luz entera, de 0 a 1, con su charco de 80 bloques- ese error es enorme justo donde
//   mas se nota: en el borde del charco. De ahi salieron el "cubo enorme", el velo, el lienzo blanco y
//   los parches. No era un parametro: era pedirle a una rejilla de 16 bloques que dibujara un detalle de
//   1 bloque.
//
//   La teoria que lo resuelve es la **hipotesis de la penumbra** (Radiance Cascades, Sannikov; el
//   tutorial de `jason.today/rc` lo formula asi):
//
//     1. la resolucion ESPACIAL necesaria para representar un objeto es INVERSAMENTE proporcional a su
//        distancia;
//     2. la resolucion ANGULAR (cuantas fuentes se distinguen) es PROPORCIONAL a su distancia.
//
//   O sea: cerca hay que tener detalle espacial de 1 bloque y basta UNA fuente; lejos no hace falta
//   detalle espacial ninguno (todo es bajo frecuencia) y hay que SUMAR muchas fuentes. Son dos campos
//   distintos y hay que separarlos:
//
//     NUCLEO = la luz de VANILLA, exacta: `(nivel + 1 - distancia) / 16`, que es un circulo con borde
//              duro a `nivel` bloques. Es de ALTA frecuencia (1 bloque) y lo entrega quien ya lo tiene:
//              el lightmap de vanilla en el vertice y, dentro de la caja, nuestro campo de 1 muestra por
//              bloque. No se agrega NUNCA: agregarlo es lo que hacia el cubo.
//
//     COLA   = lo que vanilla NO tiene: la luz que pasa de `nivel` bloques, `(nivel-1)^2 / (nivel*d^2)`.
//              Es de BAJA frecuencia (varia en decenas de bloques), asi que una rejilla gruesa la
//              representa sin degradarla. Se SUMA entre fuentes (es lo que hace que un pueblo se lea de
//              noche y una antorcha sola no) y esta ACOTADA por `TAIL_MAX`, asi que no puede saturar a
//              blanco por mucha lava que haya.
//
//   Consecuencia, y es la que pedia el General: **la calidad de la luz no depende de la distancia**,
//   porque lo unico que se abarata lejos (la cola) no tiene detalle que perder, y lo que tiene detalle
//   (el nucleo) no se abarata nunca. La unica luz que se degrada a la distancia es la DINAMICA, que es
//   transitoria por naturaleza.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * EL CONTRATO EN CPU de la luz lejana: la ley (nucleo + cola) y el arbol que agrega SOLO la cola.
 *
 * <p>Es el modelo del kernel {@code field_ladder.csh}: si aqui el error de agregar la cola no cabe en un
 * nivel de 8 bits, el kernel no puede arreglarlo. La puerta es {@code PaseLuzTest}. (o_-)</p>
 */
public final class PaseLuz {

    /** Bloques de la celda hoja: la granularidad mas fina del arbol (una columna de chunk). */
    public static final int HOJA = 16;
    /** Los lados de los niveles del arbol, del mas grueso al mas fino. */
    public static final int[] LADOS = {256, 128, 64, 32, HOJA};
    /** El error maximo que se acepta POR NODO, en 8 bits, y se mide sobre la COLA (es lo unico que se
     *  agrega). Se relajo a 1/255 al medir: el error total real sale muy por debajo de la suma de los
     *  presupuestos (los nodos donde se para el descenso apenas coinciden). */
    public static final float ERROR_MAX = 1f / 255f;
    /** La distancia minima de la ley de la cola (la celda mas fina del muestreo). */
    public static final int DIST_MIN = 8;

    /**
     * EL NUCLEO ES LA LUZ DE VANILLA: `(nivel + 1 - d) / 16`.
     *
     * <p>El 16 no es un gusto: es el denominador de la tabla de luz de Minecraft (el nivel 15 da 1,0 y
     * cada bloque que te alejas resta 1/16). Con esto el charco de una antorcha (nivel 14) acaba
     * EXACTAMENTE donde acaba en vanilla, a 14 bloques, y su valor en el bloque de al lado es 15/16, el
     * mismo que pinta el lightmap. Eso es lo que permite combinarlo con `max` sin que se note una
     * costura: las dos autoridades miden lo mismo. (o_-)</p>
     */
    public static final float ESCALA_NUCLEO = 16f;

    /**
     * EL TOPE DE LA COLA (0,2 = 51/255).
     *
     * <p>La cola es la parte DEBIL de la luz: por definicion empieza donde el nucleo ya vale 0. Su tope
     * no es un numero de gusto, es la garantia de que **el campo lejano no puede pintar blanco**: con
     * la lava de una columna sumando ~31.000 de intensidad (medido en el log de la corrida del 16-11:
     * `max=31882`), sin tope la cola valia 1,0 a 180 bloques y el terreno entero salia a 255. (x_x)</p>
     *
     * <p>[DELTA] (2026-11-16, noche 2) **BAJA DE 0,2 A 0,12 Y ESO ES LO QUE MATA EL VELO.** Con 51/255
     * el resplandor lejano de un campo de lava ponia un 20 % de luz sobre TODO el terreno visible: la
     * captura del General lo enseño como una capa de pintura marron. 31/255 se lee como resplandor.</p>
     */
    /**
     * [DELTA] LUMINA 2.0 (2026-11-19, T15) **EL TOPE ES LO UNICO QUE MANDA EN EL CAMPO LEJANO: 0,12 -> 0,20.**
     *
     * <p>MEDIDO: a 86/180 bloques de un lago de lava la ganancia 32 da EXACTAMENTE lo mismo que la 16
     * (suelo identico nivel a nivel, muros +1/+2 de 255). El campo ya esta SATURADO en el tope, asi que
     * lo unico que fija el brillo de todo el campo lejano es este numero. Con 0,12 el suelo recibia
     * 6/255 de ambar (se lee, pero poco: el General dice que "apenas se aleja se ve el degradamiento") y
     * un muro a 180 bloques 13/255.</p>
     *
     * <p>0,20 no repite el velo del 16-11 aunque sea EL MISMO numero que se probo entonces: aquella vez
     * la cola entraba SIN direccion (escalar isotropo) y con la radiancia vieja (`(L-1)^2/L` = 12 en vez
     * de 1). Ahora la cara que no mira a la fuente recibe el 35 % (`ORG_COLA_AMBIENTE`) y el suelo un
     * 35 %, no el 100 %. (o_-)</p>
     */
    public static final float TAIL_MAX = 0.2f;

    /** Un nodo del arbol: un grupo de fuentes (o, en la hoja, las fuentes mismas). (o_-) */
    private static final class Nodo {
        final int lado;
        float si;          // SUM de la intensidad de la COLA
        float sx;
        float sy;
        float sz;
        float sr;
        float sg;
        float sb;
        int cuenta;
        Nodo[] hijos;      // null en la hoja
        ArrayList<int[]> emisores;   // solo en la hoja: {x, y, z, nivel, color}

        Nodo(int lado) {
            this.lado = lado;
        }
    }

    private final HashMap<Long, Nodo> raices = new HashMap<>();
    private final HashMap<Long, Nodo> porNivel = new HashMap<>();
    /** Coste: nodos y emisores leidos desde el ultimo {@link #reiniciarCoste()}. (o_-) */
    private long visitas;

    private static long clave(int nivel, int gx, int gz) {
        return ((long) nivel << 42) ^ (((long) (gx & 0x1FFFFF)) << 21) ^ (gz & 0x1FFFFF);
    }

    public static int floorDiv(int a, int b) {
        return Math.floorDiv(a, b);
    }

    // ------------------------------------------------------------------------------------------
    // LA LEY
    // ------------------------------------------------------------------------------------------

    /**
     * EL NUCLEO: la luz de vanilla en un punto, con borde duro a `nivel` bloques.
     *
     * <p>No se agrega nunca (ver la cabecera del fichero). Lo entrega el lightmap de vanilla fuera de la
     * caja y el campo horneado dentro, los dos a 1 muestra por bloque. (o_-)</p>
     */
    public static float nucleo(int nivel, int dist) {
        if (nivel <= 0) {
            return 0f;
        }
        return Math.max(0f, (nivel + 1 - dist) / ESCALA_NUCLEO);
    }

    /**
     * LA COLA: lo que vanilla no tiene, `R(L) / d^2` con `R(L) = (L/15)^2` (la radiancia), y CERO dentro
     * del circulo.
     *
     * <p>Es lo que hace que un pueblo se lea a 100 bloques y una antorcha sola no, pero sin el 12x de
     * mas que covertia el mundo en un barniz (ver {@link #intensidadDeNivel}). En el cruce vale
     * `R/L^2` (0,0044 para una antorcha), que es 14 veces menos que el ultimo escalon del nucleo
     * (1/16): no hay anillo. (⌒‿⌒)</p>
     */
    public static float cola(int nivel, int dist) {
        if (nivel <= 1 || dist <= nivel) {
            return 0f;
        }
        float d = Math.max(dist, 1);
        return intensidadDeNivel(nivel) / (d * d);
    }

    /** La ley COMPLETA de un emisor (nucleo + cola), en 0..1. (o_-) */
    public static float peso(int nivel, int dist) {
        return nucleo(nivel, dist) + cola(nivel, dist);
    }

    /**
     * [DELTA] LUMINA 2.0 P8 (2026-11-18): **LA COLA DE UN GRUPO ES LA DE UN AREA LIGHT, NO LA DE UN
     * PUNTO.**
     *
     * <p>Un nodo del arbol no es una fuente: es un grupo de fuentes de lado {@code lado}. Tratarlo
     * como un punto con {@code 1/d^2} tiene los dos defectos de siempre: de cerca explota y de lejos
     * se apaga como una cerilla. La irradiancia de una superficie emisiva de radio {@code r = lado/2}
     * vista desde una distancia {@code d} es {@code E / (d^2 + r^2)}:</p>
     * <ul>
     *   <li>con {@code d >> r} es el {@code 1/d^2} de siempre (el campo lejano no cambia: G1);</li>
     *   <li>con {@code d ~ r} vale la mitad y no crece sin freno al acercarse;</li>
     *   <li>y una lava de 30x30 conserva su TAMANO ANGULAR a cientos de bloques.</li>
     * </ul>
     *
     * <p>ESPEJO de {@code field_ladder.csh} (allí: {@code inten / float(dm*dm + int(radio*radio))}).
     * Con {@code lado = 0} devuelve EXACTAMENTE la ley de punto, que es el contrato de la hoja (sus
     * fuentes se suman una a una).</p>
     */
    public static float colaDeArea(float energia, int dist, int lado) {
        float d = Math.max(dist, 1);
        float r = Math.max(0, lado) * 0.5f;
        return energia / (d * d + r * r);
    }

    // ------------------------------------------------------------------------------------------
    // LA FORMA DEL CHARCO (F14): el instrumento
    // ------------------------------------------------------------------------------------------
    //
    // [DELTA] (2026-11-17, noche 5) ESTAS FUNCIONES SON EL INSTRUMENTO, no el horneado.
    //
    // POR QUE EXISTEN: el reporte del General -"es muy caotico, en los bordes tiene mas intensidad de
    // forma desorganizada y la intensidad no es uniforme desde el centro", "quiero que sea lo mas
    // circular posible"- es un problema de FORMA, y una forma no se juzga con una captura (landmine
    // 74). Con estas funciones un test mide el charco en NUMEROS: perfil axial, perfil diagonal y
    // circularidad (min/max del anillo a radio euclidiano constante).
    //
    // OJO: el horneado NO las llama (el kernel y su espejo de CPU usan enteros a proposito, porque la
    // sonda [FieldProbe] compara bytes exactos). `CharcoFormaTest` comprueba que las tres cuentas dicen
    // lo mismo; si divergen, la puerta se pone roja. (o_O)

    /**
     * LA DISTANCIA QUE DEFINE LA FORMA DEL CHARCO, en bloques.
     *
     * <p>[DELTA] (2026-11-17, noche 5) **EUCLIDIANA, NO L1.** Era `|dx|+|dy|+|dz|` (el rombo de
     * vanilla: isosuperficies octaedricas). En un suelo llano el charco salia un DIAMANTE y la
     * intensidad a la misma distancia REAL cambiaba hasta un 30 % segun la direccion -"no es
     * uniforme", "los bordes desorganizados"-. Euclidiana da CIRCULO. Coste declarado: con el mismo
     * alcance el area pasa de `2*L^2` (rombo) a `pi*L^2` (circulo) => 1,57x; la palanca para
     * contenerlo es {@link #ALCANCE_K}.</p>
     */
    public static double distanciaDelCharco(int dx, int dy, int dz) {
        // La raiz ENTERA (floor), no el double: el horneado trabaja en enteros y la forma que ve el
        // jugador es ESTA (el redondeo de la rejilla de 1 muestra/bloque se interpola en el vertex).
        return Math.floor(Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz));
    }

    /**
     * EL BRILLO DE UNA MUESTRA CON **UNA** FUENTE, en 0..1 y en las unidades del horneado (SIN la
     * ganancia 1,5 del lightmap, que se aplica en la composicion).
     *
     * <p>La curva es la de vanilla: `x = (alcance - d)/15`, `brillo = x/(4-3x)` (ESPEJO de
     * `getBrightness` de `LightTexture`, ver `luz-clusters.md` §7-decies). Lo unico que cambia con F14
     * es la `d`.</p>
     */
    public static double brilloDeUnaFuente(double alcance, double distancia) {
        double x = (alcance - distancia) / 15.0;
        if (x <= 0.0) {
            return 0.0;                     // fuera del alcance: cero (la curva llega a 0, no hay corte)
        }
        if (x > 1.0) {
            x = 1.0;
        }
        return x / (4.0 - 3.0 * x);
    }

    /** El alcance EFECTIVO de un emisor: su nivel (el tope entero es `organellium.light.field.range`). */
    public static double alcanceDe(int nivel) {
        return Math.min(nivel, 15);
    }

    /** El AREA de un charco, en bloques de suelo (para publicar el coste de pasar de rombo a circulo). */
    public static double areaDe(int nivel) {
        double r = alcanceDe(nivel);
        return Math.PI * r * r;
    }

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19) **EL CROMA: CUANTO COLOR LLEVA LA LUZ (perilla de JUEGO).**
     *
     * <p><b>EL DEFECTO QUE ABRE</b> (reportado por el General el 19-11 tras jugar): "algo que extrano
     * del anterior sistema es que era mas saturado: la lava ahora es como muy apagada cuando antes era
     * muy naranja rojiza, o la redstone era full rojo".</p>
     *
     * <p><b>[DELTA] 2026-11-19 (T5): `croma` YA NO COMPENSA ENERGIA, SATURA.** Hasta hoy esta constante
     * escalaba `compensa`, que dividia el color por su luminancia para devolverle la energia de vanilla
     * (luma 0,70 contra 0,975). Eso es correcto en FLOTANTE y roto en 8 BITS: la antorcha (255,158,31)
     * pide (384,238,46) y el recorte por canal deja (255,238,46) -el verde al 93 % del rojo, matiz 55
     * grados- => "las antorchas son casi verdosas". MEDIDO en el log del cliente: `torch ->
     * rgb=(1.0, 0.619, 0.1197)` y al shader llegaba (1.0, 0.93, 0.18). Y MEDIDO con la perilla: subir
     * `croma` de 0,8 a 1,0 movia el verde de 241 a 238, o sea que no hacia nada, porque el dano ya
     * estaba hecho en el empaquetado. La energia se devuelve ahora con un ESCALAR en la composicion
     * (`orgPropio`: `k = max/luma`), que no puede cambiar el tono porque multiplica los tres canales
     * por lo mismo.</p>
     *
     * <p><b>QUE ES AHORA</b>: una saturacion alrededor de la luminancia -`lum + croma*(canal - lum)`-
     * renormalizada al canal mas fuerte, asi que NO toca la energia (el maximo se queda en 1). `1,0` =
     * el color de la fuente INTACTO (la cromaticidad de su textura: `torch -> (1.0, 0.619, 0.1197)`);
     * `<1` lo acerca al blanco; `>1` lo profundiza y de paso compensa el 20 % de blanco que mete
     * `orgTinte` en el shader. El canal dominante nunca se mueve, asi que esta perilla no puede volver a
     * amarillear una antorcha por mucho que se suba: solo puede bajar los otros dos.</p>
     *
     * <p><b>EL VALOR EFECTIVO SALE EN EL LOG</b> (`[LUMINA] croma=`): sin el, "mas saturado" y "el flag
     * no llego" son la misma foto (landmine 131). (o_-)</p>
     */
    public static final float CROMA =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getFloat("organellium.luz.croma", 1.0f);

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19, T5) **LA SATURACION DEL COLOR DE UNA FUENTE** (0..1 por canal,
     * canal mas fuerte = 1).
     *
     * <p>Se aplica al EMPAQUETAR el color del emisor (`SectionEmitters` y `LadderEmitters`), asi que el
     * horneado, el espejo de CPU y la cola lejana heredan el mismo color sin poder divergir.</p>
     *
     * <p>La forma es la de siempre para saturar sin tocar la energia: se lleva cada canal hacia su lado
     * respecto a la luminancia y se renormaliza al maximo. Con `croma = 1` es la IDENTIDAD (el color de
     * la fuente tal cual), y por construccion el canal dominante se queda en 1: el recorte por canal que
     * volvia amarilla la antorcha ya no puede ocurrir. (^_^)</p>
     */
    public static float[] tonoSaturado(float r, float g, float b) {
        float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        float r2 = lum + CROMA * (r - lum);
        float g2 = lum + CROMA * (g - lum);
        float b2 = lum + CROMA * (b - lum);
        float m = Math.max(r2, Math.max(g2, b2));
        if (m <= 1e-5f) {
            return new float[]{1.0f, 1.0f, 1.0f};      // negro no es un color de luz (o_-)
        }
        return new float[]{r2 / m, g2 / m, b2 / m};
    }

    /** El mismo tono, en 0..255 (el empaquetado de `SectionEmitters`). (o_-) */
    public static int[] tonoSaturado255(int r, int g, int b) {
        float[] t = tonoSaturado(r / 255.0f, g / 255.0f, b / 255.0f);
        return new int[]{
                Math.max(0, Math.min(255, Math.round(t[0] * 255.0f))),
                Math.max(0, Math.min(255, Math.round(t[1] * 255.0f))),
                Math.max(0, Math.min(255, Math.round(t[2] * 255.0f)))};
    }

    // ---- [DELTA] (2026-11-17, noche 9) F15: EL REBOTE FINO (luz indirecta con color) ----

    /**
     * [DELTA] (2026-11-17, noche 9) **EL PESO DEL REBOTE FINO, EN PUNTO FIJO 0..255.**
     *
     * <p>[DELTA] LUMINA 2.0 P6-bis (2026-11-18) <b>SUBIDO DE 64 (0,25) A 255 (1,00), Y ES UNA
     * CORRECCION, NO UN GUSTO.</b> Medido con la puerta `GiTest`: con 0,25 el rebote de una muestra
     * junto a una superficie a plena luz valia <b>1,9 %</b> de la luz directa (0,25 x 0,463 de
     * reflectancia / 6 vecinos), o sea INVISIBLE -ese era el motivo real de que "encender el rebote no
     * cambiara nada"-. Con 1,00 vale el <b>7,7 %</b>, que es exactamente "lo que reflejan las 6 caras
     * repartido entre ellas": la MEDIA sobre 6 ya es la distribucion que conserva la energia, asi que
     * el factor tiene que ser 1. Con 0,25 se estaba tirando el 75 % de la luz que rebota.</p>
     *
     * <p>Y sigue acotado por construccion: una MEDIA sobre 6 (no una suma) no puede pasar del maximo
     * de sus entradas, asi que el rebote nunca supera a la fuente (G8). La propagacion (el ping-pong
     * de `field_gi.csh`) converge con radio espectral <= 1/6.</p>
     *
     * <p>ESPEJO EXACTO del `pc.reboteFinoK` del splat (entero 0..255 en el push constant; si un lado
     * cambia, el otro con el). (o_-)</p>
     */
    public static final int REBOTE_FINO_K = 255;

    /**
     * [DELTA] P6-quater (2026-11-18): **EL APORTE DE LA GI EN LA COMPOSICION, EN PORCENTAJE (60).**
     *
     * <p>El equilibrio de la difusion en una sala CERRADA es `directa / (1 - ganancia)`, con ganancia =
     * reflectancia media (~0,46 en piedra) => <b>1,85x</b> la luz directa. Eso es fisicamente correcto
     * (una sala cerrada acumula rebotes) pero nuestra composicion no tiene tonemapping: recorta. Sumado
     * entero, la sala se lava. 0,6 deja el aporte en el orden del <b>+40 %</b> en las zonas dim, que es
     * "el rebote se ve" sin dejar de ser un rebote.</p>
     *
     * <p>ESPEJO de `const float GI_ESCALA` del splat (la puerta
     * `GiPresupuestoTest.laEscalaDelShaderEsLaDeJava` compara el numero).</p>
     */
    public static final int GI_ESCALA_PCT = 60;

    /**
     * [DELTA] LUMINA 2.0 (2026-11-18, noche): **EL SALTO VOCACIONAL SE FUE CON LA INYECCION.**
     *
     * <p>Aqui vivia `SALTO_FRACCION_PCT` (35 %): el tope PROPORCIONAL del salto de 4 bloques. Era el
     * parche de un defecto de fondo -el salto se SUMABA como una fuente constante por frame, y su punto
     * fijo metia ~0,18 de nivel en todo el volumen: medido en `sala`, +132 % de luma y croma 0,028 con
     * cualquier escala-. Ahora el salto es un termino mas de la MISMA media `(cerca + lejos) / 12`, los
     * pesos suman 1 y el punto fijo es el fisico (`K*g*d/(1-K*g)`). Sin inyeccion no hace falta tope.</p>
     */

    /**
     * EL ALBEDO DE UN BLOQUE a partir de su {@code MapColor.col} (lo que pinta el mapa de vanilla).
     *
     * <p>ESPEJO EXACTO del decode del SSBO de albedo en el splat: {@code (col>>16)&255, (col>>8)&255,
     * col&255}. Puro y sin registro, para que la puerta corra en JUnit (landmine 46). (o_-)</p>
     */
    public static int[] albedoDe(int mapColorArgb) {
        return new int[]{(mapColorArgb >> 16) & 255, (mapColorArgb >> 8) & 255, mapColorArgb & 255};
    }

    /**
     * [DELTA] (2026-11-17, noche 9) **EL REBOTE FINO DE UNA MUESTRA DE AIRE (F15).**
     *
     * <p><b>QUE ES</b>: la luz indirecta de muestra a muestra (1 bloque). Cada muestra de AIRE junta lo
     * que reflejan sus vecinos SOLIDOS: {@code FACTOR * media de (luz recibida x albedo)}. Es lo que le
     * falta a una sala iluminada por una antorcha -el 90 % de la escena a negro-: sin rebote solo existe
     * la luz directa, y las caras que no ven la fuente no existen.</p>
     *
     * <p><b>POR QUE SOLO LOS SOLIDOS</b>: un vecino de aire no refleja (no tiene albedo) y un vecino
     * solido no TRANSMITE, solo recibe y devuelve una fraccion => la luz no atraviesa el muro: para
     * llegar a la sala de al lado tiene que pasar por una muestra de aire que no ve nada de la primera.
     * Es el defecto del rebote viejo (P8) resuelto por construccion.</p>
     *
     * <p><b>POR QUE LA MEDIA Y NO LA SUMA</b>: con la suma, una esquina con 6 vecinos solidos devolveria
     * 6 veces el factor y la energia creceria por iteracion; con la media el maximo es el factor y una
     * sala cerrada CONVERGE (la puerta (d) lo mide). ESPEJO EXACTO de la formula del splat.</p>
     *
     * @param luz    la luz (r,g,b en 0..255) que RECIBE cada uno de los 6 vecinos, o {@code null} si ese
     *               vecino es AIRE (no refleja)
     * @param albedo el albedo (r,g,b en 0..255) del vecino; importa solo donde {@code luz != null}
     * @param k255   el factor en punto fijo (0..255; ver {@link #REBOTE_FINO_K})
     * @return el rebote en 0..255 por canal (maximo {@code k255}: no puede pintar blanco)
     */
    public static int[] reboteFino(int[][] luz, int[][] albedo, int k255) {
        double sr = 0.0;
        double sg = 0.0;
        double sb = 0.0;
        for (int i = 0; i < 6; i++) {
            if (luz[i] == null || albedo[i] == null) {
                continue;                   // vecino de aire: no refleja
            }
            // [DELTA] LUMINA 2.0 P6 (2026-11-18): **LA REFLECTANCIA ES UN ESCALAR.**
            // Antes el albedo entraba POR CANAL, asi que el material teñia la luz (un suelo de
            // redstone devolvia luz roja con una fuente blanca). Con la luma, el rebote lleva el color
            // de la LUZ y el material solo escala: G7b se cumple por construccion (dE = 0).
            double refl = reflectancia(albedo[i]);
            sr += luz[i][0] * refl;
            sg += luz[i][1] * refl;
            sb += luz[i][2] * refl;
        }
        // media sobre los 6 (los aires cuentan como cero): max = k255 (el 25 % de la luz del vecino).
        // REDONDEO, no truncado: un canal debil (33 de azul antorcha x 0,46 de piedra) vale 0,6 =>
        // truncado muere a CERO y el rebote pierde el canal. ESPEJO del splat.
        return new int[]{
                (int) Math.round(sr * k255 / (6.0 * 255.0)),
                (int) Math.round(sg * k255 / (6.0 * 255.0)),
                (int) Math.round(sb * k255 / (6.0 * 255.0))};
    }

    /**
     * [DELTA] LUMINA 2.0 P6 (2026-11-18): **LA REFLECTANCIA DE UN MATERIAL, EN 0..1 Y SIN CROMA.**
     *
     * <p>Es la LUMA del {@code MapColor} (no su color): el material decide cuanto devuelve, y el tono
     * lo pone la luz. Es la mitad de la ley de P6 - la otra mitad es que la media es sobre 6 y esta
     * topada por {@link #REBOTE_FINO_K}, asi que la GI no puede crecer con los frames (G6).</p>
     *
     * <p>Los pesos son los MISMOS que la {@code LUMA} del splat (0,299 / 0,587 / 0,114) para que el
     * espejo sea espejo.</p>
     */
    public static double reflectancia(int[] albedoRgb) {
        return (0.299 * albedoRgb[0] + 0.587 * albedoRgb[1] + 0.114 * albedoRgb[2]) / 255.0;
    }

    /**
     * EL COEFICIENTE DE LA COLA de un emisor de nivel L: **su RADIANCIA**, en unidades de vanilla
     * (luz de brillo pleno = 1). Un bloque de nivel 15 emite 1,0; una antorcha (14), 0,87.
     *
     * <p>[DELTA] (2026-11-16, noche) AQUI ESTABA EL DEFECTO QUE ARRUINABA EL COLOR: valia
     * `(L-1)^2/L`, o sea **12** para una antorcha y **12** por cada bloque de lava. Ese 12 sale de
     * fingir que la rampa de vanilla (`1 bloque por nivel, cero a L`) es una cola `1/d^2`, y no lo es:
     * vanilla corta en seco a 15 bloques, su radiancia es ~1. Con 12, un lago de lava de 40x40 (1.600
     * bloques) sumaba **19.134** y la cola se quedaba PLANO a tope (51/255) por
     * `raiz(19134/0.2)` = **309 bloques** — el mundo entero barnizado de marron (la captura del
     * 16-11), y los charcos saturados a blanco (los tres canales a 1 = color perdido). Con la
     * radiancia, ese lago llega a 0,14 a 100 bloques y 0,015 a 300: un resplandor, no un barniz.
     * (x_x)</p>
     */
    public static float intensidadDeNivel(int nivel) {
        if (nivel <= 0) {
            return 0f;
        }
        float n = Math.min(nivel, 15) / 15f;
        return n * n;
    }

    private static int cheb(int ax, int ay, int az, int bx, int by, int bz) {
        return Math.max(Math.abs(ax - bx), Math.max(Math.abs(ay - by), Math.abs(az - bz)));
    }

    // ------------------------------------------------------------------------------------------
    // EL ARBOL (agrega SOLO la cola)
    // ------------------------------------------------------------------------------------------

    public void vaciar() {
        raices.clear();
        porNivel.clear();
    }

    /** Anade una fuente: entra en la cadena de nodos (una por nivel) y en la hoja, que la guarda ENTERA. */
    public void anadir(int x, int y, int z, int nivel, int color) {
        float i = intensidadDeNivel(nivel);
        if (i <= 0f) {
            return;
        }
        for (int n = 0; n < LADOS.length; n++) {
            int lado = LADOS[n];
            int gx = floorDiv(x, lado);
            int gz = floorDiv(z, lado);
            long k = clave(n, gx, gz);
            Nodo nodo = porNivel.get(k);
            if (nodo == null) {
                nodo = new Nodo(lado);
                // [DELTA] (2026-11-16) EL NIVEL 0 TAMBIEN VIVE EN `porNivel`: si solo estuviera en
                // `raices`, el nivel 1 no encontraria a su padre al engancharse y el arbol se quedaria
                // en RAICES SIN HIJOS. El sintoma era exactamente el que se mide: `visitas/punto = 1.0`
                // y un error de 188 niveles (nunca bajaba). (x_x)
                porNivel.put(k, nodo);
                if (n == 0) {
                    raices.put(k, nodo);
                } else {
                    int ladoPadre = LADOS[n - 1];
                    Nodo padre = porNivel.get(clave(n - 1, floorDiv(x, ladoPadre), floorDiv(z, ladoPadre)));
                    if (padre != null) {
                        if (padre.hijos == null) {
                            padre.hijos = new Nodo[4];
                        }
                        int hx = ((gx % 2) + 2) % 2;
                        int hz = ((gz % 2) + 2) % 2;
                        padre.hijos[hx + 2 * hz] = nodo;
                    }
                }
            }
            nodo.si += i;
            nodo.sx += i * x;
            nodo.sy += i * y;
            nodo.sz += i * z;
            nodo.sr += i * (color & 255);
            nodo.sg += i * ((color >> 8) & 255);
            nodo.sb += i * ((color >> 16) & 255);
            nodo.cuenta++;
            if (n == LADOS.length - 1) {
                if (nodo.emisores == null) {
                    nodo.emisores = new ArrayList<>();
                }
                nodo.emisores.add(new int[]{x, y, z, nivel, color});
            }
        }
    }

    private static int[] centroide(Nodo n) {
        return new int[]{Math.round(n.sx / n.si), Math.round(n.sy / n.si), Math.round(n.sz / n.si)};
    }

    /** La cola de un nodo a distancia `d`: `I/d^2`, acotada por {@link #TAIL_MAX}. (o_-) */
    public static float irradianciaNodo(float intensidad, int d) {
        float dd = Math.max(d, DIST_MIN);
        return Math.min(TAIL_MAX, intensidad / (dd * dd));
    }

    /**
     * LO QUE ENTREGA EL SISTEMA: el nucleo exacto (lo pinta vanilla / la caja) + la cola del arbol.
     *
     * <p>El nucleo es exacto aqui porque en el juego tambien lo es: no lo calculamos, lo heredamos del
     * lightmap del vertice y del campo de 1 muestra por bloque. Lo unico que este modelo APROXIMA es la
     * cola, y es lo que mide el gate. (o_-)</p>
     */
    public float irradiancia(int px, int py, int pz) {
        return Math.min(1f, nucleoExacto(px, py, pz) + colaDelArbol(px, py, pz));
    }

    /** LA REFERENCIA: nucleo exacto + cola exacta (la suma de todas las fuentes). (o_-) */
    public float exacta(int px, int py, int pz) {
        return Math.min(1f, nucleoExacto(px, py, pz) + colaExacta(px, py, pz));
    }

    /** El nucleo en un punto: el MAXIMO de las fuentes (asi es el motor de luz de vanilla). (o_-) */
    public float nucleoExacto(int px, int py, int pz) {
        float m = 0f;
        for (Nodo hoja : porNivel.values()) {
            if (hoja.emisores == null) {
                continue;
            }
            for (int[] e : hoja.emisores) {
                float v = nucleo(e[3], cheb(px, py, pz, e[0], e[1], e[2]));
                if (v > m) {
                    m = v;
                }
            }
        }
        return m;
    }

    /** La cola EXACTA en un punto: la suma de todas las fuentes, acotada. (o_-) */
    public float colaExacta(int px, int py, int pz) {
        return Math.min(TAIL_MAX, colaExactaCruda(px, py, pz));
    }

    /**
     * [DELTA] (2026-11-16, noche 2) La cola EXACTA **SIN ACOTAR**: la suma fisica de todas las fuentes.
     *
     * <p>Existe porque el kernel ya no recorta en duro: satura suave (`magnitudEscrita`). Sin este metodo
     * no se puede comprobar que la saturacion suave hace lo que dice, porque el valor recortado esconde
     * justo el numero que se satura. (o_-)</p>
     */
    public float colaExactaCruda(int px, int py, int pz) {
        float s = 0f;
        for (Nodo hoja : porNivel.values()) {
            if (hoja.emisores == null) {
                continue;
            }
            for (int[] e : hoja.emisores) {
                s += cola(e[3], cheb(px, py, pz, e[0], e[1], e[2]));
            }
        }
        return s;
    }

    /**
     * [DELTA] (2026-11-16, noche 2) **LO QUE ACABA ESCRITO EN EL ATLAS**: `x/(1+x)` con
     * `x = suma/TAIL_MAX`. ESPEJO de `float mag = x / (1.0 + x);` del kernel.
     *
     * <p>El recorte duro (`min(suma, TAIL_MAX)`) hacia que TODO lo que pasaba del tope valiera exactamente
     * lo mismo: alrededor de un lago de lava se pintaba un disco plano del tope de mas de 90 bloques, con
     * escalon en el borde, y eso se lee como una capa de pintura. La saturacion suave es monotona, no
     * tiene escalon y sigue apuntando al tope, asi que lo que se ve es un gradiente. (⌒‿⌒)</p>
     */
    public static float magnitudEscrita(float suma) {
        float x = Math.max(0f, suma) / TAIL_MAX;
        return x / (1f + x);
    }

    /** El radio (en bloques) donde la magnitud escrita llega al 90 % del tope: `raiz(I/(9*TAIL_MAX))`. (o_-) */
    public static float radioDeNoventa(float intensidad) {
        return (float) Math.sqrt(Math.max(0f, intensidad) / (9f * TAIL_MAX));
    }

    /** La cola que devuelve el ARBOL (lo que se porta al kernel). (o_-) */
    public float colaDelArbol(int px, int py, int pz) {
        float suma = 0f;
        for (Nodo raiz : raices.values()) {
            suma += suma(raiz, px, py, pz);
        }
        return Math.min(TAIL_MAX, suma);
    }

    private float suma(Nodo n, int px, int py, int pz) {
        visitas++;
        if (n.si <= 0f) {
            return 0f;
        }
        if (n.emisores != null) {
            // HOJA: la cola EXACTA de sus fuentes. Aqui no hay aproximacion ninguna.
            float s = 0f;
            for (int[] e : n.emisores) {
                visitas++;
                s += cola(e[3], cheb(px, py, pz, e[0], e[1], e[2]));
            }
            return s;
        }
        int[] c = centroide(n);
        int d = Math.max(1, cheb(px, py, pz, c[0], c[1], c[2]));
        // CRUDO (sin el tope): el criterio de error tiene que medirse sobre la luz REAL, no sobre la
        // recortada, o un grupo muy brillante pasaria el filtro con un error de bulto.
        float crudo = n.si / (float) (Math.max(d, DIST_MIN) * Math.max(d, DIST_MIN));
        float error = crudo * ((float) n.lado / d) * ((float) n.lado / d);
        if (n.hijos == null || error <= ERROR_MAX) {
            return crudo;
        }
        float s = 0f;
        for (Nodo h : n.hijos) {
            if (h != null) {
                s += suma(h, px, py, pz);
            }
        }
        return s;
    }

    /**
     * EL TONO de la luz en un punto: `rgb` 0..1 con el canal mas fuerte a 1. Es el color medio de las
     * fuentes que iluminan ese punto, ponderado por lo que dan **ahi** (nucleo + cola).
     *
     * <p>[DELTA] (2026-11-16, tarde) ESTO ES LO QUE MANTIENE EL COLOR A LA DISTANCIA. El atlas guarda el
     * tono normalizado y la magnitud aparte, asi que el color tiene 8 bits enteros a cualquier distancia
     * (premultiplicado, una antorcha a 300 bloques se queda en 1/255 y su naranja se colapsa). Y el
     * `max` del final NO lo toca: la luz de bloque de vanilla (blanca) se tiñe con este tono, asi que el
     * pueblo se ve naranja a 300 bloques en vez de gris. (⌒‿⌒)</p>
     *
     * <p>Blanco = neutro (no tiñe) cuando no hay nada: es el mismo valor que da una fuente blanca, asi
     * que no hace falta una bandera de "hay dato". (o_-)</p>
     */
    public float[] tono(int px, int py, int pz) {
        double mejorW = 0;
        double r = 0;
        double g = 0;
        double b = 0;
        for (Nodo hoja : porNivel.values()) {
            if (hoja.emisores == null) {
                continue;
            }
            for (int[] e : hoja.emisores) {
                int d = cheb(px, py, pz, e[0], e[1], e[2]);
                // [DELTA] (2026-11-17, noche 2) EL PESO ES `1/d^2` SIN UMBRAL Y MANDAN LA FUENTE
                // DOMINANTE, NO LA MEDIA.
                //
                // POR QUE NO LA MEDIA: con el promedio ponderado, una celda con una antorcha y una lampara
                // de redstone daba un color intermedio para las DOS, y el General lo describio como "al
                // alejarme las luces no mantienen su color, se van a naranja todas". Una celda no TIENE un
                // color: tiene el color de la fuente que manda en ella. ESPEJO de `orgVotaTono` del kernel.
                double dm = Math.max(d, 1);
                double p = 1.0 / (dm * dm);
                if (p > mejorW) {
                    mejorW = p;
                    r = e[4] & 255;
                    g = (e[4] >> 8) & 255;
                    b = (e[4] >> 16) & 255;
                }
            }
        }
        double m = Math.max(r, Math.max(g, b));
        if (mejorW <= 0 || m <= 0) {
            return new float[]{1f, 1f, 1f};
        }
        return new float[]{(float) (r / m), (float) (g / m), (float) (b / m)};
    }

    public void reiniciarCoste() {
        visitas = 0;
    }

    public long visitas() {
        return visitas;
    }

    /** Cuantas hojas tienen luz (telemetria / escenas vacias). (o_-) */
    public int hojasConLuz() {
        int t = 0;
        for (Nodo n : porNivel.values()) {
            if (n.emisores != null) {
                t++;
            }
        }
        return t;
    }

    /** La intensidad de cola de un lado y una celda del mundo, para las puertas. (o_-) */
    public float intensidadDe(int lado, int wx, int wz) {
        int n = -1;
        for (int k = 0; k < LADOS.length; k++) {
            if (LADOS[k] == lado) {
                n = k;
            }
        }
        if (n < 0) {
            throw new IllegalArgumentException("lado no declarado: " + lado);
        }
        Nodo nodo = porNivel.get(clave(n, floorDiv(wx, lado), floorDiv(wz, lado)));
        return nodo == null ? 0f : nodo.si;
    }
}
