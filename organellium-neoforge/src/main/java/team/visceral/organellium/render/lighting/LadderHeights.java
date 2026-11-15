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
     * [DELTA] (2026-11-15) EL TAMANO DEL BUFFER: alturas + rejilla de secciones. Se declara AQUI (y no
     * arriba) a proposito: si referenciara `SEC_INTS` antes de su declaracion, eso es una REFERENCIA
     * ADELANTADA y javac la rechaza salvo que el campo sea una constante plegable. No se juega con eso.
     */
    public static final int BYTES_TOTAL = (TEXELES + SEC_INTS) * Integer.BYTES;
    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES_TOTAL).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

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
        }
    }

    /** Fija la altura SOLIDA de un chunk (el API comodo: la llama `scanChunk` y el test). */
    public static void fijarAltura(int cx, int cz, int alturaSolida) {
        fijar(cx, cz, alturaSolida + BIAS);
    }

    /**
     * LA MARCHA EN CPU: <b>espejo</b> de `orgBloquea` del kernel (`field_ladder.csh`).
     *
     * <p>Es la puerta de la oclusion: si el kernel y esto divergen, la luz ocluye distinto en la GPU
     * que en el test y la puerta deja de significar nada. Las constantes salen de ESTA clase
     * ({@link #PASO_MARCHA}, {@link #SIN_DATO}) y el test comprueba que el GLSL dice lo mismo. (o_-)</p>
     */
    public static boolean bloquea(int ax, int ay, int az, int bx, int by, int bz) {
        int ha = orgHeightAt(ax, az);
        int hb = orgHeightAt(bx, bz);
        if (ha == SIN_DATO || hb == SIN_DATO) {
            return false;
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