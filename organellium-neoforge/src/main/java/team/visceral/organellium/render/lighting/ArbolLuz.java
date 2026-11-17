// [DELTA] (2026-11-16) - Module: neoforge
//
// EL ARBOL DE CLUSTERS QUE ALIMENTA EL PASE UNICO (docs/plans/luz-clusters.md, F6).
//
// QUE ES: el port a la GPU del contrato `PaseLuz`. Cinco niveles de grupos (256/128/64/32/16 bloques,
// este ultimo = una columna de chunk = una hoja), y el kernel recorre el arbol con un criterio de error
// en vez de elegir un nivel por capa:
//
//     irr = I / d^2 ;  if (irr * (s/d)^2 <= 1/255) parar ;  si no, bajar a los hijos
//
// POR QUE UN ARBOL Y NO UNA PIRAMIDE DE NIVELES FIJOS: el error de agrupar crece con `(s/d)^2`, asi que
// la granularidad que hace falta crece con el CUADRADO de la distancia. Ningun nivel fijo cumple eso en
// todo el rango; el arbol si, y ademas solo paga el descenso donde la luz es brillante (el coste es
// adaptativo).
//
// LA HOJA ES LA COLUMNA: sus fuentes son el bucket de `LadderEmitters` (top-K = 8 exactas + un RESTO con
// la intensidad que no cabe). En la hoja el kernel SUMA EXACTO, no aproxima.
//
// LA MEMORIA: 5.709 nodos x 48 B = 274 KB, y el buffer lleva una cabecera con la lista COMPACTA de
// raices no vacias (para no recorrer 25 huecos en cada celda). ESPEJO del kernel `field_ladder.csh`.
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
 * El arbol de luces clusterizadas (5 niveles) que lee el pase unico. La puerta es `ArbolLuzTest`.
 */
public final class ArbolLuz {

    /** La ventana, en columnas (la misma que el barrido: 65 = +-512 bloques). */
    public static final int LADO = LadderEmitters.LADO;
    /** Los lados de los cinco niveles, del mas grueso (raiz) al mas fino (hoja). ESPEJO del kernel. */
    public static final int[] LADOS = {256, 128, 64, 32, 16};
    public static final int NIVELES = 5;
    /** Grupos por eje de cada nivel (ceil(65 / (lado/16))). ESPEJO (`NODO_N`). */
    public static final int[] N = new int[NIVELES];
    /** El primer nodo de cada nivel. ESPEJO (`NODO_BASE_N`). */
    public static final int[] BASE = new int[NIVELES];
    public static final int NODOS;
    /** ints por nodo: x, y, z, color, intensidad (bits), lado, wx0, wz0, hijos[4]. ESPEJO. */
    public static final int STRIDE = 12;
    /** La cabecera: [0] = cuantas raices no vacias, [1..] = sus indices. */
    public static final int CAB = 32;
    /** El total en ints del buffer (cabecera + nodos). */
    public static final int INTS_TOTAL;
    public static final int BYTES;

    static {
        int n = 0;
        int base = 0;
        for (int i = 0; i < NIVELES; i++) {
            int cols = LADOS[i] / 16;                 // columnas por lado del grupo
            n = (LADO + cols - 1) / cols;             // grupos por eje
            N[i] = n;
            BASE[i] = base;
            base += n * n;
        }
        NODOS = base;
        INTS_TOTAL = CAB + NODOS * STRIDE;
        BYTES = INTS_TOTAL * Integer.BYTES;
    }

    /** La distancia minima de la ley (la celda mas fina del muestreo). ESPEJO (`NODO_DIST_MIN`). */
    public static final int DIST_MIN = 8;
    /** El error maximo POR NODO, en 8 bits. ESPEJO (`NODO_ERROR`) y de `PaseLuz.ERROR_MAX`. */
    public static final float ERROR_MAX = 1f / 255f;

    // ---- acumuladores del build ----
    private static final float[] si = new float[NODOS];
    private static final float[] sx = new float[NODOS];
    private static final float[] sy = new float[NODOS];
    private static final float[] sz = new float[NODOS];
    private static final float[] sr = new float[NODOS];
    private static final float[] sg = new float[NODOS];
    private static final float[] sb = new float[NODOS];
    /** El grupo (gx,gz) que describe cada nodo (solo para enganchar hijos y telemetria). */
    private static final int[] gxs = new int[NODOS];
    private static final int[] gzs = new int[NODOS];

    private static int centroCx;
    private static int centroCz;
    private static boolean listo;
    private static boolean dirty;
    private static long versiones;
    private static int nRaices;
    /** La lista compacta de raices no vacias (se rellena tras construir; 25 como mucho). */
    private static final int[] raices = new int[64];
    private static StorageBuffer buffer;
    private static final ByteBuffer STAGING = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer OUT = STAGING.asIntBuffer();

    private ArbolLuz() {
    }

    private static int slot(int nivel, int gx, int gz) {
        int n = N[nivel];
        return BASE[nivel] + Math.floorMod(gx, n) + n * Math.floorMod(gz, n);
    }

    private static void vaciarAcumuladores() {
        java.util.Arrays.fill(si, 0f);
        java.util.Arrays.fill(sx, 0f);
        java.util.Arrays.fill(sy, 0f);
        java.util.Arrays.fill(sz, 0f);
        java.util.Arrays.fill(sr, 0f);
        java.util.Arrays.fill(sg, 0f);
        java.util.Arrays.fill(sb, 0f);
    }

    private static void anunciar() {
        if (!anunciado) {
            anunciado = true;
            Initializer.LOGGER.info("[arbol] {} nodos x {} ints + cabecera {} = {} KB; niveles {}"
                            + " (grupos/eje {}/{}/{}/{}/{})", NODOS, STRIDE, CAB, BYTES / 1024,
                    NIVELES, N[0], N[1], N[2], N[3], N[4]);
        }
    }

    private static boolean anunciado;
    /** Contador de la sonda de una vez (ver hoja). (o_-) */
    private static int sondas;

    /** Al cambiar de mundo: el arbol entero es del mundo y hay que rehacerlo. (o_-) */
    public static void vaciarTodo() {
        listo = false;
        vaciarAcumuladores();
        nRaices = 0;
        dirty = true;
        versiones++;
    }

    /**
     * El jugador cambio de chunk: reconstruir TODO el arbol.
     *
     * <p>Las hojas describen columnas del mundo y los grupos son del mundo, no de la vista: al moverse
     * cambian los que entran y salen. Reconstruir los 5.709 nodos son ~4.300 lecturas de bucket y una
     * subida de nivel (nada), y pasa una vez cada 16 bloques de caminata. (o_-)</p>
     */
    public static void centrar(int cx, int cz) {
        if (listo && cx == centroCx && cz == centroCz) {
            return;
        }
        anunciar();
        centroCx = cx;
        centroCz = cz;
        listo = true;
        vaciarAcumuladores();
        // 1) Las hojas (nivel 4): una por columna, desde su bucket.
        int cols = LADOS[NIVELES - 1] / 16;                  // 1
        int g0 = Math.floorDiv(cx, cols) - N[NIVELES - 1] / 2;
        for (int dz = 0; dz < N[NIVELES - 1]; dz++) {
            for (int dx = 0; dx < N[NIVELES - 1]; dx++) {
                hoja(g0 + dx, g0 + dz);
            }
        }
        // 2) Hacia arriba: cada padre es la SUMA de sus 4 hijos.
        for (int nivel = NIVELES - 2; nivel >= 0; nivel--) {
            int colsN = LADOS[nivel] / 16;
            int gN = Math.floorDiv(cx, colsN) - N[nivel] / 2;
            for (int dz = 0; dz < N[nivel]; dz++) {
                for (int dx = 0; dx < N[nivel]; dx++) {
                    agregar(nivel, gN + dx, gN + dz);
                }
            }
        }
        recolectarRaices();
        dirty = true;
        versiones++;
    }

    /** Una columna cambio (el barrido la reescribio): rehacer su hoja y sus 4 ancestros. (o_-) */
    public static void columna(int cx, int cz) {
        if (!listo) {
            return;                          // `centrar` lo hara
        }
        hoja(cx, cz);
        for (int nivel = NIVELES - 2; nivel >= 0; nivel--) {
            int cols = LADOS[nivel] / 16;
            agregar(nivel, Math.floorDiv(cx, cols), Math.floorDiv(cz, cols));
        }
        recolectarRaices();
        dirty = true;
        versiones++;
    }

    /**
     * La hoja de una columna: las K fuentes del bucket (que el kernel suma EXACTAS) mas el RESTO de la
     * columna como un unico cluster en su centro. La energia de la columna se conserva. (o_-)
     */
    private static void hoja(int cx, int cz) {
        int s = slot(NIVELES - 1, cx, cz);
        si[s] = 0f;
        sx[s] = 0f;
        sy[s] = 0f;
        sz[s] = 0f;
        sr[s] = 0f;
        sg[s] = 0f;
        sb[s] = 0f;
        gxs[s] = cx;
        gzs[s] = cz;
        int col = Math.floorMod(cx, LADO) + LADO * Math.floorMod(cz, LADO);
        if (LadderEmitters.lectura(cx, cz, 1) != LadderEmitters.sello(cx, cz)) {
            return;                          // la columna no es de este chunk: no aporta
        }
        int n = LadderEmitters.lectura(cx, cz, 0);
        int wbx = cx * LadderEmitters.PASO;
        int wbz = cz * LadderEmitters.PASO;
        for (int k = 0; k < n; k++) {
            int p = LadderEmitters.lectura(cx, cz, 2 + k * 2);
            int u1 = LadderEmitters.lectura(cx, cz, 3 + k * 2);
            int wx = wbx + (p & 15);
            int wz = wbz + ((p >> 4) & 15);
            int wy = ((p >>> 8) & 0xFFFF) - LadderEmitters.Y_BIAS;
            int nivel = (p >>> 24) & 15;
            sumar(s, PaseLuz.intensidadDeNivel(nivel), wx, wy, wz, u1);
        }
        // EL RESTO: la intensidad de las fuentes que no caben en el top-K, como un cluster en el centro
        // de la columna. Sin esto, una columna con lava deja el lago 16 veces mas apagado. (x_x)
        float resto = LadderEmitters.restoIntensidad(col);
        if (resto > 0f) {
            int restoY = LadderEmitters.restoAltura(col);
            // [DELTA] (2026-11-16) CON SU COLOR, no blanco: el resto de una columna de lava es la
            // intensidad de cientos de bloques y a distancia DOMINA. Pintarlo blanco era llenar el
            // terreno de luz blanca.
            sumar(s, resto, wbx + 8, restoY - LadderEmitters.Y_BIAS, wbz + 8,
                    LadderEmitters.restoColor(col));
        }
    }

    private static void sumar(int s, float i, int wx, int wy, int wz, int color) {
        if (i <= 0f) {
            return;
        }
        si[s] += i;
        sx[s] += i * wx;
        sy[s] += i * wy;
        sz[s] += i * wz;
        sr[s] += i * (color & 255);
        sg[s] += i * ((color >> 8) & 255);
        sb[s] += i * ((color >> 16) & 255);
    }

    /** El nodo (nivel, gx, gz) = la suma ponderada de sus 4 hijos del nivel siguiente. (o_-) */
    private static void agregar(int nivel, int gx, int gz) {
        int s = slot(nivel, gx, gz);
        si[s] = 0f;
        sx[s] = 0f;
        sy[s] = 0f;
        sz[s] = 0f;
        sr[s] = 0f;
        sg[s] = 0f;
        sb[s] = 0f;
        gxs[s] = gx;
        gzs[s] = gz;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                int h = slot(nivel + 1, 2 * gx + dx, 2 * gz + dz);
                si[s] += si[h];
                sx[s] += sx[h];
                sy[s] += sy[h];
                sz[s] += sz[h];
                sr[s] += sr[h];
                sg[s] += sg[h];
                sb[s] += sb[h];
            }
        }
    }

    private static void recolectarRaices() {
        nRaices = 0;
        for (int s = 0; s < N[0] * N[0]; s++) {
            if (si[BASE[0] + s] > 0f) {
                raices[nRaices++] = BASE[0] + s;
            }
        }
    }

    // ---- la GPU ----

    /** Sube el arbol (274 KB) cuando algo cambio. (o_-) */
    public static void upload(VkCommandBuffer cb) {
        if (cb == null || !dirty) {
            return;
        }
        dirty = false;
        empaquetar(OUT);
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

    /** Escribe la cabecera y los 5.709 nodos en el layout del kernel. (o_-) */
    public static void empaquetar(IntBuffer out) {
        out.put(0, nRaices);
        for (int k = 0; k < nRaices; k++) {
            out.put(1 + k, raices[k]);
        }
        for (int s = 0; s < NODOS; s++) {
            int o = CAB + s * STRIDE;
            if (si[s] <= 0f) {
                for (int k = 0; k < STRIDE; k++) {
                    out.put(o + k, 0);
                }
                out.put(o + 5, ladoDe(s));
                for (int k = 0; k < 4; k++) {
                    out.put(o + 8 + k, -1);
                }
                continue;
            }
            out.put(o, Math.round(sx[s] / si[s]) - centroCx * 16 + 2048);
            out.put(o + 1, Math.round(sy[s] / si[s]) + 1024);
            out.put(o + 2, Math.round(sz[s] / si[s]) - centroCz * 16 + 2048);
            int r = Math.min(255, Math.round(sr[s] / si[s]));
            int g = Math.min(255, Math.round(sg[s] / si[s]));
            int b = Math.min(255, Math.round(sb[s] / si[s]));
            out.put(o + 3, r | (g << 8) | (b << 16));
            out.put(o + 4, Float.floatToRawIntBits(si[s]));
            out.put(o + 5, ladoDe(s));
            // La columna del bucket (solo la usa la hoja). Las posiciones viajan RELATIVAS a la ventana
            // y con bias para que sean uints positivos: `int(uint)` con valores > 2^31 es indefinido en
            // GLSL, y el mundo llega a +-30 millones. (x_x)
            out.put(o + 6, Math.floorMod(gxs[s], LADO) + LADO * Math.floorMod(gzs[s], LADO));
            out.put(o + 7, 0);
            // Los 4 hijos (nivel+1). En la hoja, -1: el kernel suma sus fuentes EXACTAS.
            int nivel = nivelDe(s);
            for (int k = 0; k < 4; k++) {
                if (nivel == NIVELES - 1) {
                    out.put(o + 8 + k, -1);
                } else {
                    out.put(o + 8 + k, slot(nivel + 1, 2 * gxs[s] + (k & 1), 2 * gzs[s] + (k >> 1)));
                }
            }
        }
    }

    private static int nivelDe(int s) {
        for (int i = NIVELES - 1; i >= 0; i--) {
            if (s >= BASE[i]) {
                return i;
            }
        }
        return 0;
    }

    private static int ladoDe(int s) {
        return LADOS[nivelDe(s)];
    }

    public static long publicaciones() {
        return versiones;
    }

    public static int raicesConLuz() {
        return nRaices;
    }

    /** Nodos con luz (telemetria: distingue "no hay fuentes" de "el kernel no las lee"). (o_-) */
    public static int nodosConLuz() {
        int t = 0;
        for (int s = 0; s < NODOS; s++) {
            if (si[s] > 0f) {
                t++;
            }
        }
        return t;
    }

    /** La intensidad del nodo de un nivel que contiene el bloque (wx,wz). Para las puertas. (o_-) */
    public static float intensidadDe(int nivel, int wx, int wz) {
        int cols = LADOS[nivel] / 16;
        return si[slot(nivel, Math.floorDiv(wx, cols * 16), Math.floorDiv(wz, cols * 16))];
    }

    /** La intensidad del nodo (nivel, gx, gz), por indice de grupo. Para las puertas. (o_-) */
    public static float intensidadDeGrupo(int nivel, int gx, int gz) {
        return si[slot(nivel, gx, gz)];
    }

    /** El grupo (gx,gz) de un nodo, para las puertas. (o_-) */
    public static int[] grupoDe(int nivel, int wx, int wz) {
        int cols = LADOS[nivel] / 16;
        int gx = Math.floorDiv(wx, cols * 16);
        int gz = Math.floorDiv(wz, cols * 16);
        return new int[]{gx, gz};
    }

    public static String stats() {
        if (!listo) {
            return "arbol=sin construir";
        }
        float max = 0f;
        for (int s = 0; s < NODOS; s++) {
            if (si[s] > max) {
                max = si[s];
            }
        }
        // [DELTA] (2026-11-16) EL CENSO DE LAS COLUMNAS: sin esto no se puede distinguir "el barrido no
        // ha llegado" de "el sello de la columna no casa" de "la hoja no suma". Las tres dan
        // `nodos=0/5709` y las tres se arreglan en sitios distintos. (x_x)
        int selloOk = 0;
        int conEmisores = 0;
        for (int dz = -LADO / 2; dz <= LADO / 2; dz++) {
            for (int dx = -LADO / 2; dx <= LADO / 2; dx++) {
                int cx = centroCx + dx;
                int cz = centroCz + dz;
                if (LadderEmitters.lectura(cx, cz, 1) != LadderEmitters.sello(cx, cz)) {
                    continue;
                }
                selloOk++;
                if (LadderEmitters.lectura(cx, cz, 0) > 0) {
                    conEmisores++;
                }
            }
        }
        return "arbol nodos=" + nodosConLuz() + "/" + NODOS + " raices=" + nRaices + "/" + (N[0] * N[0])
                + " maxI=" + String.format(java.util.Locale.ROOT, "%.1f", max)
                // [DELTA] (2026-11-16) `cola=` es EL NUMERO QUE IMPORTA: lo maximo que puede acabar
                // escrito en el atlas (un nodo a la distancia minima, acotado por `TAIL_MAX`), en
                // unidades de 8 bits. Si algun dia pasa de 51 hay un tope roto; con el lienzo blanco del
                // 16-11 este numero era 255 en TODO el terreno. `maxI` es la intensidad CRUDA del nodo
                // (suma de la cola de sus fuentes): sirve para juzgar los emisores, no la luz.
                + " cola=" + Math.round(Math.min(PaseLuz.TAIL_MAX,
                        max / (float) (PaseLuz.DIST_MIN * PaseLuz.DIST_MIN)) * 255f) + "/255"
                + " cols[sello=" + selloOk + " conLuz=" + conEmisores + "/" + (LADO * LADO) + "]";
    }
}
