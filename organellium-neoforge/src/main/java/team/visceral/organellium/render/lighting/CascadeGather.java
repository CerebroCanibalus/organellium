// [DELTA] (2026-11-16) - Module: neoforge
//
// MODELO DE CPU DE LA AGREGACION LOCAL DE LUMINA POR CASCADAS (docs/plans/luz-cascadas.md, Fase 2-3).
//
// POR QUE EXISTE (y no es codigo muerto): cuatro corridas seguidas de la escalera produjeron velo, luz
// blanca y luz que se apaga, SIEMPRE por tocar el shader a ciegas. La regla del repo es clara: un
// algoritmo de luz se prueba en CPU contra una PUERTA antes de portarlo a la GPU (asi se hizo con la
// oclusion). Este modelo fija el CONTRATO de la agregacion LOCAL por columna de chunk -- la pieza que
// arregla la saturacion de la lista global -- y demuestra, con numeros, que:
//   (1) un lago lejano se ve iluminado (no se apaga),
//   (2) una zona vacia sigue oscura (no hay VELO),
//   (3) no hay saturacion (anadir miles de emisores lejos NO cambia lo local),
//   (4) es determinista.
// El port a GPU (field_cascade.csh) es un ESPEJO de `gather` con este mismo layout.
//
// EL LAYOUT (el mismo que tendra el buffer de la GPU): la ventana es la de la escalera (65x65 chunks).
// Cada COLUMNA de chunk guarda hasta K emisores (los de mas nivel). Una celda gruesa junta solo los
// emisores de las columnas que cubre => LOCAL por construccion => sin lista global, sin saturacion.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * Agregacion LOCAL por columna de chunk: el modelo de CPU de la Fase 3 (cascadas). Ver la cabecera.
 * <b>Espejo</b> del gather que ira en `field_cascade.csh`; la puerta es `CascadeGatherTest`.
 */
public final class CascadeGather {

    /** Columnas por eje (65 chunks = +-512 bloques, la ventana de la escalera). ESPEJO del shader. */
    public static final int LADO = 65;
    /** Emisores guardados por columna (los de mas nivel). Suficiente: una columna con lava tiene muchos
     *  bloques, pero con unos pocos representantes la celda ya sale encendida. */
    public static final int K = 4;
    /** Bloques por columna (un chunk). */
    public static final int PASO = 16;

    /** Altura + BIAS para poder guardar Y negativas en el empaquetado (0 = sin emisor). */
    private static final int Y_BIAS = 1024;

    /** [DELTA] (2026-11-16) EL AURA DE ALCANCE. ESPEJO de `AURA`/`ALCANCE_AURA` en `field_ladder.csh`:
     *  sin esto la luz lejana moria a ~80 bloques (la cola 1/d^2 cae por debajo de 1/255). */
    static final float AURA = 0.10f;
    static final float ALCANCE = 256f;

    private final int[] count = new int[LADO * LADO];
    private final int[] u0 = new int[LADO * LADO * K];     // pos+sectionY+level, empaquetado
    private final int[] u1 = new int[LADO * LADO * K];     // color

    private static int floorDiv(int a, int b) {
        return (a >= 0) ? (a / b) : -(((-a) + b - 1) / b);
    }

    private static int floorMod(int v, int m) {
        int r = v - m * floorDiv(v, m);
        return r < 0 ? r + m : r;
    }

    private static int colSlot(int cx, int cz) {
        return floorMod(cx, LADO) + LADO * floorMod(cz, LADO);
    }

    /** Vacia todo (un barrido nuevo empieza de cero). */
    public void vaciar() {
        java.util.Arrays.fill(count, 0);
        java.util.Arrays.fill(u0, 0);
    }

    /**
     * Anade un emisor a su columna, quedandose con los K de mas nivel. Empaqueta x/z locales (4 bits),
     * y+BIAS (para el desnivel), nivel (4 bits) en u0; color en u1. Espejo del llenado de la GPU.
     */
    public void anadir(int wx, int wy, int wz, int level, int color) {
        if (level <= 0) {
            return;
        }
        int col = colSlot(floorDiv(wx, PASO), floorDiv(wz, PASO));
        int lx = floorMod(wx, PASO);
        int lz = floorMod(wz, PASO);
        int packed = lx | (lz << 4) | ((wy + Y_BIAS) << 8) | ((level & 15) << 24);
        int base = col * K;
        int n = count[col];
        // Si hay hueco, ocupa el primero libre; si no, sustituye al de MENOR nivel si este es mayor.
        int peor = -1;
        int peorNivel = 99;
        for (int i = 0; i < n; i++) {
            int lv = (u0[base + i] >>> 24) & 15;
            if (lv < peorNivel) {
                peorNivel = lv;
                peor = i;
            }
            if ((u0[base + i]) == packed) {
                return;                       // ya estaba (mismo bloque)
            }
        }
        if (n < K) {
            u0[base + n] = packed;
            u1[base + n] = color;
            count[col] = n + 1;
        } else if (peor >= 0 && level > peorNivel) {
            u0[base + peor] = packed;
            u1[base + peor] = color;
        }
    }

    /** La ley FISICA del emisor (la misma que la escalera): lineal dentro del nivel, cola 1/d^2 fuera.
     *  Es la que se OCLUYE (espejo de `orgEmitterFisica`). */
    static float peso(int level, int dist) {
        if (level <= 0) {
            return 0f;
        }
        if (dist < level) {
            return (level - dist) / (float) level;
        }
        float d = Math.max(dist, 1);
        float n = level - 1;
        return (1f / level) * ((n / d) * (n / d));
    }

    /**
     * [DELTA] (2026-11-16) EL AURA: un FARO, no luz fisica, y NO se ocluye (espejo de `orgAura`).
     *
     * <p>Por que no se ocluye: las lamparas de una aldea estan DENTRO de las casas; si el aura pasara por
     * la oclusion, la pared de su propia casa la bloquearia y la aldea se veria apagada de noche. Un faro
     * se ve de lejos aunque haya una pared. Bajo tierra NO hay aura (una cueva inundaria el bosque).</p>
     */
    static float aura(int level, int dist) {
        if (level <= 0 || dist >= ALCANCE) {
            return 0f;
        }
        return AURA * (level / 15f) * (1f - dist / ALCANCE);
    }

    /**
     * El resultado de agregar en una celda gruesa de lado `lado` (bloques) centrada en (px,py,pz): junta
     * SOLO los emisores de las columnas que cubre (XZ) y de las que su Y esta a <= `reach` del centro.
     * Devuelve la intensidad 0..1 y el color en `outRgb` (r|g&lt;&lt;8|b&lt;&lt;16). Espejo de `field_ladder`.
     *
     * <p>[DELTA] (2026-11-16) PROMEDIO DE VOLUMEN, NO UN PUNTO: se evalua la ley en los OCHO centros de
     * octante de la celda y se promedia (espejo del kernel). Es la misma magnitud que el promedio de
     * las hijas, y es lo que permite que los niveles encadenados y el anillo coincidan. El `frac` por
     * nivel que habia en el kernel NO existe aqui (nunca existio en este modelo): quitarlo del kernel
     * los alinea. (o_-)</p>
     */
    public float celda(int px, int py, int pz, int lado, int reach, int[] outRgb) {
        int h = lado / 2;
        int cuarto = lado / 4;
        int cx0 = floorDiv(px - h, PASO);
        int cx1 = floorDiv(px + h, PASO);
        int cz0 = floorDiv(pz - h, PASO);
        int cz1 = floorDiv(pz + h, PASO);
        float best = 0f;
        int bestColor = 0;
        float bestAura = 0f;
        int colorAura = 0;
        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                int col = colSlot(cx, cz);
                int n = count[col];
                int base = col * K;
                int wbx = cx * PASO;
                int wbz = cz * PASO;
                for (int i = 0; i < n; i++) {
                    int p = u0[base + i];
                    int wx = wbx + (p & 15);
                    int wz = wbz + ((p >> 4) & 15);
                    int wy = ((p >>> 8) & 0xFFFF) - Y_BIAS;
                    int level = (p >>> 24) & 15;
                    int distCentro = Math.max(Math.abs(wx - px), Math.max(Math.abs(wy - py), Math.abs(wz - pz)));
                    if (distCentro > reach) {
                        continue;
                    }
                    float suma = 0f;
                    for (int j = 0; j < 8; j++) {
                        int dx = ((j & 1) != 0) ? cuarto : -cuarto;
                        int dy = (((j >> 1) & 1) != 0) ? cuarto : -cuarto;
                        int dz = (((j >> 2) & 1) != 0) ? cuarto : -cuarto;
                        int d = Math.max(Math.abs(wx - px - dx),
                                Math.max(Math.abs(wy - py - dy), Math.abs(wz - pz - dz)));
                        suma += peso(level, d);
                    }
                    // La FISICA se oculta (aqui el modelo no modela oclusion) y el AURA no: es un faro.
                    float wf = suma / 8f;
                    float wa = aura(level, distCentro);
                    if (wf > best) {
                        best = wf;
                        bestColor = u1[base + i];
                    }
                    if (wa > bestAura) {
                        bestAura = wa;
                        colorAura = u1[base + i];
                    }
                }
            }
        }
        if (bestAura > best) {
            best = bestAura;
            bestColor = colorAura;
        }
        if (outRgb != null && outRgb.length > 0) {
            outRgb[0] = bestColor;
        }
        return best;
    }
}
