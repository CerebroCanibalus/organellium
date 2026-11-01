// [DELTA] (2026-10-30) - Module: neoforge
//
// DEL ALMACEN A LA ARENA: convierte un GRUPO de secciones en una malla subible.
//
// QUE HACE: junta los quads de `MallaVoxel` de varias secciones en los dos buffers que pide
// `CalderaBridge.uploadMesh` (16 B por vertice, indices de 4 B) y les pone color.
//
// POR QUE UN GRUPO Y NO UNA SECCION: la arena se dibuja con UN handle y UN origen por llamada
// (`drawLodCell(handle, baseX, baseZ)`), asi que un grupo solo vale si TODAS sus secciones comparten
// el origen en X/Z. Eso no es una limitacion, es la forma de la celda del kombinat: una celda son
// 64x64 bloques, o sea UNA seccion de nivel 1 en planta y SEIS apiladas en Y. Por eso el grupo
// natural es la columna de una celda, y por eso el culling entre secciones se nota tanto: son seis
// secciones pegadas. (o_O)
//
// SI LOS ORIGENES NO COINCIDEN, REVIENTA. Un grupo con origenes distintos dibujaria la mitad de la
// geometria en el sitio equivocado y eso no se ve como un error, se ve como terreno raro: es el
// mismo tipo de fallo silencioso que el origen horneado de la landmine 1. (x_x)
//
// EL COLOR ES PROVISIONAL Y SE DICE: material del bloque (los 11 de `LodMateriales`) por una sombra
// de cara y por la luz de cielo del voxel. El tinte de BIOMA no entra aqui (el voxel guarda el
// bioma, pero esta a 0 hasta A5). (o_-)
package team.visceral.organellium.worldgen.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import team.visceral.organellium.worldgen.gpu.LodMalla;
import team.visceral.organellium.worldgen.gpu.LodMateriales;

/**
 * Convierte secciones del almacen en una {@link LodMalla.Malla}. Ver la cabecera del fichero.
 */
public final class MallaAlmacen {

    /** Formato del camino plano: x,y,z en float y el color en un int. (o_-) */
    public static final int BYTES_VERTICE = 16;

    /** Sombra por cara, la MISMA que el LOD de alturas para que los dos caminos se parezcan. (o_-) */
    private static final float SOMBRA_MAS_Y = 1.00f;
    private static final float SOMBRA_MENOS_Y = 0.55f;
    private static final float SOMBRA_X = 0.85f;
    private static final float SOMBRA_Z = 0.92f;

    /**
     * Color base por material (indice = constante de {@link LodMateriales}). No es el color exacto
     * de vanilla: es el color de MAPA, que es lo que se ve a 500 bloques. (o_-)
     */
    private static final int[] COLOR_MATERIAL = {
        0x3F76E4,   // AGUA
        0x6A9B3A,   // HIERBA
        0xDBCE9E,   // ARENA
        0xB8622A,   // ARENA_ROJA
        0x7F7F7F,   // PIEDRA
        0xE8E8E8,   // NIEVE
        0x8A8580,   // GRAVA
        0x8B6A44,   // TIERRA
        0x9C5A3C,   // TERRACOTA
        0x4E7A2E,   // HOJAS
        0x6B5533,   // TRONCO
    };

    /** Lo que se pinta un bloque que no decide material (piedra): el respaldo de siempre. (o_-) */
    private static final int COLOR_SIN_MATERIAL = 0x7F7F7F;

    /** [DELTA] (2026-10-31) "No fijes la superficie del agua" (ver `construir(..., superficieFluido)`). (o_-) */
    public static final int SIN_PIN = Integer.MIN_VALUE;

    /**
     * [DELTA] (2026-10-31, Q1) LAS SEIS DIRECCIONES, indexadas por las constantes `CARA_*`.
     *
     * <p>El indice de cara ES la normal (ver `MallaVoxel.CARA_*`), asi que este array es la
     * traduccion directa: +X = EAST, -X = WEST, +Y = UP, -Y = DOWN, +Z = SOUTH, -Z = NORTH. (o_-)</p>
     */
    private static final net.minecraft.core.Direction[] DIRECCIONES = {
        net.minecraft.core.Direction.EAST,
        net.minecraft.core.Direction.WEST,
        net.minecraft.core.Direction.UP,
        net.minecraft.core.Direction.DOWN,
        net.minecraft.core.Direction.SOUTH,
        net.minecraft.core.Direction.NORTH,
    };

    /**
     * [DELTA] (2026-10-30) EL MESHER GREEDY, que es lo que hace pagable el nivel 0 (1 bloque por
     * voxel, D6). Se enciende por defecto porque con el color PLANO por quad el resultado es el mismo
     * pixel: un rectangulo de caras coplanares con el mismo (bloque, luz) pinta igual que las N caras
     * que sustituye. La bandera existe para poder volver al camino viejo en un A/B sin recompilar.
     * (⌒‿⌒)
     */
    private static final boolean GREEDY =
            !"false".equals(System.getProperty("organellium.lod.greedy", "true"));

    private MallaAlmacen() {
    }

    /**
     * Cuantos quads aporta esta seccion con el MESHER ACTIVO. Es la cuenta que dimensiona el buffer,
     * asi que publicarla permite a un test comprobar la fontaneria (vertices = quads x 4) sin fijar
     * el numero de un mesher concreto: el reparto greedy/ingenuo lo decide `organellium.lod.greedy`.
     * (o_-)
     */
    public static int quadsDe(LodSeccion s, MallaVoxel.Vecino vecino) {
        return GREEDY ? MesherGreedy.caras(s, vecino) : MallaVoxel.caras(s, vecino);
    }

    /** Emite con el mesher activo: los dos escriben el MISMO formato (`MallaVoxel.STRIDE`). (o_-) */
    private static int emitir(LodSeccion s, MallaVoxel.Vecino vecino, int[] out, int desde,
                               int limite) {
        return GREEDY
                ? MesherGreedy.emitir(s, vecino, out, desde, limite)
                : MallaVoxel.emitir(s, vecino, out, desde, limite);
    }

    /**
     * Construye la malla del grupo.
     *
     * @param grupo        secciones que comparten origen en X/Z (se culean entre si)
     * @param maxVertices  tope de vertices que caben en la arena
     * @return la malla, o {@code null} si no cabe (mejor no dibujar que dibujar a medias)
     */
    public static LodMalla.Malla construir(List<LodSeccion> grupo, int maxVertices) {
        return construir(grupo, grupo, maxVertices);
    }

    /**
     * Igual, separando lo que se DIBUJA de lo que solo sirve para CULEAR.
     *
     * <p>Hace falta porque el culling util va mas alla de lo que se mesea: una celda son seis
     * secciones apiladas, pero las caras de sus CUATRO costados solo se pueden culear mirando las
     * celdas vecinas, y esas no se dibujan aqui (cada celda es su propio handle). Sin esta separacion
     * cada celda emitiria 4 x 6 x 1.024 = 24.576 quads de pared invisible. (o_O)</p>
     *
     * @param aMallar    secciones que aportan geometria (deben compartir origen en X/Z)
     * @param paraCulear todas las que el vecino puede consultar, incluidas las de {@code aMallar}
     */
    public static LodMalla.Malla construir(List<LodSeccion> aMallar, List<LodSeccion> paraCulear,
                                           int maxVertices) {
        return construir(aMallar, paraCulear, maxVertices, 0);
    }

    /**
     * [DELTA] (2026-10-31) Igual, con una MASCARA DE CUADRANTES que NO se mesea.
     *
     * <p><b>POR QUE.</b> En el borde, una celda de nivel 0 son exactamente 2x2 chunks, y los chunks
     * que SI estan cargados ya dibujan su cuadrante. Si el LOD dibuja tambien ese cuadrante, las dos
     * superficies (la del almacen y la de vanilla) NO son identicas -fp32, otro mesher, features
     * distintas- y se cruzan: se ven RAYAS (z-fighting). MEDIDO 31-10 en la captura: la nieve del
     * borde salia rayada. Y no lo arregla un sesgo de profundidad, porque la diferencia es
     * geometrica, no de redondeo. (x_x)</p>
     *
     * <p>La mascara dice que cuadrantes (16x16 bloques cada uno a nivel 0) ya los dibuja el terreno
     * real y NO se emiten. Es la regla de Voxy: el fino del borde sale del chunk real, asi que el
     * LOD solo pone lo que falta. Se filtra DESPUES de emitir (el centro del quad decide su
     * cuadrante), asi que los meshers no cambian y las caras interiores siguen culeadas como
     * siempre. (o_O)</p>
     *
     * @param mascara bit 0 = (-x,-z), 1 = (+x,-z), 2 = (-x,+z), 3 = (+x,+z); 0 = sin mascara
     */
    public static LodMalla.Malla construir(List<LodSeccion> aMallar, List<LodSeccion> paraCulear,
                                           int maxVertices, int mascara) {
        return construir(aMallar, paraCulear, maxVertices, mascara, SIN_PIN);
    }

    /**
     * [DELTA] (2026-10-31) Igual, y ademas FIJA la superficie del agua al plano del nivel del mar.
     *
     * <p>Es el arreglo de la linea fina del agua: el mip sube la superficie un bloque por nivel
     * (el voxel de nivel 1 son dos bloques y el mip se queda con el agua), asi que donde dos niveles
     * se tocan sale un escalon de un bloque. La tapa del agua se dibuja en el plano del nivel del
     * mar y el escalon desaparece. Es lo que hace `Voxy-Seam-Fix` sobre Voxy, que arrastra el mismo
     * bug sin arreglar. La medida esta en `AguaNivelMarTest`. (o_O)</p>
     *
     * @param superficieFluido la Y absoluta del plano del agua, o {@link #SIN_PIN} para no tocarla
     */
    public static LodMalla.Malla construir(List<LodSeccion> aMallar, List<LodSeccion> paraCulear,
                                           int maxVertices, int mascara, int superficieFluido) {
        if (aMallar == null || aMallar.isEmpty()) {
            return vacia();
        }

        // El origen es UNO: si no, la geometria de la mitad del grupo cae en otro sitio. (x_x)
        LodSeccion primera = aMallar.get(0);
        int baseX = primera.origenX();
        int baseZ = primera.origenZ();

        for (LodSeccion s : aMallar) {
            if (s.origenX() != baseX || s.origenZ() != baseZ) {
                throw new IllegalArgumentException(
                        "grupo con origenes distintos en X/Z: (" + baseX + "," + baseZ + ") y ("
                                + s.origenX() + "," + s.origenZ() + "); un handle = un origen");
            }
        }

        // El vecino de la costura se resuelve DENTRO del grupo: es lo que culea las seis secciones
        // apiladas de una celda. Fuera del grupo, aire (sobre-dibujo de una cara tapada, que no se
        // ve; un agujero si se veria). (⌒‿⌒)
        Map<Long, LodSeccion> porClave = new HashMap<>();
        for (LodSeccion s : paraCulear) {
            porClave.put(s.clave(), s);
        }

        // [DELTA] (2026-10-31) CUANTOS QUADS APORTA CADA SECCION. El limite de emision de cada una
        // es su propio conteo MAS UNO: si el emitter toca ese uno, es que la seccion CAMBIO entre que
        // se conto y que se emitio, y la columna se descarta (su malla seria incoherente).
        //
        // POR QUE: el mip reescribe una seccion que ya estaba marcada "lista" (la marca nunca se
        // vuelve a poner a false) y el LOD la lee en OTRO hilo: seedia contar 366 quads y emitia
        // 367 => `ArrayIndexOutOfBoundsException` y el CLIENTE MURIO. MEDIDO 31-10, con un mundo
        // fresco (que es cuando el mip esta en plena racha). (x_x)
        int[] nPorSeccion = new int[aMallar.size()];
        int quads = 0;
        int maxQuads = 0;

        for (int idxSec = 0; idxSec < aMallar.size(); idxSec++) {
            LodSeccion s = aMallar.get(idxSec);
            int n = quadsDe(s, vecinoDe(s, porClave));
            nPorSeccion[idxSec] = n;
            quads += n;
            maxQuads = Math.max(maxQuads, n);
        }

        if (quads == 0) {
            return vacia();
        }
        if ((long) quads * 4L > maxVertices) {
            return null;
        }

        ByteBuffer vertices = ByteBuffer.allocateDirect(quads * 4 * BYTES_VERTICE)
                .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer indices = ByteBuffer.allocateDirect(quads * 6 * 4)
                .order(ByteOrder.LITTLE_ENDIAN);

        // El scratch tiene un quad de HOLGURA: el emitter puede escribir ese y el corte lo detecta.
        int[] scratch = new int[(maxQuads + 1) * MallaVoxel.STRIDE];
        Map<Long, Integer> colorDeBloque = new HashMap<>();

        // [DELTA] (2026-10-31) Solo se consulta en las TAPAS que cruzan el nivel del mar (unas pocas
        // por columna), asi que el mapa es por si el mismo id sale varias veces en el grupo. (o_-)
        Map<Integer, Boolean> aguaCache = new HashMap<>();
        int nVert = 0;
        int nInd = 0;

        for (int idxSec = 0; idxSec < aMallar.size(); idxSec++) {
            LodSeccion s = aMallar.get(idxSec);
            int limite = nPorSeccion[idxSec] + 1;
            int n = emitir(s, vecinoDe(s, porClave), scratch, 0, limite);

            if (n > nPorSeccion[idxSec]) {
                // La seccion cambio entre el conteo y la emision: la malla seria incoherente, asi que
                // la columna NO se dibuja esta pasada (se reintenta en la siguiente). (o_O)
                return null;
            }

            int yOrigen = s.origenY();

            for (int q = 0; q < n; q++) {
                int o = q * MallaVoxel.STRIDE;

                // [DELTA] (2026-10-31) EL CUADRANTE QUE YA DIBUJA EL CHUNK REAL NO SE EMITE. (o_-)
                if (mascara != 0 && cubiertoPorElChunk(scratch, o, mascara)) {
                    continue;
                }

                int cara = scratch[o + MallaVoxel.IDX_CARA];

                // [DELTA] (2026-10-31) LA SUPERFICIE DEL AGUA SE FIJA AL NIVEL DEL MAR (la linea fina).
                //
                // Un voxel de nivel 1 son DOS bloques, y el mip se queda con el mas opaco: el agua
                // de 62 gana al aire de 63, asi que el voxel entero es agua y su tapa cae en 64 en
                // vez de 63. O sea que el agua SUBE un bloque al bajar de resolucion y donde dos
                // niveles se tocan aparece un escalon de un bloque: visto de canto, LA LINEA.
                // MEDIDO sin GPU en `AguaNivelMarTest` (63 a nivel 0, 64 a nivel 1). (x_x)
                //
                // Es el bug de Voxy, y su arreglo es el de la comunidad (`Voxy-Seam-Fix`): el agua
                // no se dibuja donde acaba su voxel, se dibuja en el plano del nivel del mar. (o_O)
                //
                // Y SE RECORTA EL VOXEL ENTERO, no solo la tapa: bajar la TAPA y dejar los COSTADOS
                // en el techo del voxel deja un liston vertical de agua de un bloque POR ENCIMA de
                // la superficie, y eso se ve como una linea palida en cada orilla. MEDIDO 31-10 en
                // la captura: `a5g` (sin pin) limpio, `a5i` (con la tapa sola) con la linea en todas
                // las orillas. Los dos lados del agua tienen que acabar en el MISMO plano. (x_x)
                //
                // El guardia es el CRUCE: solo se recorta el voxel que CONTIENE el plano, para no
                // llevarse un estanque de la altura 70 al nivel del mar.
                if (superficieFluido != SIN_PIN) {
                    int techoAbs = yOrigen + Math.max(Math.max(scratch[o + 1], scratch[o + 4]),
                            Math.max(scratch[o + 7], scratch[o + 10]));
                    int escala = 1 << s.lvl();

                    if (techoAbs >= superficieFluido && techoAbs - escala < superficieFluido
                            && esAgua(scratch[o + MallaVoxel.IDX_BLOQUE], aguaCache)) {
                        int local = superficieFluido - yOrigen;

                        for (int k = 0; k < 4; k++) {
                            scratch[o + k * 3 + 1] = Math.min(scratch[o + k * 3 + 1], local);
                        }
                    }
                }
                int color = colorDe(scratch[o + MallaVoxel.IDX_BLOQUE],
                        scratch[o + MallaVoxel.IDX_LUZ], cara, colorDeBloque);
                int base = nVert;

                for (int k = 0; k < 4; k++) {
                    int v = base + k;
                    vertices.putFloat(v * BYTES_VERTICE, scratch[o + k * 3]);
                    // La Y va ABSOLUTA: `drawLodCell` solo traslada X y Z. (o_-)
                    vertices.putFloat(v * BYTES_VERTICE + 4, yOrigen + scratch[o + k * 3 + 1]);
                    vertices.putFloat(v * BYTES_VERTICE + 8, scratch[o + k * 3 + 2]);
                    vertices.putInt(v * BYTES_VERTICE + 12, color);
                }

                // Dos triangulos por quad, conservando el antihorario del contrato. (o_-)
                indices.putInt(nInd, base);
                indices.putInt(nInd + 4, base + 1);
                indices.putInt(nInd + 8, base + 2);
                indices.putInt(nInd + 12, base);
                indices.putInt(nInd + 16, base + 2);
                indices.putInt(nInd + 20, base + 3);

                nVert += 4;
                nInd += 24;
            }
        }

        return new LodMalla.Malla(vertices, indices, nVert, nInd / 4, aMallar.size());
    }

    /**
     * [DELTA] (2026-10-31) ¿Ese id de paleta es AGUA?
     *
     * <p>Se pregunta por el BLOQUE y no por `LodMateriales.materialDeBloque`, que es la tabla que
     * decide el color: esa no clasifica el agua (devuelve `SIN_MATERIAL`), asi que un predicado por
     * material era SIEMPRE falso y el pin no se aplicaba. MEDIDO 31-10: el test seguia dando 64 con
     * el pin puesto. Preguntar por el bloque no depende de registros de fluidos, que en un test sin
     * FML no estan. (x_x)</p>
     */
    private static boolean esAgua(int bloque, Map<Integer, Boolean> cache) {
        Boolean guardado = cache.get(bloque);

        if (guardado != null) {
            return guardado;
        }

        var estado = PaletaLod.estado(bloque);
        boolean agua = estado != null && estado.getBlock() == net.minecraft.world.level.block.Blocks.WATER;
        cache.put(bloque, agua);

        return agua;
    }

    /**
     * [DELTA] (2026-10-31) ¿El quad cae en un cuadrante que ya dibuja el terreno real?
     *
     * <p>El centro del quad decide (los quads son axis-aligned, asi que el centro cae dentro). Los
     * cuadrantes son las CUATRO esquinas de la celda: a nivel 0 una celda son 2x2 chunks de 16
     * bloques, y cada chunk cubre exactamente una. (o_-)</p>
     */
    private static boolean cubiertoPorElChunk(int[] scratch, int o, int mascara) {
        int xmin = Integer.MAX_VALUE;
        int xmax = Integer.MIN_VALUE;
        int zmin = Integer.MAX_VALUE;
        int zmax = Integer.MIN_VALUE;

        for (int k = 0; k < 4; k++) {
            int x = scratch[o + k * 3];
            int z = scratch[o + k * 3 + 2];
            xmin = Math.min(xmin, x);
            xmax = Math.max(xmax, x);
            zmin = Math.min(zmin, z);
            zmax = Math.max(zmax, z);
        }

        int mitad = LodSeccion.LADO / 2;

        // [DELTA] (2026-10-31) SOLO SI EL QUAD ESTA ENTERO DENTRO DEL CUADRANTE TAPADO.
        //
        // Con el CENTRO del quad, un llano fundido por el greedy en un quad de 32x32 (centro en
        // 16,16) caia en el cuadrante (1,1) y, si ese estaba tapado, se tiraba el quad ENTERO: un
        // agujero de 32x32 en los otros tres. Un agujero es mucho peor que un solape, asi que la
        // regla es conservadora: si el quad CRUZA la frontera, se emite (solape de un quad como
        // mucho). MEDIDO 31-10 leyendo el codigo, no la captura: el bug estaba ahi. (x_x)
        for (int bit = 0; bit < 4; bit++) {
            if ((mascara & (1 << bit)) == 0) {
                continue;
            }

            boolean enX = (bit & 1) == 0 ? xmax < mitad : xmin >= mitad;
            boolean enZ = (bit & 2) == 0 ? zmax < mitad : zmin >= mitad;

            if (enX && enZ) {
                return true;
            }
        }

        return false;
    }

    /** Una malla sin nada: el grupo estaba vacio o todo era aire. (o_-) */
    private static LodMalla.Malla vacia() {
        ByteBuffer v = ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer i = ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN);
        return new LodMalla.Malla(v, i, 0, 0, 0);
    }

    /**
     * El vecino de la seccion, resuelto contra las OTRAS secciones del grupo. Fuera del grupo
     * devuelve aire. (o_-)
     */
    private static MallaVoxel.Vecino vecinoDe(LodSeccion s, Map<Long, LodSeccion> porClave) {
        int lvl = s.lvl();
        int sx = s.sx();
        int sy = s.sy();
        int sz = s.sz();
        int lado = LodSeccion.LADO;

        return (x, y, z) -> {
            int dx = 0;
            int dy = 0;
            int dz = 0;
            int lx = x;
            int ly = y;
            int lz = z;

            if (x < 0) {
                dx = -1;
                lx += lado;
            } else if (x >= lado) {
                dx = 1;
                lx -= lado;
            }

            if (y < 0) {
                dy = -1;
                ly += lado;
            } else if (y >= lado) {
                dy = 1;
                ly -= lado;
            }

            if (z < 0) {
                dz = -1;
                lz += lado;
            } else if (z >= lado) {
                dz = 1;
                lz -= lado;
            }

            LodSeccion otra = porClave.get(LodSeccion.clave(lvl, sx + dx, sy + dy, sz + dz));

            return otra == null ? Voxel.AIRE : otra.obtener(lx, ly, lz);
        };
    }

    /** Color de un quad: material, sombra de cara y luz de cielo del voxel. (o_-) */
    private static int colorDe(int bloque, int luz, int cara, Map<Long, Integer> cache) {
        int base = colorDeCara(bloque, cara, cache);

        float sombra = switch (cara) {
            case MallaVoxel.CARA_MAS_Y -> SOMBRA_MAS_Y;
            case MallaVoxel.CARA_MENOS_Y -> SOMBRA_MENOS_Y;
            case MallaVoxel.CARA_MAS_X, MallaVoxel.CARA_MENOS_X -> SOMBRA_X;
            default -> SOMBRA_Z;
        };

        // La luz de cielo NO apaga del todo: a 0 se ve el 45 %, como la penumbra de vanilla. Si
        // apagara, las cuevas y el interior de las montanas serian agujeros negros. (o_-)
        float factor = sombra * (0.45f + 0.55f * (Math.min(15, Math.max(0, luz)) / 15.0f));

        int r = Math.min(255, Math.round(((base >> 16) & 0xFF) * factor));
        int g = Math.min(255, Math.round(((base >> 8) & 0xFF) * factor));
        int b = Math.min(255, Math.round((base & 0xFF) * factor));

        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /**
     * [DELTA] (2026-10-31, Q1) EL COLOR REAL DEL BLOQUE, POR CARA, cacheado.
     *
     * <p>POR QUE: con 11 colores de material, una hoja de roble y una de abedul daban el MISMO
     * verde, y una piedra y un ladrillo de piedra el mismo gris. Eso es lo que hace que el LOD
     * parezca una maqueta. El promedio del sprite del bloque da cientos de colores distintos y
     * **no cuesta ni un vertice** (se calcula UNA vez por bloque y cara; la cache vive lo que vive
     * la malla).</p>
     *
     * <p>POR CARA, no por bloque: la tapa de hierba es verde y el costado marron; con un solo color
     * la montana saldria entera de uno de los dos.</p>
     *
     * <p>CON TINTE SE QUEDA EL MATERIAL: una cara con `tintIndex >= 0` (hierba, hojas) es una
     * textura GRIS que vanilla tine con el color del bioma. Promediarla daria gris, que es peor que
     * el verde de hoy. Cuando el bioma del voxel deje de ser 0 (A5) esto se cambia por el tinte
     * real. (o_-)</p>
     */
    private static int colorDeCara(int bloque, int cara, Map<Long, Integer> cache) {
        long clave = ((long) bloque << 3) | (cara & 7);
        Integer guardado = cache.get(clave);

        if (guardado != null) {
            return guardado;
        }

        int color = colorRealDeCara(bloque, cara);
        cache.put(clave, color);

        return color;
    }

    /** El promedio del sprite de esa cara, o el color de material si no se puede leer. (o_-) */
    private static int colorRealDeCara(int bloque, int cara) {
        int material = colorDeBloque(bloque);

        try {
            var estado = PaletaLod.estado(bloque);

            if (estado == null) {
                return material;
            }

            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();

            if (mc == null || mc.getBlockRenderer() == null) {
                return material;
            }

            var modelo = mc.getBlockRenderer().getBlockModel(estado);
            var quads = modelo.getQuads(estado, DIRECCIONES[cara],
                    net.minecraft.util.RandomSource.create(0),
                    net.neoforged.neoforge.client.model.data.ModelData.EMPTY, null);

            if (quads.isEmpty()) {
                return material;
            }

            var quad = quads.get(0);

            if (quad.getTintIndex() >= 0) {
                return material;
            }

            int promedio = promedioDelSprite(quad.getSprite());

            return promedio == 0 ? material : promedio;
        } catch (Throwable t) {
            // Sin cliente (un test JUnit), sin atlas o con un modelo raro: los 11 de siempre.
            return material;
        }
    }

    /**
     * El color medio de un sprite, ignorando los pixeles transparentes.
     *
     * <p>`NativeImage.getPixelRGBA` devuelve **ABGR**, no ARGB: el rojo esta en los 8 bits bajos.
     * Equivocarse aqui da un color plausible pero con los canales cambiados, que en el terreno se
     * ve como biomas de color raro y no como un error. (x_x)</p>
     *
     * @return el color en ARGB, o 0 si no se pudo leer
     */
    private static int promedioDelSprite(net.minecraft.client.renderer.texture.TextureAtlasSprite sprite) {
        if (sprite == null) {
            return 0;
        }

        com.mojang.blaze3d.platform.NativeImage imagen = sprite.contents().getOriginalImage();

        if (imagen == null) {
            return 0;
        }

        int ancho = imagen.getWidth();
        int alto = imagen.getHeight();
        long r = 0;
        long g = 0;
        long b = 0;
        long n = 0;

        for (int y = 0; y < alto; y++) {
            for (int x = 0; x < ancho; x++) {
                int p = imagen.getPixelRGBA(x, y);

                if (((p >>> 24) & 0xFF) == 0) {
                    continue;
                }

                r += p & 0xFF;
                g += (p >>> 8) & 0xFF;
                b += (p >>> 16) & 0xFF;
                n++;
            }
        }

        if (n == 0) {
            return 0;
        }

        return 0xFF000000 | ((int) (r / n) << 16) | ((int) (g / n) << 8) | (int) (b / n);
    }

    /** Color base de un id de la paleta: su material, o el respaldo. (o_-) */
    private static int colorDeBloque(int bloque) {
        var estado = PaletaLod.estado(bloque);

        if (estado == null) {
            return COLOR_SIN_MATERIAL;
        }

        byte material = LodMateriales.materialDeBloque(estado);

        if (material == LodMateriales.SIN_MATERIAL || material < 0 || material >= COLOR_MATERIAL.length) {
            return COLOR_SIN_MATERIAL;
        }

        return COLOR_MATERIAL[material];
    }
}
