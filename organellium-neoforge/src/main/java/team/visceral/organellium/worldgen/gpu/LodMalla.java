// [DELTA] (2026-10-29) - Module: neoforge
//
// L2: DE CELDAS A MALLA. Convierte una `LodProductor.Rejilla` en vertices e indices que la arena
// de `CalderaBridge` puede subir.
//
// CONTRATO DEL VERTICE DE ENTRADA (leido de `CalderaBridge.uploadMeshInternal`, no adivinado):
//   16 bytes = float x, float y, float z, int color
//   color = (luz << 24) | (r << 16) | (g << 8) | b     con luz en 0..255
// Las posiciones son RELATIVAS al origen de la celda que se pasa a `drawLodCell`, y
// `quantizeXZ` las recorta a 0..65535 y `quantizeY` a -2048..63487 (bias 2048). O sea: la malla
// tiene que ir en coordenadas relativas a la base de la rejilla, no del mundo.
//
// LA CUENTA QUE OBLIGA AL FALDON SELECTIVO: la arena opaca son 4 MB y el vertice INTERNO de
// `EXTERNAL_LOD` son 20 B, asi que caben 209.715 vertices. Con faldon en las 4 caras de cada celda
// son 20 vertices por celda => solo 10.485 celdas: NO CABE el plan (76.800). Con el faldon SOLO
// donde el vecino esta mas bajo, la mayoria de las celdas son 4 vertices y el terreno llano no paga
// paredes que no se ven. Es la diferencia entre "no cabe" y "cabe".
//
// L3 (costuras) VIVE AQUI: el borde de la rejilla no tiene vecino, asi que se emite faldon hacia su
// `suelo`. Eso es lo que tapa el escalon entre anillos de distinta resolucion y el borde contra los
// chunks reales.
//
// COLOR PROVISIONAL: todavia no hay bloque superficial ni tinte de bioma (L1.1), asi que el color
// sale de la altura y del agua. Es una rampa fea pero RECONOCIBLE, y se sustituye sin tocar la
// geometria. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Constructor de malla del LOD. Ver la cabecera del fichero.
 */
public final class LodMalla {

    /** Vertice de entrada que espera `CalderaBridge.uploadMesh`. */
    public static final int BYTES_VERTICE = 16;
    /** Vertice INTERNO de `EXTERNAL_LOD`: USHORT x4 (pos) + USHORT x4 (sprite) + USHORT x2 (uv). */
    public static final int BYTES_VERTICE_INTERNO = 20;
    /** Bytes de la arena opaca de `CalderaBridge` (`OPAQUE_ARENA_VERTEX_BYTES`). */
    public static final int ARENA_VERTEX_BYTES = 4_194_304;
    /** Indices que caben en la arena de indices (`OPAQUE_ARENA_INDEX_BYTES` / 4). */
    public static final int ARENA_INDICES = 2_097_152 / 4;

    /** Vertices que caben en la arena opaca. */
    public static final int ARENA_VERTICES = ARENA_VERTEX_BYTES / BYTES_VERTICE_INTERNO;

    /** Luz a tope: no hay iluminacion real en el LOD todavia. */
    private static final int LUZ = 0xF0;

    private LodMalla() {
    }

    /**
     * Malla lista para subir.
     *
     * @param vertices     buffer de {@link #BYTES_VERTICE} por vertice
     * @param indices      buffer de indices de 4 bytes
     * @param nVertices    vertices escritos
     * @param nIndices     indices escritos (multiplo de 3)
     * @param celdas       celdas que aportaron geometria
     */
    public record Malla(ByteBuffer vertices, ByteBuffer indices,
                        int nVertices, int nIndices, int celdas) {

        public long bytes() {
            return (long) this.nVertices * BYTES_VERTICE + (long) this.nIndices * 4L;
        }
    }

    // ------------------------------------------------------------------ color provisional

    /**
     * Color provisional por altura y agua. Se sustituye por el bloque superficial real en L1.1.
     *
     * <p>Los cortes son los del overworld: playa bajo el mar, verde hasta la altura media, piedra en
     * la montana y nieve arriba. No pretende ser bonito: pretende que un error de geometria se
     * distinga de un error de color. (o_-)</p>
     */
    public static int colorDe(int techo, int agua, int nivelMar) {
        if (agua >= 0 && techo < agua) {
            return color(0x3F, 0x76, 0xE4);
        }
        if (techo < nivelMar + 2) {
            return color(0xDB, 0xCE, 0x9E);   // arena
        }
        if (techo < 96) {
            return color(0x6A, 0x9B, 0x3A);   // hierba
        }
        if (techo < 140) {
            return color(0x7F, 0x7F, 0x7F);   // piedra
        }
        return color(0xE8, 0xE8, 0xE8);       // nieve
    }

    /**
     * ¿Esta celda dibuja lamina de agua? UNA sola definicion: `contar` y `construir` la usan las
     * dos. Estaban duplicadas y divergieron (contar miraba solo `agua >= 0`, construir ademas
     * `agua >= techo`); si la divergencia hubiera sido al reves, `construir` habria escrito mas de
     * lo contado y DESBORDADO el buffer. Lo cazo un test. (o_O)
     */
    public static boolean tieneLaminaDeAgua(LodProductor.Celda c) {
        return c.agua() >= 0 && c.agua() >= c.techo();
    }

    private static int color(int r, int g, int b) {
        return (LUZ << 24) | (r << 16) | (g << 8) | b;
    }

    // ------------------------------------------------------------------ conteo (antes de escribir)

    /**
     * Cuenta vertices e indices SIN escribir nada.
     *
     * <p>Existe para no descubrir a mitad de la escritura que la arena no da: si la cuenta pasa del
     * tope, no se construye y se dice. Un buffer que se queda corto en silencio es un trozo de
     * mundo que desaparece sin error. (x_x)</p>
     */
    public static long[] contar(LodProductor.Rejilla r) {
        long vertices = 0;
        long indices = 0;

        for (int iz = 0; iz < r.nZ(); iz++) {
            for (int ix = 0; ix < r.nX(); ix++) {
                LodProductor.Celda c = r.en(ix, iz);

                if (c.vacia()) {
                    continue;
                }

                vertices += 4;   // techo
                indices += 6;

                if (tieneLaminaDeAgua(c)) {
                    vertices += 4;   // lamina de agua
                    indices += 6;
                }

                vertices += 4L * ladosExpuestos(r, ix, iz, c);
                indices += 6L * ladosExpuestos(r, ix, iz, c);
            }
        }

        return new long[]{vertices, indices};
    }

    /**
     * Cuantos lados de esta celda dan a un vecino MAS BAJO (o al borde de la rejilla).
     *
     * <p>Es la pieza que hace que el faldon sea barato: en terreno llano devuelve 0 y la celda
     * cuesta 4 vertices, no 20.</p>
     */
    public static int ladosExpuestos(LodProductor.Rejilla r, int ix, int iz, LodProductor.Celda c) {
        int lados = 0;

        // +x, -x, +z, -z. Fuera de la rejilla cuenta como expuesto: es el borde y hay que taparlo.
        lados += ladoExpuesto(c, vecino(r, ix + 1, iz));
        lados += ladoExpuesto(c, vecino(r, ix - 1, iz));
        lados += ladoExpuesto(c, vecino(r, ix, iz + 1));
        lados += ladoExpuesto(c, vecino(r, ix, iz - 1));

        return lados;
    }

    private static LodProductor.Celda vecino(LodProductor.Rejilla r, int ix, int iz) {
        // `en` devuelve VACIA fuera de la rejilla; aqui el borde se trata como "sin vecino".
        return r.en(ix, iz);
    }

    private static int ladoExpuesto(LodProductor.Celda c, LodProductor.Celda vecino) {
        if (vecino.vacia()) {
            return 1;   // borde: se tapa hasta el suelo de la celda
        }
        return vecino.techo() < c.techo() ? 1 : 0;
    }

    // ------------------------------------------------------------------ construccion

    /**
     * Construye la malla.
     *
     * @param nivelMar nivel del mar del generador (para el color provisional del agua)
     * @return la malla, o {@code null} si no cabe en la arena (mejor no dibujar que dibujar a
     *         medias)
     */
    public static Malla construir(LodProductor.Rejilla r, int maxVertices, int nivelMar) {
        long[] cuenta = contar(r);

        if (cuenta[0] > maxVertices || cuenta[1] > ARENA_INDICES) {
            return null;
        }

        ByteBuffer vertices = ByteBuffer.allocateDirect((int) cuenta[0] * BYTES_VERTICE)
                .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer indices = ByteBuffer.allocateDirect((int) cuenta[1] * 4)
                .order(ByteOrder.LITTLE_ENDIAN);

        int nVert = 0;
        int nInd = 0;
        int celdas = 0;
        int paso = r.paso();

        for (int iz = 0; iz < r.nZ(); iz++) {
            for (int ix = 0; ix < r.nX(); ix++) {
                LodProductor.Celda c = r.en(ix, iz);

                if (c.vacia()) {
                    continue;
                }

                celdas++;

                // Coordenadas RELATIVAS a la base de la rejilla (0..65535 es el limite del
                // quantize de `CalderaBridge`). (o_-)
                int x0 = ix * paso;
                int x1 = x0 + paso;
                int z0 = iz * paso;
                int z1 = z0 + paso;
                int arriba = c.techo() + 1;
                int color = colorDe(c.techo(), c.agua(), nivelMar);

                // Techo.
                nVert = quad(vertices, nVert, indices, nInd, x0, arriba, z0, x1, z1, color);
                nInd += 6;

                // Faldones: solo donde el vecino esta mas bajo o no existe (borde / costura).
                int base = c.suelo() + 1;

                if (ladoExpuesto(c, vecino(r, ix + 1, iz)) == 1) {
                    int abajo = Math.min(base, masBajo(vecino(r, ix + 1, iz), base));
                    nVert = pared(vertices, nVert, indices, nInd, x1, z0, z1, arriba, abajo, color, true);
                    nInd += 6;
                }

                if (ladoExpuesto(c, vecino(r, ix - 1, iz)) == 1) {
                    int abajo = Math.min(base, masBajo(vecino(r, ix - 1, iz), base));
                    nVert = pared(vertices, nVert, indices, nInd, x0, z0, z1, arriba, abajo, color, false);
                    nInd += 6;
                }

                if (ladoExpuesto(c, vecino(r, ix, iz + 1)) == 1) {
                    int abajo = Math.min(base, masBajo(vecino(r, ix, iz + 1), base));
                    nVert = pared(vertices, nVert, indices, nInd, z1, x0, x1, arriba, abajo, color, true);
                    nInd += 6;
                }

                if (ladoExpuesto(c, vecino(r, ix, iz - 1)) == 1) {
                    int abajo = Math.min(base, masBajo(vecino(r, ix, iz - 1), base));
                    nVert = pared(vertices, nVert, indices, nInd, z0, x0, x1, arriba, abajo, color, false);
                    nInd += 6;
                }

                // Lamina de agua por encima del techo.
                if (tieneLaminaDeAgua(c)) {
                    int y = c.agua() + 1;
                    nVert = quad(vertices, nVert, indices, nInd,
                            x0, y, z0, x1, z1, colorDe(c.techo(), c.agua(), nivelMar));
                    nInd += 6;
                }
            }
        }

        vertices.position(0);
        indices.position(0);
        return new Malla(vertices, indices, nVert, nInd, celdas);
    }

    /** Altura a la que llega el faldon mirando al vecino: nunca por debajo del suelo de la celda. */
    private static int masBajo(LodProductor.Celda vecino, int base) {
        if (vecino.vacia()) {
            return base;
        }
        return Math.max(vecino.techo() + 1, Integer.MIN_VALUE);
    }

    /** Quad horizontal con dos triangulos. Devuelve el nuevo contador de vertices. */
    private static int quad(ByteBuffer v, int n, ByteBuffer idx, int i0,
                            int x0, int y, int z0, int x1, int z1, int color) {
        vertice(v, n, x0, y, z0, color);
        vertice(v, n + 1, x1, y, z0, color);
        vertice(v, n + 2, x1, y, z1, color);
        vertice(v, n + 3, x0, y, z1, color);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 1);
        indice(idx, i0 + 2, n + 2);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 2);
        indice(idx, i0 + 5, n + 3);

        return n + 4;
    }

    /**
     * Pared vertical. {@code ejeX} dice si la pared corre en X (cara norte/sur) o en Z (este/oeste).
     * Los dos puntos {@code a} y {@code b} son la coordenada que varia.
     */
    private static int pared(ByteBuffer v, int n, ByteBuffer idx, int i0,
                             int fijo, int a, int b, int arriba, int abajo, int color, boolean ejeX) {
        int x0;
        int z0;
        int x1;
        int z1;

        if (ejeX) {
            x0 = fijo;
            x1 = fijo;
            z0 = a;
            z1 = b;
        } else {
            x0 = a;
            x1 = b;
            z0 = fijo;
            z1 = fijo;
        }

        vertice(v, n, x0, arriba, z0, color);
        vertice(v, n + 1, x1, arriba, z1, color);
        vertice(v, n + 2, x1, abajo, z1, color);
        vertice(v, n + 3, x0, abajo, z0, color);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 1);
        indice(idx, i0 + 2, n + 2);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 2);
        indice(idx, i0 + 5, n + 3);

        return n + 4;
    }

    private static void vertice(ByteBuffer v, int n, int x, int y, int z, int color) {
        v.putFloat(n * BYTES_VERTICE, x);
        v.putFloat(n * BYTES_VERTICE + 4, y);
        v.putFloat(n * BYTES_VERTICE + 8, z);
        v.putInt(n * BYTES_VERTICE + 12, color);
    }

    private static void indice(ByteBuffer idx, int pos, int valor) {
        idx.putInt(pos * 4, valor);
    }
}
