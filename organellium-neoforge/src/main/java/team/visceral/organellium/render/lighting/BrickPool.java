// [DELTA] (2026-11-15) - Module: neoforge
//
// EL NUCLEO DE LUMINA DISPERSA (C1): ASIGNADOR DE BRICKS + TABLA DE PAGINAS.
//
// POR QUE EXISTE (docs/plans/luz-dispersa.md): el anillo obliga a pagar atlas por el volumen ENTERO y
// el 95 % de ese volumen es aire. Con bricks dispersos se paga solo por el espacio ILUMINADO. Este
// fichero es la parte que decide DONDE vive cada brick; el shader solo pregunta "dame el slot de esta
// clave" y lee 512 texeles.
//
// QUE ES UN BRICK: 8^3 muestras a 1 por bloque = 512 texeles = 2 KB. Es EXACTAMENTE el tile de una
// seccion partido en 8, asi que el horneado no cambia (lo dice el plan y es lo que abarata C1).
//
// LAS TRES DECISIONES QUE NO SON OBVIAS:
//
//  1. **HASH ABIERTO CON LAPIDAS, NO ENCADENADO.** El shader tiene que resolver la clave con un numero
//     FIJO de sondas (2-4), asi que la tabla no puede tener listas. Se sondea linealmente y al borrar
//     se deja una LAPIDA (-2): si se pusiera "vacio" (-1) se cortaria la cadena de sondeo y las claves
//     que estan detras se volverian invisibles (el bug clasico, y silencioso: la luz desaparece).
//
//  2. **RELOJ (CLOCK), NO LRU POR LISTA.** Una lista doblemente enlazada por slot es correcta y es lo
//     que uno escribe primero, pero necesita 8 B por slot de punteros y actualizarlos en cada toque
//     (cada vertice toca su brick). El reloj usa UN BIT por slot y barre en O(1) amortizado: es lo que
//     se puede pagar en la GPU, y aqui se replica para que el dia que se mueva al device no cambie la
//     semantica.
//
//  3. **CLAVE DE 63 BITS EN UN long** (3 x 21 bits con signo): +-1.048.574 secciones por eje = +-16,7 M
//     de bloques. Sobra por dos ordenes de magnitud. Si algun dia no sobra, sube a 128 bits y ya.
//
// LO QUE ESTE FICHERO NO HACE (todavia): subirse a un buffer de la GPU, ni escribir el brick. Eso es
// C1-b (storage buffer + shader). Aqui esta el estado y su aritmetica, con puerta.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] (2026-11-15) Asignador de bricks con tabla de paginas por hash abierto y desalojo por reloj.
 *
 * <p>Sin dependencias de Minecraft ni de LWJGL a proposito: la puerta corre en JUnit y el dia que el
 * estado viva en un SSBO, este fichero es su ESPEJO de CPU (el mismo patron que `VoxelOccupancyBuffer`
 * y `LadderHeights`, que ya se portaron asi sin romperse).</p>
 */
public final class BrickPool {

    /** Bits de la tabla de paginas: 2^19 = 524.288 claves. 6 MB en Java (long + int por entrada). */
    public static final int BITS_TABLA = 19;
    private static final int MASCARA_TABLA = (1 << BITS_TABLA) - 1;

    /** 21 bits por eje => +-1.048.574 secciones (a 8 bloques cada una: +-8,3 M de bloques). */
    private static final int BITS_EJE = 21;
    private static final long MASCARA_EJE = (1L << BITS_EJE) - 1;

    /** El centinela de "libre" y el de "lapida". NUNCA pueden ser un slot valido (>= 0). */
    private static final int LIBRE = -1;
    private static final int LAPIDA = -2;

    /** El hueco de clave vacia (no se usa real: las claves son de secciones de mundo). */
    private static final long CLAVE_VACIA = Long.MIN_VALUE;

    private static long[] clave = new long[0];      // la clave de cada entrada de la tabla
    private static int[] valor = new int[0];        // slot, LIBRE o LAPIDA
    private static long[] dueno = new long[0];      // que clave ocupa cada slot (CLAVE_VACIA = libre)
    private static boolean[] usado = new boolean[0]; // el bit del reloj

    private static int capacidad;
    private static int reloj;
    private static long desalojos;
    private static long aciertos;
    private static long fallos;
    private static long inserciones;

    private BrickPool() {
    }

    /**
     * [DELTA] (2026-11-15) REDIMENSIONA el pool. `bricks` es cuantos bricks caben (2 KB cada uno en la
     * GPU: 16.384 = 33 MB). Al cambiar de tamano se pierde TODO: el llamador tiene que saber que un
     * redimensionado invalida el atlas (el arranque, no el juego).
     */
    public static synchronized void reiniciar(int bricks) {
        capacidad = Math.max(1, bricks);
        clave = new long[1 << BITS_TABLA];
        valor = new int[1 << BITS_TABLA];
        java.util.Arrays.fill(valor, LIBRE);
        dueno = new long[capacidad];
        java.util.Arrays.fill(dueno, CLAVE_VACIA);
        usado = new boolean[capacidad];
        reloj = 0;
        desalojos = 0;
        aciertos = 0;
        fallos = 0;
        inserciones = 0;
    }

    /** La clave de una seccion de mundo (8 bloques). ESPEJO del empaquetado del shader. (o_-) */
    public static long claveDe(int sx, int sy, int sz) {
        return ((long) (sx & (int) MASCARA_EJE) << (2 * BITS_EJE))
                | ((long) (sy & (int) MASCARA_EJE) << BITS_EJE)
                | ((long) (sz & (int) MASCARA_EJE) & MASCARA_EJE);
    }

    /** El slot del brick, o {@link #NO_HAY}. (o_-) */
    public static final int NO_HAY = -1;

    /**
     * El slot de una clave (-1 si no esta). Cuenta acierto/fallo: es la metrica que dira si el pool
     * tiene el tamano correcto (un 70 % de fallos es que el pool es pequeno, no que el hash sea malo).
     */
    public static synchronized int obtener(long k) {
        if (valor.length == 0) {
            return NO_HAY;
        }
        int i = mezclar(k) & MASCARA_TABLA;
        while (valor[i] != LIBRE) {
            if (valor[i] != LAPIDA && clave[i] == k) {
                aciertos++;
                return valor[i];
            }
            i = (i + 1) & MASCARA_TABLA;
        }
        fallos++;
        return NO_HAY;
    }

    /**
     * [DELTA] (2026-11-15) DA DE ALTA una clave y devuelve su slot, desalojando si hace falta.
     *
     * <p>Devuelve {@link #NO_HAY} si la clave ya estaba (el llamador debe usar {@link #obtener}): no se
     * asignan dos slots a la misma clave, que seria el bug de "dos bricks escribiendose".</p>
     */
    public static synchronized int asignar(long k) {
        if (valor.length == 0 || obtener(k) != NO_HAY) {
            return NO_HAY;
        }
        fallos--;                       // el `obtener` de arriba conto un fallo que no es tal
        int slot = tomarSlotLibre();
        if (slot < 0) {
            return NO_HAY;              // el pool es de tamano 0: no hay donde
        }
        int i = mezclar(k) & MASCARA_TABLA;
        while (valor[i] != LIBRE && valor[i] != LAPIDA) {
            i = (i + 1) & MASCARA_TABLA;
        }
        clave[i] = k;
        valor[i] = slot;
        dueno[slot] = k;
        inserciones++;
        return slot;
    }

    /** Marca el slot como usado este "giro" del reloj (lo llama cada lectura). (o_-) */
    public static synchronized void tocar(int slot) {
        if (slot >= 0 && slot < capacidad) {
            usado[slot] = true;
        }
    }

    /**
     * EL RELOJ: busca un slot libre; si no hay, le quita el turno al primero no usado (y borra su
     * clave de la tabla, dejando lapida). (o_-)
     */
    private static int tomarSlotLibre() {
        for (int n = 0; n < capacidad; n++) {
            if (dueno[n] == CLAVE_VACIA) {
                return n;
            }
        }
        // lleno: barrido de reloj
        for (int vueltas = 0; vueltas <= 2; vueltas++) {
            for (int n = 0; n < capacidad; n++) {
                int s = reloj;
                reloj = (reloj + 1) % capacidad;
                if (!usado[s]) {
                    borrarDeTabla(dueno[s]);
                    dueno[s] = CLAVE_VACIA;
                    desalojos++;
                    return s;
                }
                usado[s] = false;
            }
        }
        return NO_HAY;
    }

    /** Borra una clave de la tabla dejando LAPIDA (no LIBRE: cortaria la cadena de sondeo). (o_-) */
    private static void borrarDeTabla(long k) {
        int i = mezclar(k) & MASCARA_TABLA;
        while (valor[i] != LIBRE) {
            if (valor[i] != LAPIDA && clave[i] == k) {
                int slot = valor[i];
                valor[i] = LAPIDA;
                if (slot >= 0 && slot < capacidad) {
                    usado[slot] = false;
                }
                return;
            }
            i = (i + 1) & MASCARA_TABLA;
        }
    }

    /**
     * [DELTA] (2026-11-15) LA MEZCLA. <b>Tiene que ser expresable IDENTICA en GLSL</b>, y eso manda mas
     * que su calidad estadistica: por eso es 32 BITS sobre los tres ejes y no splitmix64 (que necesita
     * `int64_t` en el shader, extension aparte, en el VERTICE de todo el terreno).
     *
     * <p>Es FNV-1a sobre (x, y, z) mas una avalancha final. Todas las operaciones son `int`/`uint` de
     * 32 bits (multiplicacion, xor, desplazamiento), que GLSL hace exactamente igual: si un dia Java y
     * el shader mezclan distinto, cada uno busca en otro sitio y el brick "no aparece" aunque este
     * escrito (mismo tipo de fallo que el indice del tile, landmine 111).</p>
     */
    static int mezclar(int sx, int sy, int sz) {
        int h = 0x811C9DC5;                    // FNV-1a offset basis
        h = (h ^ sx) * 0x01000193;             // FNV prime, un paso por eje
        h = (h ^ sy) * 0x01000193;
        h = (h ^ sz) * 0x01000193;
        h ^= h >>> 15;                         // avalancha final (que el bit alto influya en el bajo)
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        return h;
    }

    /** La mezcla de una clave: se decodifican los tres ejes y se mezclan igual que el shader. (o_-) */
    static int mezclar(long k) {
        return mezclar(ejeX(k), ejeY(k), ejeZ(k));
    }

    /** Los tres ejes de una clave (ESPEJO del decode del shader). (o_-) */
    public static int ejeX(long k) {
        return signo21((int) ((k >>> (2 * BITS_EJE)) & MASCARA_EJE));
    }

    public static int ejeY(long k) {
        return signo21((int) ((k >>> BITS_EJE) & MASCARA_EJE));
    }

    public static int ejeZ(long k) {
        return signo21((int) (k & MASCARA_EJE));
    }

    /** Extiende el signo de los 21 bits (los bits de arriba de la clave son la x). (o_-) */
    private static int signo21(int v) {
        return (v << (32 - BITS_EJE)) >> (32 - BITS_EJE);
    }

    // ---- telemetria (la que dira si el pool tiene el tamano correcto) ----

    public static synchronized int capacidad() {
        return capacidad;
    }

    public static synchronized long desalojos() {
        return desalojos;
    }

    public static synchronized long aciertos() {
        return aciertos;
    }

    public static synchronized long fallos() {
        return fallos;
    }

    public static synchronized long inserciones() {
        return inserciones;
    }

    /** Cuantos slots estan ocupados ahora mismo. (o_-) */
    public static synchronized int ocupados() {
        int n = 0;
        for (int i = 0; i < capacidad; i++) {
            if (dueno[i] != CLAVE_VACIA) {
                n++;
            }
        }
        return n;
    }
}
