// [DELTA] (2026-11-14) - Module: neoforge
//
// LAS ALTURAS DE LA ESCALERA: el mapa de superficie que le da OCLUSION a la luz LEJANA.
//
// EL PROBLEMA QUE ARREGLA (reportado por el General): "a 200 bloques la luz atraviesa montañas". La
// escalera por profundidad (`field_ladder.csh`) reparte la luz de los emisores hasta +-512 bloques
// con la LEY del emisor, pero SIN ninguna prueba de visibilidad: fuera de la caja del near tier
// (+-64) no habia dato de oclusion y el alcance de la fuente era todo el criterio (lo decia el propio
// kernel, y era el agujero conocido).
//
// POR QUE UN MAPA DE ALTURAS Y NO LA REJILLA DE OCUPACION:
//   La rejilla de ocupacion que ya existe (VoxelOccupancyBuffer) ES la caja del near tier: 8x4x8
//   secciones = 256 slots = los 256 tiles del atlas. Ocluir a 200 bloques pidiendo esa caja obliga a
//   desdoblar DOS cosas que hoy son una (la caja de ocupacion y la caja del campo) y a tocar ~50
//   puntos entre shaders y Java. Este mapa cuesta 16 KB, no toca nada del near tier y arregla
//   EXACTAMENTE el sintoma: la luz no atraviesa una montaña.
//
// QUE NO ARREGLA (declarado): las CUEVAS. Una altura no ve un tunel, asi que si el emisor o la celda
// estan por debajo de la superficie NO se testea (queda el comportamiento de antes: sin oclusion). Eso
// se hace en el kernel (`orgBloquea`), no aqui, para que el mapa sea una verdad simple: "el bloque
// SOLIDO mas alto de este chunk".
//
// COMO SE LLENA: lo hace el MISMO barrido progresivo que descubre los emisores
// (`LadderEmitters.escanear` -> `scanChunk`), 4 chunks por frame => la ventana entera (+-512 bloques)
// tarda ~17 s en estar completa, igual que la lista de emisores. Mientras un texel no tenga dato vale
// 0 = "no bloquea", que es el comportamiento de antes (nunca peor).
//
// EL INDICE ES UN ANILLO SOBRE LA COORDENADA DE MUNDO (`floorMod(chunk, LADO)`), no sobre la posicion
// relativa: asi el mapa no hay que moverlo cuando el jugador camina (el coste de moverlo seria copiar
// 4.225 enteros cada 16 bloques). La unica concesion: un SALTO grande (teletransporte) deja texeles
// viejos que no son de su chunk => se limpia la malla entera y se vuelve a llenar (17 s sin oclusion,
// otra vez el comportamiento de antes).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

public final class LadderHeights {

    /**
     * Texeles por eje: la MISMA ventana que el barrido de emisores (2*RADIO+1 chunks). 65 = 65
     * chunks = 1.040 bloques de lado, con un texel por chunk.
     */
    public static final int LADO = 2 * LadderEmitters.RADIO + 1;

    public static final int TEXELES = LADO * LADO;
    public static final int BYTES = TEXELES * Integer.BYTES;

    /** Bloques por texel: un texel = un chunk (ESPEJO: `field_ladder.csh` divide por 16). */
    public static final int PASO = 16;

    /** Altura + BIAS en el buffer: 0 = SIN DATO (la altura 0 real vale BIAS, que nunca es 0). */
    public static final int BIAS = 1024;

    /**
     * Bloques por paso de la marcha. ESPEJO del kernel (`H_PASO`): si divergen, la marcha de la GPU y
     * la del test no miden lo mismo y la puerta deja de valer.
     */
    public static final int PASO_MARCHA = 8;

    /** El valor que devuelve el kernel para "sin dato" (ESPEJO de `-32000`). */
    public static final int SIN_DATO = -32000;

    /** La altura por texel (0 = sin dato). Es el espejo de CPU del buffer, para no releer la GPU. */
    private static final int[] H = new int[TEXELES];

    // ---- [DELTA] (2026-11-15) LA REJILLA DE SECCIONES: EL DATO QUE FALTABA PARA LAS CUEVAS ----
    //
    // QUE ARREGLA: un mapa de ALTURAS no ve un tunel, asi que si un extremo del rayo esta bajo tierra
    // se abandonaba la prueba (`bajoTierraNoSeTestea`) y la luz atravesaba el INTERIOR de una montana.
    //
    // COMO, SIN PAGAR 2 MB Y SIN LEER BLOQUES: la PALETA de una seccion de 16^3 contesta en O(1) si
    // esta vacia (`hasOnlyAir`) o si no tiene un solo bloque que no ocluya (`maybeHas(!canOcclude)` =>
    // roca maciza). Y el barrido de emisores YA consulta la paleta (`maybeHas(emision > 0)`), asi que
    // el dato sale casi gratis: 24 secciones por chunk x 4 chunks/frame = 96 consultas/frame.
    //
    // TRES ESTADOS (2 bits): AIRE (la luz pasa), SOLIDA (un rayo que la cruce esta tapado: correcto por
    // construccion) y MIXTA (no se decide => se devuelve el comportamiento de antes, que es no tapar).
    // La MIXTA es la mayoria de la superficie, asi que esto quita el caso GRUESO (la luz cruzando el
    // interior de una montana) y deja el fino (un tunel de 3 bloques) para la caja de 2 MB.
    //
    // LA VENTANA: 64 secciones por eje XZ (=+-512 bloques, lo mismo que la escalera) y 16 en Y
    // (=+-128). 65.536 secciones x 2 bits = 16 KB, ANEXADOS al final del buffer de alturas: cero
    // descriptores nuevos (landmine 119) y un solo upload.
    public static final int SEC_LADO = 64;
    public static final int SEC_ALTO = 16;
    public static final int SEC_CELDAS = SEC_LADO * SEC_ALTO * SEC_LADO;
    /** 16 secciones por int (2 bits cada una). */
    public static final int SEC_INTS = SEC_CELDAS / 16;
    /** El primer int de la rejilla dentro del buffer (despues de las alturas). ESPEJO del kernel. */
    public static final int SEC_BASE = TEXELES;

    public static final int AIRE = 0;
    public static final int SOLIDA = 1;
    public static final int MIXTA = 2;

    private static final int[] SEC = new int[SEC_INTS];
    /** Bits por seccion en la marcha (16 bloques). ESPEJO del kernel. */
    public static final int SEC_PASO = 16;

    /** El indice de la rejilla de secciones, con ANILLO (igual que el atlas del campo). (o_-) */
    public static int secSlot(int secX, int secY, int secZ) {
        return floorMod(secX, SEC_LADO)
                + SEC_LADO * (floorMod(secY, SEC_ALTO) + SEC_ALTO * floorMod(secZ, SEC_LADO));
    }

    /** Clasifica una seccion de mundo. Escribe en el espejo de CPU y en el staging. (o_-) */
    public static void clasificar(int secX, int secY, int secZ, int estado) {
        int idx = secSlot(secX, secY, secZ);
        int w = idx >> 4;
        int sh = (idx & 15) * 2;
        int nuevo = (SEC[w] & ~(3 << sh)) | ((estado & 3) << sh);
        if (SEC[w] != nuevo) {
            SEC[w] = nuevo;
            STAGING_I.put(SEC_BASE + w, nuevo);
            sucio = true;
        }
    }

    /** El estado de una seccion de mundo (AIRE/SOLIDA/MIXTA). (o_-) */
    public static int estado(int secX, int secY, int secZ) {
        int idx = secSlot(secX, secY, secZ);
        return (SEC[idx >> 4] >> ((idx & 15) * 2)) & 3;
    }

    /** El estado de un bloque (lo que usa la marcha). (o_-) */
    public static int estadoDeBloque(int x, int y, int z) {
        return estado(x >> 4, y >> 4, z >> 4);
    }

    /**
     * [DELTA] (2026-11-16) FASE 1 DE LUMINA POR CASCADAS: EL MAX-MIP DE ALTURAS (docs/plans/luz-cascadas.md).
     *
     * <p>QUE ES: una piramide de "altura MAXIMA" (maximum mipmap), un nivel por potencia de 2: la celda
     * de nivel `l` mide `2^l` chunks de lado y guarda la altura SOLIDA mas alta de la region que cubre.
     * Es el mismo dato de {@link #H} (un texel por chunk) pero en version jerarquica.</p>
     *
     * <p>PARA QUE: atajo CONSERVADOR de la marcha. Un rayo de luz lejano hoy recorre hasta ~60 pasos de
     * 8 bloques consultando la altura uno a uno. Con el mip, si la altura MAXIMA de TODA la caja (en
     * chunks) que cubre el rayo esta por debajo del punto mas bajo del rayo, el rayo NO puede tocar
     * terreno => se aclara en O(1) (<=4 lecturas) sin marchar. Es conservador por construccion
     * (maximo), asi que NUNCA aclara un rayo que la marcha exacta taparia: solo ahorra pasos.</p>
     *
     * <p>MEMORIA: 1498 ints = 6 KB, anexados al MISMO buffer (cero descriptores nuevos, landmine 119).
     * Se reconstruye del {@link #H} crudo (no se persiste: es derivado).</p>
     */
    public static final int MIP_LEVELS = 7;                  // L1 (2 chunks) .. L7 (128 chunks)
    public static final int MIP_BASE = TEXELES + SEC_INTS;   // despues de las alturas y las secciones
    private static final int[] MIP_DIM = new int[MIP_LEVELS];
    private static final int[] MIP_OFF = new int[MIP_LEVELS];
    private static final int MIP_TOTAL;
    static {
        int total = 0;
        for (int l = 1; l <= MIP_LEVELS; l++) {
            int dim = (LADO + (1 << l) - 1) >> l;            // ceil(LADO / 2^l)
            MIP_DIM[l - 1] = dim;
            MIP_OFF[l - 1] = total;
            total += dim * dim;
        }
        MIP_TOTAL = total;
    }

    /**
     * [DELTA] (2026-11-15) EL TAMANO DEL BUFFER: alturas + rejilla de secciones + max-mip de alturas. Se
     * declara AQUI (y no arriba) a proposito: si referenciara `SEC_INTS` antes de su declaracion, eso es
     * una REFERENCIA ADELANTADA y javac la rechaza salvo que el campo sea una constante plegable.
     */
    public static final int BYTES_TOTAL = (TEXELES + SEC_INTS + MIP_TOTAL) * Integer.BYTES;
    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES_TOTAL).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /** El espejo de CPU del max-mip (para no releer la GPU y para la puerta). (o_-) */
    private static final int[] MIP = new int[MIP_TOTAL];

    private static StorageBuffer buffer;
    private static boolean sucio;
    private static long texelesEscritos;
    private static long limpiezas;

    private static int ultimoCX = Integer.MIN_VALUE;
    private static int ultimoCZ = Integer.MIN_VALUE;

    private LadderHeights() {
    }

    /**
     * Modulo con signo CORREGIDO, escrito a mano: el `%` de GLSL con operandos negativos no esta
     * definido (el de Java si, pero el espejo tiene que decir lo mismo). ESPEJO de `orgFloorMod`.
     */
    public static int floorMod(int v, int m) {
        int r = v - m * floorDiv(v, m);
        return r < 0 ? r + m : r;
    }

    /** Division hacia -infinito (el `>> 4` no vale: GLSL no garantiza el signo). ESPEJO de `orgFloorDiv`. */
    public static int floorDiv(int a, int b) {
        return (a >= 0) ? (a / b) : -(((-a) + b - 1) / b);
    }

    /** El indice del texel de un chunk. ESPEJO del kernel. (o_-) */
    public static int texel(int chunkX, int chunkZ) {
        return floorMod(chunkX, LADO) + LADO * floorMod(chunkZ, LADO);
    }

    /** La altura de un texel (SIN_DATO si no hay dato). */
    public static int altura(int t) {
        return (t < 0 || t >= TEXELES || H[t] == 0) ? SIN_DATO : H[t] - BIAS;
    }

    /**
     * [DELTA] (2026-11-15) EL VOLCADO PARA EL DISCO (la persistencia, ver {@link LadderCache}).
     * Copia el espejo de CPU: el mapa se llena a 4 chunks/frame y la primera vuelta tarda ~17 s, asi
     * que sin esto cada sesion empieza sin oclusion en el horizonte.
     */
    public static void exportar(int[] out) {
        int n = Math.min(H.length, out.length);
        System.arraycopy(H, 0, out, 0, n);
        // [DELTA] (2026-11-15) la REJILLA DE SECCIONES viaja en el mismo volcado (van tras las
        // alturas): sin ella, al entrar al mundo se pierde el dato de las cuevas y vuelve a haber 17 s
        // de luz cruzando montanas.
        int m = Math.min(SEC.length, out.length - TEXELES);
        if (m > 0) {
            System.arraycopy(SEC, 0, out, TEXELES, m);
        }
    }

    /**
     * [DELTA] (2026-11-15) LA CARGA DESDE EL DISCO: el mapa arranca con lo de la ultima sesion y el
     * barrido lo corrige al pasar. Se marca sucio => se sube a la GPU en el primer frame (sin esto la
     * GPU seguiria con ceros y la oclusion no existiria hasta la vuelta entera).
     */
    public static void importar(int[] in) {
        int n = Math.min(H.length, in.length);
        int escritos = 0;
        for (int i = 0; i < n; i++) {
            if (in[i] != 0 && H[i] != in[i]) {
                H[i] = in[i];
                escritos++;
            }
            STAGING_I.put(i, H[i]);
        }
        // [DELTA] (2026-11-15) la REJILLA DE SECCIONES, igual: se copia al espejo y al staging.
        int m = Math.min(SEC.length, in.length - TEXELES);
        for (int i = 0; i < m; i++) {
            if (SEC[i] != in[TEXELES + i]) {
                SEC[i] = in[TEXELES + i];
                STAGING_I.put(SEC_BASE + i, SEC[i]);
                escritos++;
            }
        }
        if (escritos > 0) {
            sucio = true;
            texelesEscritos += escritos;
        }
        reconstruirMip();              // [DELTA] (2026-11-16) el max-mip se deriva de H
    }

    /**
     * Llena el texel de un chunk con la altura del bloque SOLIDO mas alto de sus 256 columnas.
     *
     * <p>EL MAXIMO, NO LA MEDIA: para OCLUIR conviene pasarse (una cresta de 3 bloques dentro del
     * chunk tiene que tapar). El precio es que una garganta mas estrecha que un chunk se cierra a
     * 200+ bloques; a esa distancia el rayo tiene que pasar POR ENCIMA de la cresta de todas formas.
     * (o_-)</p>
     */
    public static void scanChunk(LevelReader level, int cx, int cz) {
        ChunkAccess access = level.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (access == null) {
            return;
        }
        int max = Integer.MIN_VALUE;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                // `getHeight` devuelve el primer bloque de AIRE; la superficie es el de debajo.
                int h = access.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                if (h > max) {
                    max = h;
                }
            }
        }
        if (max == Integer.MIN_VALUE) {
            return;
        }
        int v = max + BIAS;
        if (v <= 0) {
            v = 1;                            // 0 esta reservado para "sin dato"
        }
        fijar(cx, cz, v);
    }

    /**
     * Fija el valor CRUDO de un texel (altura + BIAS, 0 = sin dato).
     *
     * <p>La llama el barrido (arriba) y el TEST, que necesita montar montañas sin un mundo de verdad:
     * la ley de la marcha vive en el kernel y su espejo de CPU ({@link #bloquea}) se prueba con este
     * terreno sintetico. (o_-)</p>
     */
    public static void fijar(int cx, int cz, int valorCrudo) {
        int t = texel(cx, cz);
        if (H[t] != valorCrudo) {
            H[t] = valorCrudo;
            STAGING_I.put(t, valorCrudo);
            sucio = true;
            texelesEscritos++;
            reconstruirMip();          // [DELTA] (2026-11-16) el max-mip depende de H
        }
    }

    /** Fija la altura SOLIDA de un chunk (el API comodo: la llama `scanChunk` y el test). */
    public static void fijarAltura(int cx, int cz, int alturaSolida) {
        fijar(cx, cz, alturaSolida + BIAS);
    }

    /**
     * [DELTA] (2026-11-16) RECONSTRUYE EL MAX-MIP desde {@link #H} crudo. Se llama al cambiar H (fijar,
     * importar, limpiar). Cuesta ~5.700 lecturas, y solo corre cuando el barrido escribe algo (no por
     * frame), asi que es ruido. (o_-)
     */
    public static void reconstruirMip() {
        int prevOff = 0;
        int prevDim = LADO;
        boolean prevEsH = true;                 // solo el nivel 1 lee de H
        for (int l = 1; l <= MIP_LEVELS; l++) {
            int dim = MIP_DIM[l - 1];
            int off = MIP_OFF[l - 1];
            for (int z = 0; z < dim; z++) {
                for (int x = 0; x < dim; x++) {
                    int m = 0;
                    for (int dz = 0; dz < 2; dz++) {
                        int pz = 2 * z + dz;
                        if (pz >= prevDim) {
                            continue;
                        }
                        for (int dx = 0; dx < 2; dx++) {
                            int px = 2 * x + dx;
                            if (px >= prevDim) {
                                continue;
                            }
                            int v = prevEsH ? H[pz * LADO + px] : MIP[prevOff + pz * prevDim + px];
                            if (v > m) {
                                m = v;
                            }
                        }
                    }
                    MIP[off + z * dim + x] = m;
                    STAGING_I.put(MIP_BASE + off + z * dim + x, m);
                }
            }
            prevOff = off;
            prevDim = dim;
            prevEsH = false;
        }
    }

    /**
     * El maximo CRUDO (altura + BIAS) sobre la caja de TEXELES [tx0..tx1] x [tz0..tz1] (coords del anillo,
     * sin envolver). Elige el nivel cuyo lado (2^l chunks) cubre la caja en <= 2 celdas por eje => <= 4
     * lecturas. Devuelve 0 si no hay dato. (o_-)
     */
    static int mipMaxEnTexeles(int tx0, int tz0, int tx1, int tz1) {
        int span = Math.max(tx1 - tx0, tz1 - tz0);
        int l = 1;
        while (l < MIP_LEVELS && (1 << l) < span) {
            l++;
        }
        int dim = MIP_DIM[l - 1];
        int off = MIP_OFF[l - 1];
        int ix0 = tx0 >> l;
        int ix1 = tx1 >> l;
        int iz0 = tz0 >> l;
        int iz1 = tz1 >> l;
        int m = 0;
        for (int iz = iz0; iz <= iz1; iz++) {
            if (iz < 0 || iz >= dim) {
                continue;
            }
            for (int ix = ix0; ix <= ix1; ix++) {
                if (ix < 0 || ix >= dim) {
                    continue;
                }
                int v = MIP[off + iz * dim + ix];
                if (v > m) {
                    m = v;
                }
            }
        }
        return m;
    }

    /**
     * [DELTA] (2026-11-16) ¿EL RAYO ES CLARAMENTE CLARO? (atajo conservador de la marcha).
     *
     * <p>true SOLO si la altura MAXIMA de todo el terreno que cubre la caja (en chunks) del segmento esta
     * por debajo del punto mas bajo del rayo => nada puede taparlo. Es conservador: ante envolver el
     * anillo o no tener dato, devuelve FALSE (se sigue con la marcha exacta). Nunca aclara algo tapado.</p>
     */
    static boolean mipDiceClaro(int ax, int az, int bx, int bz, int minY) {
        int cax = floorDiv(ax, PASO);
        int caz = floorDiv(az, PASO);
        int cbx = floorDiv(bx, PASO);
        int cbz = floorDiv(bz, PASO);
        int wminx = Math.min(cax, cbx);
        int wmaxx = Math.max(cax, cbx);
        int wminz = Math.min(caz, cbz);
        int wmaxz = Math.max(caz, cbz);
        if (wmaxx - wminx >= LADO || wmaxz - wminz >= LADO) {
            return false;                      // cruza todo el anillo: no hay atajo seguro
        }
        int t0x = floorMod(wminx, LADO);
        int t1x = floorMod(wmaxx, LADO);
        int t0z = floorMod(wminz, LADO);
        int t1z = floorMod(wmaxz, LADO);
        if (t1x - t0x != wmaxx - wminx || t1z - t0z != wmaxz - wminz) {
            return false;                      // el rango se envolvio en el anillo: no atajo
        }
        int raw = mipMaxEnTexeles(t0x, t0z, t1x, t1z);
        if (raw == 0) {
            return false;                      // sin dato: se sigue con la marcha (nunca peor)
        }
        return (raw - BIAS) < minY;            // todo el terreno del bbox esta bajo el rayo
    }

    /**
     * LA MARCHA EN CPU: <b>espejo</b> de `orgBloquea` del kernel (`field_ladder.csh`).
     *
     * <p>Es la puerta de la oclusion: si el kernel y esto divergen, la luz ocluye distinto en la GPU
     * que en el test y la puerta deja de significar nada. Las constantes salen de ESTA clase
     * ({@link #PASO_MARCHA}, {@link #SIN_DATO}) y el test comprueba que el GLSL dice lo mismo. (o_-)</p>
     */
    /**
     * [DELTA] S1 (2026-11-20) **EL EMISOR ENTERRADO NO ALUMBRA LA SUPERFICIE (margen en bloques).**
     *
     * <p>MEDIDO (S0, escena `escalon-caja`): con la escalera encendida el suelo daba 0,1489 a 26 bloques
     * de la lava y 0,1481 a 46 (-0,5 %): un PLATO. Con `light.ladder=false`, 0,1510 y 0,1373 (gris): el
     * campo decae. El plato era la escalera, y su causa es esta: cuando un extremo del rayo estaba bajo
     * tierra se abandonaba la prueba de alturas y se pasaba a la rejilla de secciones, que devuelve MIXTA
     * para una cueva (roca con aire) y MIXTA **no tapa** por contrato. El barrido de la escalera reporta
     * miles de columnas con luz (`conLuz=5801`): la lava ENTERRADA del mundo sumaba `1/d^2` en la
     * superficie atravesando el terreno, y con miles de fuentes el `x/(1+x)` se saturaba en toda la
     * escena.</p>
     *
     * <p>LA REGLA no necesita dato nuevo: el mapa de alturas es el TECHO de cada columna. Un emisor por
     * debajo del techo de SU columna esta tapado para todo receptor que este por encima del suyo. Un
     * lago en la superficie esta a la altura de su columna (no se toca); un lago en un POZO tampoco (el
     * techo de su columna es el fondo del pozo); una cueva bajo una montana si se tapa. Coste declarado:
     * un lago bajo un puente deja de alumbrar fuera (raro y ya sombreado). (o_-)</p>
     */
    public static final int ENTERRADO_MARGEN = 2;

    public static boolean bloquea(int ax, int ay, int az, int bx, int by, int bz) {
        // [DELTA] (2026-11-16) ATAJO CONSERVADOR (max-mip de alturas, docs/plans/luz-cascadas.md).
        // Si TODO el terreno de la caja del rayo esta por debajo del rayo, no puede tapar => claro en
        // O(1) sin marchar. Es conservador (maximo), asi que el resultado es IDENTICO a la marcha
        // exacta; solo se ahorran pasos. Lo fija `LadderMipTest` (equivalencia contra `marchaExacta`).
        // [DELTA] S1-bis (2026-11-20): el ATAJO solo puede decir "claro" si las DOS columnas tienen
        // techo medido. Si falta una, decide la marcha exacta, que sabe que sin techo no se alumbra
        // hacia arriba; dejar al atajo devolver "claro" seria volver al agujero por la puerta de atras
        // (y `LadderMipTest` compara las dos, asi que lo canta).
        if (orgHeightAt(ax, az) != SIN_DATO && orgHeightAt(bx, bz) != SIN_DATO
                && mipDiceClaro(ax, az, bx, bz, Math.min(ay, by))) {
            return false;
        }
        return marchaExacta(ax, ay, az, bx, by, bz);
    }

    /**
     * La marcha SIN el atajo (el cuerpo de siempre). <b>Espejo</b> de `orgBloquea` del kernel. La puerta
     * de equivalencia de `LadderMipTest` comprueba que el atajo no cambia el resultado.
     */
    static boolean marchaExacta(int ax, int ay, int az, int bx, int by, int bz) {
        int ha = orgHeightAt(ax, az);
        int hb = orgHeightAt(bx, bz);
        if (hb == SIN_DATO) {
            return false;                 // sin dato en el RECEPTOR: se calla (la regla de siempre)
        }
        // [DELTA] S1-bis (2026-11-20): SIN DATO DE ALTURA NO SE ALUMBRA HACIA ARRIBA (ESPEJO del kernel).
        //
        // MEDIDO (S1): con solo la regla del emisor enterrado el campo no cambio (0,1489 / 0,1481), y
        // la telemetria lo explica: `texeles=609/4225` (el 14 % de la ventana tiene altura). La regla
        // vieja ("no saber nunca puede apagar nada") hacia que el 86 % de las fuentes sumaran sin
        // oclusion. Asimetria: sin techo medido se puede alumbrar HACIA ABAJO (cueva a cueva) pero no
        // hacia arriba, porque la unica forma de llegar es cruzar terreno no medido.
        if (ha == SIN_DATO) {
            return by > ay + ENTERRADO_MARGEN;
        }
        // [DELTA] S1 (2026-11-20): el emisor enterrado no alumbra la superficie (ESPEJO del kernel).
        if (ay < ha - ENTERRADO_MARGEN && by > hb + ENTERRADO_MARGEN) {
            return true;
        }
        if (ay <= ha || by <= hb) {
            // [DELTA] (2026-11-15) BAJO TIERRA: AHORA SI SE PRUEBA, CON LA REJILLA DE SECCIONES.
            //
            // Antes esto era `return false`: un extremo bajo tierra abandonaba la prueba y la luz
            // atravesaba el INTERIOR de una montana (el agujero que se declaro en 2026-11-14 y que la
            // rejilla gruesa venia a cerrar). Solo bloquea la seccion SOLIDA (roca maciza sin un solo
            // bloque que no ocluya): la MIXTA no decide, asi que el peor caso sigue siendo el de antes.
            return bloqueaPorSecciones(ax, ay, az, bx, by, bz);
        }
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int largo = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        int n = (largo + PASO_MARCHA - 1) / PASO_MARCHA;
        if (n < 2) {
            return false;
        }
        for (int i = 1; i < n; i++) {
            int px = ax + dx * i / n;
            int py = ay + dy * i / n;
            int pz = az + dz * i / n;
            int h = orgHeightAt(px, pz);
            if (h != SIN_DATO && py <= h) {
                return true;
            }
        }
        return false;
    }

    /**
     * [DELTA] (2026-11-15) LA MARCHA BAJO TIERRA: cruza la rejilla de SECCIONES de 16 bloques.
     *
     * <p>Espejo exacto de `orgBloqueaPorSecciones` del kernel (`field_ladder.csh`): mismo paso, mismas
     * secciones excluidas (los extremos NO se testean: el emisor puede estar dentro de una seccion
     * mixta y la celda tambien) y mismo veredicto (solo SOLIDA bloquea). (o_-)</p>
     */
    static boolean bloqueaPorSecciones(int ax, int ay, int az, int bx, int by, int bz) {
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int largo = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        int n = (largo + SEC_PASO - 1) / SEC_PASO;
        for (int i = 1; i < n; i++) {
            int px = ax + dx * i / n;
            int py = ay + dy * i / n;
            int pz = az + dz * i / n;
            if (estadoDeBloque(px, py, pz) == SOLIDA) {
                return true;
            }
        }
        return false;
    }

    /** La altura de la superficie en un bloque de mundo (SIN_DATO si el chunk no se barrio). */
    public static int orgHeightAt(int wx, int wz) {
        int t = texel(floorDiv(wx, PASO), floorDiv(wz, PASO));
        return (H[t] == 0) ? SIN_DATO : H[t] - BIAS;
    }

    /**
     * Un tick: si el jugador pego un SALTO grande, la malla esta llena de texeles que ya no son de su
     * chunk => se limpia (y se vuelve a llenar con el barrido). Con el jugador andando no se toca nada:
     * el anillo se mueve solo. (x_x)
     */
    public static void tick(int chunkX, int chunkZ) {
        if (ultimoCX == Integer.MIN_VALUE) {
            ultimoCX = chunkX;
            ultimoCZ = chunkZ;
            return;
        }
        if (Math.abs(chunkX - ultimoCX) > 16 || Math.abs(chunkZ - ultimoCZ) > 16) {
            limpiar();
        }
        ultimoCX = chunkX;
        ultimoCZ = chunkZ;
    }

    /** Vacia la malla (0 = sin dato = no bloquea) Y la rejilla de secciones. (o_-) */
    public static void limpiar() {
        java.util.Arrays.fill(H, 0);
        for (int i = 0; i < TEXELES; i++) {
            STAGING_I.put(i, 0);
        }
        // [DELTA] (2026-11-15) la rejilla tambien: un salto de teletransporte invalida las DOS cosas
        // (las secciones son de mundo, igual que los texeles del anillo).
        limpiarSecciones();
        reconstruirMip();          // [DELTA] (2026-11-16) H esta a cero => el max-mip tambien
        sucio = true;
        limpiezas++;
    }

    /** [DELTA] (2026-11-15) Vacia SOLO la rejilla de secciones (los tests y el barrido lo usan). (o_-) */
    public static void limpiarSecciones() {
        java.util.Arrays.fill(SEC, 0);
        for (int i = 0; i < SEC_INTS; i++) {
            STAGING_I.put(SEC_BASE + i, 0);
        }
        sucio = true;
    }

    /** Sube la malla a la GPU, SOLO si cambio (es estatica casi siempre). (o_-) */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null || !sucio) {
            return;
        }
        sucio = false;
        ByteBuffer src = STAGING;
        src.position(0).limit(BYTES_TOTAL);
        buffer().reset();
        buffer().recordCopyCmd(src);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES_TOTAL, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /** Texeles con dato (lo que la oclusion puede usar). (o_-) */
    public static int conDato() {
        int n = 0;
        for (int i = 0; i < TEXELES; i++) {
            if (H[i] != 0) {
                n++;
            }
        }
        return n;
    }

    public static String stats() {
        return "escalera-alturas: lado=" + LADO + " texeles=" + conDato() + "/" + TEXELES
                + " escritos=" + texelesEscritos + " limpiezas=" + limpiezas;
    }
}