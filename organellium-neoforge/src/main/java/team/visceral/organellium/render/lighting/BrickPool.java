// [DELTA] (2026-11-15) - Module: neoforge
//
// EL NUCLEO DE LUMINA DISPERSA (C1/C2): QUE BRICK LE TOCA A CADA CLAVE.
//
// POR QUE EXISTE (docs/plans/luz-dispersa.md): el anillo obliga a pagar atlas por el volumen ENTERO y el
// 95 % es aire. Con bricks dispersos se paga solo por el espacio ILUMINADO. Este fichero decide donde
// vive cada brick; el vertice solo pregunta "dame el slot de esta clave".
//
// QUE ES UN BRICK: 8^3 muestras a 1 por bloque = 512 texeles = 2 KB (el tile de una seccion partido en 8).
//
// ==================== LA DECISION QUE LO CAMBIO TODO (2026-11-15) ====================
//
// La primera version ASIGNABA el slot con un RELOJ (como una cache con bits de uso) y publicaba la
// correspondencia clave -> slot en una TABLA de 2 MB, que el vertice consultaba por el `Sampler11`.
//
// **NO CABE.** El dibujo del terreno tiene 12 slots de textura y los 12 estan ocupados: 0/2/5/6/7/8/9/10/11
// los declara el pipeline del terreno, y 1, 3 y 4 los bindea el vendor cada frame justo antes del terreno
// (`DefaultMainPass`: overlay, tinte y la cascada 0 del sol). La consulta necesita DOS samplers -la tabla
// para resolver la clave, el atlas para leer las muestras- y no hay un segundo hueco.
//
// **SOLUCION: EL SLOT SE CALCULA, NO SE CONSULTA.** `slot = hash(clave) & 4095` en LOS DOS LADOS (misma
// mezcla de 32 bits). El vertice no necesita tabla: calcula el slot, lee la ETIQUETA que el brick guarda
// dentro (franja de tags del atlas), la compara, y si no casa **cae al compósito viejo** (`Sampler6`), que
// sigue donde estaba. Asi:
//   - un solo sampler (el atlas de bricks, en el slot que deja libre la tabla),
//   - el atlas es AUTODESCRIPTIVO (no hay estado aparte que se pueda desincronizar),
//   - y una colision degrada a la calidad de HOY, nunca a luz de otro sitio.
//
// LO QUE SE PIERDE CON EL RELOJ: nada que se eche de menos. Con el reloj el slot era "el que toque", y
// habia que publicarlo. Con el hash el slot es una funcion de la clave: determinista, sin estado en la GPU,
// y el que llega despues gana la colision (que es lo que `asignar` ya hacia).
//
// LA ETIQUETA ES UN HASH DE LA CLAVE (20 bits, como antes): dos claves distintas pueden compartir etiqueta
// y entonces el vertice creeria tener un brick bueno. Pasa en ~2^-20 por comparacion, y el valor
// `TAG_INVALIDO` se RESERVA para que un atlas sin escribir (o el blanco del vendor) NUNCA case.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] (2026-11-15) Cache directa de bricks: el slot es `hash(clave) & 4095`, sin tabla.
 *
 * <p>Sin dependencias de Minecraft ni de LWJGL a proposito: es aritmetica de estado, y su ESPEJO es
 * {@code organellium_brick.glsl} (la puerta {@code BrickContractTest} exige que digan lo mismo).</p>
 */
public final class BrickPool {

    /** 9 bits por eje: +-256 bricks (a 8 bloques cada uno: +-2048 bloques). */
    public static final int BITS_EJE = 9;
    public static final int LIMITE_EJE = 1 << (BITS_EJE - 1);      // 256
    private static final int MASCARA_EJE = (1 << BITS_EJE) - 1;

    /** 12 bits de slot: 4096 bricks (8 MB de atlas, ver {@link BrickAtlas}). */
    public static final int BITS_SLOT = 12;
    public static final int MAX_SLOTS = 1 << BITS_SLOT;
    public static final int MASCARA_SLOT = MAX_SLOTS - 1;

    /** 20 bits de etiqueta (lo que el brick guarda para saber de quien es). */
    public static final int BITS_ETIQUETA = 20;
    public static final int MASCARA_ETIQUETA = (1 << BITS_ETIQUETA) - 1;

    /**
     * [DELTA] (2026-11-15) EL VALOR RESERVADO: ninguna clave produce esta etiqueta.
     *
     * <p>Sirve para que una zona del atlas SIN ESCRIBIR nunca case. El atlas se crea con basura y el
     * vendor sirve BLANCO cuando un slot esta sin enlazar: con el blanco la etiqueta leida seria
     * {@code 0xFFFFF}, y si ese valor fuera valido habria vertices leyendo "brick bueno" de un texel que
     * no es de nadie (luz de otro sitio, sin error). {@link #etiquetaDe} lo remapea.</p>
     */
    public static final int TAG_INVALIDO = MASCARA_ETIQUETA;

    /** La clave de "fuera de la ventana": no hay brick, manda el compósito. */
    public static final int CLAVE_FUERA = -1;

    /** El slot de "no esta". */
    public static final int NO_HAY = -1;

    /** El hueco de "slot sin dueno" en `dueno`. */
    private static final int LIBRE = 0;

    /**
     * LA UNICA ESTRUCTURA: que clave vive en cada slot. Hace de cache Y de fuente de etiquetas.
     *
     * <p>4096 ints = 16 KB. No es la tabla de 2 MB que se elimino: aqui no hay "entrada por clave", hay
     * "clave por slot", que es lo minimo para saber a quien pisamos y que etiqueta le toca al brick.</p>
     */
    private static int[] dueno = new int[0];

    private static int capacidad;
    private static long aciertos;
    private static long fallos;
    private static long inserciones;
    private static long colisiones;
    private static long pisotones;
    private static long fuera;

    private BrickPool() {
    }

    /** Se asegura de que hay capacidad (un pool que se usa sin nacer devuelve NO_HAY EN SILENCIO). */
    public static synchronized void asegurar() {
        if (capacidad <= 0) {
            reiniciar(MAX_SLOTS);
        }
    }

    /**
     * [DELTA] (2026-11-15) EL POOL ES SIEMPRE 4096 (o 0 = "no existe").
     *
     * <p><b>NO SE PUEDE REDUCIR</b>: el slot es `hash(clave) & 4095` y ese `&` es CONTRATO con el shader
     * (el vertice calcula el mismo numero). Un pool de 64 con slots de 0..4095 serian indices fuera de
     * rango, o peor, un `& 63` que el shader no hace. `bricks <= 0` sigue significando "el pool no
     * nacio".</p>
     */
    public static synchronized void reiniciar(int bricks) {
        capacidad = bricks <= 0 ? 0 : MAX_SLOTS;
        dueno = new int[capacidad];
        aciertos = 0;
        fallos = 0;
        inserciones = 0;
        colisiones = 0;
        pisotones = 0;
        fuera = 0;
    }

    /**
     * [DELTA] (2026-11-16) LA CLAVE DE UN BRICK, SIN VENTANA.
     *
     * <p><b>POR QUE YA NO RECHAZA NADA</b>: hasta hoy devolvia {@link #CLAVE_FUERA} fuera de +-256 bricks
     * (+-2048 bloques). En el mundo del General -a mas de 2048 bloques del origen- eso dejaba TODAS las
     * claves fuera: la feature arranco INERTE (medido: {@code paquetes=0 ocupados=0/4096} en una partida
     * entera). Un brick no puede depender de donde este el mundo respecto al origen.</p>
     *
     * <p>Ahora la clave da la VUELTA cada 512 bricks (4096 bloques) con las mascaras de 9 bits, que es lo
     * que ya hacia el empaquetado; lo unico que cambia es que no se tira la clave. Dos bricks a 4096
     * bloques exactos comparten clave -y por tanto slot y etiqueta-: es ALIASING, y es benigno porque la
     * caja mide 128 bloques y los dos no pueden estar dentro a la vez.</p>
     */
    public static int claveDe(int bx, int by, int bz) {
        return (((bx + LIMITE_EJE) & MASCARA_EJE) << (2 * BITS_EJE))
                | (((by + LIMITE_EJE) & MASCARA_EJE) << BITS_EJE)
                | ((bz + LIMITE_EJE) & MASCARA_EJE);
    }

    /**
     * LA MEZCLA: FNV-1a sobre los tres ejes + avalancha final, TODO en 32 bits.
     *
     * <p>Tiene que ser expresable IDENTICA en GLSL (multiplicacion, xor y desplazamiento de `uint`) o el
     * vertice busca en otro slot y el brick "no aparece" aunque este escrito. (o_-)</p>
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

    /** [DELTA] (2026-11-15) EL SLOT: una funcion de la clave. ESPEJO de `orgBrickSlotDe`. (o_-) */
    public static int slotDe(int clave) {
        return mezclar(clave) & MASCARA_SLOT;
    }

    /**
     * [DELTA] (2026-11-15) LA ETIQUETA de una clave (20 bits, nunca {@link #TAG_INVALIDO}).
     *
     * <p>El remapeo de `TAG_INVALIDO` es lo que hace que un atlas sin escribir no pueda casar. Cuesta
     * que una clave de 2^20 use la etiqueta de otra: 2^-20 por comparacion, y el sintoma -si pasara- es
     * leer el brick de otro sitio. (o_-)</p>
     */
    public static int etiquetaDe(int clave) {
        int e = (mezclar(clave) >>> 12) & MASCARA_ETIQUETA;
        return e == TAG_INVALIDO ? TAG_INVALIDO - 1 : e;
    }

    /** El slot del brick, o {@link #NO_HAY}. ESPEJO de `BrickPool.obtener`. (o_-) */
    public static synchronized int obtener(int clave) {
        if (clave < 0 || capacidad <= 0) {
            return NO_HAY;
        }
        int slot = slotDe(clave);
        if (dueno[slot] == clave) {
            aciertos++;
            return slot;
        }
        fallos++;
        return NO_HAY;
    }

    /**
     * Da de alta una clave y devuelve su slot. Si el slot lo ocupaba OTRA clave, esa se pierde (colision)
     * y se cuenta: es el precio de no tener tabla, y el vertice lo cubre con el compósito.
     *
     * <p>Si la clave ya estaba devuelve {@link #NO_HAY}: dos bricks escribiendose a la vez es parpadeo.</p>
     */
    public static synchronized int asignar(int clave) {
        if (clave < 0 || capacidad <= 0) {
            return NO_HAY;
        }
        int slot = slotDe(clave);
        if (dueno[slot] == clave) {
            return NO_HAY;                     // ya estaba
        }
        if (dueno[slot] != LIBRE) {
            colisiones++;                      // el slot era de otra clave: se pierde (benigno)
        }
        dueno[slot] = clave;
        inserciones++;
        return slot;
    }

    /**
     * [DELTA] (2026-11-15) DA DE ALTA LOS 8 BRICKS DE UNA SECCION (16 bloques = 2x2x2 bricks de 8).
     *
     * <p>Se llama desde `OrganelliumField.bake()` -el unico sitio donde una seccion se hornea- y desde la
     * subida del CACHE. `asignar` es idempotente, asi que re-hornear una seccion no ensucia nada.</p>
     *
     * @return cuantos bricks NUEVOS se dieron de alta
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

    /**
     * [DELTA] (2026-11-15) EL DUENO DE UN SLOT: la clave que vive ahi (`0` = nadie).
     *
     * <p>Es lo que el kernel necesita para escribir la etiqueta de cada brick: no hace falta ninguna otra
     * estructura, porque dueno ES la etiqueta (se deriva con {@link #etiquetaDe}).</p>
     */
    public static synchronized int dueno(int slot) {
        return slot >= 0 && slot < capacidad ? dueno[slot] : LIBRE;
    }

    /** Un pisotón: se pidio un brick que el hash habia desplazado a un slot ya ocupado. (o_-) */
    public static synchronized void pisoton() {
        pisotones++;
    }

    /** Cuantos bricks se han pedido FUERA de la ventana (no hay brick: manda el compósito). (o_-) */
    public static synchronized long fueraDeVentana() {
        return fuera;
    }

    // ---- telemetria: la que dira si el pool tiene el tamano correcto ----

    public static synchronized int capacidad() {
        return capacidad;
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

    public static synchronized long colisiones() {
        return colisiones;
    }

    public static synchronized long pisotones() {
        return pisotones;
    }

    public static synchronized int ocupados() {
        int n = 0;
        for (int i = 0; i < capacidad; i++) {
            if (dueno[i] != LIBRE) {
                n++;
            }
        }
        return n;
    }
}
