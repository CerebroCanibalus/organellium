// [DELTA] (2026-11-15) - Module: neoforge
//
// EL NUCLEO DE LUMINA DISPERSA (C1): ASIGNADOR DE BRICKS + TABLA DE PAGINAS.
//
// POR QUE EXISTE (docs/plans/luz-dispersa.md): el anillo obliga a pagar atlas por el volumen ENTERO y
// el 95 % de ese volumen es aire. Con bricks dispersos se paga solo por el espacio ILUMINADO. Este
// fichero decide DONDE vive cada brick; el shader solo pregunta "dame el slot de esta clave".
//
// QUE ES UN BRICK: 8^3 muestras a 1 por bloque = 512 texeles = 2 KB (el tile de una seccion partido en
// 8), asi que el horneado NO cambia.
//
// ============================ LAS CINCO DECISIONES ============================
//
// 1. **TABLA DIRECTA, NO HASH ABIERTO.** El primer intento fue hash abierto con lapidas (correcto y con
//    puerta). Se cambio al descubrir la restriccion del motor (`TerrainPipelineBase`, 2026-10-21): el
//    camino grafico del vendor NO declara storage buffers, solo `COMBINED_IMAGE_SAMPLER` => la tabla
//    tiene que ser una TEXTURA. Y si cada sonda es un `texelFetch` en el VERTICE DE TODO EL TERRENO
//    (1 M de vertices/frame), se resuelve en UNA lectura: `i = hash(clave) & MASCARA` y se compara la
//    etiqueta. Eso es una cache directa, como las de CPU.
//
// 2. **UNA SOLA PALABRA DE 32 BITS POR ENTRADA** (20 de etiqueta + 12 de slot). La clave entera son 27
//    bits y con el slot no cabe en 32; partirlo en dos texeles serian DOS `texelFetch` en el camino
//    mas caliente del juego. Se guarda una ETIQUETA (hash de la clave): colar una clave ajena con la
//    misma etiqueta es ~2^-20 por entrada ocupada, y el sintoma es benigno (esa seccion se queda sin
//    brick un frame y la cubre el clipmap).
//
// 3. **CLAVE DE 27 BITS EN UN int** (3 x 9 bits = +-256 bricks = +-2048 bloques). Cabe en un `uint` de
//    GLSL SIN int64 y el decode es el mismo en los dos lados. Fuera de esa ventana manda el clipmap.
//
// 4. **MEZCLA DE 32 BITS** (FNV-1a sobre x,y,z + avalancha): multiplicacion, xor y desplazamiento, que
//    GLSL hace exactamente igual. Nada de splitmix64: exigiria `int64_t` en el vertice.
//
// 5. **RELOJ PARA EL SLOT LIBRE.** La tabla dice clave -> entrada; la entrada necesita un SLOT del
//    atlas, y eso si es un asignador con desalojo. El reloj (un bit por slot, barrido O(1) amortizado)
//    es lo unico que se puede pagar aqui.
//
// LO QUE NO HACE: crear la textura. Eso es `BrickTable` (GPU); este fichero es su espejo de CPU, y
// `volcarA` es el contrato exacto entre los dos.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] (2026-11-15) Asignador de bricks con tabla directa empaquetada y desalojo por reloj.
 *
 * <p>Sin dependencias de Minecraft ni de LWJGL a proposito: es la aritmetica de estado, y el dia que
 * viva en una textura este fichero es su ESPEJO de CPU (el mismo patron con el que se portaron
 * `VoxelOccupancyBuffer` y `LadderHeights` sin romperse).</p>
 */
public final class BrickPool {

    /** 2^19 entradas: una palabra por entrada = 2 MB de tabla (y 2 MB de textura RGBA8_UINT). */
    public static final int BITS_TABLA = 19;
    public static final int ENTRADAS = 1 << BITS_TABLA;
    private static final int MASCARA_TABLA = ENTRADAS - 1;

    /** 9 bits por eje: +-256 bricks (a 8 bloques cada uno: +-2048 bloques). */
    public static final int BITS_EJE = 9;
    public static final int LIMITE_EJE = 1 << (BITS_EJE - 1);      // 256
    private static final int MASCARA_EJE = (1 << BITS_EJE) - 1;

    /** La entrada: 20 bits de etiqueta + 12 de slot. */
    public static final int BITS_ETIQUETA = 20;
    public static final int MASCARA_ETIQUETA = (1 << BITS_ETIQUETA) - 1;
    public static final int BITS_SLOT = 12;
    public static final int MAX_SLOTS = 1 << BITS_SLOT;            // 4096 bricks = 8 MB de bricks
    public static final int MASCARA_SLOT = MAX_SLOTS - 1;

    /** Entrada vacia. Es imposible que la produzca un alta (la etiqueta llena + el slot lleno). */
    public static final int ENTRADA_VACIA = (MASCARA_ETIQUETA << BITS_SLOT) | MASCARA_SLOT;

    /** La clave de "fuera de la ventana": no hay brick, manda el clipmap. */
    public static final int CLAVE_FUERA = -1;

    /** El slot de "no esta". */
    public static final int NO_HAY = -1;

    /** El hueco de "slot libre" en `dueno`. */
    private static final int SLOT_LIBRE = -1;

    /** LA TABLA EMPAQUETADA: una palabra por entrada. Es EXACTAMENTE lo que se vuelca a la GPU. */
    private static final int[] TABLA = new int[ENTRADAS];

    private static int[] dueno = new int[0];        // la clave que ocupa cada slot (SLOT_LIBRE = libre)
    private static boolean[] usado = new boolean[0];

    /**
     * [DELTA] (2026-11-15) LAS ENTRADAS SUCIAS: lo UNICO que hay que subir a la GPU por cambio de brick.
     *
     * <p>Subir la tabla entera (2 MB) en cada alta serian ~20 MB/s de PCIe y una copia gorda por evento: eso
     * SI seria un problema. Subir solo los indices tocados son 4 bytes por entrada (~10 cambios/s en una
     * sesion normal) => ruido, y el volumen (los bricks, 2 KB cada uno) NUNCA viaja: lo escribe el horneado
     * con `imageStore` desde un compute, como hoy.</p>
     *
     * <p>Si se desborda (256 entradas en un frame, p. ej. al entrar en un mundo con miles de secciones en
     * cache) se marca `todoSucio` y el que sube hace el volcado completo UNA vez: es el mismo caso que ya
     * existe hoy con la subida del cache, y va con presupuesto.</p>
     */
    public static final int SUCIOS_MAX = 256;
    private static final int[] SUCIOS = new int[SUCIOS_MAX];
    private static int sucios;
    private static boolean todoSucio;

    private static int capacidad;
    private static int reloj;
    private static long desalojos;
    private static long colisiones;
    private static long aciertos;
    private static long fallos;
    private static long inserciones;
    private static long fuera;

    private BrickPool() {
    }

    /**
     * [DELTA] (2026-11-15) EL POOL NACIDO: se asegura de que hay capacidad.
     *
     * <p><b>POR QUE EXISTE</b> (lo destapo la primera corrida con la tabla encendida, 2026-11-15): sin
     * nadie que llame a {@link #reiniciar}, `capacidad` es 0 y {@link #asignar} devuelve {@link #NO_HAY}
     * EN SILENCIO. El sintoma habria sido "la tabla existe, el vertice pregunta, y no hay ni un brick"
     * sin un solo error en el log. Un pool que se usa sin nacer es un bug de llamada, no de estado, y
     * este metodo lo hace imposible.</p>
     */
    public static synchronized void asegurar() {
        if (capacidad <= 0) {
            reiniciar(MAX_SLOTS);
        }
    }

    /**
     * [DELTA] (2026-11-15) DA DE ALTA LOS 8 BRICKS DE UNA SECCION.
     *
     * <p><b>POR QUE 8</b>: una seccion son 16 bloques y un brick son 8 => 2x2x2 = 8 octantes. El
     * horneado no cambia de tamano de trabajo: el mismo volumen, partido en ocho.</p>
     *
     * <p><b>POR QUE AQUI Y NO EN EL KERNEL TODAVIA</b>: el horneado escribe `fieldA`/`fieldB` (el atlas
     * que lee el vertice) y el splat y el blur escriben el mismo atlas. Pasar el destino a bricks exige
     * cambiar los CUATRO a la vez o la luz se va. Mientras eso no se haga, esto da de alta las entradas
     * para que la SUBIDA se ejercite de verdad (hasta hoy la lista de sucias estaba siempre vacia y la
     * copia dispersa no habia corrido nunca) y para medir cuantos bricks pide el near tier: 256
     * secciones x 8 = 2048, la mitad del pool.</p>
     *
     * <p><b>LAS CLAVES SON DE MUNDO</b>: `claveDe` acepta +-256 bricks (+-2048 bloques) y fuera de ahi
     * devuelve {@link #CLAVE_FUERA}, que se cuenta en {@link #fueraDeVentana()}. Recentrar la ventana
     * en la camara es el paso siguiente (y es exactamente el problema del anillo: una ventana que se
     * mueve invalida claves).</p>
     *
     * @return cuantos bricks NUEVOS se dieron de alta (0 si la seccion ya los tenia)
     */
    public static synchronized int altaSeccion(int sx, int sy, int sz) {
        asegurar();
        int nuevos = 0;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                for (int k = 0; k < 2; k++) {
                    int clave = claveDe(sx * 2 + i, sy * 2 + j, sz * 2 + k);
                    if (clave < 0) {
                        fuera++;
                        continue;
                    }
                    if (asignar(clave) >= 0) {
                        nuevos++;
                    }
                }
            }
        }
        return nuevos;
    }

    /** Cuantos bricks se han pedido FUERA de la ventana (no hay brick: manda el clipmap). (o_-) */
    public static synchronized long fueraDeVentana() {
        return fuera;
    }

    /** Redimensiona el pool (arranque, no juego: pierde TODO). (o_-) */
    public static synchronized void reiniciar(int bricks) {
        // 0 es un valor VALIDO: "el pool no existe" (y es el estado en el que nace la clase). Se
        // conserva a proposito para que la puerta pueda comprobar que sin nacer no se asigna nada.
        capacidad = Math.max(0, Math.min(bricks, MAX_SLOTS));
        java.util.Arrays.fill(TABLA, ENTRADA_VACIA);
        dueno = new int[capacidad];
        java.util.Arrays.fill(dueno, SLOT_LIBRE);
        usado = new boolean[capacidad];
        reloj = 0;
        sucios = 0;
        todoSucio = false;
        desalojos = 0;
        colisiones = 0;
        aciertos = 0;
        fallos = 0;
        inserciones = 0;
        fuera = 0;
    }

    /** La clave de un brick (8 bloques) en coordenadas RELATIVAS a la ventana. ESPEJO del shader. */
    public static int claveDe(int bx, int by, int bz) {
        if (bx < -LIMITE_EJE || bx >= LIMITE_EJE
                || by < -LIMITE_EJE || by >= LIMITE_EJE
                || bz < -LIMITE_EJE || bz >= LIMITE_EJE) {
            return CLAVE_FUERA;
        }
        return (((bx + LIMITE_EJE) & MASCARA_EJE) << (2 * BITS_EJE))
                | (((by + LIMITE_EJE) & MASCARA_EJE) << BITS_EJE)
                | ((bz + LIMITE_EJE) & MASCARA_EJE);
    }

    /** La etiqueta de una clave (lo que se guarda). ESPEJO del shader. (o_-) */
    public static int etiquetaDe(int clave) {
        return (mezclar(clave) >>> 12) & MASCARA_ETIQUETA;
    }

    /** El slot del brick, o {@link #NO_HAY}. UNA lectura de tabla: es lo que cabe en el vertice. */
    public static synchronized int obtener(int clave) {
        if (clave < 0 || capacidad <= 0) {
            return NO_HAY;
        }
        int e = TABLA[mezclar(clave) & MASCARA_TABLA];
        if ((e >>> BITS_SLOT) == etiquetaDe(clave)) {
            aciertos++;
            return e & MASCARA_SLOT;
        }
        fallos++;
        return NO_HAY;
    }

    /**
     * Da de alta una clave y devuelve su slot. Si la entrada ya tiene OTRA etiqueta, esa otra se va
     * (colision) y su slot vuelve al reloj. Si la clave ya estaba devuelve {@link #NO_HAY}: darle dos
     * slots a la misma clave son dos bricks escribiendose. (o_-)
     */
    public static synchronized int asignar(int clave) {
        if (clave < 0 || capacidad <= 0) {
            return NO_HAY;
        }
        int i = mezclar(clave) & MASCARA_TABLA;
        int etiqueta = etiquetaDe(clave);
        int e = TABLA[i];
        if ((e >>> BITS_SLOT) == etiqueta) {
            return NO_HAY;                    // ya estaba (misma etiqueta en su entrada)
        }
        if (e != ENTRADA_VACIA) {
            colisiones++;                     // la entrada era de otra etiqueta: se pierde (benigno)
            int viejo = e & MASCARA_SLOT;
            if (viejo >= 0 && viejo < capacidad) {
                dueno[viejo] = SLOT_LIBRE;    // y su slot vuelve a estar libre
            }
        }
        int slot = tomarSlotLibre();
        if (slot < 0) {
            return NO_HAY;
        }
        TABLA[i] = (etiqueta << BITS_SLOT) | slot;
        marcarSucia(i);
        dueno[slot] = clave;
        inserciones++;
        return slot;
    }

    /** Marca el slot como usado en este giro del reloj (lo hace cada lectura). (o_-) */
    public static synchronized void tocar(int slot) {
        if (slot >= 0 && slot < capacidad) {
            usado[slot] = true;
        }
    }

    /** EL RELOJ: un slot libre; si no hay, se le quita el turno al primero no usado. (o_-) */
    private static int tomarSlotLibre() {
        for (int n = 0; n < capacidad; n++) {
            if (dueno[n] == SLOT_LIBRE) {
                return n;
            }
        }
        for (int vueltas = 0; vueltas <= 2; vueltas++) {
            for (int n = 0; n < capacidad; n++) {
                int s = reloj;
                reloj = (reloj + 1) % capacidad;
                if (!usado[s]) {
                    borrarDeTabla(dueno[s]);
                    dueno[s] = SLOT_LIBRE;
                    desalojos++;
                    return s;
                }
                usado[s] = false;
            }
        }
        return NO_HAY;
    }

    /** Borra la entrada de una clave (su slot se va a reusar). (o_-) */
    private static void borrarDeTabla(int clave) {
        if (clave < 0) {
            return;
        }
        int i = mezclar(clave) & MASCARA_TABLA;
        if ((TABLA[i] >>> BITS_SLOT) == etiquetaDe(clave)) {
            TABLA[i] = ENTRADA_VACIA;
            marcarSucia(i);
        }
    }

    /**
     * LA MEZCLA: FNV-1a sobre los tres ejes + avalancha final, TODO en 32 bits.
     *
     * <p>Tiene que ser expresable IDENTICA en GLSL (multiplicacion, xor y desplazamiento de `uint`) o
     * Java y el shader buscan en sitios distintos y el brick "no aparece" aunque este escrito (el mismo
     * tipo de fallo que el indice del tile, landmine 111). (o_-)</p>
     */
    public static int mezclar(int clave) {
        int x = (clave >>> (2 * BITS_EJE)) & MASCARA_EJE;
        int y = (clave >>> BITS_EJE) & MASCARA_EJE;
        int z = clave & MASCARA_EJE;
        int h = 0x811C9DC5;                    // FNV-1a offset basis
        h = (h ^ x) * 0x01000193;
        h = (h ^ y) * 0x01000193;
        h = (h ^ z) * 0x01000193;
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        return h;
    }

    /** Anota una entrada para la subida por cambio. (o_-) */
    private static void marcarSucia(int i) {
        if (sucios < SUCIOS_MAX) {
            SUCIOS[sucios++] = i;
        } else {
            todoSucio = true;          // se sube todo UNA vez (mismo caso que el cache al entrar)
        }
    }

    /**
     * [DELTA] (2026-11-15) LO QUE HAY QUE SUBIR: los indices de las entradas tocadas desde la ultima
     * vez. Devuelve cuantas son y las copia a `destino`. Si {@link #todoSucio()} esta a true, el que
     * sube tiene que hacer el volcado completo (son 2 MB, y solo pasa en el arranque o al entrar a un
     * mundo con el cache lleno).
     */
    public static synchronized int sucios(int[] destino) {
        int n = Math.min(sucios, destino.length);
        System.arraycopy(SUCIOS, 0, destino, 0, n);
        return n;
    }

    public static synchronized boolean todoSucio() {
        return todoSucio;
    }

    /** El que sube llama a esto DESPUES de copiar (si no, sube lo mismo para siempre). (o_-) */
    public static synchronized void limpiarSucios() {
        sucios = 0;
        todoSucio = false;
    }

    /** [DELTA] (2026-11-15) EL CONTRATO CON LA GPU: vuelca la tabla tal cual a la textura. (o_-) */
    public static synchronized void volcarA(int[] destino) {
        System.arraycopy(TABLA, 0, destino, 0, Math.min(TABLA.length, destino.length));
    }

    /** La entrada cruda de la tabla (para la puerta). (o_-) */
    public static synchronized int entrada(int i) {
        return TABLA[i];
    }

    /** El slot de una entrada cruda (para la puerta). (o_-) */
    public static int slotDeEntrada(int e) {
        return e & MASCARA_SLOT;
    }

    /** La etiqueta de una entrada cruda (para la puerta). (o_-) */
    public static int etiquetaDeEntrada(int e) {
        return e >>> BITS_SLOT;
    }

    // ---- telemetria: la que dira si el pool tiene el tamano correcto y si la tabla directa vale ----

    public static synchronized int capacidad() {
        return capacidad;
    }

    public static synchronized long desalojos() {
        return desalojos;
    }

    public static synchronized long colisiones() {
        return colisiones;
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

    public static synchronized int ocupados() {
        int n = 0;
        for (int i = 0; i < capacidad; i++) {
            if (dueno[i] != SLOT_LIBRE) {
                n++;
            }
        }
        return n;
    }
}
