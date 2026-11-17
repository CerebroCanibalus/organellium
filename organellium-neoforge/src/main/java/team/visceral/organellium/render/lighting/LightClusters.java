// [DELTA] (2026-11-16) - Module: neoforge
//
// LAS LUCES CLUSTERIZADAS: la piramide de nodos de la luz LEJANA (docs/plans/luz-clusters.md).
//
// QUE ES: hoy la escalera recorre los EMISORES de cada columna que cubre la celda. Una celda de 256
// bloques cubre 256 columnas x 4 emisores = hasta 1024 evaluaciones, y como el atlas guarda 8 bits la
// cola 1/d^2 de un emisor suelto se redondea a CERO a partir de ~50 bloques. De ahi nacio el AURA: una
// rampa lineal de 256 bloques aplicada como relleno, que es lo que el General ve como "un degradado que
// no encaja nada con Minecraft".
//
// LA CLAVE (Ayerbe & Patow, "Clustered voxel real-time GI", CAG 2022; y Clustered Shading): se
// clusterizan las LUCES, no el espacio. Para un grupo de emisores dentro de una bola de radio `s` vista
// desde `d`:
//
//     SUM_i I_i / d_i^2  =  I_cluster / d^2  (1 + O((s/d)^2)) ,   I_cluster = SUM_i I_i
//
// con `I_i` = el coeficiente de la cola de la ley FISICA que ya usa la escalera. O sea: sumar
// intensidades y evaluar en el centroide es EXACTO al primer orden, y el error es `(s/d)^2` => el nivel
// del cluster se elige con su radio ~ la distancia a la que se usa. No es una aproximacion de la
// fisica agrupada con una constante nueva: es la MISMA ley, sumada.
//
// LA CONSECUENCIA VISUAL (lo que se busca): un pueblo con 50 luces a 100 bloques es UN nodo de
// intensidad 50 => se ve el resplandor; una antorcha sola es un nodo de intensidad 1 => su 1/d^2 ya
// vale < 1/255 => no se ve. Como Minecraft. Nada de rampas.
//
// LA PIRAMIDE: N1 = 4x4 columnas (64x64 bloques) para las celdas de 32-64, N2 = 16x16 columnas
// (256x256) para las de 128-256. 314 nodos x 20 B = 6 KB (los buckets de emisores son 169 KB).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * La piramide de luces clusterizadas. Instanciable (como {@link CascadeGather}) para poder fijar su
 * contrato en CPU; la GPU usa la instancia estatica que alimenta el barrido de `LadderEmitters`.
 * <b>Espejo</b> del bucle de nodos de `field_ladder.csh`; la puerta es `LightClustersTest`.
 */
public final class LightClusters {

    /**
     * Columnas por eje de la ventana (la misma que el barrido: 65 chunks = +-512 bloques).
     *
     * <p>NO se copia de `LadderEmitters.LADO` a proposito: si esta clase se inicializara mientras
     * `LadderEmitters` esta a medio inicializar, el valor seria 0 y la piramide entera quedaria en un
     * nodo, EN SILENCIO (landmine 111, costo una corrida con `lado=1 texeles=1`). Se lee la propiedad y
     * una puerta exige que coincida con `LadderEmitters.LADO`. (x_x)</p>
     */
    public static final int LADO =
            2 * Math.max(4, Integer.getInteger("organellium.light.ladder.radio", 32)) + 1;
    /** Columnas por grupo del nivel 1 (4x4 = 64x64 bloques). ESPEJO del kernel (`NODO_GRUPO1`). */
    public static final int GRUPO1 = 4;
    public static final int LADO1 = (LADO + GRUPO1 - 1) / GRUPO1;
    /** Columnas por grupo del nivel 2 (16x16 = 256x256 bloques). ESPEJO (`NODO_GRUPO2`). */
    public static final int GRUPO2 = 16;
    public static final int LADO2 = (LADO + GRUPO2 - 1) / GRUPO2;
    public static final int NODOS1 = LADO1 * LADO1;
    public static final int NODOS2 = LADO2 * LADO2;
    public static final int NODOS = NODOS1 + NODOS2;
    /** El primer nodo del nivel 2 en el buffer (los del nivel 1 van primero). */
    public static final int BASE2 = NODOS1;
    /** ints por nodo: x, y, z (centroide), color RGB8, intensidad (bits de float), SELLO de su region.
     *  ESPEJO (`NODO_STRIDE`). El sello es lo que impide que una celda fuera de la ventana lea el nodo
     *  de otra region: los indices son un anillo modulo `LADO`, asi que sin el, una celda a 3.000
     *  bloques leeria un nodo a 300 (la misma enfermedad que el sello de columna, que costo una
     *  sesion). (x_x) */
    public static final int STRIDE = 6;
    public static final int INTS = NODOS * STRIDE;
    public static final int BYTES = INTS * Integer.BYTES;
    /** Bloques por grupo (el lado del cubo que cubre un nodo de cada nivel). */
    public static final int BLOQUES1 = GRUPO1 * 16;
    public static final int BLOQUES2 = GRUPO2 * 16;
    /** La distancia minima de la ley del nodo, en bloques. ESPEJO (`NODO_DIST_MIN`).
     *  Sin ella, una celda encima de la fuente divide por 0 y sale infinito. Es la celda mas fina de
     *  la escalera: por debajo de eso manda el campo horneado (1 muestra/bloque). (o_-) */
    public static final int DIST_MIN = 8;
    /** La primera capa de la escalera que se calcula con nodos (0 y 1 van por emisor: estan a 64-128
     *  bloques y un nodo de 64 a esa distancia tendria `s ~ d`, o sea error del 100 %). ESPEJO. */
    public static final int DESDE_NIVEL = 2;

    // ---- acumuladores (por nodo): SUM I, SUM I*x, SUM I*color, y la cuenta ----
    private final float[] inten = new float[NODOS];
    private final float[] cx = new float[NODOS];
    private final float[] cy = new float[NODOS];
    private final float[] cz = new float[NODOS];
    private final float[] cr = new float[NODOS];
    private final float[] cg = new float[NODOS];
    private final float[] cb = new float[NODOS];
    private final int[] cuenta = new int[NODOS];
    /** La region (grupo) que describe cada nodo. 0 = vacio. ESPEJO de `orgSelloNodo`. (o_-) */
    private final int[] selloN = new int[NODOS];

    /** El sello de un grupo: que region del mundo describe. Misma formula que el de las columnas. (o_-) */
    public static int selloNodo(int gx, int gz) {
        return ((gx & 0xFFFF) | ((gz & 0xFFFF) << 16)) + 1;
    }

    /**
     * EL COEFICIENTE DE LA COLA de la ley fisica (`orgEmitterFisica`):
     *
     * <p>`peso(L,d) = (1/L) * ((L-1)/d)^2` para `d >= L` => el coeficiente que multiplica a `1/d^2` es
     * `(L-1)^2/L`. Con el, la irradiancia de un nodo es `I/d^2` y coincide EXACTAMENTE con la ley de
     * cada uno de sus miembros fuera del alcance de estos. Nivel 1 => 0 (un emisor de nivel 1 solo
     * ilumina su propio bloque). (o_-)</p>
     */
    public static float intensidadDeNivel(int level) {
        if (level <= 1) {
            return 0f;
        }
        float n = level - 1;
        return (n * n) / level;
    }

    /** La irradiancia de un nodo a `dist` bloques: la MISMA cola, sumada. Espejo de `orgClusterLey`. */
    public static float irradiancia(float intensidad, int dist) {
        if (intensidad <= 0f) {
            return 0f;
        }
        float d = Math.max(dist, DIST_MIN);
        return Math.min(1f, intensidad / (d * d));
    }

    /**
     * La luz que llega al punto (px,py,pz) desde la piramide: SUMA de los 3x3 nodos del nivel.
     *
     * <p>Espejo de la rama de nodos de `field_ladder.csh`. Lo que aqui NO hay es la oclusion: en la GPU
     * cada aporte que supera 1/255 pasa por `orgBloquea`. Se omite a proposito (el modelo de CPU mide la
     * LEY; la oclusion tiene sus propias puertas). (o_-)</p>
     */
    public float irradianciaEn(int nivel, int px, int py, int pz) {
        int bloque = (nivel == 1) ? BLOQUES1 : BLOQUES2;
        int gx0 = floorDiv(px, bloque) - 1;
        int gz0 = floorDiv(pz, bloque) - 1;
        float suma = 0f;
        for (int gz = gz0; gz <= gz0 + 2; gz++) {
            for (int gx = gx0; gx <= gx0 + 2; gx++) {
                int s = slotDe(nivel, gx, gz);
                if (inten[s] <= 0f || selloN[s] != selloNodo(gx, gz)) {
                    continue;
                }
                int[] c = centro(s);
                int d = Math.max(Math.abs(c[0] - px), Math.max(Math.abs(c[1] - py), Math.abs(c[2] - pz)));
                suma += irradiancia(inten[s], d);
            }
        }
        return Math.min(1f, suma);
    }

    private static int floorDiv(int a, int b) {
        return Math.floorDiv(a, b);
    }

    private static int floorMod(int v, int m) {
        return Math.floorMod(v, m);
    }

    /** El slot de un nodo: `x + LADO*z` (x el mas rapido), con el anillo. ESPEJO del kernel. (o_-) */
    public static int slotDe(int nivel, int gx, int gz) {
        int lado = (nivel == 1) ? LADO1 : LADO2;
        int base = (nivel == 1) ? 0 : BASE2;
        return base + floorMod(gx, lado) + lado * floorMod(gz, lado);
    }

    /** El slot del nodo de un nivel que CONTIENE el bloque (wx, wz). Para las puertas. (o_-) */
    public int nodo(int nivel, int wx, int wz) {
        int bloque = (nivel == 1) ? BLOQUES1 : BLOQUES2;
        return slotDe(nivel, floorDiv(wx, bloque), floorDiv(wz, bloque));
    }

    public void vaciar() {
        java.util.Arrays.fill(inten, 0f);
        java.util.Arrays.fill(cx, 0f);
        java.util.Arrays.fill(cy, 0f);
        java.util.Arrays.fill(cz, 0f);
        java.util.Arrays.fill(cr, 0f);
        java.util.Arrays.fill(cg, 0f);
        java.util.Arrays.fill(cb, 0f);
        java.util.Arrays.fill(cuenta, 0);
        java.util.Arrays.fill(selloN, 0);
    }

    private void limpiar(int slot) {
        inten[slot] = 0f;
        cx[slot] = 0f;
        cy[slot] = 0f;
        cz[slot] = 0f;
        cr[slot] = 0f;
        cg[slot] = 0f;
        cb[slot] = 0f;
        cuenta[slot] = 0;
        selloN[slot] = 0;
    }

    /**
     * Suma un emisor a los DOS niveles de la piramide (es lo que hace la GPU al ascender). La
     * intensidad se pondera por el nivel del emisor: la lava pesa mas que el polvo de redstone. (o_-)
     */
    public void anadir(int wx, int wy, int wz, int level, int color) {
        float i = intensidadDeNivel(level);
        if (i <= 0f) {
            return;
        }
        for (int nivel = 1; nivel <= 2; nivel++) {
            int bloque = (nivel == 1) ? BLOQUES1 : BLOQUES2;
            int gx = floorDiv(wx, bloque);
            int gz = floorDiv(wz, bloque);
            int slot = slotDe(nivel, gx, gz);
            selloN[slot] = selloNodo(gx, gz);
            sumar(slot, i, wx, wy, wz, color);
        }
    }

    /** El sello de la region que describe el nodo (0 = vacio). (o_-) */
    public int sello(int slot) {
        return selloN[slot];
    }

    private void sumar(int slot, float i, int wx, int wy, int wz, int color) {
        inten[slot] += i;
        cx[slot] += i * wx;
        cy[slot] += i * wy;
        cz[slot] += i * wz;
        cr[slot] += i * (color & 255);
        cg[slot] += i * ((color >> 8) & 255);
        cb[slot] += i * ((color >> 16) & 255);
        cuenta[slot]++;
    }

    public float intensidad(int slot) {
        return inten[slot];
    }

    public int cuenta(int slot) {
        return cuenta[slot];
    }

    /** El centroide ponderado por intensidad, redondeado. Null-safe: ceros si el nodo esta vacio. (o_-) */
    public int[] centro(int slot) {
        float i = inten[slot];
        if (i <= 0f) {
            return new int[]{0, 0, 0};
        }
        return new int[]{Math.round(cx[slot] / i), Math.round(cy[slot] / i), Math.round(cz[slot] / i)};
    }

    /** El color medio ponderado por intensidad (r|g&lt;&lt;8|b&lt;&lt;16). (o_-) */
    public int color(int slot) {
        float i = inten[slot];
        if (i <= 0f) {
            return 0;
        }
        int r = Math.min(255, Math.round(cr[slot] / i));
        int g = Math.min(255, Math.round(cg[slot] / i));
        int b = Math.min(255, Math.round(cb[slot] / i));
        return r | (g << 8) | (b << 16);
    }

    /** Escribe los nodos en el layout del buffer (6 ints por nodo). Un nodo vacio = todo ceros. (o_-) */
    public void empaquetar(IntBuffer out) {
        for (int s = 0; s < NODOS; s++) {
            int o = s * STRIDE;
            if (inten[s] <= 0f) {
                for (int k = 0; k < STRIDE; k++) {
                    out.put(o + k, 0);
                }
                continue;
            }
            int[] c = centro(s);
            out.put(o, c[0]);
            out.put(o + 1, c[1]);
            out.put(o + 2, c[2]);
            out.put(o + 3, color(s));
            out.put(o + 4, Float.floatToRawIntBits(inten[s]));
            out.put(o + 5, selloN[s]);
        }
    }

    // ---- LA INSTANCIA DE LA GPU (la alimenta el barrido) ----

    private static LightClusters inst;
    private static int centroCx;
    private static int centroCz;
    private static boolean listo;
    private static boolean dirty;
    private static long versiones;
    private static StorageBuffer buffer;
    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    private static LightClusters instancia() {
        if (inst == null) {
            inst = new LightClusters();
        }
        return inst;
    }

    private static boolean anunciado;

    /** Telemetria del tamano (landmine 128: un pool que no ha nacido no avisa y no asigna). (o_-) */
    private static void anunciar() {
        if (anunciado) {
            return;
        }
        anunciado = true;
        Initializer.LOGGER.info("[nodos] piramide: {} nodos x {} ints = {} KB (N1 {} = {}b, N2 {} = {}b)"
                        + " desde la capa {} de la escalera", NODOS, STRIDE, BYTES / 1024,
                NODOS1, BLOQUES1, NODOS2, BLOQUES2, DESDE_NIVEL);
    }

    /** Al cambiar de mundo / dimension: los nodos son del mundo, no de la vista. (o_-) */
    public static void vaciarTodo() {
        instancia().vaciar();
        listo = false;
        dirty = true;
        versiones++;
    }

    /**
     * El jugador cambio de chunk: reconstruir TODA la piramide.
     *
     * <p>POR QUE ENTERA (y no un anillo como las columnas): cada nodo es un grupo de columnas, y al
     * moverse cambian los grupos que entran y salen. Reconstruir 314 grupos son ~44.000 lecturas de
     * bucket (nada) y pasa una vez cada 16 bloques de caminata; así ningun nodo puede quedarse con el
     * contenido de la ventana anterior. (o_-)</p>
     */
    public static void centrar(int cx, int cz) {
        if (listo && cx == centroCx && cz == centroCz) {
            return;
        }
        anunciar();
        centroCx = cx;
        centroCz = cz;
        LightClusters i = instancia();
        i.vaciar();
        for (int nivel = 1; nivel <= 2; nivel++) {
            int grupos = (nivel == 1) ? GRUPO1 : GRUPO2;
            int lado = (nivel == 1) ? LADO1 : LADO2;
            int gx0 = floorDiv(cx, grupos) - lado / 2;
            int gz0 = floorDiv(cz, grupos) - lado / 2;
            for (int gz = 0; gz < lado; gz++) {
                for (int gx = 0; gx < lado; gx++) {
                    i.grupo(nivel, gx0 + gx, gz0 + gz);
                }
            }
        }
        listo = true;
        dirty = true;
        versiones++;
    }

    /** Una columna del mundo cambio (el barrido la reescribio): rehacer sus dos grupos. (o_-) */
    public static void columna(int cx, int cz) {
        if (!listo) {
            return;                     // `centrar` lo hara; sin ventana, un grupo suelto no dice nada
        }
        LightClusters i = instancia();
        i.grupo(1, floorDiv(cx, GRUPO1), floorDiv(cz, GRUPO1));
        i.grupo(2, floorDiv(cx, GRUPO2), floorDiv(cz, GRUPO2));
        dirty = true;
        versiones++;
    }

    /**
     * Reconstruye UN grupo leyendo las columnas de `LadderEmitters`. El sello de la columna manda: una
     * columna que no es la de su chunk (el barrido no la reescribio) NO aporta, igual que en el gather.
     */
    private void grupo(int nivel, int gx, int gz) {
        int slot = slotDe(nivel, gx, gz);
        limpiar(slot);
        selloN[slot] = selloNodo(gx, gz);
        int grupos = (nivel == 1) ? GRUPO1 : GRUPO2;
        for (int dz = 0; dz < grupos; dz++) {
            for (int dx = 0; dx < grupos; dx++) {
                int ccx = gx * grupos + dx;
                int ccz = gz * grupos + dz;
                if (LadderEmitters.lectura(ccx, ccz, 1) != LadderEmitters.sello(ccx, ccz)) {
                    continue;
                }
                int n = LadderEmitters.lectura(ccx, ccz, 0);
                int wbx = ccx * LadderEmitters.PASO;
                int wbz = ccz * LadderEmitters.PASO;
                for (int k = 0; k < n; k++) {
                    int p = LadderEmitters.lectura(ccx, ccz, 2 + k * 2);
                    int u1 = LadderEmitters.lectura(ccx, ccz, 3 + k * 2);
                    int wx = wbx + (p & 15);
                    int wz = wbz + ((p >> 4) & 15);
                    int wy = ((p >>> 8) & 0xFFFF) - LadderEmitters.Y_BIAS;
                    int level = (p >>> 24) & 15;
                    sumar(slot, intensidadDeNivel(level), wx, wy, wz, u1);
                }
            }
        }
    }

    /** Sube la piramide a la GPU (6 KB) cuando algo cambio. (o_-) */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null || !dirty) {
            return;
        }
        dirty = false;
        instancia().empaquetar(STAGING_I);
        STAGING.position(0).limit(BYTES);
        buffer().reset();
        buffer().recordCopyCmd(STAGING);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /** Cambios publicados (lo que ensucia la escalera). (o_-) */
    public static long publicaciones() {
        return versiones;
    }

    /** Nodos con luz AHORA (telemetria: distingue "no hay fuentes" de "el gather no las lee"). (o_-) */
    public static int conLuz() {
        if (inst == null) {
            return 0;
        }
        int t = 0;
        for (int s = 0; s < NODOS; s++) {
            if (inst.inten[s] > 0f) {
                t++;
            }
        }
        return t;
    }

    public static String stats() {
        if (inst == null) {
            return "nodos=0/" + NODOS;
        }
        float max = 0f;
        for (int s = 0; s < NODOS; s++) {
            if (inst.inten[s] > max) {
                max = inst.inten[s];
            }
        }
        return "nodos=" + conLuz() + "/" + NODOS + " (N1 " + NODOS1 + " + N2 " + NODOS2 + ")"
                + " grupo=" + BLOQUES1 + "/" + BLOQUES2 + "b"
                + " max=" + String.format(java.util.Locale.ROOT, "%.1f", max);
    }

    /** Constructor para las puertas (la GPU usa la instancia estatica). (o_-) */
    public LightClusters() {
    }
}
