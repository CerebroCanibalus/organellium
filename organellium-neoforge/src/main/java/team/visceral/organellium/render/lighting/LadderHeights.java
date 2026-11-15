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

    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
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
        System.arraycopy(H, 0, out, 0, Math.min(H.length, out.length));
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
            return false;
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

    /** Vacia la malla (0 = sin dato = no bloquea). (o_-) */
    public static void limpiar() {
        java.util.Arrays.fill(H, 0);
        for (int i = 0; i < TEXELES; i++) {
            STAGING_I.put(i, 0);
        }
        sucio = true;
        limpiezas++;
    }

    /** Sube la malla a la GPU, SOLO si cambio (es estatica casi siempre). (o_-) */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null || !sucio) {
            return;
        }
        sucio = false;
        ByteBuffer src = STAGING;
        src.position(0).limit(BYTES);
        buffer().reset();
        buffer().recordCopyCmd(src);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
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