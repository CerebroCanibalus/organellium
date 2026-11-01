// [DELTA] (2026-10-30) - Module: neoforge
//
// EL MESHER GREEDY: de una `LodSeccion` a RECTANGULOS, no a caras.
//
// POR QUE EXISTE (la cuenta que lo justifica): `MallaVoxel` emite UN quad por cara. Una seccion
// LLENA son 6 caras de 32x32 = 6.144 quads, y una celda del kombinat son 6 secciones => ~37.000
// quads por columna a nivel 0. Con el formato actual (4 vertices por quad) eso son 148.000 vertices
// por columna y en la arena de 419.000 caben CUATRO. MEDIDO a nivel 1 (2 bloques por voxel): 20
// columnas de 289. El nivel 0 que pidio el General (D6, 1 bloque por voxel) es 8x mas geometria en
// volumen, o sea inviable con un quad por cara.
//
// El greedy lo arregla porque el terreno es COPLANAR: una llanura de 32x32 es UN quad por cara, no
// 1.024. Voxy hace exactamente esto en `ScanMesher2D` (`emitQuad(x, z, length, width, data)`).
//
// LA CLAVE DEL MERGE ES EL PAR (bloque, luz), y no es un detalle: el que pinta la cara
// (`MallaAlmacen.colorDe`) saca el color de esos dos numeros. Fusionar dos caras con distinta luz en
// un solo quad le daria a las dos el color de una, o sea un manchon de luz. Por eso la mascara lleva
// el par como clave y dos caras solo se funden si coinciden LOS DOS. (o_-)
//
// CONSECUENCIA BUENA, y es la puerta del cambio: como el color es PLANO por quad (no hay textura ni
// interpolacion entre vertices), un quad greedy con (bloque, luz) homogeneo pinta EXACTAMENTE el
// mismo pixel que los N quads que sustituye. La malla puede bajar de 6.144 a 6 quads SIN cambiar un
// pixel. La puerta no es "se ve parecido": es `png_diff == 0` con la misma camara. (⌒‿⌒)
//
// EL WINDING NO SE INVENTA AQUI: las 4 esquinas de cada cara se toman de `MallaVoxel.ESQUINAS`, que
// esta verificada a mano (landmine 31), y solo se le sustituyen los desplazamientos 0/1 por el largo
// y el ancho del rectangulo. Como el cambio es una escala positiva en los dos ejes del plano, el
// sentido antihorario se conserva por construccion. (o_O)
//
// EL FORMATO DE SALIDA ES EL MISMO QUE `MallaVoxel` (`STRIDE` = 15 ints), a proposito: el adaptador
// (`MallaAlmacen`) y su contrato de arena no se enteran de que mesher los escribio.
package team.visceral.organellium.worldgen.lod;

/**
 * Mesher greedy: funde caras coplanares y contiguas del mismo bloque y la misma luz en un quad con
 * largo y ancho. Ver la cabecera del fichero.
 */
public final class MesherGreedy {

    /** Reexporta el formato para que el adaptador no dependa de cual mesher lo escribio. (o_-) */
    public static final int STRIDE = MallaVoxel.STRIDE;
    public static final int IDX_CARA = MallaVoxel.IDX_CARA;
    public static final int IDX_BLOQUE = MallaVoxel.IDX_BLOQUE;
    public static final int IDX_LUZ = MallaVoxel.IDX_LUZ;

    private static final int LADO = LodSeccion.LADO;

    /** Eje de la normal de cada cara (0=X, 1=Y, 2=Z). (o_-) */
    private static final int[] EJE = new int[6];

    /** Los dos ejes del PLANO de cada cara: la mascara se barre en (A, B). (o_-) */
    private static final int[] EJE_A = new int[6];
    private static final int[] EJE_B = new int[6];

    /**
     * Las 4 esquinas de cada cara como desplazamientos (normal, A, B), sacadas de
     * {@link MallaVoxel#ESQUINAS}. 12 ints por cara = 4 esquinas x 3 ejes. (o_-)
     */
    private static final int[][] ESQUINAS = new int[6][12];

    static {
        for (int c = 0; c < 6; c++) {
            // El eje de la normal es el unico con desplazamiento distinto de cero. (o_-)
            int eje = MallaVoxel.DX[c] != 0 ? 0 : (MallaVoxel.DY[c] != 0 ? 1 : 2);
            int a = (eje + 1) % 3;
            int b = (eje + 2) % 3;

            EJE[c] = eje;
            EJE_A[c] = a;
            EJE_B[c] = b;

            for (int k = 0; k < 4; k++) {
                ESQUINAS[c][k * 3] = MallaVoxel.ESQUINAS[c][k * 3 + eje];
                ESQUINAS[c][k * 3 + 1] = MallaVoxel.ESQUINAS[c][k * 3 + a];
                ESQUINAS[c][k * 3 + 2] = MallaVoxel.ESQUINAS[c][k * 3 + b];
            }
        }
    }

    private MesherGreedy() {
    }

    /** Cuantos quads greedy tiene la seccion, sin mirar fuera: la frontera cuenta como aire. (o_-) */
    public static int caras(LodSeccion seccion) {
        return emitir(seccion, null, null, 0, Integer.MAX_VALUE);
    }

    /** Igual, culeando contra las secciones vecinas que conozca {@code vecino}. (o_-) */
    public static int caras(LodSeccion seccion, MallaVoxel.Vecino vecino) {
        return emitir(seccion, vecino, null, 0, Integer.MAX_VALUE);
    }

    /** Escribe los quads greedy en {@code out} a partir del indice {@code desde}. (o_-) */
    public static int emitir(LodSeccion seccion, int[] out, int desde) {
        return emitir(seccion, null, out, desde, Integer.MAX_VALUE);
    }

    /**
     * Igual, culeando contra las secciones vecinas que conozca {@code vecino}.
     *
     * <p>Con {@code out == null} solo cuenta. Es a proposito que contar y escribir sean EL MISMO
     * recorrido: si fueran dos, el que dimensiona el buffer y el que lo llena podrian discrepar y el
     * fallo seria una escritura fuera de rango (landmine 11). (x_x)</p>
     *
     * @return cuantos quads escribio (o conto)
     */
    /**
     * [DELTA] (2026-10-31) EL EMISOR ACOTADO. limite es el maximo de quads que puede escribir.
     *
     * <p>POR QUE: la seccion puede cambiar ENTRE que se cuenta y que se emite (el mip reescribe una
     * seccion que ya estaba marcada "lista" y el LOD la lee en otro hilo). MEDIDO 31-10: contaba 366
     * quads y emitia 367 => ArrayIndexOutOfBoundsException y el cliente murio. Con el limite, el
     * emitter PARA y el que llama ve que no llego (y descarta la columna). (x_x)</p>
     */
    public static int emitir(LodSeccion seccion, MallaVoxel.Vecino vecino, int[] out, int desde,
                             int limite) {
        int escala = seccion.bloquesPorVoxel();

        // Una mascara por cara, reusada entre cortes: 1 int por celda del plano (32x32 = 4 KB).
        // La clave es (bloque << 8) | luz; como el aire tiene bloque 0, la clave 0 significa "nada
        // que dibujar" sin necesitar un segundo array. (o_-)
        int[] mascara = new int[LADO * LADO];

        int i = desde;
        int quads = 0;
        int[] pos = new int[3];
        int[] vecinoPos = new int[3];

        for (int c = 0; c < 6; c++) {
            int eje = EJE[c];
            int ea = EJE_A[c];
            int eb = EJE_B[c];
            int dx = MallaVoxel.DX[c];
            int dy = MallaVoxel.DY[c];
            int dz = MallaVoxel.DZ[c];

            for (int corte = 0; corte < LADO; corte++) {
                // 1) LA MASCARA del corte: que celdas del plano tienen esta cara visible. (o_-)
                for (int ia = 0; ia < LADO; ia++) {
                    for (int ib = 0; ib < LADO; ib++) {
                        pos[eje] = corte;
                        pos[ea] = ia;
                        pos[eb] = ib;

                        long v = seccion.obtener(pos[0], pos[1], pos[2]);
                        if (Voxel.aire(v)) {
                            mascara[ia * LADO + ib] = 0;
                            continue;
                        }

                        vecinoPos[0] = pos[0] + dx;
                        vecinoPos[1] = pos[1] + dy;
                        vecinoPos[2] = pos[2] + dz;

                        mascara[ia * LADO + ib] = MallaVoxel.aire(seccion, vecino,
                                vecinoPos[0], vecinoPos[1], vecinoPos[2], v)
                                // La clave: bloque en 20 bits (Voxel.MAX_BLOQUE) y luz de cielo en
                                // un nibble => `bloque << 8` cabe de sobra en un int (2^28). El aire
                                // tiene bloque 0, asi que la clave 0 es "nada" sin segundo array.
                                // OJO: hoy solo entra la luz de CIELO porque es lo unico que mira
                                // `MallaAlmacen.colorDe`; cuando el LOD lea el campo de LUMINA
                                // (`lumina-lod.md`, L2) habra que meter tambien la de BLOQUE, o las
                                // antorchas se fundiran con lo de al lado. (o_-)
                                ? ((Voxel.bloque(v) << 8) | (Voxel.luzCielo(v) & 0xFF))
                                : 0;
                    }
                }

                // 2) EL MERGE: por cada celda viva, el rectangulo mas grande que comparte clave.
                //    Se crece primero en A y luego en B, que es el greedy clasico de dos pasadas;
                //    no da el optimo global (eso es NP) y no hace falta: da el mismo orden de
                //    magnitud con una sola pasada. (⌒‿⌒)
                for (int ib = 0; ib < LADO; ib++) {
                    for (int ia = 0; ia < LADO; ia++) {
                        int clave = mascara[ia * LADO + ib];
                        if (clave == 0) {
                            continue;
                        }

                        int ancho = 1;
                        while (ia + ancho < LADO && mascara[(ia + ancho) * LADO + ib] == clave) {
                            ancho++;
                        }

                        int alto = 1;
                        boolean sigue = true;
                        while (sigue && ib + alto < LADO) {
                            for (int k = 0; k < ancho; k++) {
                                if (mascara[(ia + k) * LADO + ib + alto] != clave) {
                                    sigue = false;
                                    break;
                                }
                            }
                            if (sigue) {
                                alto++;
                            }
                        }

                        // Consumido: que el siguiente barrido no lo vuelva a emitir. (o_-)
                        for (int j = 0; j < alto; j++) {
                            for (int k = 0; k < ancho; k++) {
                                mascara[(ia + k) * LADO + ib + j] = 0;
                            }
                        }

                        if (out != null) {
                            if (quads >= limite) {
                                return quads;   // el buffer se lleno: el que llama lo detecta (x_x)
                            }
                            int[] e = ESQUINAS[c];
                            for (int k = 0; k < 4; k++) {
                                pos[eje] = corte + e[k * 3];
                                pos[ea] = ia + e[k * 3 + 1] * ancho;
                                pos[eb] = ib + e[k * 3 + 2] * alto;

                                out[i + k * 3] = pos[0] * escala;
                                out[i + k * 3 + 1] = pos[1] * escala;
                                out[i + k * 3 + 2] = pos[2] * escala;
                            }
                            out[i + IDX_CARA] = c;
                            out[i + IDX_BLOQUE] = clave >> 8;
                            out[i + IDX_LUZ] = clave & 0xFF;
                            i += STRIDE;
                        }
                        quads++;
                    }
                }
            }
        }

        return quads;
    }
}
