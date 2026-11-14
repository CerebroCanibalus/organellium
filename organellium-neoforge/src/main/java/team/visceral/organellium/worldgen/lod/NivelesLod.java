// [DELTA] (2026-10-31) - Module: neoforge
//
// LA GEOMETRIA DE LOS NIVELES DEL LOD Y EL REPARTO DE LA ARENA, EN UN SOLO SITIO.
//
// POR QUE EXISTE ESTA CLASE: el lado del nodo, los chunks por lado, el coste tipico de una columna y
// el reparto del presupuesto estaban EN TRES SITIOS a la vez (`ArbolLod.ladoBloques`,
// `FuenteAlmacen.ladoBloques`/`ladoChunks`, `FuenteAlmacen.repartirPresupuesto`) y los tres tenian
// el mismo numero magico: **3 niveles**. Con `Math.min(2, nivel)`, `new int[3]` y un `REPARTO` de
// tres porcentajes, subir a los niveles 3 y 4 no era anadir un nivel: era cazar todos los sitios
// donde el 3 estaba escrito a mano. Aqui el numero vive UNA vez (`MAX`) y todo lo demas se deriva.
//
// EL NIVEL n (lo mismo que Voxy y que Distant Horizons): la seccion cubre `32 << n` bloques de lado
// y cada voxel son `1 << n` bloques. O sea: nivel 0 = 32 bloques (1 bloque por voxel), nivel 4 =
// 512 bloques (16 bloques por voxel). La MEMORIA por volumen de mundo se divide por 8 en cada
// nivel (la seccion mide siempre 32^3 voxels, y cada voxel cubre el doble de lado), y por eso los
// niveles gruesos son la unica forma de llegar lejos sin OOM. (o_O)
//
// EL REPARTO: el nivel mas grueso paga el ANILLO (lo que se ve al fondo) y lo que sobra se reparte
// entre los finos. Esa separacion no es un gusto: con el presupuesto total, el anillo se comia el
// 96 % y a los finos les quedaban 7.215 vertices, menos que una columna (landmine 63). Y el
// criterio (que nivel merece cada nodo) y el reparto (quien se lleva la arena) son DOS COSAS:
// hacerlos con el mismo numero hace las dos mal (landmine 59). (x_x)
//
// ES PURA: no sabe de Minecraft, ni de la GPU, ni del almacen. Se prueba entera en `NivelesLodTest`.
package team.visceral.organellium.worldgen.lod;

/**
 * La geometria de los niveles del LOD y el reparto de la arena. Ver la cabecera del fichero.
 */
public final class NivelesLod {

    /**
     * [DELTA] (2026-10-31) EL NIVEL MAS GRUESO QUE EXISTE: 4 => nodos de 512 bloques (16 bloques
     * por voxel).
     *
     * <p>El tope NO es arbitrario: `LodSeccion` mete el nivel en 4 bits (`BITS_LVL`), asi que 15
     * seria el maximo del formato. 4 es el que tiene sentido con una vista de 12-32 chunks: la raiz
     * mide 512 bloques, o sea que el anillo entero del LOD cabe en un punado de nodos y el escalon
     * entre niveles cae a 256/512 bloques, donde el nodo mide menos pixeles que el umbral de
     * subdivision. Mas alla de 4 el terreno ya mide menos de un pixel por voxel a cualquier FOV y
     * solo se gana memoria, no detalle. (o_-)</p>
     */
    public static final int MAX = 4;

    /** [DELTA] (2026-10-31) EL LADO EN BLOQUES del nodo de nivel 0. (o_-) */
    public static final int LADO_NIVEL_0 = 32;

    /**
     * [DELTA] (2026-10-31) EL COSTE MEDIDO de una columna, en vertices, por nivel.
     *
     * <p>MEDIDO 31-10 con el mesher greedy: nivel 0 ~14.700 (no los 9.800 de la estimacion vieja,
     * landmine 58), nivel 1 ~7.700, nivel 2 ~5.000. La serie NO baja como el area (que cae 4x por
     * nivel): las caras verticales y la variacion de luz/bloque rompen la fusion del greedy, asi
     * que el coste converge a una meseta en vez de a cero. (o_-)</p>
     */
    private static final int[] TIPICO_MEDIDO = {14_700, 7_700, 5_000};

    /**
     * [DELTA] (2026-10-31) CUANTO CAE LA DIFERENCIA entre dos niveles consecutivos, medido.
     *
     * <p>De 0 a 1 la diferencia es 7.000 y de 1 a 2 es 2.700: ratio 0,386. Es lo que se usa para
     * ESTIMAR los niveles 3 y 4, que todavia no se han medido. Y es una ESTIMACION, no un dato: el
     * numero de verdad lo pone el cache del mesher en cuanto la columna se malla una vez
     * (`FuenteAlmacen.coste`), asi que esto solo decide el primer frame de una celda. Medir antes
     * de fijar en piedra es la leccion de la landmine 58. (o_-)</p>
     */
    private static final double RATIO_CAIDA = 0.386;

    /** [DELTA] (2026-10-31) La tabla completa (medida + extrapolada), calculada UNA vez. (^o^) */
    private static final int[] TIPICO = construirTipicos();

    /**
     * [DELTA] (2026-10-31) EL PESO DE CADA NIVEL FINO en el reparto, de fino a grueso.
     *
     * <p><b>LA REGLA ES LA QUE YA ESTABA, no una nueva.</b> Cada nivel toma su peso de lo que QUEDA
     * (no del total), y el sobrante final va al nivel mas fino. Con dos finos y 699.050 vertices da
     * 468.613 / 105.437 / 125.000 (niveles 0, 1 y el anillo), que es EXACTAMENTE lo que daba el
     * codigo anterior: el cambio es que ahora vale para cualquier numero de niveles, no que reparta
     * distinto. Repartir de verdad por peso (40/30 del total) le quitaria 140.000 vertices al nivel
     * 0, que es el que se mira. (o_-)</p>
     */
    private static final int[] PESO_FINO = {40, 30, 20, 10};

    /**
     * [DELTA] (2026-10-31) LA PARTE DEL NIVEL MAS GRUESO, en porcentaje del presupuesto.
     *
     * <p>Es lo que paga el ANILLO (las columnas del fondo, que se dibujan todas al nivel mas
     * grueso). Medido 31-10: sin esta parte separada, el anillo se comia el 96 % y el nivel 0 se
     * quedaba en CERO columnas (`n0Plan=0`, landmine 63). (x_x)</p>
     */
    private static final int PORCENTAJE_GRUESO = 30;

    /** [DELTA] (2026-10-31) El suelo de la estimacion: una columna nunca es gratis. (o_-) */
    private static final int COSTE_MINIMO = 500;

    private NivelesLod() {
    }

    /**
     * [DELTA] (2026-10-31) EL LADO EN BLOQUES DE UN NODO: {@code 32 << nivel} (32, 64, 128, 256,
     * 512). (o_-)
     */
    public static int ladoBloques(int nivel) {
        return LADO_NIVEL_0 << clamp(nivel);
    }

    /**
     * [DELTA] (2026-10-31) CHUNKS POR LADO del nodo: 0 =&gt; 2, 1 =&gt; 4, 4 =&gt; 32.
     *
     * <p>OJO CON EL DESPLAZAMIENTO: `4 << (nivel - 1)` SE ROMPE CON NIVEL 0 (Java evalua el
     * desplazamiento modulo 32, asi que `-1` es `&lt;&lt; 31`: desborda a NEGATIVO y el lado sale 0,
     * con lo que TODA seccion "cabe dentro del circulo de chunks"). La forma que vale para todos
     * los niveles es `2 &lt;&lt; nivel`. (x_x)</p>
     */
    public static int ladoChunks(int nivel) {
        return 2 << clamp(nivel);
    }

    /** [DELTA] (2026-10-31) Bloques por voxel del nivel: 1, 2, 4, 8, 16. (o_-) */
    public static int bloquesPorVoxel(int nivel) {
        return 1 << clamp(nivel);
    }

    /**
     * [DELTA] (2026-10-31) EL COSTE TIPICO DE UNA COLUMNA (vertices) a este nivel.
     *
     * <p>Medido para 0..2 y extrapolado para 3..4 (ver {@link #RATIO_CAIDA}). (o_-)</p>
     */
    public static int costeTipico(int nivel) {
        return TIPICO[clamp(nivel)];
    }

    /**
     * [DELTA] (2026-10-31) EL REPARTO DE LA ARENA ENTRE LOS NIVELES, en vertices.
     *
     * <p><b>EL NIVEL GRUESO PAGA EL ANILLO.</b> Se calcula el radio que esa parte puede cubrir
     * (`radioQuePaga`) y se le da EXACTAMENTE lo que cuesta ese anillo: ni un vertice mas. Lo que
     * sobra va a los finos por {@link #PESO_FINO}.</p>
     *
     * <p><b>LA SUMA ES EL PRESUPUESTO, AL VERTICE.</b> Cada fino toma su peso de lo que QUEDA y el
     * sobrante final va al nivel mas fino, que es el que se ve: con division entera, cuatro niveles
     * pierden hasta 3 vertices por corte y el nivel 0 es el que se queda sin ellos. (o_-)</p>
     *
     * <p><b>CON UN SOLO FINO (nivelMax = 1, el default) EL ANILLO PASA A COBRAR DE VERDAD.</b> Antes
     * el 30 % se calculaba y se guardaba en `tope[2]`, que el nivel 1 no leia NUNCA: el anillo se
     * dibujaba con lo que le tocara del reparto de los finos (~18 % del total) en vez de con su
     * coste, y la mitad se quedaba sin dibujar. Ahora `tope[1]` es el coste del anillo, ni un
     * vertice mas. Con nivelMax = 2 el reparto sale IDENTICO al de antes. (x_x)</p>
     *
     * @param presupuesto el tope TOTAL de vertices (la arena)
     * @param nivelMax    el nivel mas grueso que se dibuja
     * @return el tope de cada nivel, de 0 a {@code nivelMax} (la longitud es {@code nivelMax + 1})
     */
    public static long[] repartir(long presupuesto, int nivelMax) {
        return repartir(presupuesto, nivelMax, 0);
    }

    /**
     * [DELTA] (2026-11-14) EL REPARTO CON EL RADIO DEL ANILLO FIJADO (el alcance de producto).
     *
     * <p><b>POR QUE HACE FALTA.</b> El reparto de antes sacaba el radio del anillo DEL PRESUPUESTO
     * (`radioQuePaga`), o sea que el alcance del LOD era una consecuencia de la arena: si el
     * presupuesto bajaba, el mundo se encogia y aparecia un borde cuadrado. Con `radioFijo` el
     * alcance es una decision (la vista, la niebla) y lo que decide la arena es <b>el detalle</b>
     * dentro de el. (o_O)</p>
     *
     * <p><b>EL TOPE DE SEGURIDAD.</b> El anillo fijo NO puede comerse la arena entera (si la
     * exigencia es mayor que el 90 % del presupuesto, el radio BAJA a lo que cabe): un alcance que
     * no se puede pagar tiene que degradar a menos distancia, nunca a un borde sin geometria. El
     * numero que de verdad se usa lo publica la sonda (`radio=`). (x_x)</p>
     */
    public static long[] repartir(long presupuesto, int nivelMax, int radioFijo) {
        int max = clamp(nivelMax);
        long[] tope = new long[max + 1];

        // [DELTA] (2026-10-31) UN SOLO NIVEL: no hay anillo que separar (todo es el nivel 0). (o_-)
        if (max == 0) {
            tope[0] = presupuesto;
            return tope;
        }

        // [DELTA] (2026-10-31) LA PARTE DEL NIVEL GRUESO: el anillo, ni un vertice mas. (o_O)
        long parteGruesa = presupuesto * PORCENTAJE_GRUESO / 100L;
        int radio = radioAnillo(presupuesto, max, radioFijo);
        long costeAnillo = (2L * radio + 1L) * (2L * radio + 1L) * costeTipico(max);

        tope[max] = Math.min(presupuesto, costeAnillo);

        // [DELTA] (2026-10-31) Y EL RESTO, ENTRE LOS FINOS, POR PESO. (o_-)
        long resto = presupuesto - tope[max];
        long sumaPesos = 0;

        for (int n = 0; n < max; n++) {
            sumaPesos += pesoFino(n);
        }

        for (int n = 0; n < max && sumaPesos > 0; n++) {
            long parte = resto * pesoFino(n) / sumaPesos;
            tope[n] = parte;
            resto -= parte;
        }

        // [DELTA] (2026-10-31) EL SOBRANTE AL NIVEL MAS FINO: es el que se ve. (o_-)
        tope[0] += resto;

        return tope;
    }

    /**
     * [DELTA] (2026-11-14) EL RADIO DEL ANILLO, CON O SIN ALCANCE FIJO. Puro y determinista: lo
     * llaman el reparto y el que planifica el arbol, y TIENEN que obtener el mismo numero (si no, el
     * arbol pide un anillo que el reparto no pago, y el borde se queda sin geometria). (o_-)
     */
    public static int radioAnillo(long presupuesto, int nivelMax, int radioFijo) {
        int max = clamp(nivelMax);

        if (max == 0) {
            return 0;
        }

        if (radioFijo <= 0) {
            return radioQuePaga(presupuesto * PORCENTAJE_GRUESO / 100L, max);
        }

        long topeSeguro = presupuesto * 9L / 10L;
        long coste = (2L * radioFijo + 1L) * (2L * radioFijo + 1L) * costeTipico(max);

        return coste <= topeSeguro ? radioFijo : radioQuePaga(topeSeguro, max);
    }

    /**
     * [DELTA] (2026-10-31) EL RADIO DEL ANILLO QUE UN PRESUPUESTO PUEDE PAGAR.
     *
     * <p>El anillo son las columnas del nivel mas grueso que caben en su parte: un cuadrado de
     * {@code (2r+1)^2} columnas, cada una a {@link #costeTipico}. Despejando, el radio es
     * {@code (sqrt(tope / coste) - 1) / 2}. (o_-)</p>
     */
    public static int radioQuePaga(long tope, int nivel) {
        int coste = costeTipico(nivel);
        double columnas = Math.sqrt((double) Math.max(1L, tope) / coste);
        int radio = (int) Math.floor((columnas - 1.0) / 2.0);

        return Math.max(1, radio);
    }

    // ------------------------------------------------------------------ dentro

    /**
     * [DELTA] (2026-10-31) LA TABLA DE COSTES: lo medido y, detras, la extrapolacion.
     *
     * <p>La diferencia entre niveles cae con {@link #RATIO_CAIDA}, asi que el coste tiende a una
     * meseta (~3.500 vertices) en vez de a cero: por eso el nivel 4 sigue costando, y por eso el
     * anillo de 512 bloques se paga con vertices y no con nada. (o_-)</p>
     */
    private static int[] construirTipicos() {
        int[] t = new int[MAX + 1];

        for (int n = 0; n <= Math.min(MAX, TIPICO_MEDIDO.length - 1); n++) {
            t[n] = TIPICO_MEDIDO[n];
        }

        int ultimo = Math.min(MAX, TIPICO_MEDIDO.length - 1);
        double delta = (TIPICO_MEDIDO[ultimo] - TIPICO_MEDIDO[ultimo - 1]) * RATIO_CAIDA;

        for (int n = ultimo + 1; n <= MAX; n++) {
            t[n] = Math.max(COSTE_MINIMO, (int) Math.round(t[n - 1] + delta));
            delta *= RATIO_CAIDA;
        }

        return t;
    }

    /** [DELTA] (2026-10-31) El peso de un nivel fino (0..3); los que no existen pesan 0. (o_-) */
    private static int pesoFino(int nivel) {
        return nivel >= 0 && nivel < PESO_FINO.length ? PESO_FINO[nivel] : 0;
    }

    /** [DELTA] (2026-10-31) El nivel, dentro de lo que existe (0..MAX). (o_-) */
    private static int clamp(int nivel) {
        return Math.max(0, Math.min(MAX, nivel));
    }
}
