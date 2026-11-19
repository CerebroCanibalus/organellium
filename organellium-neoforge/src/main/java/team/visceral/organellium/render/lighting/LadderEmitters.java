// [DELTA] (2026-11-14) - Module: neoforge
//
// LOS EMISORES DE LA LUZ LEJANA, POR COLUMNA DE CHUNK (agregacion LOCAL de LUMINA por cascadas).
//
// [DELTA] (2026-11-16) POR QUE YA NO ES UNA LISTA PLANA GLOBAL: la version anterior guardaba una unica
// lista de emisores con TOPE (512) recorrida de cerca a lejos. MEDIDO en partida real: `n=2048 max=2048`
// => la lista se LLENA con los emisores mas cercanos al jugador y lo LEJANO no entra => el lago no se
// ilumina, y como el conjunto cambia al caminar la luz parpadea. Diagnostico completo en
// docs/plans/luz-cascadas.md.
//
// AHORA: una COLUMNA por chunk (16x16 en XZ, todo Y). Cada columna guarda hasta K emisores (los de mas
// nivel) + un contador, y se reconstruye EN SU SITIO al escanear su chunk (sin limpiar nada => sin el
// "dip" cada vuelta). Una celda gruesa junta SOLO las columnas que cubre => LOCAL por construccion =>
// sin saturacion, sin reordenarse al caminar. El contrato esta probado en CPU (`CascadeGatherTest`) y el
// kernel `field_ladder.csh` es su espejo.
//
// MEMORIA: 65 x 65 columnas x 9 ints = 152 KB (antes 10 KB de lista; el atlas del campo es 4 MB).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Path;

import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

import team.visceral.organellium.render.chunk.EmitterColor;

public final class LadderEmitters {

    /** Chunks por frame: 4 son ~0,6 ms (la seccion se descarta por la paleta, no por bloque). (o_-) */
    private static final int POR_FRAME =
            Math.max(1, Integer.getInteger("organellium.light.ladder.chunks", 4));

    /** El radio del barrido, en chunks. 32 = +-512 bloques (el alcance de la escalera). (o_-) */
    public static final int RADIO = Math.max(4, Integer.getInteger("organellium.light.ladder.radio", 32));

    /** Columnas por eje (= la ventana del barrido). ESPEJO del shader (`BUCK_LADO` == `H_LADO`). */
    public static final int LADO = 2 * RADIO + 1;

    // ---- [DELTA] (2026-11-16) EL BUCKET POR COLUMNA (espejo EXACTO de field_ladder.csh) ----
    /**
     * Emisores guardados por columna (los de mas nivel).
     *
     * <p>[DELTA] (2026-11-16) K = 8 (antes 4), Y EL RESTO NO SE TIRA: el pase unico SUMA la luz, y
     * guardar solo 4 fuentes de una columna con lava deja el lago 16 veces mas apagado de lo que es
     * ("la luz no llega"). Las que no caben van a `RESTO` como UN cluster con su intensidad total, asi
     * que la energia de la columna se conserva exacta. (x_x)</p>
     */
    public static final int BUCK_K = 8;
    /** 1 (count) + 1 (SELLO del chunk) + 2 (u0,u1) x K. ESPEJO del shader (`BUCK_STRIDE`). */
    public static final int BUCK_STRIDE = 2 + 2 * BUCK_K;
    public static final int BUCK_COLS = LADO * LADO;
    public static final int BUCK_INTS = BUCK_COLS * BUCK_STRIDE;
    /** La intensidad (bits de float) de los emisores que NO caben en el top-K, por columna. */
    public static final int RESTO_I = BUCK_INTS;
    /** La altura (y + BIAS) media de esos emisores, por columna. 0 = no hay resto. */
    public static final int RESTO_Y = BUCK_INTS + BUCK_COLS;
    /** El COLOR medio (r|g&lt;&lt;8|b&lt;&lt;16) de esos emisores, por columna. */
    public static final int RESTO_RGB = BUCK_INTS + 2 * BUCK_COLS;
    public static final int INTS_TOTAL = BUCK_INTS + 3 * BUCK_COLS;
    /** Bloques por columna (un chunk). ESPEJO del shader (`BUCK_PASO`). */
    public static final int PASO = 16;
    /** Altura + BIAS en u0 (para que quepa en un uint positivo). ESPEJO (`BUCK_YBIAS`). */
    public static final int Y_BIAS = 1024;
    public static final int BYTES = INTS_TOTAL * Integer.BYTES;

    /** SOLO para la cabecera del `LadderCache` (que persiste alturas + una lista vacia). Ya NO es la
     *  lista de emisores: los emisores van por bucket. */
    public static final int MAX = 512;
    public static final int INTS = 5;

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer BUCK = STAGING.asIntBuffer();

    /** Hay columnas nuevas sin subir. */
    private static boolean dirty;
    /** Cambios de columna (lo mira `OrganelliumField` para marcarse sucio). */
    private static long versiones;

    /** El cursor es el indice en ORDEN (de cerca a lejos). */
    private static int cursor;
    private static int[] ORDEN;
    private static int ordenLado;
    private static int centroX;
    private static int centroZ;

    private static long chunksEscaneados;
    private static long seccionesConLuz;
    private static long cargados;
    private static long guardados;

    /** Scratch del top-K de UNA columna (una por chunk). */
    private static final int[] TOPK_U0 = new int[BUCK_K];
    private static final int[] TOPK_U1 = new int[BUCK_K];
    private static final int[] TOPK_LV = new int[BUCK_K];
    /** La energia de TODA la columna (para sacar el RESTO que no cabe en el top-K). (o_-) */
    private static float totalE;
    private static float totalSy;
    private static float totalSr;
    private static float totalSg;
    private static float totalSb;

    // [DELTA] P10b-2: `nivelVisto`/`dimVista` se fueron con el detector: lo lleva `ReseteoNivel`.
    private static long ultimoGuardadoMs;
    private static final int[] CACHE_EMISORES = new int[MAX * INTS];

    /**
     * [DELTA] (2026-11-15) LAS ALTURAS NO SE RESERVAN EN LA CABECERA (rompe un ciclo de inicializacion:
     * `LadderHeights` lee `RADIO` de aqui). Se reserva al primer uso.
     */
    private static int[] cacheAlturas;

    private static int[] alturasCache() {
        if (cacheAlturas == null) {
            cacheAlturas = new int[LadderHeights.TEXELES + LadderHeights.SEC_INTS];
        }
        return cacheAlturas;
    }

    private LadderEmitters() {
    }

    private static int colSlot(int cx, int cz) {
        return LadderHeights.floorMod(cx, LADO) + LADO * LadderHeights.floorMod(cz, LADO);
    }

    /**
     * [DELTA] (2026-11-16) EL SELLO DE LA COLUMNA: QUE CHUNK DESCRIBE ESA COLUMNA.
     *
     * <p>POR QUE HACE FALTA (el defecto medido): el barrido salta los chunks NO CARGADOS y deja la
     * columna con el contenido del chunk que ocupaba ese slot del anillo ANTES -- que esta a 65 chunks
     * de distancia. El gather lee esa columna creyendo que es la del chunk que le toca y coloca los
     * emisores viejos en la posicion del nuevo => LUZ DONDE NO HAY NADA, clavada en el terreno mientras
     * el jugador no se mueve, y se apaga cuando el barrido reescribe la columna ("a veces no aparece de
     * plano"). Reportado: parches entrecortados en terreno llano y abierto (2026-11-16).</p>
     *
     * <p>Con el sello, una columna que no es la del chunk pedido NO APORTA: se prefiere no tener dato
     * (oscuridad, que se corrige sola en la vuelta del barrido) a tener el de otro sitio. ESPEJO EXACTO
     * de `orgSelloCol` en `field_ladder.csh`. 0 = columna vacia (nunca es un sello valido). (o_-)</p>
     */
    public static int sello(int cx, int cz) {
        return ((cx & 0xFFFF) | ((cz & 0xFFFF) << 16)) + 1;
    }

    /**
     * [DELTA] (2026-11-16) LECTURA de una columna del bucket (para la piramide de `LightClusters`).
     *
     * <p>La piramide se construye en CPU leyendo lo mismo que sube a la GPU: si leyera del mundo por su
     * cuenta habria dos verdades y el nodo podria describir emisores que el gather no ve. (o_-)</p>
     */
    static int lectura(int cx, int cz, int i) {
        return BUCK.get(colSlot(cx, cz) * BUCK_STRIDE + i);
    }

    /** La intensidad de las fuentes de una columna que NO caben en el top-K. (o_-) */
    static float restoIntensidad(int col) {
        return Float.intBitsToFloat(BUCK.get(RESTO_I + col));
    }

    /** La altura media (con BIAS) de esas fuentes. (o_-) */
    static int restoAltura(int col) {
        return BUCK.get(RESTO_Y + col);
    }

    /** El color medio (r|g&lt;&lt;8|b&lt;&lt;16) de esas fuentes. (o_-) */
    static int restoColor(int col) {
        return BUCK.get(RESTO_RGB + col);
    }

    /**
     * SOLO PARA LAS PUERTAS: escribe una columna del bucket sin Minecraft.
     *
     * <p>Sin esto, el arbol (`ArbolLuz`) solo se podria probar arrancando un mundo, y su conservacion de
     * energia quedaria sin puerta. Es un banco de pruebas, no una via de datos: nadie mas la llama.
     * (o_-)</p>
     */
    static void columnaDePrueba(int cx, int cz, int[] u0, int[] u1, float resto, int restoY) {
        int slot = colSlot(cx, cz);
        int base = slot * BUCK_STRIDE;
        BUCK.put(base, u0.length);
        BUCK.put(base + 1, sello(cx, cz));
        for (int k = 0; k < u0.length; k++) {
            BUCK.put(base + 2 + k * 2, u0[k]);
            BUCK.put(base + 3 + k * 2, u1[k]);
        }
        BUCK.put(RESTO_I + slot, Float.floatToRawIntBits(resto));
        BUCK.put(RESTO_Y + slot, restoY);
    }

    /** El orden del barrido: DE CERCA A LEJOS, calculado UNA vez. (o_-) */
    private static void construirOrden(int radio) {
        int lado = 2 * radio + 1;
        Integer[] idx = new Integer[lado * lado];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = i;
        }
        final int r = radio;
        java.util.Arrays.sort(idx, (a, b) -> {
            int ax = (a % (2 * r + 1)) - r;
            int az = (a / (2 * r + 1)) - r;
            int bx = (b % (2 * r + 1)) - r;
            int bz = (b / (2 * r + 1)) - r;
            return Integer.compare(ax * ax + az * az, bx * bx + bz * bz);
        });
        int[] out = new int[idx.length];
        for (int i = 0; i < idx.length; i++) {
            out[i] = idx[i];
        }
        ORDEN = out;
        ordenLado = lado;
    }

    /**
     * Un paso del barrido: escanea hasta {@link #POR_FRAME} chunks en orden de cercania y reconstruye
     * EN SU SITIO la columna de cada uno (no limpia nada: sin el "dip" de la lista plana). (o_-)
     */
    public static void tick() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        LevelReader level = mc.level;
        // [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): EL DETECTOR ES UNO SOLO ({@link ReseteoNivel}).
        //
        // ANTES: cada pieza comparaba el `Level` (o la dimension) por su cuenta, y solo las que tenian
        // ese codigo se vaciaban. Esta vaciaba SUS columnas; el campo (emisores por seccion, sellos del
        // anillo, tiles horneados, bricks, GI) NO tenia detector ninguno => seguia con la luz y la
        // geometria del mundo anterior. Y como el sello de una seccion son solo sus coordenadas, la
        // (0,0,0) del Nether se daba por "fresca" con los datos de la (0,0,0) del Overworld.
        ReseteoNivel.comprobar(mc.level);
        int cx = net.minecraft.core.SectionPos.blockToSectionCoord(
                net.minecraft.util.Mth.floor(mc.player.getX()));
        int cz = net.minecraft.core.SectionPos.blockToSectionCoord(
                net.minecraft.util.Mth.floor(mc.player.getZ()));
        LadderHeights.tick(cx, cz);
        if (cx != centroX || cz != centroZ) {
            centroX = cx;
            centroZ = cz;
        }
        // [DELTA] (2026-11-16) LA PIRAMIDE DE LUCES CLUSTERIZADAS: centrada en el mundo (no en la vista).
        // Va ANTES del barrido para que las columnas que se reescriban tengan sus grupos vivos.
        ArbolLuz.centrar(cx, cz);
        if (ORDEN == null || ordenLado != 2 * RADIO + 1) {
            construirOrden(RADIO);
        }
        for (int n = 0; n < POR_FRAME; n++) {
            if (cursor >= ORDEN.length) {
                cursor = 0;                 // vuelta nueva: se reconstruye columna a columna (sin limpiar)
                guardarAlDisco();
            }
            int i = ORDEN[cursor++];
            int dx = (i % (2 * RADIO + 1)) - RADIO;
            int dz = (i / (2 * RADIO + 1)) - RADIO;
            escanear(level, centroX + dx, centroZ + dz, mc.player.getBlockY());
        }
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): **EL RESETEO DE LA ESCALERA EN EL CAMBIO DE MUNDO.**
     *
     * <p>Lo llama {@link ReseteoNivel} (el unico detector). Vacia las columnas de emisores (son de
     * mundo: la columna (0,0) del Nether no tiene nada que ver con la del Overworld), tira el arbol de
     * agregados y trae del disco las ALTURAS de la dimension nueva (el mapa de alturas se guarda por
     * mundo y dimension, ver {@link LadderCache}).</p>
     */
    public static void reiniciarMundo() {
        for (int i = 0; i < INTS_TOTAL; i++) {
            BUCK.put(i, 0);
        }
        dirty = true;
        versiones++;
        cursor = 0;
        chunksEscaneados = 0;
        ArbolLuz.vaciarTodo();
        // [DELTA] P10b-2: las ALTURAS tambien son de mundo (y de dimension: el techo del Nether no es
        // el del Overworld). Se vacian antes de importar, o un fichero ausente dejaria las del anterior.
        LadderHeights.limpiar();
        cargarDelDisco();
    }

    /**
     * [DELTA] (2026-11-16) ¿EL EMISOR SE VE? (¿tiene aire al lado?)
     *
     * <p>POR QUE (la cifra que lo delato): el log de la corrida dio un nodo con intensidad **31.882**.
     * Eso es ~2.400 bloques de lava sumados en UNA columna: el VOLUMEN de un lago, no su superficie. Un
     * bloque de lava rodeado de lava no irradia a nada -la luz no sale de ahi-, pero sumando el volumen
     * el nodo se vuelve un faro de 2.850 bloques de radio y satura el terreno a blanco. Solo cuenta lo
     * que tiene aire al lado. Es la misma pregunta que hace la oclusion, hecha una vez al barrer (aqui
     * es barata: solo para los emisores). (x_x)</p>
     *
     * <p>Conservador en los bordes de seccion: si el vecino cae FUERA de la seccion no se puede saber
     * sin pedir otra, asi que se toma por expuesto (mejor contar de mas que apagar una fuente).</p>
     */
    private static boolean expuesto(LevelChunkSection sec, int x, int y, int z) {
        if (x > 0 && sec.getBlockState(x - 1, y, z).isAir()) {
            return true;
        }
        if (x < 15 && sec.getBlockState(x + 1, y, z).isAir()) {
            return true;
        }
        if (z > 0 && sec.getBlockState(x, y, z - 1).isAir()) {
            return true;
        }
        if (z < 15 && sec.getBlockState(x, y, z + 1).isAir()) {
            return true;
        }
        if (y > 0 && sec.getBlockState(x, y - 1, z).isAir()) {
            return true;
        }
        if (y < 15 && sec.getBlockState(x, y + 1, z).isAir()) {
            return true;
        }
        // En el borde de la seccion no se sabe: se cuenta (conservador).
        return x == 0 || x == 15 || y == 0 || y == 15 || z == 0 || z == 15;
    }

    private static int clasificarSeccion(LevelChunkSection sec) {
        if (sec == null || sec.hasOnlyAir()) {
            return LadderHeights.AIRE;
        }
        if (!sec.maybeHas(s -> !s.canOcclude())) {
            return LadderHeights.SOLIDA;
        }
        return LadderHeights.MIXTA;
    }

    /** Escanea un chunk: deja la ALTURA (oclusion) y reconstruye la COLUMNA de sus emisores. (o_-) */
    private static void escanear(LevelReader level, int cx, int cz, int py) {
        chunksEscaneados++;
        LadderHeights.scanChunk(level, cx, cz);
        ChunkAccess access = level.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (!(access instanceof LevelChunk chunk)) {
            return;
        }
        // Top-K de ESTE chunk (= su columna), por nivel.
        int tn = 0;
        totalE = 0f;
        totalSy = 0f;
        totalSr = 0f;
        totalSg = 0f;
        totalSb = 0f;
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            LevelChunkSection sec = chunk.getSection(i);
            int sy = chunk.getSectionYFromSectionIndex(i);
            if (Math.abs(sy * 16 + 8 - py) <= 128) {
                LadderHeights.clasificar(cx, sy, cz, clasificarSeccion(sec));
            }
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            if (!sec.maybeHas(s -> s.getLightEmission() > 0)) {
                continue;
            }
            seccionesConLuz++;
            int bx0 = cx * 16;
            int by0 = sy * 16;
            int bz0 = cz * 16;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = sec.getBlockState(x, y, z);
                        int emision = state.getLightEmission();
                        if (emision <= 0) {
                            continue;
                        }
                        if (!expuesto(sec, x, y, z)) {
                            continue;               // encerrado en su propio volumen: no irradia
                        }
                        int wx = bx0 + x;
                        int wy = by0 + y;
                        int wz = bz0 + z;
                        // [DELTA] (2026-11-17) LA COLA ES UN EFECTO DE HORIZONTE: **EL EMISOR ENTERRADO
                        // NO CUENTA**.
                        //
                        // MEDIDO (arnes de captura, escena de DOS antorchas sobre nieve plana de noche):
                        // el log dio `maxI=3553.8 plano=57b`, o sea la cola saturada en 57 bloques con dos
                        // antorchas. Eso es el lavado calido que cubre todo el terreno. No eran las
                        // antorchas: era la LAVA DE LAS CUEVAS. La oclusion de la cola es un mapa de
                        // ALTURAS y en esa corrida solo tenia dato en **609 de 4.225 texeles**, y el
                        // criterio del mapa es "sin dato = no bloquea" (=correcto para no inventar sombra,
                        // pero deja pasar todo lo enterrado). Al cargar chunks el mapa se llena y el
                        // lavado cambia => los "parches intermitentes al cargar el mundo". (x_x)
                        //
                        // LO QUE SE PIERDE, DECLARADO: el resplandor LEJANO de lo enterrado (una cueva
                        // con lava no tiñe el horizonte). La CAJA (1 muestra/bloque, con su propia
                        // oclusion por vóxeles) los sigue llevando, asi que una cueva se ve iluminada de
                        // cerca como siempre. (⌒‿⌒)
                        boolean cielo = level.canSeeSky(new net.minecraft.core.BlockPos(wx, wy, wz));
                        if (!cielo) {
                            int sup = LadderHeights.orgHeightAt(wx, wz);
                            if (sup == LadderHeights.SIN_DATO || wy < sup - 2) {
                                continue;           // enterrado: lo lleva la CAJA, no la cola
                            }
                        }
                        float[] c = EmitterColor.of(state, level, wx, wy, wz);
                        int r = clamp255(Math.round(c[0] * 255.0f));
                        int g = clamp255(Math.round(c[1] * 255.0f));
                        int b = clamp255(Math.round(c[2] * 255.0f));
                        // [DELTA] LUMINA 2.0 (2026-11-19, T5) EL MISMO COLOR QUE LA CAJA: la
                        // saturacion de la perilla `organellium.luz.croma` se aplica tambien aqui, o el
                        // charco de cerca y el resplandor de lejos saldrian de colores distintos (el de
                        // cerca con perilla y el de lejos sin ella). Con croma = 1,0 es la identidad.
                        // (⌒‿⌒)
                        int[] sat = PaseLuz.tonoSaturado255(r, g, b);
                        r = sat[0];
                        g = sat[1];
                        b = sat[2];
                        int u0 = x | (z << 4) | ((wy + Y_BIAS) << 8) | ((emision & 15) << 24);
                        int u1 = r | (g << 8) | (b << 16);
                        // La energia de la COLUMNA (todas, no solo las del top-K): lo que no cabe se
                        // guarda como un unico cluster en `RESTO` para no perderla. (o_-)
                        float ie = PaseLuz.intensidadDeNivel(emision);
                        totalE += ie;
                        totalSy += ie * wy;
                        totalSr += ie * r;
                        totalSg += ie * g;
                        totalSb += ie * b;
                        tn = insertarTopK(tn, u0, u1, emision);
                    }
                }
            }
        }
        escribirColumna(cx, cz, tn);
    }

    /** Inserta en el top-K por nivel. Devuelve el nuevo tamano. (o_-) */
    private static int insertarTopK(int tn, int u0, int u1, int nivel) {
        int peor = -1;
        int peorLv = 99;
        for (int k = 0; k < tn; k++) {
            if (TOPK_U0[k] == u0) {
                return tn;                          // ya estaba (mismo bloque)
            }
            if (TOPK_LV[k] < peorLv) {
                peorLv = TOPK_LV[k];
                peor = k;
            }
        }
        if (tn < BUCK_K) {
            TOPK_U0[tn] = u0;
            TOPK_U1[tn] = u1;
            TOPK_LV[tn] = nivel;
            return tn + 1;
        }
        if (peor >= 0 && nivel > peorLv) {
            TOPK_U0[peor] = u0;
            TOPK_U1[peor] = u1;
            TOPK_LV[peor] = nivel;
        }
        return tn;
    }

    /** Escribe la columna (count + sello + pares + RESTO) si CAMBIO. (o_-) */
    private static void escribirColumna(int cx, int cz, int tn) {
        int slot = colSlot(cx, cz);
        int base = slot * BUCK_STRIDE;
        int s = sello(cx, cz);
        // La energia del top-K y su centroide en Y, para sacar por diferencia el RESTO. (o_-)
        float topE = 0f;
        float topSy = 0f;
        float topSr = 0f;
        float topSg = 0f;
        float topSb = 0f;
        for (int k = 0; k < tn; k++) {
            float ie = PaseLuz.intensidadDeNivel(TOPK_LV[k]);
            topE += ie;
            topSy += ie * (((TOPK_U0[k] >>> 8) & 0xFFFF) - Y_BIAS);
            topSr += ie * (TOPK_U1[k] & 255);
            topSg += ie * ((TOPK_U1[k] >> 8) & 255);
            topSb += ie * ((TOPK_U1[k] >> 16) & 255);
        }
        float resto = totalE - topE;
        if (resto < 1e-4f) {
            resto = 0f;
        }
        int restoY = (resto > 0f)
                ? Math.round((totalSy - topSy) / resto) + Y_BIAS
                : 0;
        int restoBits = Float.floatToRawIntBits(resto);
        // [DELTA] (2026-11-16) EL COLOR DEL RESTO. Estaba fijo a blanco y era la mitad del sintoma
        // "luces blancas por todo el terreno": un nodo de resto domina a distancia (es la intensidad de
        // cientos de bloques de lava) y pintaba BLANCO. Tiene que llevar el color medio de sus fuentes.
        int restoRgb = 0;
        if (resto > 0f) {
            int tr = Math.min(255, Math.round((totalSr - topSr) / resto));
            int tg = Math.min(255, Math.round((totalSg - topSg) / resto));
            int tb = Math.min(255, Math.round((totalSb - topSb) / resto));
            restoRgb = tr | (tg << 8) | (tb << 16);
        }
        boolean cambio = BUCK.get(base) != tn || BUCK.get(base + 1) != s
                || BUCK.get(RESTO_I + slot) != restoBits || BUCK.get(RESTO_Y + slot) != restoY
                || BUCK.get(RESTO_RGB + slot) != restoRgb;
        if (!cambio) {
            for (int k = 0; k < tn; k++) {
                if (BUCK.get(base + 2 + k * 2) != TOPK_U0[k]
                        || BUCK.get(base + 3 + k * 2) != TOPK_U1[k]) {
                    cambio = true;
                    break;
                }
            }
        }
        if (!cambio) {
            return;
        }
        BUCK.put(base, tn);
        BUCK.put(base + 1, s);
        for (int k = 0; k < tn; k++) {
            BUCK.put(base + 2 + k * 2, TOPK_U0[k]);
            BUCK.put(base + 3 + k * 2, TOPK_U1[k]);
        }
        BUCK.put(RESTO_I + slot, restoBits);
        BUCK.put(RESTO_Y + slot, restoY);
        BUCK.put(RESTO_RGB + slot, restoRgb);
        dirty = true;
        versiones++;
        // [DELTA] (2026-11-16) EL ARBOL DE CLUSTERS se rehace con la columna: es su unico consumidor
        // aguas abajo y asi no puede quedar desfasado de lo que sube a la GPU. (o_-)
        ArbolLuz.columna(cx, cz);
    }

    /** Sube el bucket a la GPU (snapshot entero) si cambio. 152 KB. (o_-) */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null || !dirty) {
            return;
        }
        dirty = false;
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

    /** Emisores guardados AHORA (suma de las columnas). Para la telemetria. (o_-) */
    public static int count() {
        int t = 0;
        for (int c = 0; c < BUCK_COLS; c++) {
            t += BUCK.get(c * BUCK_STRIDE);
        }
        return t;
    }

    public static boolean completo() {
        return true;
    }

    /** El centro de la ventana, en chunks (el arbol guarda sus X/Z relativas a el). (o_-) */
    public static int centroX() {
        return centroX;
    }

    public static int centroZ() {
        return centroZ;
    }

    /** Cambios publicados (lo que ensucia la escalera). (o_-) */
    public static long publicaciones() {
        return versiones;
    }

    public static String stats() {
        return "escalera-emisores(bucket): n=" + count() + " cols=" + BUCK_COLS + " K=" + BUCK_K
                + " radioChunks=" + RADIO + " chunks=" + chunksEscaneados
                + " conLuz=" + seccionesConLuz + " versiones=" + versiones
                + " disco[cargados=" + cargados + " guardados=" + guardados + "]";
    }

    // ---- LA PERSISTENCIA (alturas; los emisores se rebarren cada sesion) ----

    private static void cargarDelDisco() {
        Path dir = OrganelliumFieldCache.dir();
        int n = LadderCache.cargar(dir, CACHE_EMISORES, alturasCache());
        if (n < 0) {
            return;                             // sin fichero / otra version: se barre
        }
        // [DELTA] (2026-11-16) solo se importan las ALTURAS (y las secciones): los emisores van por
        // bucket y se rebarren. La lista plana del fichero se ignora.
        LadderHeights.importar(alturasCache());
        cargados++;
        Initializer.LOGGER.info("[escalera] persistencia: alturas cargadas del disco (el barrido las "
                + "corrige al pasar)");
    }

    private static void guardarAlDisco() {
        long ahora = System.currentTimeMillis();
        if (ahora - ultimoGuardadoMs < 20_000L) {
            return;
        }
        Path dir = OrganelliumFieldCache.dir();
        if (dir == null) {
            return;
        }
        LadderHeights.exportar(alturasCache());
        // count=0: el fichero guarda solo alturas + secciones (los emisores no se persisten).
        if (LadderCache.guardar(dir, 0, BUCK, alturasCache())) {
            ultimoGuardadoMs = ahora;
            guardados++;
        }
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
