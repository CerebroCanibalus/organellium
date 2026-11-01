// [DELTA] (2026-10-30) - Module: neoforge
//
// LA MALLA DE VOXELS: de una `LodSeccion` a quads. Es el corazon del mesher de A3.
//
// POR QUE NO SE REUSA `LodMalla`: aquella construye desde `SnapshotChunks` (un mapa de ALTURA por
// columna), o sea que solo sabe dibujar la tapa del terreno. El almacen tiene VOXELS: cuevas, agua,
// arboles y paredes. Un mesher de altura no puede dibujar eso. (o_O)
//
// LA REGLA DE CULLING, que es todo el contrato: una cara se emite si el vecino es AIRE. Y el vecino
// FUERA de la seccion cuenta como aire: suponerlo solido ahorra quads pero ABRE AGUJEROS en la
// costura entre secciones, y un agujero se ve; el sobre-dibujo de una cara tapada, no. (⌒‿⌒)
//
// PERO EL SOBRE-DIBUJO TAMBIEN SE PAGA: una celda son SEIS secciones de nivel 1 apiladas, y sin
// mirar al vecino cada junta entre dos secciones solidas emite un plano de 32x32 por los dos lados.
// MEDIDO en el papel: 5 juntas x 2 x 1.024 = 10.240 quads invisibles por celda, 640 KB, y a 289
// celdas no cabe en la arena de 16 MB. Por eso el `Vecino` existe: el que mesea un GRUPO de
// secciones puede culear tambien en la frontera. (x_x)
//
// EL FORMATO DE SALIDA: `STRIDE` ints por quad, en este orden:
//   [x0,y0,z0, x1,y1,z1, x2,y2,z2, x3,y3,z3, cara, bloque, luz]
// Las esquinas van en BLOQUES LOCALES a la seccion (0..32*bloquesPorVoxel) y en sentido
// antihorario visto desde FUERA. `cara` es el indice de la normal (ver CARA_*). `luz` es la luz de
// cielo del voxel (0..15) y viaja en el quad porque pintar la cara necesita el dato: sin el habria
// que volver a buscar el voxel desde las coordenadas, que es fragil. (o_-)
//
// EL WINDING ES LO QUE MAS SE FALLA (landmine 31): un quad con los vertices al reves tiene la normal
// invertida, la GPU lo descarta por culling, y el terreno se ve HUECO POR DENTRO. Las tablas de
// abajo estan calculadas con la regla de la mano derecha: normal = (B-A) x (C-A). (x_x)
package team.visceral.organellium.worldgen.lod;

/**
 * Cuenta y emite los quads visibles de una seccion. Ver la cabecera del fichero.
 */
public final class MallaVoxel {

    /** Indices de cara = normal. (o_-) */
    public static final int CARA_MAS_X = 0;
    public static final int CARA_MENOS_X = 1;
    public static final int CARA_MAS_Y = 2;
    public static final int CARA_MENOS_Y = 3;
    public static final int CARA_MAS_Z = 4;
    public static final int CARA_MENOS_Z = 5;

    /** Ints por quad: 12 de esquinas + la cara + el bloque + la luz. (o_-) */
    public static final int STRIDE = 15;

    /** Desplazamientos dentro del quad, por nombre, para no contar a mano en dos sitios. (o_-) */
    public static final int IDX_CARA = 12;
    public static final int IDX_BLOQUE = 13;
    public static final int IDX_LUZ = 14;

    /**
     * [DELTA] (A3) Lo que hay al otro lado de la frontera de la seccion.
     *
     * <p>Las coordenadas son LOCALES a la seccion y pueden estar fuera de {@code 0..LADO-1}: es el
     * llamador quien sabe que seccion hay ahi. Sin vecino (o con uno que devuelva aire) el
     * comportamiento es el de siempre y no se culea la costura. (o_-)</p>
     */
    @FunctionalInterface
    public interface Vecino {

        /** @return el voxel en coordenadas locales, posiblemente fuera de rango */
        long en(int x, int y, int z);
    }

    /**
     * El vecino de cada cara. (o_-)
     *
     * <p>[DELTA] (2026-10-30) PASA A PAQUETE-PRIVADO a proposito: `MesherGreedy` deriva de aqui el
     * eje normal y las esquinas de su quad. Dos copias de esta tabla es la clase de bug que nadie
     * encuentra (landmine 31: un winding invertido compila, cuenta bien y solo se ve mirando). Una
     * sola fuente de verdad para la geometria. (⌒‿⌒)</p>
     */
    static final int[] DX = {1, -1, 0, 0, 0, 0};
    static final int[] DY = {0, 0, 1, -1, 0, 0};
    static final int[] DZ = {0, 0, 0, 0, 1, -1};

    /**
     * Las 4 esquinas de cada cara, como desplazamientos 0/1 del voxel, en orden ANTIHORARIO visto
     * desde fuera. (x_x)
     *
     * <p>[DELTA] (2026-10-30) Paquete-privado por lo mismo que {@link #DX}: el mesher greedy la usa
     * como base y le sustituye los 0/1 por el largo y el ancho del rectangulo. (o_-)</p>
     */
    static final int[][] ESQUINAS = {
        {1, 0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1},   // +X
        {0, 0, 1, 0, 1, 1, 0, 1, 0, 0, 0, 0},   // -X
        {0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0},   // +Y
        {0, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1},   // -Y
        {0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1, 1},   // +Z
        {1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 1, 0},   // -Z
    };

    private MallaVoxel() {
    }

    /**
     * Cuantas caras visibles tiene la seccion, sin mirar fuera: la frontera cuenta como aire. (o_-)
     */
    public static int caras(LodSeccion seccion) {
        return caras(seccion, null);
    }

    /** Igual, pero culeando contra las secciones vecinas que conozca {@code vecino}. (o_-) */
    public static int caras(LodSeccion seccion, Vecino vecino) {
        int n = 0;
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    if (Voxel.aire(seccion.obtener(x, y, z))) {
                        continue;
                    }
                    for (int c = 0; c < 6; c++) {
                        if (aire(seccion, vecino, x + DX[c], y + DY[c], z + DZ[c])) {
                            n++;
                        }
                    }
                }
            }
        }
        return n;
    }

    /**
     * Escribe los quads en {@code out} a partir del indice {@code desde}, con el formato de
     * {@link #STRIDE}.
     *
     * @return cuantos quads escribio (el mismo numero que {@link #caras})
     */
    public static int emitir(LodSeccion seccion, int[] out, int desde) {
        return emitir(seccion, null, out, desde, Integer.MAX_VALUE);
    }

    /**
     * [DELTA] (2026-10-31) EL EMISOR ACOTADO. limite es el maximo de quads que puede escribir.
     *
     * <p>POR QUE: la seccion puede cambiar ENTRE que se cuenta y que se emite (el mip reescribe una
     * seccion que ya estaba marcada "lista" y el LOD la lee en otro hilo). MEDIDO 31-10: contaba 366
     * quads y emitia 367 => ArrayIndexOutOfBoundsException y el cliente murio. Con el limite, el
     * emitter PARA y el que llama ve que no llego (y descarta la columna). (x_x)</p>
     */
    public static int emitir(LodSeccion seccion, Vecino vecino, int[] out, int desde, int limite) {
        int escala = seccion.bloquesPorVoxel();
        int i = desde;
        int quads = 0;

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    long v = seccion.obtener(x, y, z);
                    if (Voxel.aire(v)) {
                        continue;
                    }
                    int bx = x * escala;
                    int by = y * escala;
                    int bz = z * escala;
                    int luz = Voxel.luzCielo(v);
                    int bloque = Voxel.bloque(v);

                    for (int c = 0; c < 6; c++) {
                        if (out != null && quads >= limite) {
                            return quads;   // el buffer se lleno: el que llama lo detecta (x_x)
                        }
                        if (!aire(seccion, vecino, x + DX[c], y + DY[c], z + DZ[c], v)) {
                            continue;
                        }
                        int[] e = ESQUINAS[c];
                        for (int k = 0; k < 4; k++) {
                            out[i + k * 3] = bx + e[k * 3] * escala;
                            out[i + k * 3 + 1] = by + e[k * 3 + 1] * escala;
                            out[i + k * 3 + 2] = bz + e[k * 3 + 2] * escala;
                        }
                        out[i + IDX_CARA] = c;
                        out[i + IDX_BLOQUE] = bloque;
                        out[i + IDX_LUZ] = luz;
                        i += STRIDE;
                        quads++;
                    }
                }
            }
        }
        return quads;
    }

    /**
     * El vecino esta fuera de la seccion o es aire. Fuera, lo decide {@code vecino}. (o_-)
     *
     * <p>[DELTA] (2026-10-30) Paquete-privado: `MesherGreedy` culea con LA MISMA regla. Si el
     * greedy tuviera su propia copia, un cambio en una dejaria los dos caminos dibujando distinto y
     * la diferencia se veria como agujeros solo en uno. (x_x)</p>
     */
    static boolean aire(LodSeccion s, Vecino vecino, int x, int y, int z) {
        return aire(s, vecino, x, y, z, Voxel.AIRE);
    }

    /**
     * [DELTA] (2026-10-31) Igual, y ademas: **EL AGUA NO TAPA LA CARA DE UN SOLIDO**.
     *
     * <p><b>POR QUE.</b> La culea de siempre solo mira si el vecino es AIRE, asi que la cara de la
     * tierra contra el agua no se emitia. Eso no se veia mientras las dos superficies estaban al
     * ras, pero en cuanto la superficie del agua se fija al nivel del mar (landmine 69) el agua
     * queda un bloque por debajo de la orilla y ese bloque de mas es un AGUJERO por el que se ve el
     * CIELO: una linea palida de un pixel en cada orilla. MEDIDO 31-10 en la captura: `a5g` (sin
     * pin) limpio, `a5j` (con pin) con la linea en el contorno de cada lamina de agua. (x_x)</p>
     *
     * <p><b>Y ES LO CORRECTO</b>, no un parche: en vanilla la cara de la arena contra el agua SI se
     * dibuja (por eso se ve el fondo). La regla es asimetrica a proposito: solido contra agua emite
     * (se ve la orilla), agua contra solido NO (la dibuja el solido) y agua contra agua NO (si no,
     * cada voxel de agua emitiria sus seis caras). Con el greedy el coste es un quad por seccion
     * porque el fondo del oceano es coplanar y se funde. (o_-)</p>
     *
     * @param actual el voxel que pide la cara; con {@link Voxel#AIRE} se comporta como antes
     */
    static boolean aire(LodSeccion s, Vecino vecino, int x, int y, int z, long actual) {
        long vecinoV;

        if (x >= 0 && x < LodSeccion.LADO
                && y >= 0 && y < LodSeccion.LADO
                && z >= 0 && z < LodSeccion.LADO) {
            vecinoV = s.obtener(x, y, z);
        } else if (vecino == null) {
            return true;
        } else {
            vecinoV = vecino.en(x, y, z);
        }

        if (Voxel.aire(vecinoV)) {
            return true;
        }

        return esAgua(vecinoV) && !esAgua(actual);
    }

    /**
     * [DELTA] (2026-10-31) ¿Ese voxel es agua? Por ID de paleta cacheado: es UNA comparacion de int
     * en el camino caliente del mesher (que es el cuello medido, 10,95 ms por seccion), no una
     * consulta al registro por cara. (o_-)
     */
    static boolean esAgua(long v) {
        if (Voxel.aire(v)) {
            return false;
        }

        return Voxel.bloque(v) == idAgua();
    }

    /** El id de paleta del agua, resuelto UNA vez (el registro esta congelado al jugar). (o_-) */
    private static int idAgua() {
        int id = ID_AGUA;

        if (id == Integer.MIN_VALUE) {
            id = PaletaLod.id(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
            ID_AGUA = id;
        }

        return id;
    }

    private static int ID_AGUA = Integer.MIN_VALUE;
}
