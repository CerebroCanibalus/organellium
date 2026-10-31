// [DELTA] (2026-10-30) - Module: neoforge
//
// LA SECCION DEL LOD: 32^3 voxels de 64 bits en un `long[]` contiguo.
//
// QUE ES Y QUE NO ES: es un CUBO DE MUNDO, no una seccion de chunk. Su lado en bloques es
// `32 * (1 << lvl)`, o sea **32 bloques en el nivel 0** (2x2 chunks) y el doble en cada nivel. Los
// chunks siguen siendo 16^3 y de eso se encarga el camino de siempre; esto es la representacion de
// lo que se ve, y en el nivel 0 es EXACTA: un voxel es un bloque.
//
// POR QUE 1 BLOQUE EN EL NIVEL 0 (decision 30-10, camino B): con 4 bloques por voxel el almacen es
// un RESUMEN del terreno, no la verdad: un chunk extraido de ahi sale a bloques de 4x4x4. Con 1
// bloque el chunk se MATERIALIZA desde el almacen sin inventar detalle, que es lo que A7 necesita
// para matar la generacion por CPU. Es la geometria de Voxy. El precio es memoria: 8 B por bloque
// (256 KB por seccion) contra 0,125 B/bloque del resumen de 4; se paga con el presupuesto del
// almacen (el nivel 0 solo vive cerca) y, mas adelante, paletizando (4 bits = 16 KB por seccion).
//
// POR QUE 32 Y NO 16: con 16^3 el numero de secciones se multiplica por 8 y cada una paga su
// cabecera (malla, draw, entrada del SSBO); y el mesher greedy necesita ver 32 bloques de lado para
// fusionar caras largas sin cortarlas en cada seccion. Voxy llego al mismo numero por el mismo
// motivo. (o_-)
//
// EL ORDEN DE INDICES ES `x | (z << 5) | (y << 10)`, CON X CONTIGUO.
//
// No es cosmetico: el mesher greedy recorre por capas (y fuera) y dentro de cada capa barre filas
// en X. Con X en los bits bajos ese barrido es lineal en memoria y la CPU no se pasa el rato
// esperando cache. Con Y contiguo (el orden "natural" de un array 3D) cada paso de X salta 1024
// longs = 8 KB, o sea una linea de cache por voxel. (x_x)
//
// LO QUE SE GUARDA ADEMAS DEL ARRAY, Y POR QUE:
//
//   - `porOctante[8]`: cuantos voxels no-aire hay en cada octante de 16^3. Es la oclusion
//     jerarquica barata: si un octante esta a 0, no hay nada que dibujar ahi y el recorrido ni
//     entra. Se DERIVA de aqui `noAire` y la mascara `octantes()`, para que no haya dos contadores
//     que puedan desincronizarse (una mascara que miente es peor que no tener mascara). (⌒‿⌒)
//   - `refs`: cuantas cosas vivas la estan usando. El almacen solo desaloja a refs==0. Sin esto, el
//     LRU puede tirar una seccion que el mesher esta leyendo en otro hilo. (o_O)
package team.visceral.organellium.worldgen.lod;

/**
 * Un cubo de {@code 32^3} voxels del LOD. Ver la cabecera del fichero.
 */
public final class LodSeccion {

    /** Voxels por lado. (^o^) */
    public static final int LADO = 32;
    /** Mascara de los 5 bits de coordenada local. (^o^) */
    public static final int MASCARA = LADO - 1;
    public static final int VOLUMEN = LADO * LADO * LADO;
    /** Bytes de un `long[]` lleno: 256 KB. Es el numero que decide si hace falta paletizar. (o_-) */
    public static final long BYTES = (long) VOLUMEN * Long.BYTES;

    /**
     * Bloques por voxel en el nivel 0: **1**. Un voxel es un bloque, asi que el almacen guarda el
     * terreno exacto y un chunk se puede materializar desde el sin inventar detalle (A7). Los
     * niveles son mips puros: 1, 2, 4, 8... bloques por voxel. (o_o)
     */
    public static final int BLOQUES_POR_VOXEL_BASE = 1;

    /** Bits de la coordenada de seccion dentro de la clave. 20 => +-524.288 secciones. (o_-) */
    public static final int BITS_COORD = 20;
    public static final int BITS_LVL = 4;
    public static final int MASCARA_COORD = (1 << BITS_COORD) - 1;
    public static final int MASCARA_LVL = (1 << BITS_LVL) - 1;

    /**
     * [DELTA] (2026-10-31, M1) LA SECCION PALETIZADA: **64 KB en vez de 256 KB**.
     *
     * <p>POR QUE: un `long[]` de 32.768 entradas son 256 KB por seccion y el almacen tiene cientos.
     * MEDIDO 31-10: 760 secciones = 190 MB, y el presupuesto (256 MB) se agotaba con 224 celdas. El
     * truco es el MISMO que usa Voxy al serializar (`SaveLoadSystem3.serialize`: tabla de valores
     * distintos y **2 bytes por voxel**), pero aplicado en RAM en vez de en disco.</p>
     *
     * <p>EL AHORRO: `short[]` de indices (64 KB) + la paleta con los valores DISTINTOS de la seccion.
     * En terreno normal una seccion tiene decenas de valores distintos (bloque + bioma + luz), no
     * 32.768: la paleta son unos cientos de bytes. Total ~66 KB => **3,9x menos**.</p>
     *
     * <p>EL PRECIO: `obtener()` gana UNA indireccion (`paleta[indices[i]]`). Es el camino caliente
     * del mesher (32^3 lecturas por seccion), asi que se paga; el ahorro es 4x en la cosa que se
     * agota (la memoria). (o_O)</p>
     */
    private final short[] indices = new short[VOLUMEN];

    /** [DELTA] (M1) Tamano inicial de la paleta y de la tabla de hash. (o_-) */
    private static final int PALETA_INICIAL = 8;
    private static final int LUT_INICIAL = 32;

    /**
     * [DELTA] (2026-10-31, M1) Bytes REALES de una seccion vacia: la unidad con la que se razona el
     * presupuesto. {@link #BYTES} sigue siendo el peor caso (256 KB) y ya NO es lo que se ocupa.
     * (o_-)
     */
    public static final long BYTES_VACIA = (long) VOLUMEN * Short.BYTES
            + (long) PALETA_INICIAL * Long.BYTES
            + (long) LUT_INICIAL * Long.BYTES
            + (long) LUT_INICIAL * Short.BYTES;

    /** Los valores distintos de la seccion. El indice 0 es AIRE y siempre existe. (o_-) */
    private long[] paleta = new long[PALETA_INICIAL];

    /** Cuantos valores tiene la paleta (incluido el aire). (o_-) */
    private int nPaleta;

    /** Tabla de hash abierta valor -> indice de paleta. `lutValor[i] < 0` = hueco. (o_-) */
    private long[] lutClave = new long[LUT_INICIAL];
    private short[] lutValor = new short[LUT_INICIAL];
    private int lutMascara = LUT_INICIAL - 1;

    private final int[] porOctante = new int[8];
    private final int lvl;
    private final int sx;
    private final int sy;
    private final int sz;
    private final long clave;

    private int refs;

    /** [DELTA] (GOSPLAN A3) Ver {@link #listo()}: una seccion a medio escribir no se malla. (o_-) */
    private volatile boolean listo;

    public LodSeccion(int lvl, int sx, int sy, int sz) {
        if (lvl < 0 || lvl > MASCARA_LVL) {
            throw new IllegalArgumentException("nivel fuera de 4 bits: " + lvl);
        }
        this.lvl = lvl;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        this.clave = clave(lvl, sx, sy, sz);

        // [DELTA] (M1) El AIRE es el indice 0 y SIEMPRE esta: es el valor mas comun de la seccion
        // (el voxelizador escribe 32.768 voxels y la mayoria son aire sobre aire) y reservarle el
        // hueco evita preguntar "existe?" en el camino caliente. (o_-)
        this.paleta[0] = Voxel.AIRE;
        this.nPaleta = 1;
        java.util.Arrays.fill(this.lutValor, (short) -1);
        meter(Voxel.AIRE, 0);
    }

    /** [DELTA] (M1) Hash de un valor de voxel. (o_-) */
    private static int mezclar(long v) {
        long x = v * 0x9E3779B97F4A7C15L;
        return (int) (x ^ (x >>> 32));
    }

    /** [DELTA] (M1) El indice de paleta de un valor, o -1 si no esta. (o_-) */
    private int indiceDe(long v) {
        int i = mezclar(v) & lutMascara;

        while (true) {
            short val = lutValor[i];

            if (val < 0) {
                return -1;
            }

            if (lutClave[i] == v) {
                return val & 0xFFFF;
            }

            i = (i + 1) & lutMascara;
        }
    }

    /** [DELTA] (M1) Inserta en la tabla de hash (sin crecer). (o_-) */
    private void meter(long v, int idx) {
        int i = mezclar(v) & lutMascara;

        while (lutValor[i] >= 0) {
            i = (i + 1) & lutMascara;
        }

        lutClave[i] = v;
        lutValor[i] = (short) idx;
    }

    /** [DELTA] (M1) Mete un valor nuevo en la paleta y devuelve su indice. (o_-) */
    private int agregar(long v) {
        if (nPaleta >= paleta.length) {
            paleta = java.util.Arrays.copyOf(paleta, paleta.length * 2);
        }

        int idx = nPaleta;
        paleta[idx] = v;
        nPaleta++;

        if (nPaleta * 2 > lutClave.length) {
            int nuevo = lutClave.length * 2;
            lutClave = new long[nuevo];
            lutValor = new short[nuevo];
            java.util.Arrays.fill(lutValor, (short) -1);
            lutMascara = nuevo - 1;

            for (int i = 0; i < nPaleta; i++) {
                meter(paleta[i], i);
            }
        }

        meter(v, idx);

        return idx;
    }

    /**
     * La clave del mapa: nivel (4 bits) + X, Z, Y (20 cada uno). El orden X,Z,Y es el mismo que el
     * de dentro de la seccion, para que la clave y el indice local "se lean igual". (o_-)
     */
    public static long clave(int lvl, int sx, int sy, int sz) {
        return ((long) (lvl & MASCARA_LVL) << 60)
                | ((long) (sx & MASCARA_COORD) << 40)
                | ((long) (sz & MASCARA_COORD) << 20)
                | ((long) (sy & MASCARA_COORD));
    }

    /**
     * [DELTA] (2026-10-31, D1) Las tres coordenadas de una clave, para quien planifica por encima
     * de la seccion (el LOD arma un corte del quadtree con claves sueltas).
     *
     * <p>La extension de signo se hace con el desplazamiento ARITMETICO: `k << 4 >> 44` deja los 20
     * bits de X abajo CON su signo. Un `>>>` a secas devuelve siempre positivo y una coordenada
     * negativa se leeria como 1.048.575. (x_x)</p>
     */
    public static int nivelDeClave(long k) {
        return (int) ((k >>> 60) & MASCARA_LVL);
    }

    /** [DELTA] (D1) X de una clave (con signo). (o_-) */
    public static int sxDeClave(long k) {
        return (int) ((k << 4) >> 44);
    }

    /** [DELTA] (D1) Z de una clave (con signo). (o_-) */
    public static int szDeClave(long k) {
        return (int) ((k << 24) >> 44);
    }

    /** Indice local. X contiguo (ver la cabecera). (^o^) */
    public static int indice(int x, int y, int z) {
        return x | (z << 5) | (y << 10);
    }

    /** Bloques por voxel en este nivel: 4, 8, 16... (o_-) */
    public int bloquesPorVoxel() {
        return BLOQUES_POR_VOXEL_BASE << this.lvl;
    }

    /** Lado en bloques de la seccion: 128, 256, 512... (o_-) */
    public int ladoBloques() {
        return LADO * bloquesPorVoxel();
    }

    /** Origen en bloques (esquina de minimo X/Y/Z). (o_-) */
    public int origenX() {
        return this.sx * ladoBloques();
    }

    public int origenY() {
        return this.sy * ladoBloques();
    }

    public int origenZ() {
        return this.sz * ladoBloques();
    }

    /**
     * Coordenada de seccion del mundo para un bloque, en este nivel. Con `>>` y no con division:
     * el lado siempre es potencia de dos (32 en el nivel 0) y en negativos la division trunca hacia
     * cero (landmine de la casa: `-1 / 32 == 0` cuando deberia ser -1). (x_x)
     */
    public static int seccionDe(int bloque, int lvl) {
        return bloque >> (5 + lvl);
    }

    public long obtener(int x, int y, int z) {
        return this.paleta[this.indices[indice(x, y, z)] & 0xFFFF];
    }

    /**
     * Escribe un voxel y mantiene los contadores. Si el valor no cambia no toca nada (el
     * voxelizador escribe 32.768 voxels por seccion y la mayoria son aire sobre aire). (o_-)
     */
    public void poner(int x, int y, int z, long v) {
        int i = indice(x, y, z);
        long viejo = this.paleta[this.indices[i] & 0xFFFF];

        if (viejo == v) {
            return;
        }

        int idx = indiceDe(v);

        if (idx < 0) {
            idx = agregar(v);
        }

        this.indices[i] = (short) idx;
        boolean eraAire = Voxel.aire(viejo);
        boolean esAire = Voxel.aire(v);

        if (eraAire == esAire) {
            return;
        }

        int o = octante(x, y, z);

        if (esAire) {
            this.porOctante[o]--;
        } else {
            this.porOctante[o]++;
        }
    }

    /** Octante 0..7 de una coordenada local. (o_-) */
    public static int octante(int x, int y, int z) {
        return ((x >> 4) & 1) | (((z >> 4) & 1) << 1) | (((y >> 4) & 1) << 2);
    }

    /** Voxels no-aire de la seccion. Se deriva de los octantes: una sola verdad. (o_-) */
    public int noAire() {
        int n = 0;

        for (int c : this.porOctante) {
            n += c;
        }

        return n;
    }

    /** Mascara de octantes con algo dentro. 0 = seccion vacia, no se dibuja ni se guarda. (⌒‿⌒) */
    public int octantes() {
        int m = 0;

        for (int i = 0; i < 8; i++) {
            if (this.porOctante[i] > 0) {
                m |= 1 << i;
            }
        }

        return m;
    }

    public boolean vacia() {
        return octantes() == 0;
    }

    /**
     * Una COPIA del contenido en el formato crudo (`long[]`). Ya no hay array crudo dentro: la
     * seccion vive paletizada, asi que esto materializa 256 KB solo si alguien lo pide. (o_-)
     */
    public long[] datos() {
        long[] crudo = new long[VOLUMEN];

        for (int i = 0; i < VOLUMEN; i++) {
            crudo[i] = this.paleta[this.indices[i] & 0xFFFF];
        }

        return crudo;
    }

    /**
     * [DELTA] (2026-10-31, M1) LOS BYTES QUE OCUPA DE VERDAD, no los teoricos.
     *
     * <p>{@link #BYTES} sigue siendo el peor caso (256 KB) y sirve para razonar; esto es lo que hay.
     * La sonda del almacen suma esto, asi que el numero que se publica es el real. (o_-)</p>
     */
    public long bytes() {
        return (long) this.indices.length * Short.BYTES
                + (long) this.paleta.length * Long.BYTES
                + (long) this.lutClave.length * Long.BYTES
                + (long) this.lutValor.length * Short.BYTES;
    }

    public int lvl() {
        return this.lvl;
    }

    public int sx() {
        return this.sx;
    }

    public int sy() {
        return this.sy;
    }

    public int sz() {
        return this.sz;
    }

    public long clave() {
        return this.clave;
    }

    public int refs() {
        return this.refs;
    }

    /** Marca la seccion como en uso. Devuelve las referencias que quedan. (o_-) */
    public int retener() {
        return ++this.refs;
    }

    /** Suelta una referencia. `true` cuando ya no la usa nadie y el almacen puede desalojarla. (o_-) */
    public boolean soltar() {
        if (this.refs > 0) {
            this.refs--;
        }

        return this.refs == 0;
    }

    /**
     * [DELTA] (GOSPLAN A3) LA SECCION ESTA TERMINADA.
     *
     * <p>El almacen REGISTRA la seccion antes de escribirla (`Almacen.seccion()` la mete en el mapa y
     * el voxelizador la rellena despues), asi que un lector puede verla a medio escribir. El mesher
     * no puede: una seccion a medias es terreno que falta, y como el LOD se reconstruye al vuelo se
     * veria un parpadeo de agujeros cada vez que entra una celda. El que escribe la marca al
     * terminar y el que lee se salta las que no estan. (o_O)</p>
     */
    public boolean listo() {
        return this.listo;
    }

    /** Marca la seccion como terminada. Solo lo llama el que la escribe. (o_-) */
    public void marcarListo() {
        this.listo = true;
    }
}
