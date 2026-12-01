// [DELTA] F1 (2026-11-30) - EL REGISTRO POR COORDENADA DE SECCION: UNA SOLA VERDAD.
//
// POR QUE EXISTE (plan `docs/plans/luz-estado-unico.md` 2.1-2.3): hoy la pregunta "que hay en la
// seccion X" la contestan doce estructuras indexadas por el SLOT DEL ANILLO, y el anillo RECICLA sus
// slots cuando la caja se mueve. De ahi salen las landmines 169, 204, 210, 211, 212, 225, 229, 230 y
// 232: el dato de una seccion se lee por un indice que ya apunta a otra, o se tira sin avisar. El
// sintoma siempre es el mismo: "medio atlas en negro" o "parches de luz sin fuente".
//
// QUE ES ESTO: la estructura de datos de F1a, SIN consumidores todavia (el payload sigue por slot, o
// sea que la conducta no cambia ni un pixel). Un registro por COORDENADA DE SECCION con:
//   coord         la CLAVE (sx, sy, sz empaquetadas en un long; no un hash de identidad)
//   version       el UNICO sello: sube con TODO lo que cambie el contenido
//   bakedVersion  la version que el tile del atlas representa
//   tile          el slot del atlas, o -1 (presentacion, efimera: perder un tile no pierde dato)
//   flags         1 = grilla con dato, 2 = emisores con dato, 4 = en la caja
// y un BITMAP DE SUCIAS sin capacidad (marcar dos veces es marcar una vez): no se puede perder un
// cambio, que es el fallo de las cuatro colas actuales.
//
// EL INVARIANTE (lo unico que hay que vigilar, plan 2.2):
//   sirve(i) == tile >= 0 && (flags & (GRILLA|EMISORES)) == ambos && bakedVersion == version
// `ValidezSlots` pasara a ser la serializacion de ESTE predicado (F1b), no una opinion aparte.
// (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] F1a (2026-11-30) EL REGISTRO DE SECCIONES DE LUZ, POR COORDENADA.
 *
 * <p><b>COSTE</b>: 16.384 registros x 24 B = 393 KB, mapa de claves 131 KB, bitmap 2 KB. Reemplaza
 * ~12 arrays del mismo orden de tamano (plan 6): la memoria no sube.</p>
 *
 * <p><b>HILO</b>: F1a es de un solo hilo (el del render, igual que las estructuras a las que sustituye).
 * Si F2 lleva el refresco a workers, la sincronizacion se disena ENTONCES y con su puerta; no se deja
 * "por si acaso" (un candado que no se prueba es peor que ninguno).</p>
 */
public final class RegistroSecciones {

    /**
     * Capacidad del pool: 2 x SLOTS (plan 2.1) REDONDEADA A POTENCIA DE DOS. `VoxelOccupancyBuffer.SLOTS`
     * es 8.000, asi que 2 x 8.000 = 16.000 NO es potencia de dos, y el mapa abierto necesita `& (CAP-1)`
     * para direccionar sin modulo; con 16.000 la mascara no envuelve y dos claves distintas caen en el
     * mismo hueco (lo cazo la puerta: 100 registros y solo 99 sucios). Es 16.384. (x_x)
     */
    public static final int CAP = Integer.highestOneBit(Math.max(64, 2 * VoxelOccupancyBuffer.SLOTS) - 1) << 1;

    /** La seccion tiene la rejilla de ocupacion leida y con dato. (o_-) */
    public static final int F_GRILLA = 1;
    /** La seccion tiene el registro de emisores leido y con dato. (o_-) */
    public static final int F_EMISORES = 2;
    /** La seccion esta DENTRO de la caja actual (las de fuera se pueden desalojar). (o_-) */
    public static final int F_EN_CAJA = 4;
    /** Las dos que hacen falta para servir (el invariante). (o_-) */
    public static final int F_DATO = F_GRILLA | F_EMISORES;

    /** 21 bits por eje: +-1.048.575 secciones, de sobra para el borde de 30M de bloques. (o_-) */
    private static final int BITS = 21;
    private static final int MASCARA = (1 << BITS) - 1;

    /** La clave de cada hueco del pool; 0 es una clave VALIDA ((0,0,0)) => hace falta `ocupado`. */
    private static final long[] CLAVE = new long[CAP];
    private static final boolean[] OCUPADO = new boolean[CAP];

    private static final int[] VERSION = new int[CAP];
    private static final int[] HORNEADA = new int[CAP];
    private static final int[] FLAGS = new int[CAP];
    private static final int[] TILE = new int[CAP];

    /** El bitmap de sucias: 1 bit por registro, PERSISTENTE (no tiene capacidad). (o_-) */
    private static final long[] SUCIAS = new long[CAP / 64];

    private static int ocupados;
    /** Cursor del horneado: avanza SIEMPRE, y lo que no se hornea conserva su bit. (o_-) */
    private static int cursor;
    /**
     * Cuantos bits de sucias estan puestos, MANTENIDO a mano. Hace falta para no barrer 16.384
     * posiciones en cada llamada al horneado cuando no hay nada que hacer (el caso normal, a 30-60 fps):
     * un contador que se desincroniza lo caza la puerta `elContadorDeSuciasCuadraConElBitmap`. (o_-)
     */
    private static int nSucias;

    private RegistroSecciones() {
    }

    // ------------------------------------------------------------------ la clave

    /** (sx, sy, sz) -> la clave de 63 bits. La identidad es ESTA, no el slot. (o_-) */
    public static long clave(int sx, int sy, int sz) {
        return ((long) (sx & MASCARA) << (2 * BITS)) | ((long) (sy & MASCARA) << BITS) | (sz & MASCARA);
    }

    /** El eje X de una clave, con signo (21 bits). (o_-) */
    public static int sx(long clave) {
        return (int) (clave << (64 - 3 * BITS) >> (64 - BITS));
    }

    /** El eje Y de una clave, con signo (21 bits). (o_-) */
    public static int sy(long clave) {
        return (int) (clave << (64 - 2 * BITS) >> (64 - BITS));
    }

    /** El eje Z de una clave, con signo (21 bits). (o_-) */
    public static int sz(long clave) {
        return (int) (clave << (64 - BITS) >> (64 - BITS));
    }

    // ------------------------------------------------------------------ el mapa

    /** El indice del registro de esa clave, o -1 si no esta. (o_-) */
    public static int buscar(int sx, int sy, int sz) {
        long clave = clave(sx, sy, sz);
        int i = ((int) (clave ^ (clave >>> 32))) & (CAP - 1);
        for (int n = 0; n < CAP; n++) {
            if (!OCUPADO[i]) {
                return -1;
            }
            if (CLAVE[i] == clave) {
                return i;
            }
            i = (i + 1) & (CAP - 1);
        }
        return -1;
    }

    /**
     * ENTRAR en la caja: el registro de esa seccion, creandolo si hace falta. NO lee el mundo (eso lo
     * hace el llamante): aqui solo nace el registro vacio (`tile = -1`, `version = 0`). (o_-)
     */
    public static int entrar(int sx, int sy, int sz) {
        long clave = clave(sx, sy, sz);
        int i = ((int) (clave ^ (clave >>> 32))) & (CAP - 1);
        for (int n = 0; n < CAP; n++) {
            if (!OCUPADO[i]) {
                OCUPADO[i] = true;
                CLAVE[i] = clave;
                VERSION[i] = 0;
                HORNEADA[i] = -1;
                FLAGS[i] = 0;
                TILE[i] = -1;
                ocupados++;
                return i;
            }
            if (CLAVE[i] == clave) {
                return i;
            }
            i = (i + 1) & (CAP - 1);
        }
        throw new IllegalStateException("registro de secciones LLENO (" + CAP + "): falta desalojar "
                + "antes de entrar (plan 2.3-a)");
    }

    /**
     * SALIR de la caja: `tile = -1` y nada mas. El DATO no se mueve, no se invalida y no se rehornea;
     * si la seccion vuelve a entrar, ya esta (plan 2.3-a: esto solo ya elimina `caja movida #N`).
     * (o_-)
     */
    public static void salir(int i) {
        if (i >= 0) {
            TILE[i] = -1;
            FLAGS[i] &= ~F_EN_CAJA;
        }
    }

    /** Se le asigna un tile del atlas al entrar en la caja (presentacion, efimera). (o_-) */
    public static void asignarTile(int i, int tile) {
        TILE[i] = tile;
        FLAGS[i] |= F_EN_CAJA;
    }

    /** El registro tiene dato para ese bit (`F_GRILLA` / `F_EMISORES`). (o_-) */
    public static void conDato(int i, int bits) {
        FLAGS[i] |= bits;
    }

    /**
     * CAMBIAR el contenido: `version++` y el bit de sucio. El bitmap NO tiene capacidad, asi que N
     * cambios en un frame son UN bit y ninguno se pierde (plan 2.3-b). (o_-)
     */
    public static void cambio(int i) {
        VERSION[i]++;
        int w = i >>> 6;
        long bit = 1L << (i & 63);
        if ((SUCIAS[w] & bit) == 0) {
            SUCIAS[w] |= bit;
            nSucias++;
        }
    }

    /** El horneado de esa seccion ya representa su version. (o_-) */
    public static void hornear(int i) {
        HORNEADA[i] = VERSION[i];
        limpiarSucia(i);
    }

    /** Quita el bit de sucio (horneado, o descarte que el llamante ya trato). (o_-) */
    private static void limpiarSucia(int i) {
        int w = i >>> 6;
        long bit = 1L << (i & 63);
        if ((SUCIAS[w] & bit) != 0) {
            SUCIAS[w] &= ~bit;
            nSucias--;
        }
    }

    /** Hay un cambio sin hornear en ese registro. (o_-) */
    public static boolean sucia(int i) {
        return (SUCIAS[i >>> 6] & (1L << (i & 63))) != 0;
    }

    /** EL INVARIANTE: esa seccion se puede leer sin mentir. (o_-) */
    public static boolean sirve(int i) {
        return i >= 0 && TILE[i] >= 0 && (FLAGS[i] & F_DATO) == F_DATO && HORNEADA[i] == VERSION[i];
    }

    /**
     * EL CURSOR DEL HORNEADO (plan 2.3-c): avanza una posicion por llamada y devuelve el registro si
     * toca hornearlo. Sin LIFO, sin reintentos y sin presupuesto que agote nada: lo que no se hornea
     * hoy CONSERVA su bit. Devuelve -1 si esa posicion no tiene registro.
     *
     * <p>OJO: que el bit siga puesto no basta; el llamante tiene que comprobar `enCaja`, la vecindad y
     * `tile` antes de hornear (el plan lo deja escrito como los tres `continue`). (o_-)</p>
     */
    public static int siguienteSucia() {
        if (nSucias == 0) {
            return -1;
        }
        for (int n = 0; n < CAP; n++) {
            cursor = (cursor + 1) & (CAP - 1);
            if (OCUPADO[cursor] && sucia(cursor)) {
                return cursor;
            }
        }
        return -1;
    }

    /** Se puede desalojar: fuera de la caja y ya horneado (plan 2.1). (o_-) */
    public static boolean puedeSalir(int i) {
        return i >= 0 && (FLAGS[i] & F_EN_CAJA) == 0 && HORNEADA[i] == VERSION[i];
    }

    /** Libera el hueco (el registro se pierde; su dato ya no hacia falta). (o_-) */
    public static void liberar(int i) {
        if (i < 0) {
            return;
        }
        OCUPADO[i] = false;
        CLAVE[i] = 0;
        limpiarSucia(i);
        ocupados--;
    }

    // ------------------------------------------------------------------ lectura para las puertas

    public static int version(int i) {
        return VERSION[i];
    }

    public static int horneada(int i) {
        return HORNEADA[i];
    }

    public static int flags(int i) {
        return FLAGS[i];
    }

    public static int tile(int i) {
        return TILE[i];
    }

    public static int ocupados() {
        return ocupados;
    }

    /** Cuantos registros sirven AHORA (el lado izquierdo del invariante). (o_-) */
    public static int sirven() {
        int n = 0;
        for (int i = 0; i < CAP; i++) {
            if (OCUPADO[i] && sirve(i)) {
                n++;
            }
        }
        return n;
    }

    /** Cuantos tienen el bit de sucio (el derecho del invariante cuando ya se horneo todo). (o_-) */
    public static int sucias() {
        return nSucias;
    }

    /** La foto de una linea para el log: ocupados / sirven / sucias. (o_-) */
    public static String stats() {
        return "registro: ocupados=" + ocupados + " sirven=" + sirven() + " sucias=" + sucias()
                + " de " + CAP;
    }

    /** Vacia TODO. Solo para el arranque de mundo y para las puertas. (x_x) */
    public static void reiniciar() {
        java.util.Arrays.fill(OCUPADO, false);
        java.util.Arrays.fill(CLAVE, 0L);
        java.util.Arrays.fill(VERSION, 0);
        java.util.Arrays.fill(HORNEADA, -1);
        java.util.Arrays.fill(FLAGS, 0);
        java.util.Arrays.fill(TILE, -1);
        java.util.Arrays.fill(SUCIAS, 0L);
        ocupados = 0;
        cursor = 0;
        nSucias = 0;
    }
}
