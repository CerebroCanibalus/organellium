// [DELTA] (2026-10-29) - Module: neoforge
//
// L2: DE CELDAS A MALLA. Convierte una `LodProductor.Rejilla` en vertices e indices que la arena
// de `CalderaBridge` puede subir.
//
// DOS FORMATOS, Y POR QUE DOS:
//   PLANO (16 B)        float x,y,z + int color. Es el de siempre (`uploadMesh`). Se queda porque es
//                       el camino probado y el que usan los tests sin mundo ni atlas.
//   TEXTURIZADO (40 B)  float x,y,z + int color + rect de sprite (u0,v0,u1,v1) + tileUV. Es el que
//                       come `CalderaBridge.uploadTexturedMesh` (leido de
//                       `uploadTexturedMeshInternal`, no adivinado) y el que pinta
//                       `shaders/basic/external_lod_tex/lod_tex.{vsh,fsh}` con el atlas de bloques.
//
// CONTRATO DEL VERTICE PLANO: color = (luz << 24) | (r << 16) | (g << 8) | b con luz en 0..255.
// CONTRATO DEL VERTICE TEXTURIZADO: los mismos 16 B y detras u0,v0,u1,v1 (rect del sprite en el
// atlas, 0..1) y tileU,tileV (indice de tile POR VERTICE). `lod_tex.vsh` interpola `vTileUV` y el
// fragmento hace `fract(vTileUV)`: o sea que dos vertices con tileU 0 y 1 hacen UNA repeticion de la
// textura a lo largo del quad, y dos con 0 y 4 hacen cuatro. El upload redondea el tileUV a entero,
// asi que la cuenta se hace en TILES, no en fracciones. (o_O)
//
// LA CUENTA QUE OBLIGA AL FALDON SELECTIVO: el vertice INTERNO texturizado son 24 B
// (`EXTERNAL_LOD_TEXTURED.getVertexSize()`), asi que la arena de 16 MB son 699.050 vertices. Con
// faldon en las 4 caras de cada celda son 20 vertices por celda => solo 34.952 celdas. Con el faldon
// SOLO donde el vecino esta mas bajo, la mayoria de las celdas son 4 vertices y el terreno llano no
// paga paredes que no se ven.
//
// SOMBREADO POR CARA: sin el, el techo y la pared de un acantilado salen del MISMO color y el LOD se
// lee como una mancha plana. Los factores son los de vanilla (arriba 1.0, norte/sur 0.8, este/oeste
// 0.6) aplicados al color del vertice, que es lo que hace que un escalon se vea como un escalon.
// Esto es lo que mas cambia la cara del LOD y no cuesta ni un vertice. (o_-)
//
// L3 (costuras) VIVE AQUI: el borde de la rejilla no tiene vecino, asi que se emite faldon hacia su
// `suelo`. Eso es lo que tapa el escalon entre anillos de distinta resolucion y el borde contra los
// chunks reales.
package team.visceral.organellium.worldgen.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Constructor de malla del LOD. Ver la cabecera del fichero.
 */
public final class LodMalla {

    /** Vertice de entrada que espera `CalderaBridge.uploadMesh` (camino plano). */
    public static final int BYTES_VERTICE = 16;

    /**
     * Vertice de entrada que espera `CalderaBridge.uploadTexturedMesh`: 16 B del plano + 4 floats del
     * rect del sprite + 2 floats del tileUV. `INPUT_TEXTURED_VERTEX_SIZE_BYTES` de `CalderaBridge`.
     */
    public static final int BYTES_VERTICE_TEXTURIZADO = 40;

    /** Vertice INTERNO plano de `EXTERNAL_LOD`: USHORT x4 (pos) + UBYTE x4 (color). */
    public static final int BYTES_VERTICE_INTERNO = 20;

    /** Vertice INTERNO texturizado de `EXTERNAL_LOD_TEXTURED`: 8 + 4 + 8 + 4. */
    public static final int BYTES_VERTICE_INTERNO_TEX = 24;

    // [DELTA] (2026-10-29) L2: estos dos tienen que decir lo MISMO que `OPAQUE_ARENA_VERTEX_BYTES` y
    // `OPAQUE_ARENA_INDEX_BYTES` de `CalderaBridge`. Se copian a mano (y no se leen de alli) porque
    // esta clase la usan los tests del worldgen, y tocar `CalderaBridge` desde su inicializacion
    // arrastraria todo su estado estatico al arranque de un test. El guardia contra la deriva es
    // `LodMallaTest`, que fija los dos numeros: si uno cambia sin el otro, el test lo dice. (x_x)
    /** Bytes de la arena opaca de `CalderaBridge` (`OPAQUE_ARENA_VERTEX_BYTES`). */
    // [DELTA] (2026-10-31) 64 MB por defecto (ver `CalderaBridge.OPAQUE_ARENA_VERTEX_BYTES`):
    // con 16 MB el LOD no podia ni pagar su propio anillo. La MISMA expresion, para que las dos
    // copias no se separen.
    public static final int ARENA_VERTEX_BYTES =
            Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 64)) * 1024 * 1024;
    /** Indices que caben en la arena de indices (`OPAQUE_ARENA_INDEX_BYTES` / 4). */
    public static final int ARENA_INDICES = ARENA_VERTEX_BYTES / 2 / 4;

    /** Vertices PLANOS que caben en la arena opaca. */
    public static final int ARENA_VERTICES = ARENA_VERTEX_BYTES / BYTES_VERTICE_INTERNO;

    /** Vertices TEXTURIZADOS que caben en la arena opaca (24 B por vertice interno). */
    public static final int ARENA_VERTICES_TEX = ARENA_VERTEX_BYTES / BYTES_VERTICE_INTERNO_TEX;

    /** Luz a tope: el LOD no calcula iluminacion propia, hereda la del cielo. */
    private static final int LUZ = 0xF0;

    // Factores de sombreado por cara (vanilla: `LevelRenderer` / `getShade`). (o_-)
    private static final float SOMBRA_TECHO = 1.00f;
    // [DELTA] (2026-10-30) PAREDES SUAVES. Con `BLOQUE` cada escalon emite pared, y con 0,80/0,60 el
    // terreno salia RAYADO: franjas oscuras alternas que compiten con el techo y hacen que el LOD
    // parezca una cebra. En Distant Horizons la pared no compite, insinua el escalon y nada mas.
    // Se acerca a 1 sin llegar: si vale 1 exacto el escalon desaparece visualmente y el terreno se
    // lee plano otra vez. (o_-)
    private static final float SOMBRA_Z = 0.92f;
    private static final float SOMBRA_X = 0.85f;

    /**
     * [DELTA] (2026-10-29) L1.1: bloques que cubre UNA repeticion de la textura.
     *
     * <p>Se puede cambiar en caliente con {@code -Dorganellium.lod.tex.bloques=N}. El default (8) es
     * un compromiso medido a ojo: con 16 (una textura por celda) la repeticion se ve como un sello
     * repetido; con 1 (una por bloque) el mip la promedia y no se ve nada. 8 deja dos repeticiones
     * por celda de 16 bloques. (o_o)</p>
     */
    private static final int TILE_BLOQUES =
            Math.max(1, Integer.getInteger("organellium.lod.tex.bloques", 8));

    private LodMalla() {
    }

    /**
     * Resuelve el rect de atlas de un material.
     *
     * <p>Vive fuera de esta clase porque el atlas es del CLIENTE (`Minecraft`) y esta clase la usan
     * los tests del worldgen sin cliente ni recursos. El resolvedor real esta en
     * {@code render/lod/AtlasLod}; los tests pasan uno fijo. (o_-)</p>
     */
    public interface ResolutorSprite {

        /**
         * @param material el material de la celda ({@link LodMateriales})
         * @param superior {@code true} para la cara de arriba, {@code false} para la pared
         * @return {u0, v0, u1, v1} en coordenadas del atlas, o {@code null} si no hay sprite
         */
        float[] rect(byte material, boolean superior);
    }

    /**
     * Malla lista para subir.
     *
     * @param vertices     buffer de {@code bytesVertice} por vertice
     * @param indices      buffer de indices de 4 bytes
     * @param nVertices    vertices escritos
     * @param nIndices     indices escritos (multiplo de 3)
     * @param celdas       celdas que aportaron geometria
     * @param bytesVertice 16 (plano) o 40 (texturizado)
     */
    public record Malla(ByteBuffer vertices, ByteBuffer indices,
                        int nVertices, int nIndices, int celdas, int bytesVertice) {

        /** Constructor del camino plano, que es el que usan los tests. */
        public Malla(ByteBuffer vertices, ByteBuffer indices, int nVertices, int nIndices, int celdas) {
            this(vertices, indices, nVertices, nIndices, celdas, BYTES_VERTICE);
        }

        public long bytes() {
            return (long) this.nVertices * this.bytesVertice + (long) this.nIndices * 4L;
        }
    }

    // ------------------------------------------------------------------ color provisional

    /**
     * Color provisional por altura y agua. Es el camino SIN bioma (servidor sin mundo, tests).
     *
     * <p>Los cortes son los del overworld: playa bajo el mar, verde hasta la altura media, piedra en
     * la montana y nieve arriba. Con L1.1 el color real sale de `LodMateriales` (material + tinte de
     * bioma); esto queda como respaldo para que un error de geometria se distinga de un error de
     * color. (o_-)</p>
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
     * Color BASE de la celda: el tinte del material si lo hay, la rampa provisional si no.
     *
     * <p>La lamina de agua de una celda inundada usa el mismo tinte, y eso es correcto porque el
     * material de una celda inundada ES {@link LodMateriales#AGUA} (su tinte es el color del agua del
     * bioma): la lamina tapa el fondo, asi que el fondo no necesita su propio color. (o_-)</p>
     */
    static int colorBase(LodProductor.Celda c, int nivelMar) {
        if (!c.tieneMaterial()) {
            return colorDe(c.techo(), c.agua(), nivelMar);
        }

        return (LUZ << 24) | (c.tinte() & 0xFFFFFF);
    }

    /**
     * Aplica el sombreado de la cara al color. El alfa (la luz) NO se toca: el sombreado es de color,
     * no de iluminacion, o el lightmap lo volveria a multiplicar y saldria doble. (o_O)
     */
    static int sombrear(int color, float factor) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;

        r = Math.min(255, Math.round(r * factor));
        g = Math.min(255, Math.round(g * factor));
        b = Math.min(255, Math.round(b * factor));

        return (color & 0xFF000000) | (r << 16) | (g << 8) | b;
    }

    /**
     * Esta celda dibuja lamina de agua? UNA sola definicion: `contar` y `construir` la usan las dos.
     *
     * <p>Estaban duplicadas y divergieron (contar miraba solo `agua >= 0`, construir ademas
     * `agua >= techo`); si la divergencia hubiera sido al reves, `construir` habria escrito mas de
     * lo contado y DESBORDADO el buffer. Lo cazo un test. (o_O)</p>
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

                // [DELTA] (2026-10-29, noche) El faldon ya no depende de que el vecino este mas bajo:
                // solo se emite donde NO hay vecino (ver `FALDON`). Si `contar` siguiera contando los
                // lados expuestos por altura, reservaria de mas (inofensivo) y ademas mentiria en
                // `vert/celda`, que es la cifra con la que se decide si cabe en la arena. (x_x)
                vertices += 4L * faldones(r, ix, iz, c);
                indices += 6L * faldones(r, ix, iz, c);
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

    /**
     * [DELTA] (2026-10-29, noche) Cuantos faldones emite esta celda: uno por lado SIN vecino.
     * Ver {@link #FALDON}. (o_-)
     */
    private static int faldones(LodProductor.Rejilla r, int ix, int iz, LodProductor.Celda c) {
        int n = 0;

        if (pagaFaldon(r, ix, iz, c, 1, 0)) {
            n++;
        }

        if (pagaFaldon(r, ix, iz, c, -1, 0)) {
            n++;
        }

        if (pagaFaldon(r, ix, iz, c, 0, 1)) {
            n++;
        }

        if (pagaFaldon(r, ix, iz, c, 0, -1)) {
            n++;
        }

        return n;
    }

    private static int ladoExpuesto(LodProductor.Celda c, LodProductor.Celda vecino) {
        if (vecino.vacia()) {
            return 1;   // borde: se tapa hasta el suelo de la celda
        }
        return vecino.techo() < c.techo() ? 1 : 0;
    }

    // ------------------------------------------------------------------ construccion PLANA

    /**
     * Construye la malla PLANA.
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

                // [DELTA] (2026-10-29, noche) Las MISMAS alturas por esquina que el camino texturado:
                // si los dos caminos no suavizan igual, el brazo de diagnostico (`textura=false`)
                // ensena una piramide que el camino bueno no tiene y miente. (o_-)
                int[] esq = esquinas(r, ix, iz);
                int[] ys = {esq[0] + 1, esq[1] + 1, esq[2] + 1, esq[3] + 1};
                int base = colorBase(c, nivelMar);

                // Techo.
                nVert = quadH(vertices, nVert, indices, nInd, x0, z0, x1, z1, ys,
                        coloresTecho(r, ix, iz, c, nivelMar));
                nInd += 6;

                // Faldones: en SUAVE solo donde no hay vecino; en BLOQUE donde el vecino este mas
                // bajo. Ver `pagaFaldon` / `FALDON`.
                if (pagaFaldon(r, ix, iz, c, 1, 0)) {
                    nVert = paredH(vertices, nVert, indices, nInd, x1, z0, z1, ys[1], ys[2],
                            fondoFaldon(c, vecino(r, ix + 1, iz), ys[1], ys[2]),
                            sombrear(base, SOMBRA_X), true, 1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, -1, 0)) {
                    nVert = paredH(vertices, nVert, indices, nInd, x0, z0, z1, ys[0], ys[3],
                            fondoFaldon(c, vecino(r, ix - 1, iz), ys[0], ys[3]),
                            sombrear(base, SOMBRA_X), true, -1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, 0, 1)) {
                    nVert = paredH(vertices, nVert, indices, nInd, z1, x0, x1, ys[3], ys[2],
                            fondoFaldon(c, vecino(r, ix, iz + 1), ys[3], ys[2]),
                            sombrear(base, SOMBRA_Z), false, 1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, 0, -1)) {
                    nVert = paredH(vertices, nVert, indices, nInd, z0, x0, x1, ys[0], ys[1],
                            fondoFaldon(c, vecino(r, ix, iz - 1), ys[0], ys[1]),
                            sombrear(base, SOMBRA_Z), false, -1);
                    nInd += 6;
                }

                // Lamina de agua por encima del techo.
                //
                // [DELTA] (2026-10-30) SOLO SI LA CELDA ESTA ENTERA DEBAJO DEL AGUA. Con las esquinas
                // suavizadas el terreno puede CRUZAR el nivel del mar dentro de la misma celda, y
                // entonces la lamina (plana, a `agua+1`) y el terreno se pelean por el pixel: es el
                // punteado que se ve en la costa. Si la celda sobresale, no se dibuja lamina; la
                // orilla queda donde el terreno sube, que es donde tiene que quedar.
                if (tieneLaminaDeAgua(c)
                        && Math.max(Math.max(esq[0], esq[1]), Math.max(esq[2], esq[3])) <= c.agua()) {
                    int y = c.agua() + 1;
                    nVert = quad(vertices, nVert, indices, nInd, x0, y, z0, x1, z1,
                            sombrear(colorBase(c, nivelMar), SOMBRA_TECHO));
                    nInd += 6;
                }
            }
        }

        vertices.position(0);
        indices.position(0);
        return new Malla(vertices, indices, nVert, nInd, celdas);
    }

    // ------------------------------------------------------------------ construccion TEXTURIZADA

    /**
     * Construye la malla TEXTURIZADA (40 B por vertice).
     *
     * <p>La geometria es EXACTAMENTE la misma que {@link #construir}: mismos quads, mismos faldones,
     * mismos indices. Lo que cambia es que cada vertice lleva ademas el rect del sprite y el tileUV,
     * y el color lleva el TINTE del bioma en vez de la rampa.</p>
     *
     * @param sprites resolvedor de sprites (cliente: `AtlasLod`; tests: uno fijo)
     * @return la malla, o {@code null} si no cabe o si no hay resolvedor
     */
    public static Malla construirTexturado(LodProductor.Rejilla r, int maxVertices, int nivelMar,
                                           ResolutorSprite sprites) {
        if (sprites == null) {
            return null;
        }

        long[] cuenta = contar(r);

        if (cuenta[0] > maxVertices || cuenta[1] > ARENA_INDICES) {
            return null;
        }

        ByteBuffer vertices = ByteBuffer.allocateDirect((int) cuenta[0] * BYTES_VERTICE_TEXTURIZADO)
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

                int x0 = ix * paso;
                int x1 = x0 + paso;
                int z0 = iz * paso;
                int z1 = z0 + paso;

                // [DELTA] (2026-10-29, noche) ALTURAS POR ESQUINA: la celda deja de ser una placa
                // plana a `techo+1`. Ver `alturaEsquina`. (o_-)
                int[] esq = esquinas(r, ix, iz);
                int[] ys = {esq[0] + 1, esq[1] + 1, esq[2] + 1, esq[3] + 1};

                byte material = c.tieneMaterial() ? c.material() : LodMateriales.HIERBA;
                float[] rectArriba = sprites.rect(material, true);
                float[] rectLado = sprites.rect(material, false);

                if (rectArriba == null) {
                    rectArriba = new float[4];
                }

                if (rectLado == null) {
                    rectLado = rectArriba;
                }

                int base = colorBase(c, nivelMar);

                nVert = quadTexH(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                        x0, z0, x1, z1, ys,
                        coloresTecho(r, ix, iz, c, nivelMar), rectArriba);
                nInd += 6;

                // Faldones: en SUAVE solo donde no hay vecino; en BLOQUE donde el vecino este mas
                // bajo. Ver `pagaFaldon` / `FALDON`.
                if (pagaFaldon(r, ix, iz, c, 1, 0)) {
                    nVert = paredTexH(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                            x1, z0, z1, ys[1], ys[2],
                            fondoFaldon(c, vecino(r, ix + 1, iz), ys[1], ys[2]),
                            sombrear(base, SOMBRA_X), rectLado, true, 1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, -1, 0)) {
                    nVert = paredTexH(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                            x0, z0, z1, ys[0], ys[3],
                            fondoFaldon(c, vecino(r, ix - 1, iz), ys[0], ys[3]),
                            sombrear(base, SOMBRA_X), rectLado, true, -1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, 0, 1)) {
                    nVert = paredTexH(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                            z1, x0, x1, ys[3], ys[2],
                            fondoFaldon(c, vecino(r, ix, iz + 1), ys[3], ys[2]),
                            sombrear(base, SOMBRA_Z), rectLado, false, 1);
                    nInd += 6;
                }

                if (pagaFaldon(r, ix, iz, c, 0, -1)) {
                    nVert = paredTexH(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                            z0, x0, x1, ys[0], ys[1],
                            fondoFaldon(c, vecino(r, ix, iz - 1), ys[0], ys[1]),
                            sombrear(base, SOMBRA_Z), rectLado, false, -1);
                    nInd += 6;
                }

                // [DELTA] (2026-10-30) Solo si la celda esta ENTERA debajo del agua: con las esquinas
                // suavizadas el terreno puede cruzar el nivel del mar dentro de la celda y entonces
                // la lamina y el terreno se pelean por el pixel (el punteado de la costa). Ver el
                // gemelo en `construir`.
                if (tieneLaminaDeAgua(c)
                        && Math.max(Math.max(esq[0], esq[1]), Math.max(esq[2], esq[3])) <= c.agua()) {
                    int y = c.agua() + 1;

                    // [DELTA] (2026-10-30) EL AGUA DEL LOD ES PLANA, SIN TEXTURA. Repetir
                    // `water_still` cada 8 bloques a un angulo rasante produce muare: medido en dos
                    // capturas, con `tex.bloques=16` el enrejado se hace MAS grande y mas feo, o sea
                    // que la frecuencia la manda el TILE, no el mip. A 500+ bloques la textura no
                    // aporta nada y el tinte de bioma ya es el color del agua. Con `rect` a cero el
                    // shader toma la rama `duv.x <= 0` y pinta el color del vertice: el muare
                    // desaparece de raiz, no se disimula. (o_-)
                    float[] rectAgua = new float[4];

                    nVert = quadTex(vertices, nVert, indices, nInd, r.baseX(), r.baseZ(),
                            x0, y, z0, x1, z1,
                            sombrear(colorBase(c, nivelMar), SOMBRA_TECHO), rectAgua);
                    nInd += 6;
                }
            }
        }

        vertices.position(0);
        indices.position(0);
        return new Malla(vertices, indices, nVert, nInd, celdas, BYTES_VERTICE_TEXTURIZADO);
    }

    /**
     * [DELTA] (2026-10-29) L1.2-b: OCLUSION AMBIENTAL por vertice.
     *
     * <p>Es la pieza que convierte una pila de placas planas en relieve. La regla es la de vanilla:
     * una esquina del quad se oscurece si las celdas que la tocan estan MAS ALTAS que esta (lado,
     * lado y diagonal); con las dos lados tapadas la esquina es la mas oscura. No anade ni un vertice:
     * solo cambia el color de los 4 que ya hay.</p>
     *
     * <p>El borde de la rejilla NO oscurece (`r.en` devuelve VACIA y `alto` da false): si oscureciera,
     * el anillo entero saldria con un marco negro.</p>
     *
     * @return factor 0.55 (rincon cerrado) .. 1.0 (esquina libre)
     */
    /** [DELTA] (2026-10-30) Direccion del sol para el sombreado suave del LOD (normalizada). */
    private static final float SOL_X = 0.35f;
    private static final float SOL_Y = 0.87f;
    private static final float SOL_Z = 0.35f;

    /**
     * [DELTA] (2026-10-30) SOMBREADO SUAVE POR PENDIENTE — sustituye al AO.
     *
     * <p>El AO era un umbral sobre "el vecino esta mas alto" y con las cuestas suavizadas caia en
     * cualquier pendiente: el resultado se lee como FACETAS de 4 bloques, que es exactamente lo que
     * se reporto ("el LOD mas cercano se ve muy cubico y de muy baja resolucion"). Esto es lo mismo
     * pero fisico: se estima la PENDIENTE de la esquina con las alturas de las celdas de cada lado y
     * se ilumina con una direccion de sol fija. Al ser un gradiente continuo, dos celdas contiguas no
     * pueden caer en lados distintos de un umbral: no hay facetas, hay una superficie iluminada.</p>
     *
     * <p>Las medias son de DOS celdas por lado para que la pendiente no dependa de una sola celda
     * (una sola da dientes de sierra en las crestas).</p>
     *
     * @return factor 0.70 (ladera en sombra) .. 1.0 (llano o de cara al sol)
     */
    static float factorLuz(LodProductor.Rejilla r, int ix, int iz, int dx, int dz, int paso) {
        int xp = media2(r, ix + dx, iz, ix + dx, iz + dz);
        int xm = media2(r, ix, iz, ix, iz + dz);
        int zp = media2(r, ix, iz + dz, ix + dx, iz + dz);
        int zm = media2(r, ix, iz, ix + dx, iz);

        if (xp == Integer.MIN_VALUE || xm == Integer.MIN_VALUE
                || zp == Integer.MIN_VALUE || zm == Integer.MIN_VALUE) {
            return 1.0f;
        }

        float gx = (xp - xm) / (float) paso;
        float gz = (zp - zm) / (float) paso;

        float nx = -gx;
        float ny = 1.0f;
        float nz = -gz;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        float punto = (nx * SOL_X + ny * SOL_Y + nz * SOL_Z) / len;

        return 0.70f + 0.30f * Math.max(0.0f, punto);
    }

    /** Media de las alturas de dos celdas; {@link Integer#MIN_VALUE} si no existe ninguna. */
    private static int media2(LodProductor.Rejilla r, int x0, int z0, int x1, int z1) {
        int suma = 0;
        int n = 0;

        int a = techoDe(r, x0, z0);

        if (a != Integer.MIN_VALUE) {
            suma += a;
            n++;
        }

        int b = techoDe(r, x1, z1);

        if (b != Integer.MIN_VALUE) {
            suma += b;
            n++;
        }

        return n == 0 ? Integer.MIN_VALUE : suma / n;
    }

    private static int techoDe(LodProductor.Rejilla r, int ix, int iz) {
        LodProductor.Celda c = r.en(ix, iz);

        return c.vacia() ? Integer.MIN_VALUE : c.techo();
    }

    /**
     * Los cuatro colores de la cara de arriba, uno por esquina, ya con el AO y el sombreado del techo.
     * El orden es el de los vertices del quad: (x0,z0), (x1,z0), (x1,z1), (x0,z1). (o_-)
     */
    static int[] coloresTecho(LodProductor.Rejilla r, int ix, int iz, LodProductor.Celda c, int nivelMar) {
        int paso = r.paso();

        return new int[]{
                sombrear(tinteEsquina(r, ix, iz, -1, -1, c, nivelMar),
                        SOMBRA_TECHO * factorLuz(r, ix, iz, -1, -1, paso)),
                sombrear(tinteEsquina(r, ix, iz, 1, -1, c, nivelMar),
                        SOMBRA_TECHO * factorLuz(r, ix, iz, 1, -1, paso)),
                sombrear(tinteEsquina(r, ix, iz, 1, 1, c, nivelMar),
                        SOMBRA_TECHO * factorLuz(r, ix, iz, 1, 1, paso)),
                sombrear(tinteEsquina(r, ix, iz, -1, 1, c, nivelMar),
                        SOMBRA_TECHO * factorLuz(r, ix, iz, -1, 1, paso)),
        };
    }

    /**
     * [DELTA] (2026-10-30) TINTE POR ESQUINA, no por celda.
     *
     * <p>El tinte de bioma es por CELDA, asi que a 4 bloques por celda el terreno se ve como un
     * mosaico de cuadrados de color. Es lo que se reporto como "el LOD mas cercano se ve muy cubico
     * y de muy baja resolucion": la geometria ya estaba suavizada, lo que seguia cuadrado era el
     * COLOR. Se promedia con las mismas 4 celdas que la altura, asi que la frontera entre dos biomas
     * pasa a ser un degradado de un vertice en vez de un borde recto.</p>
     *
     * <p>La textura (el sprite) NO se puede interpolar y sigue siendo la del material de la celda;
     * lo que se suaviza es el color que la tinta.</p>
     */
    static int tinteEsquina(LodProductor.Rejilla r, int ix, int iz, int dx, int dz,
                            LodProductor.Celda propia, int nivelMar) {
        int sumaR = 0;
        int sumaG = 0;
        int sumaB = 0;
        int n = 0;

        for (int a = 0; a <= 1; a++) {
            for (int b = 0; b <= 1; b++) {
                LodProductor.Celda c = r.en(ix + dx * a, iz + dz * b);

                if (c.vacia()) {
                    continue;
                }

                int col = colorBase(c, nivelMar);

                sumaR += (col >> 16) & 0xFF;
                sumaG += (col >> 8) & 0xFF;
                sumaB += col & 0xFF;
                n++;
            }
        }

        if (n == 0) {
            return colorBase(propia, nivelMar);
        }

        return (LUZ << 24) | ((sumaR / n) << 16) | ((sumaG / n) << 8) | (sumaB / n);
    }

    /**
     * [DELTA] (2026-10-30) MODO SUAVE — EL "LOOK" DEL LOD, y ahora una decision y no un efecto.
     *
     * <p>Encendido (default) la altura de cada vertice es la MEDIA de las 4 celdas que lo tocan, asi
     * que las vecinas llegan a la misma altura en la arista compartida y el terreno se lee como
     * cuestas CURVAS en vez de escalones. Medido en la captura del General: "curvo el LOD... se ve
     * muy cool". No es un artefacto: es lo que pasa cuando la superficie es continua.</p>
     *
     * <p>Apagado vuelve el modo BLOQUE de antes: placa plana a `techo+1` y pared contra el vecino
     * mas bajo. Sirve para comparar y para quien quiera el borde duro de vanilla. OJO: los dos modos
     * NO son solo cosmeticos, cambian tambien las paredes — en suave la superficie ya es continua y
     * una pared contra un vecino que existe se ve como una franja oscura; en bloque la pared ES el
     * escalon y sin ella quedaria un hueco. Por eso la bandera manda sobre las dos cosas.</p>
     */
    public static final boolean SUAVE =
            "true".equals(System.getProperty("organellium.lod.suave", "false"));

    /**
     * [DELTA] (2026-10-29, noche) PROFUNDIDAD DEL FALDON, en bloques.
     *
     * <p>Antes cada celda emitia una pared contra el vecino mas bajo, de altura completa (hasta el
     * suelo de la celda). Eso era necesario cuando la celda era una placa plana: la pared ERA el
     * escalon. Con las esquinas suavizadas la superficie ya es continua, asi que esa pared queda
     * EXPUESTA como una franja oscura pegada al terreno (y en el borde del anillo es un muro de
     * decenas de bloques). Ahora solo se emite faldon donde NO hay vecino —borde del anillo y
     * huecos— y basta con que baje lo justo para tapar la junta en T entre anillos de distinto paso.</p>
     */
    private static final int FALDON = 16;

    /**
     * [DELTA] (2026-10-29, noche) ALTURA SUAVIZADA DE UNA ESQUINA. Es la pieza que convierte la
     * piramide de escalones en cuestas.
     *
     * <p>Una celda plana a `techo+1` produce un escalon de `paso` bloques de ancho contra cada
     * vecino mas alto: visto de lejos eso es una piramide de platos, que es exactamente lo que se
     * reporto ("la resolucion justo antes de los chunks reales es bastante pobre"). La altura de un
     * VERTICE la comparten las 4 celdas que lo tocan, asi que promediarlas da una superficie
     * CONTINUA: las celdas vecinas llegan a la misma altura en la arista compartida y no hay ni
     * escalon ni grieta.</p>
     *
     * <p>Se promedia solo lo que existe: una celda VACIA no cuenta. Si las 4 estan vacias devuelve
     * {@link Integer#MIN_VALUE} y el que llama descarta la celda.</p>
     *
     * @param dx -1 o +1: hacia que lado de la celda cae la esquina
     * @param dz -1 o +1: idem en Z
     */
    static int alturaEsquina(LodProductor.Rejilla r, int ix, int iz, int dx, int dz) {
        int suma = 0;
        int n = 0;

        for (int a = 0; a <= 1; a++) {
            for (int b = 0; b <= 1; b++) {
                LodProductor.Celda c = r.en(ix + dx * a, iz + dz * b);

                if (!c.vacia()) {
                    suma += c.techo();
                    n++;
                }
            }
        }

        return n == 0 ? Integer.MIN_VALUE : suma / n;
    }

    /**
     * Las 4 alturas de la celda, una por vertice del quad, ya suavizadas y ordenadas como los
     * vertices: (x0,z0), (x1,z0), (x1,z1), (x0,z1). (o_-)
     */
    static int[] esquinas(LodProductor.Rejilla r, int ix, int iz) {
        if (!SUAVE) {
            // Modo BLOQUE: las 4 esquinas a la altura de la celda. Es el comportamiento de antes.
            int h = r.en(ix, iz).techo();

            return new int[]{h, h, h, h};
        }

        return new int[]{
                alturaEsquina(r, ix, iz, -1, -1),
                alturaEsquina(r, ix, iz, 1, -1),
                alturaEsquina(r, ix, iz, 1, 1),
                alturaEsquina(r, ix, iz, -1, 1),
        };
    }

    /**
     * [DELTA] (2026-10-30) Este lado paga faldon?
     *
     * <p>SUAVE: solo donde NO hay vecino (borde del anillo y huecos), porque la superficie ya es
     * continua. BLOQUE: donde el vecino este mas bajo, porque la pared ES el escalon. (o_-)</p>
     */
    private static boolean pagaFaldon(LodProductor.Rejilla r, int ix, int iz, LodProductor.Celda c,
                                      int dx, int dz) {
        LodProductor.Celda v = vecino(r, ix + dx, iz + dz);

        return SUAVE ? v.vacia() : ladoExpuesto(c, v) == 1;
    }

    /** Hasta donde baja el faldon de este lado, segun el modo. Ver {@link #pagaFaldon}. */
    private static int fondoFaldon(LodProductor.Celda c, LodProductor.Celda v, int a, int b) {
        if (SUAVE) {
            return Math.min(a, b) - FALDON;
        }

        int abajoCelda = c.suelo() + 1;

        return Math.min(abajoCelda, masBajo(v, abajoCelda));
    }

    /** Altura a la que llega el faldon mirando al vecino: nunca por debajo del suelo de la celda. */
    private static int masBajo(LodProductor.Celda vecino, int base) {
        if (vecino.vacia()) {
            return base;
        }
        return Math.max(vecino.techo() + 1, Integer.MIN_VALUE);
    }

    // ------------------------------------------------------------------ escritura de vertices

    /** Quad horizontal con dos triangulos. Devuelve el nuevo contador de vertices. */
    private static int quad(ByteBuffer v, int n, ByteBuffer idx, int i0,
                            int x0, int y, int z0, int x1, int z1, int color) {
        vertice(v, n, x0, y, z0, color);
        vertice(v, n + 1, x1, y, z0, color);
        vertice(v, n + 2, x1, y, z1, color);
        vertice(v, n + 3, x0, y, z1, color);

        // [DELTA] (2026-10-29) EL ORDEN DE LOS INDICES ES EL QUE DECIDE LA CARA, y estaba AL REVES.
        //
        // La normal del triangulo (v0,v1,v2) es cross(v1-v0, v2-v1) = cross((dx,0,0),(0,0,dz)) =
        // (0, -dx*dz, 0): apuntaba hacia ABAJO. La GPU la descartaba como trasera (cull BACK), asi
        // que el LOD se dibujaba SOLO con las paredes y sin techo: "no tiene parte superior". Se
        // invierte el recorrido (0,2,1 / 0,3,2) y la normal sale +Y. Las paredes ya estaban bien
        // (su normal sale hacia fuera), por eso el sintoma parecia "solo texturas laterales". (x_x)
        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /**
     * Pared vertical. {@code ejeX} dice si la pared esta en un plano X (cara este/oeste) o en un
     * plano Z (cara norte/sur). Los dos puntos {@code a} y {@code b} son la coordenada que varia.
     *
     * <p>[DELTA] (2026-10-29) {@code sentido} es hacia donde apunta la normal: {@code +1} si mira al
     * +X (o +Z) y {@code -1} si mira al -X (o -Z). Existe porque el orden de los indices fija la cara
     * y cada direccion necesita el suyo: con el orden de siempre, la pared -X y la +Z salian
     * traseras y se descartaban. Se derivaba a ojo y estaba mal en dos de las cuatro. (x_x)</p>
     */
    private static int pared(ByteBuffer v, int n, ByteBuffer idx, int i0,
                             int fijo, int a, int b, int arriba, int abajo, int color,
                             boolean ejeX, int sentido) {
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

        // La normal del orden (0,1,2) es +X en las paredes de plano X y -Z en las de plano Z. Se
        // invierte cuando la cara que se quiere ver es la contraria. (o_O)
        boolean reves = (ejeX && sentido < 0) || (!ejeX && sentido > 0);

        if (reves) {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 2);
            indice(idx, i0 + 2, n + 1);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 3);
            indice(idx, i0 + 5, n + 2);
        } else {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 1);
            indice(idx, i0 + 2, n + 2);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 2);
            indice(idx, i0 + 5, n + 3);
        }

        return n + 4;
    }

    /** Quad horizontal PLANO con altura POR VERTICE (cuesta). Gemelo sin textura de `quadTexH`. (o_-) */
    private static int quadH(ByteBuffer v, int n, ByteBuffer idx, int i0,
                             int x0, int z0, int x1, int z1, int[] ys, int[] c4) {
        vertice(v, n, x0, ys[0], z0, c4[0]);
        vertice(v, n + 1, x1, ys[1], z0, c4[1]);
        vertice(v, n + 2, x1, ys[2], z1, c4[2]);
        vertice(v, n + 3, x0, ys[3], z1, c4[3]);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /** Pared PLANO con la altura de arriba por extremo (trapecio). Gemelo sin textura de `paredTexH`. (o_-) */
    private static int paredH(ByteBuffer v, int n, ByteBuffer idx, int i0,
                              int fijo, int a, int b, int arribaA, int arribaB, int abajo,
                              int color, boolean ejeX, int sentido) {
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

        vertice(v, n, x0, arribaA, z0, color);
        vertice(v, n + 1, x1, arribaB, z1, color);
        vertice(v, n + 2, x1, abajo, z1, color);
        vertice(v, n + 3, x0, abajo, z0, color);

        boolean reves = (ejeX && sentido < 0) || (!ejeX && sentido > 0);

        if (reves) {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 2);
            indice(idx, i0 + 2, n + 1);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 3);
            indice(idx, i0 + 5, n + 2);
        } else {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 1);
            indice(idx, i0 + 2, n + 2);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 2);
            indice(idx, i0 + 5, n + 3);
        }

        return n + 4;
    }

    /**
     * Quad horizontal con UN COLOR POR VERTICE (la cara de arriba con AO). Mismo giro que `quad`.
     * El orden de {@code c4} es el de los vertices: (x0,z0), (x1,z0), (x1,z1), (x0,z1). (o_-)
     */
    private static int quadAO(ByteBuffer v, int n, ByteBuffer idx, int i0,
                              int x0, int y, int z0, int x1, int z1, int[] c4) {
        vertice(v, n, x0, y, z0, c4[0]);
        vertice(v, n + 1, x1, y, z0, c4[1]);
        vertice(v, n + 2, x1, y, z1, c4[2]);
        vertice(v, n + 3, x0, y, z1, c4[3]);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /** Quad horizontal TEXTURIZADO. El tileUV se deriva de la coordenada de mundo, no del indice. */    private static int quadTex(ByteBuffer v, int n, ByteBuffer idx, int i0, int baseX, int baseZ,
                               int x0, int y, int z0, int x1, int z1, int color, float[] rect) {
        float tu0 = tile(baseX + x0);
        float tu1 = tile(baseX + x1);
        // [DELTA] (2026-10-29) LA V VA NEGADA. En el atlas, V=0 es el borde de ARRIBA del sprite, y
        // en el mundo +Z es el SUR (hacia abajo en una vista cenital). Con la V creciendo con +Z, el
        // sprite se pintaba girado 180 grados: la franja de hierba de `grass_block_side` salia abajo.
        // Se niega el valor (el upload lo redondea a entero y el fragmento hace `fract`, asi que el
        // signo solo cambia la DIRECCION de la progresion, no el tile). (o_O)
        float tv0 = -tile(baseZ + z0);
        float tv1 = -tile(baseZ + z1);

        verticeTex(v, n, x0, y, z0, color, rect, tu0, tv0);
        verticeTex(v, n + 1, x1, y, z0, color, rect, tu1, tv0);
        verticeTex(v, n + 2, x1, y, z1, color, rect, tu1, tv1);
        verticeTex(v, n + 3, x0, y, z1, color, rect, tu0, tv1);

        // [DELTA] (2026-10-29) MISMO GIRO QUE `quad`: con (0,1,2 / 0,2,3) la normal sale -Y y la
        // cara de arriba se descarta. Ver el comentario largo de `quad`. (x_x)
        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /** Quad horizontal TEXTURIZADO con un color por vertice (cara de arriba con AO). (o_-) */
    private static int quadTexAO(ByteBuffer v, int n, ByteBuffer idx, int i0, int baseX, int baseZ,
                                 int x0, int y, int z0, int x1, int z1, int[] c4, float[] rect) {
        float tu0 = tile(baseX + x0);
        float tu1 = tile(baseX + x1);
        float tv0 = -tile(baseZ + z0);
        float tv1 = -tile(baseZ + z1);

        verticeTex(v, n, x0, y, z0, c4[0], rect, tu0, tv0);
        verticeTex(v, n + 1, x1, y, z0, c4[1], rect, tu1, tv0);
        verticeTex(v, n + 2, x1, y, z1, c4[2], rect, tu1, tv1);
        verticeTex(v, n + 3, x0, y, z1, c4[3], rect, tu0, tv1);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /** Quad horizontal TEXTURIZADO con altura POR VERTICE (cuesta) y un color por vertice. (o_-) */
    private static int quadTexH(ByteBuffer v, int n, ByteBuffer idx, int i0, int baseX, int baseZ,
                                int x0, int z0, int x1, int z1, int[] ys, int[] c4, float[] rect) {
        float tu0 = tile(baseX + x0);
        float tu1 = tile(baseX + x1);
        float tv0 = -tile(baseZ + z0);
        float tv1 = -tile(baseZ + z1);

        verticeTex(v, n, x0, ys[0], z0, c4[0], rect, tu0, tv0);
        verticeTex(v, n + 1, x1, ys[1], z0, c4[1], rect, tu1, tv0);
        verticeTex(v, n + 2, x1, ys[2], z1, c4[2], rect, tu1, tv1);
        verticeTex(v, n + 3, x0, ys[3], z1, c4[3], rect, tu0, tv1);

        indice(idx, i0, n);
        indice(idx, i0 + 1, n + 2);
        indice(idx, i0 + 2, n + 1);
        indice(idx, i0 + 3, n);
        indice(idx, i0 + 4, n + 3);
        indice(idx, i0 + 5, n + 2);

        return n + 4;
    }

    /**
     * Pared vertical TEXTURIZADA con la altura de arriba POR EXTREMO, o sea un trapecio.
     *
     * <p>Con las esquinas suavizadas la arista de arriba de una celda ya no es horizontal: sus dos
     * extremos estan a la altura media de sus esquinas. Una pared de altura constante (la de antes)
     * sobresaldria por un lado y dejaria un hilo de cielo por el otro. El fondo sigue siendo plano
     * (`abajo`), que es donde el faldon se encuentra con el suelo. (o_-)</p>
     */
    private static int paredTexH(ByteBuffer v, int n, ByteBuffer idx, int i0, int baseX, int baseZ,
                                 int fijo, int a, int b, int arribaA, int arribaB, int abajo,
                                 int color, float[] rect, boolean ejeX, int sentido) {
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

        float tA = tile(ejeX ? baseZ + a : baseX + a);
        float tB = tile(ejeX ? baseZ + b : baseX + b);
        float tArribaA = -tile(arribaA);
        float tArribaB = -tile(arribaB);
        float tAbajo = -tile(abajo);

        verticeTex(v, n, x0, arribaA, z0, color, rect, tA, tArribaA);
        verticeTex(v, n + 1, x1, arribaB, z1, color, rect, tB, tArribaB);
        verticeTex(v, n + 2, x1, abajo, z1, color, rect, tB, tAbajo);
        verticeTex(v, n + 3, x0, abajo, z0, color, rect, tA, tAbajo);

        // Mismo criterio de cara que `pared`: ver su comentario. (o_O)
        boolean reves = (ejeX && sentido < 0) || (!ejeX && sentido > 0);

        if (reves) {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 2);
            indice(idx, i0 + 2, n + 1);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 3);
            indice(idx, i0 + 5, n + 2);
        } else {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 1);
            indice(idx, i0 + 2, n + 2);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 2);
            indice(idx, i0 + 5, n + 3);
        }

        return n + 4;
    }

    /** Pared vertical TEXTURIZADA: la U corre en horizontal y la V en la altura. */
    private static int paredTex(ByteBuffer v, int n, ByteBuffer idx, int i0, int baseX, int baseZ,
                                int fijo, int a, int b, int arriba, int abajo, int color,
                                float[] rect, boolean ejeX, int sentido) {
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

        float tA = tile(ejeX ? baseZ + a : baseX + a);
        float tB = tile(ejeX ? baseZ + b : baseX + b);
        // [DELTA] (2026-10-29) LA V DE LA PARED TAMBIEN VA NEGADA, y es la que mas se notaba: la V
        // crecia con la Y del mundo, o sea que el sprite se leia de abajo arriba y la franja de
        // hierba de `grass_block_side` salia pegada al suelo. Con la V negada, V=0 cae en el borde
        // de arriba de la pared, que es donde el atlas la tiene. (o_O)
        float tArriba = -tile(arriba);
        float tAbajo = -tile(abajo);

        verticeTex(v, n, x0, arriba, z0, color, rect, tA, tArriba);
        verticeTex(v, n + 1, x1, arriba, z1, color, rect, tB, tArriba);
        verticeTex(v, n + 2, x1, abajo, z1, color, rect, tB, tAbajo);
        verticeTex(v, n + 3, x0, abajo, z0, color, rect, tA, tAbajo);

        // Mismo criterio de cara que `pared`: ver su comentario. (o_O)
        boolean reves = (ejeX && sentido < 0) || (!ejeX && sentido > 0);

        if (reves) {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 2);
            indice(idx, i0 + 2, n + 1);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 3);
            indice(idx, i0 + 5, n + 2);
        } else {
            indice(idx, i0, n);
            indice(idx, i0 + 1, n + 1);
            indice(idx, i0 + 2, n + 2);
            indice(idx, i0 + 3, n);
            indice(idx, i0 + 4, n + 2);
            indice(idx, i0 + 5, n + 3);
        }

        return n + 4;
    }

    private static void vertice(ByteBuffer v, int n, int x, int y, int z, int color) {
        v.putFloat(n * BYTES_VERTICE, x);
        v.putFloat(n * BYTES_VERTICE + 4, y);
        v.putFloat(n * BYTES_VERTICE + 8, z);
        v.putInt(n * BYTES_VERTICE + 12, color);
    }

    private static void verticeTex(ByteBuffer v, int n, int x, int y, int z, int color,
                                   float[] rect, float tu, float tv) {
        int o = n * BYTES_VERTICE_TEXTURIZADO;

        v.putFloat(o, x);
        v.putFloat(o + 4, y);
        v.putFloat(o + 8, z);
        v.putInt(o + 12, color);
        v.putFloat(o + 16, rect[0]);
        v.putFloat(o + 20, rect[1]);
        v.putFloat(o + 24, rect[2]);
        v.putFloat(o + 28, rect[3]);
        v.putFloat(o + 32, tu);
        v.putFloat(o + 36, tv);
    }

    /**
     * Tile de una coordenada de mundo: cuantas repeticiones de textura hay desde la base de la
     * rejilla.
     *
     * <p>Se mide RELATIVO a la base y no en absoluto porque el upload redondea el tileUV a entero y
     * un valor absoluto de 30 M de bloques ya no cabe exacto en un float: el redondeo daria saltos de
     * tile dentro de la misma celda. Relativo, el rango es de ~3.000 bloques y el redondeo es exacto.
     * La continuidad dentro del anillo se mantiene, que es lo que evita la costura entre celdas.
     * (o_O)</p>
     */
    static float tile(int relativo) {
        return relativo / (float) TILE_BLOQUES;
    }

    private static void indice(ByteBuffer idx, int pos, int valor) {
        idx.putInt(pos * 4, valor);
    }
}
