// [DELTA] (2026-10-31) - Module: neoforge
//
// EL ARBOL DEL LOD: UN NODO SE DIBUJA ENTERO O SE SUBDIVIDE EN SUS 4 HIJOS.
//
// LA REGLA (la de Voxy y Distant Horizons): el LOD es un cuadtree de columnas (nivel 0 = 32
// bloques de lado, y el doble en cada nivel: hasta el 4, o sea 512; en Y el nodo ya lleva su
// columna entera). Un nodo se dibuja ENTERO o se subdivide en sus 4 HIJOS (2x2 en XZ), NUNCA se
// mezcla.
//
// CUANTOS NIVELES HAY: lo dice `NivelesLod.MAX`, no este fichero. Antes el 3 estaba escrito a mano
// en tres sitios (`Math.min(2, ...)`, `new int[3]`, el `guardado` de tres elementos) y subir a los
// niveles 3 y 4 no era anadir un nivel: era cazar el numero por todo el fichero. Ahora la
// aritmetica del nivel vive en `NivelesLod` y aqui solo se recorre lo que esa clase dice. (o_-)
//
// POR QUE NO BASTA CON "CADA COLUMNA ELIGE SU NIVEL" (que es lo que habia): con esa regla, dos
// columnas vecinas acababan en niveles distintos y la costura era un mosaico. MEDIDO 31-10,
// `porNivel=11/29/11` con las columnas de nivel 0 y las de nivel 1 ENCRUZADAS. El arbol pone el
// cambio de nivel en el BORDE de un nodo: una frontera limpia.
//
// EL GRUPO ES ENTERO O NADA: si un solo hijo falla (no hay datos, o su nivel no tiene
// presupuesto), lo dibuja el PADRE (mas tosco, pero barato y SIN HUECO) y se deshace lo hecho. Por
// eso el plan sale recortado POR CONSTRUCCION (un padre y su hijo nunca se dibujan a la vez) y no
// hace falta un corte posterior.
//
// POR QUE ESTA CLASE ESTA APARTE (y no dentro de `FuenteAlmacen`): el arbol NO necesita Minecraft.
// Sacarlo aqui permite probarlo entero (ver `LodArbolTest`), y no es un capricho: el arbol se
// escribio con CUATRO errores de signo y de direccion (todos del dia 31-10), y ninguno se ve en una
// captura: se ven como "el LOD no baja de nivel" o como agujeros. Un test que las Numbers fije es
// un gate de verdad; una captura no es un gate.
//
// LAS CUATRO TRAMPAS (MEDIDAS 31-10, todas en este fichero):
//  1. EL SIGNO: el nivel n es MAS GRUESO cuanto MAS ALTO es (el 0 son 32 bloques y el 2 son 128).
//     El nodo es demasiado grueso cuando `nivel > nivelIdeal` (NO `nivel < nivelIdeal`).
//  2. LA DIRECCION: al subdividir se baja a un nivel MAS FINO (n-1), porque los hijos de un nodo
//     son sus quarters. Con `n+1` se subia al nivel mas grueso, que no existe.
//  3. LA RAIZ NO TIENE PADRE: si los hijos de la raiz fallan, la raiz se dibuja ENTERA (es el
//     ultimo recurso), porque no hay un nodo mas grueso que la cubra.
//  5. EL PEDIDO DEL NIVEL 0 VA ANTES DE MIRAR SI HAY DATOS: el deposito tira el nivel 0 al
//     PUBLICAR la celda, asi que un pedido posterior llega tarde y el nivel 0 no llega nunca.
//  4. EL PRESUPUESTO ES POR NIVEL: el anillo (que se dibuja al nivel mas grueso) se paga con la
//     PARTE del nivel grueso, no con el total (si no, el anillo se come el 96 % y los finos no
//     tienen ni para una columna).
package team.visceral.organellium.render.lod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.NivelesLod;

/**
 * El cuadtree del LOD. Ver la cabecera del fichero.
 */
public final class ArbolLod {

    /** [DELTA] (2026-10-31) EL LADO EN BLOQUES de la columna de nivel 0. (o_-) */
    public static final int LADO_NIVEL_0 = NivelesLod.LADO_NIVEL_0;

    /** [DELTA] (2026-10-31) TOPE DE CELDAS PEDIDAS A NIVEL 0. (o_-) */
    public static final int MAX_PEDIDAS =
            Math.max(1, Integer.getInteger("organellium.lod.almacen.pedidas", 48));

    private ArbolLod() {
    }

    /**
     * [DELTA] (2026-10-31) LO QUE EL ARBOL NECESITA PREGUNTAR DE CADA NODO.
     *
     * <p>Son las cuatro consultas que dependian de Minecraft (el almacen, los chunks, la distancia
     * y el coste): al sacarlas a una interfaz, el arbol entero se puede probar sin juego. (o_-)</p>
     */
    public interface Consulta {

        /** ¿Hay datos (voxels) en este nodo? (o_-) */
        boolean hayDatos(int nivel, int sx, int sz);

        /** ¿El terreno real (los chunks cargados) cubre este nodo entero? (o_-) */
        boolean tapada(int nivel, int sx, int sz);

        /**
         * [DELTA] (2026-10-31) ¿El nodo esta cubierto A MEDIAS por los chunks reales?
         *
         * <p>Es la pregunta que faltaba, y su ausencia era EL CORTE que se ve entre el terreno real y
         * el LOD: una celda parcialmente cubierta se resolvia con "el chunk que mira a la camara" y,
         * con celdas de 128 bloques, eso dejaba hasta <b>128 bloques sin que los dibujara nadie</b>.
         * MEDIDO 31-10 con el histograma: `192-256:D1` y `256-320:D15` (16 columnas en 128 bloques)
         * cuando a 320-384 ya habia `D61`. El usuario lo describio como "chunks invisibles en medio",
         * que es literalmente lo que era. (x_x)</p>
         *
         * <p>La respuesta correcta es la de Voxy: el borde se <b>refina</b> hasta el nivel 0 y se
         * dibuja desde el almacen (que tiene los mismos bloques que el chunk), asi que el LOD
         * <b>conecta</b> con el terreno real en vez de empezar detras. (o_O)</p>
         */
        default boolean parcial(int nivel, int sx, int sz) {
            return false;
        }

        /** La distancia al nodo (en bloques), para el nivel que pide la pantalla. (o_-) */
        double distancia(int nivel, int sx, int sz);

        /** El coste de dibujar este nodo entero, en vertices. (o_-) */
        int coste(int nivel, int sx, int sz);

        /**
         * [DELTA] (2026-10-31) LA COBERTURA MEDIDA EN LA GPU: el lado mayor de la caja proyectada
         * del nodo, en PIXELES. 0 = sin medida (no estaba en el frustum, o la GPU no la midio).
         *
         * <p>Es `default` a proposito: el arbol tiene que poder probarse con una consulta minima
         * (`LodArbolTest`) y la medida es un EXTRA, no un requisito. Sin ella se usa la formula
         * geometrica (`focal / distancia`). (o_-)</p>
         */
        default double coberturaPx(int nivel, int sx, int sz) {
            return 0.0;
        }

        /**
         * [DELTA] (2026-11-14) LA PRIORIDAD DEL NODO: la PORCION DE PANTALLA QUE OCUPA, en pixeles
         * cuadrados (area proyectada de su huella).
         *
         * <p><b>POR QUE EXISTE Y QUE CAMBIA.</b> El presupuesto de arena se gastaba de CERCA A LEJOS:
         * el orden era la distancia al jugador, que es la definicion de "un anillo". Eso gasta el
         * detalle fino en lo que esta cerca del PIE, aunque no se vea (detras de una montana, de
         * espaldas, fuera de la pantalla), y deja sin detalle una ladera lejana que ocupa media
         * pantalla. La regla de Voxy es la contraria: <b>"lo que se ve manda"</b>, y la cantidad que
         * lo dice es el AREA EN PANTALLA (que la GPU ya mide y publica por nodo). (o_O)</p>
         *
         * <p>Devuelve 0 cuando no hay medida: entonces el arbol ordena por distancia (el
         * comportamiento viejo), asi el arbol se puede seguir probando sin GPU. (o_-)</p>
         */
        default double prioridad(int nivel, int sx, int sz) {
            return 0.0;
        }
    }

    /**
     * [DELTA] (2026-10-31) EL PEDIDO DEL NIVEL 0.
     *
     * <p>El deposito TIRA el nivel 0 que no se pide, asi que sin este pedido el arbol no baja
     * nunca. Se pide por el origen en BLOQUES de la celda (no por el indice de seccion), que es
     * como lo entiende el deposito. (o_-) */
    public interface Peticion {

        /** Pide el nivel 0 de la celda que empieza en este bloque. (o_-) */
        void pedirNivel0(int bloqueX, int bloqueZ);
    }

    /**
     * [DELTA] (2026-10-31) EL RESULTADO DEL ARBOL.
     *
     * <p>[DELTA] (2026-10-31) LAS TABLAS POR NIVEL LAS DIMENSIONA EL ARBOL, no una constante: con
     * `new long[3]` y `new int[3]` escritos a mano, un nivel 3 se contaba en el indice 2 (o
     * reventaba) y la sonda publicaba tres numeros para cinco niveles. (x_x)</p>
     */
    public static final class Plan {

        /** Los nodos que se dibujan, en orden (de cerca a lejos). (o_-) */
        public final List<Long> nodos = new ArrayList<>();

        /** Lo gastado por nivel (vertices). Tiene `nivelMax + 1` entradas. (o_-) */
        public final long[] gastado;

        /** Las raices que no se pudieron resolver de ninguna manera (NADIE las dibuja). (o_-) */
        public final List<int[]> huecos = new ArrayList<>();

        /** El nivel de cada nodo del plan (para la sonda: el degradado por nivel). (o_-) */
        public int[] niveles = new int[0];

        /** [DELTA] (2026-10-31) Cuantos nodos hay de cada nivel (0..nivelMax). (o_-) */
        public int[] porNivel;

        /** [DELTA] (2026-10-31) El nivel mas grueso del plan (la raiz del arbol). (o_-) */
        public final int nivelMax;

        Plan(int nivelMax) {
            this.nivelMax = Math.max(0, nivelMax);
            this.gastado = new long[this.nivelMax + 1];
            this.porNivel = new int[this.nivelMax + 1];
        }
    }

    /**
     * [DELTA] (2026-10-31) EL NIVEL QUE PIDE LA PANTALLA (la densidad de pixeles).
     *
     * <p>Un voxel de nivel {@code n} son {@code 2^n} bloques y mide {@code 2^n * pixelesPorBloque}
     * pixeles. Para que se VEA tiene que medir al menos un pixel: {@code 2^n * p >= 1} =&gt;
     * {@code n >= -log2(p)}. Es la formula de Distant Horizons
     * ({@code floor(log_base(distancia / unidad))}) pero con la UNIDAD EN PIXELES (el focal), asi que
     * el LOD se afina solo con una pantalla mayor.</p>
     *
     * @param pixelesPorBloque los pixeles que mide un bloque en esa celda
     * @param nivelMax el nivel mas grueso que existe
     */
    public static int nivelIdeal(double pixelesPorBloque, int nivelMax) {
        if (pixelesPorBloque <= 0.0) {
            return nivelMax;
        }

        double n = Math.ceil(-Math.log(pixelesPorBloque) / Math.log(2.0));

        return Math.max(0, Math.min(nivelMax, (int) n));
    }

    /**
     * [DELTA] (2026-10-31) EL LADO EN BLOQUES DE UN NODO: {@code 32 << nivel} (32, 64, 128, 256,
     * 512).
     *
     * <p>Es lo que convierte la cobertura medida (pixeles) en DENSIDAD (pixeles por bloque): sin
     * esto la medida no se puede comparar con el tamano de un voxel. Delega en {@link NivelesLod},
     * que es el unico sitio donde vive el numero. (o_-)</p>
     */
    public static int ladoBloques(int nivel) {
        return NivelesLod.ladoBloques(nivel);
    }

    /**
     * [DELTA] (2026-10-31) EL PLAN DEL ARBOL.
     *
     * @param c las consultas (el almacen, los chunks, la distancia y el coste)
     * @param focal los pixeles por bloque a un bloque de distancia (del FOV y del framebuffer)
     * @param nivelMax el nivel mas grueso que existe (la raiz del arbol)
     * @param rx las raices en X (indices del nivel {@code nivelMax})
     * @param rz las raices en Z
     * @param tope el presupuesto por nivel (vertices)
     * @param peticion donde se pide el nivel 0 (puede ser null)
     */
    public static Plan planificar(Consulta c, double focal, int nivelMax,
                                  int[] rx, int[] rz, long[] tope, Peticion peticion) {
        Plan plan = new Plan(nivelMax);

        // [DELTA] (2026-10-31) EL TOPE TIENE QUE CUBRIR TODOS LOS NIVELES. Si `tope` es corto, el
        // gasto de un nivel se le cobraria al ultimo que exista en la tabla y el reparto mentiria
        // sin un solo error: mejor reventar con el nombre del problema. (x_x)
        if (tope.length <= plan.nivelMax) {
            throw new IllegalArgumentException("faltan topes: hay " + tope.length
                    + " niveles y el arbol dibuja hasta el " + plan.nivelMax);
        }

        // [DELTA] (2026-11-14) DE CERCA A LEJOS *O* LO QUE MAS SE VE. El presupuesto se gasta en lo que
        // mas ocupa en pantalla (la regla de Voxy); si no hay medida, en lo que esta mas cerca. Es la
        // diferencia entre "un anillo alrededor del jugador" y "la pantalla": un nodo de espaldas ya
        // no se come la arena. (o_O)
        int[] orden = new int[rx.length];
        double[] clave = new double[rx.length];

        for (int i = 0; i < rx.length; i++) {
            orden[i] = i;
            clave[i] = claveOrden(c, nivelMax, rx[i], rz[i]);
        }

        ordenarPorClave(orden, clave);

        for (int i : orden) {
            boolean ok = nodo(c, plan, focal, nivelMax, nivelMax, rx[i], rz[i],
                    tope, peticion, plan.nodos);

            if (!ok) {
                // [DELTA] (2026-10-31) LA RAIZ ES EL ULTIMO RECURSO (trampa 3): si sus hijos no se
                // pudieron subdividir, se dibuja ENTERA, al nivel mas grueso. Sin esto el area de
                // la raiz se queda SIN NADA: no hay un padre mas grueso que la cubra. (o_O)
                if (c.hayDatos(nivelMax, rx[i], rz[i])
                        && cabe(c, plan, tope, nivelMax, rx[i], rz[i])) {
                    dibujar(c, plan, tope, nivelMax, rx[i], rz[i], plan.nodos);
                    continue;
                }

                plan.huecos.add(new int[]{rx[i], rz[i]});
            }
        }

        int[] niveles = new int[plan.nodos.size()];
        int[] porNivel = new int[plan.nivelMax + 1];

        for (int i = 0; i < plan.nodos.size(); i++) {
            int n = LodSeccion.nivelDeClave(plan.nodos.get(i));
            niveles[i] = n;

            if (n >= 0 && n < porNivel.length) {
                porNivel[n]++;
            }
        }

        plan.niveles = niveles;
        plan.porNivel = porNivel;

        return plan;
    }

    /**
     * [DELTA] (2026-10-31) UN NODO DEL ARBOL.
     *
     * @return true si el nodo quedo RESUELTO (dibujado entero, o tapado por los chunks reales);
     *         false si no se pudo (no hay datos, o su nivel no tiene presupuesto): entonces lo
     *         dibuja el PADRE, que es mas grueso y mas barato.
     */
    private static boolean nodo(Consulta c, Plan plan, double focal, int nivelMax,
                                int n, int sx, int sz, long[] tope, Peticion peticion,
                                List<Long> salida) {
        // 1. ¿LO DIBUJA EL TERRENO REAL? (los chunks cargados mandan, no la geometria)
        if (c.tapada(n, sx, sz)) {
            return true;   // resuelto: no hace falta dibujarlo (o_-)
        }

        // 2. EL PEDIDO DEL NIVEL 0, ANTES DE MIRAR SI HAY DATOS (trampa 5).
        //
        // MEDIDO 31-10: el pedido iba DESPUES de la comprobacion de datos, y el deposito tira el
        // nivel 0 AL PUBLICAR la celda. O sea: el pedido llegaba TARDE (la celda ya estaba
        // publicada y su nivel 0 ya era basura) y el nivel 0 no llegaba NUNCA: MEDIDO
        // `conservadas=0` y `n0Ok=0` (cero columnas finas en todo el LOD). La regla: hay que
        // pedir el nivel 0 de la celda ANTES de que el productor la publique. (x_x)
        if (n == 1 && peticion != null) {
            for (int dx = 0; dx < 2; dx++) {
                for (int dz = 0; dz < 2; dz++) {
                    peticion.pedirNivel0(((sx << 1) + dx) * LADO_NIVEL_0,
                            ((sz << 1) + dz) * LADO_NIVEL_0);
                }
            }
        }

        // 3. ¿HAY DATOS EN ESTE NIVEL?
        if (!c.hayDatos(n, sx, sz)) {
            return false;  // sin datos: lo dibuja el padre (o_-)
        }

        // 4. EL NIVEL QUE PIDE LA PANTALLA (la densidad de pixeles)
        //
        // [DELTA] (2026-10-31) LA MEDIDA DE LA GPU MANDA. `coberturaPx` es el lado del nodo en
        // pantalla (pixeles, medido por el compute del cull con la matriz del frame); dividido por
        // su lado en bloques da los PIXELES POR BLOQUE de verdad, con el escorzo incluido. Si no
        // hay medida (la celda no estaba en el frustum) se cae a `focal / distancia`, que es la
        // formula geometrica de siempre: una celda fuera de vista NO se degrada por no verse (si
        // no, al girar la camara el nivel saltaria y el terreno haria pop). (o_O)
        double medido = c.coberturaPx(n, sx, sz);
        double pixelesPorBloque;

        if (medido > 0.0) {
            pixelesPorBloque = medido / ladoBloques(n);
        } else {
            double d = Math.max(1.0, c.distancia(n, sx, sz));
            pixelesPorBloque = focal / d;
        }

        int ideal = nivelIdeal(pixelesPorBloque, nivelMax);

        // [DELTA] (2026-10-31) EL BORDE SE REFINA HASTA EL NIVEL 0, SIEMPRE.
        //
        // Una celda cubierta A MEDIAS por los chunks reales no puede dibujarse entera (su parte
        // cubierta se solaparia con el terreno real) ni saltarse (la parte NO cubierta se quedaria
        // sin que la dibuje nadie: ese era el corte). La unica salida es BAJAR: se subdivide hasta
        // el nivel 0, donde el solape es de 32 bloques como mucho y la geometria sale del mismo
        // almacen que el chunk, asi que el LOD CONECTA con el terreno real. Es la regla de Voxy (el
        // fino sale del chunk real). MEDIDO 31-10: sin esto, `192-256:D1` y `256-320:D15` — 128
        // bloques con 16 columnas, o sea un HUECO del ancho de una celda de nivel 2. (x_x)
        boolean refinar = n > 0 && c.parcial(n, sx, sz);

        // 5. ¿ES DEMASIADO GRUESO? -> SUBDIVIDIR EN LOS 4 HIJOS (el grupo entero o nada)
        //    OJO: el signo (n > ideal) y la direccion (n-1). Ver las trampas 1 y 2 de la cabecera.
        if ((n > ideal || refinar) && n > 0) {
            // LOS 4 HIJOS, EN EL ORDEN DE LA PANTALLA (antes: de cerca a lejos). Ver `claveOrden`.
            int[] hx = {0, 1, 0, 1};
            int[] hz = {0, 0, 1, 1};
            int[] ordenHijos = {0, 1, 2, 3};
            double[] claveHijos = new double[4];

            for (int i = 0; i < 4; i++) {
                claveHijos[i] = claveOrden(c, n - 1, (sx << 1) + hx[i], (sz << 1) + hz[i]);
            }

            // 4 elementos: seleccion a mano, sin allocar nada mas.
            for (int i = 0; i < 4; i++) {
                int mejor = i;

                for (int j = i + 1; j < 4; j++) {
                    if (claveHijos[ordenHijos[j]] > claveHijos[ordenHijos[mejor]]) {
                        mejor = j;
                    }
                }

                int t = ordenHijos[i];
                ordenHijos[i] = ordenHijos[mejor];
                ordenHijos[mejor] = t;
            }

            List<Long> hijos = new ArrayList<>();
            // [DELTA] (2026-10-31) EL PRESUPUESTO SE GUARDA ENTERO, no en tres casillas: con
            // `{gastado[0], gastado[1], gastado[2]}` escrito a mano, un nivel 3 deshacia el grupo
            // y NO devolvia su gasto (el padre se dibujaba sobre un presupuesto ya cobrado). (x_x)
            long[] guardado = plan.gastado.clone();
            boolean grupoCompleto = true;

            for (int h : ordenHijos) {
                if (!nodo(c, plan, focal, nivelMax, n - 1, (sx << 1) + hx[h], (sz << 1) + hz[h],
                        tope, peticion, hijos)) {
                    grupoCompleto = false;
                    break;
                }
            }

            if (grupoCompleto) {
                salida.addAll(hijos);
                return true;
            }

            // [DELTA] (2026-10-31) EL GRUPO ENTERO O NADA, Y EL RESPIRO ES DE UN NIVEL (no dos).
            // Un solo hijo que falla hace que se dibuje ESTE nodo (mas tosco), y se deshace lo
            // hecho: el padre de los hijos es este nodo, asi que dibujarlo aqui NO es doble
            // geometria. MEDIDO 31-10: con el fallo subiendo dos niveles (el nieto hacia el
            // abuelo), perder una columna de 32x32 hacia que TODO el area de 128x128 se dibujara
            // en el nivel mas grueso. (x_x)
            System.arraycopy(guardado, 0, plan.gastado, 0, plan.gastado.length);
        }

        // 5. DIBUJAR EL NODO ENTERO: ¿queda presupuesto en SU nivel?
        if (!cabe(c, plan, tope, n, sx, sz)) {
            return false;   // no cabe: lo dibuja el padre (mas grueso y mas barato) (o_O)
        }

        dibujar(c, plan, tope, n, sx, sz, salida);
        return true;
    }

    /** [DELTA] (2026-10-31) ¿CABE ESTE NODO EN EL PRESUPUESTO DE SU NIVEL? (o_-) */
    private static boolean cabe(Consulta c, Plan plan, long[] tope, int n, int sx, int sz) {
        int idx = indiceDe(plan, n);

        return plan.gastado[idx] + c.coste(n, sx, sz) <= tope[idx];
    }

    /**
     * [DELTA] (2026-11-14) LA CLAVE DE ORDEN DE UN NODO: su area en pantalla o, si no hay medida, el
     * INVERSO de la distancia (mas cerca = clave mayor = antes).
     *
     * <p>Es una sola cantidad y no un comparador con dos ramas a proposito: un comparador que mezcla
     * dos criterios puede ser INCONSISTENTE (a &lt; b, b &lt; c, c &lt; a) y entonces el orden depende
     * del algoritmo. Con una clave numerica el orden es total. (o_O)</p>
     *
     * <p>OJO CON LA ESCALA: una medida real (px^2, cientos o miles) siempre gana a un inverso de
     * distancia (0..1). Es lo que se quiere: si hay medida, manda la medida; el inverso solo ordena
     * lo que nadie midio. (o_-)</p>
     */
    private static double claveOrden(Consulta c, int nivel, int sx, int sz) {
        double prio = c.prioridad(nivel, sx, sz);

        if (prio > 0.0) {
            return prio;
        }

        return 1.0 / (1.0 + Math.max(0.0, c.distancia(nivel, sx, sz)));
    }

    /**
     * [DELTA] (2026-11-14) ORDEN DESCENDENTE POR CLAVE, SIN BOXEO.
     *
     * <p>Antes era `Integer[]` + `Arrays.sort(Comparator)`: una casilla y un comparador por nodo y
     * orden por pasada. Con ~300 raices eso son ~600 objetos por pasada; el test de la casa es que
     * la pasada del plan cuesta milisegundos y se paga cada 1,7 s, asi que no es el cuello, pero es
     * gratis quitarlo. Merge sort iterativo sobre dos arrays primitivos (estable, sin allocar). (o_-)</p>
     */
    static void ordenarPorClave(int[] orden, double[] clave) {
        int n = orden.length;
        if (n < 2) {
            return;
        }
        int[] tmp = new int[n];
        int[] src = orden;
        int[] dst = tmp;

        for (int ancho = 1; ancho < n; ancho <<= 1) {
            for (int i = 0; i < n; i += ancho << 1) {
                int medio = Math.min(i + ancho, n);
                int fin = Math.min(i + (ancho << 1), n);
                int a = i;
                int b = medio;
                int k = i;

                while (a < medio && b < fin) {
                    // Descendente: gana la clave MAYOR; el empate respeta el orden de entrada.
                    if (clave[src[a]] >= clave[src[b]]) {
                        dst[k++] = src[a++];
                    } else {
                        dst[k++] = src[b++];
                    }
                }
                while (a < medio) {
                    dst[k++] = src[a++];
                }
                while (b < fin) {
                    dst[k++] = src[b++];
                }
            }
            int[] t = src;
            src = dst;
            dst = t;
        }

        if (src != orden) {
            System.arraycopy(src, 0, orden, 0, n);
        }
    }

    /**
     * [DELTA] (2026-10-31) EL INDICE DEL NIVEL EN LAS TABLAS DEL PLAN.
     *
     * <p>El `Math.min(n, 2)` de antes era la trampa: un nivel 3 se cobraba contra el presupuesto
     * del 2. Acotar al TAMANO DE LA TABLA (y no a un 2 escrito a mano) mantiene el invariante
     * "todo nivel que existe tiene su casilla" sin volver a escribir el numero. Y el tope de
     * niveles se valida ANTES (`planificar`): si `tope` es corto, es un error de quien llama y
     * revienta con nombre en vez de cobrarle el gasto al nivel equivocado. (x_x)</p>
     */
    private static int indiceDe(Plan plan, int n) {
        return Math.max(0, Math.min(n, plan.gastado.length - 1));
    }

    /**
     * [DELTA] (2026-10-31) DIBUJA EL NODO ENTERO.
     *
     * <p>[DELTA] (2026-10-31) EL NODO SE APUNTA EN LA LISTA LOCAL (`salida`), NO EN EL PLAN
     * GLOBAL: si se apuntara en el plan, los hijos que se deshacen (el grupo incompleto) se
     * quedarian dibujados y el padre tambien: doble geometria. MEDIDO 31-10, lo atrapo
     * `LodArbolTest.unHijoSinDatosHaceQueDibujarElPadreYNoElAbuelo` (15 columnas de nivel 0 en
     * vez de 12: tres hijos del padre seguian en el plan). (x_x)</p>
     */
    private static void dibujar(Consulta c, Plan plan, long[] tope, int n, int sx, int sz,
                                List<Long> salida) {
        int idx = indiceDe(plan, n);

        plan.gastado[idx] += c.coste(n, sx, sz);
        salida.add(LodSeccion.clave(n, sx, 0, sz));
    }
}
