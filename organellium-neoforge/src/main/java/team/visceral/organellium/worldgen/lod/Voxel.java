// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL VOXEL DEL LOD: 8 bytes con BLOQUE + BIOMA + LUZ dentro.
//
// POR QUE UN `long` Y NO UNA CLASE `Voxel` CON CAMPOS: una seccion de 32^3 son 32.768 voxels.
// Con un objeto por voxel serian 32.768 punteros (256 KB solo de punteros) mas 32.768 objetos de
// 16-24 bytes = ~1 MB por seccion, y el GC tendria que recorrerlos. Con un `long` la seccion es un
// `long[]` de 256 KB, contiguo, sin objetos y sin GC. Es el mismo motivo por el que Voxy lo hace
// asi (`common/world/other/Mapper.java`).
//
// EL REPARTO DE BITS (identico a Voxy, a proposito):
//
//     bits 56..63   luz      8 bits = cielo (4 altos) | bloque (4 bajos)
//     bits 47..55   bioma    9 bits = 512 biomas
//     bits 27..46   bloque  20 bits = 1.048.576 estados
//     bits  0..26   LIBRES   Voxy mete aqui el indice del hijo en el mip; nosotros podemos meter
//                            AO o un flag de agua sin tocar nada mas.
//
// POR QUE COPIAR SUS BITS Y NO INVENTAR LOS MINE: es lo que permite portar el mesher y el mipper
// sin traducir nada, y lo que hace que un voxel suyo y uno nuestro signifiquen lo mismo al leer
// codigo de referencia. Adoptar su contrato no es pereza, es no tener dos verdades. (o_o)
//
// `AIRE == 0` ES PARTE DEL CONTRATO: una seccion recien creada es un `long[]` de ceros y ya esta
// vacia, sin recorrerla. `PaletaLod` garantiza que el aire valga 0 (reserva el 0 y desplaza el id
// del registro) para que esa igualdad no dependa del orden en que se registren los bloques. (x_x)
package team.visceral.organellium.worldgen.lod;

/**
 * El contrato de 64 bits de un voxel del LOD. Solo funciones puras: sin estado, sin registro, sin
 * mundo. Es lo que se puede probar sin arrancar nada.
 */
public final class Voxel {

    /** Aire. Es 0 porque una seccion nueva es un array de ceros. (^o^) */
    public static final long AIRE = 0L;

    public static final int BITS_BLOQUE = 20;
    public static final int BITS_BIOMA = 9;
    public static final int BITS_LUZ = 8;

    public static final int DESP_BLOQUE = 27;
    public static final int DESP_BIOMA = 47;
    public static final int DESP_LUZ = 56;

    public static final long MASCARA_BLOQUE = (1L << BITS_BLOQUE) - 1L;
    public static final int MASCARA_BIOMA = (1 << BITS_BIOMA) - 1;
    public static final int MASCARA_LUZ = (1 << BITS_LUZ) - 1;
    public static final int MASCARA_NIBBLE = 0xF;

    /** Techos de cada campo: el valor mas alto que cabe sin recortar. Se comprueban al construir. */
    public static final int MAX_BLOQUE = (int) MASCARA_BLOQUE;
    public static final int MAX_BIOMA = MASCARA_BIOMA;
    public static final int MAX_LUZ = MASCARA_LUZ;

    /** Luz de cielo llena (15) empaquetada en el nibble alto. (⌒‿⌒) */
    public static final int LUZ_CIELO_LLENA = 0xF;

    private Voxel() {
    }

    /**
     * Empaqueta un voxel. Los tres campos se comprueban: un id de bloque fuera de 20 bits se
     * recortaria en silencio y el bloque se veria como otro cualquiera, sin un solo error en el
     * log. Un `if` por voxel es nada contra 32.768 voxels por seccion, y el fallo que evita es de
     * los que se buscan durante horas. (o_O)
     */
    public static long de(int bloque, int bioma, int luz) {
        if (bloque < 0 || bloque > MAX_BLOQUE) {
            throw new IllegalArgumentException("bloque fuera de 20 bits: " + bloque);
        }
        if (bioma < 0 || bioma > MAX_BIOMA) {
            throw new IllegalArgumentException("bioma fuera de 9 bits: " + bioma);
        }
        if (luz < 0 || luz > MAX_LUZ) {
            throw new IllegalArgumentException("luz fuera de 8 bits: " + luz);
        }

        return ((long) luz << DESP_LUZ)
                | ((long) bioma << DESP_BIOMA)
                | ((long) bloque << DESP_BLOQUE);
    }

    /**
     * Atajo para el caso de V0: un voxel a cielo abierto. No hay luz de bloque calculada todavia
     * (la propagacion es G2 del inventario GPU), asi que la unica luz honesta es "le da el sol" o
     * "no le da". (o_-)
     */
    public static long deCielo(int bloque, int bioma, boolean cielo) {
        return de(bloque, bioma, cielo ? LUZ_CIELO_LLENA << 4 : 0);
    }

    public static int bloque(long v) {
        return (int) ((v >>> DESP_BLOQUE) & MASCARA_BLOQUE);
    }

    public static int bioma(long v) {
        return (int) ((v >>> DESP_BIOMA) & MASCARA_BIOMA);
    }

    /** El byte de luz crudo (cielo en el nibble alto, bloque en el bajo). (μ_μ) */
    public static int luz(long v) {
        return (int) ((v >>> DESP_LUZ) & MASCARA_LUZ);
    }

    public static int luzCielo(long v) {
        return (luz(v) >>> 4) & MASCARA_NIBBLE;
    }

    public static int luzBloque(long v) {
        return luz(v) & MASCARA_NIBBLE;
    }

    /** Aire = id de bloque 0. No se mira la luz ni el bioma: un voxel de aire con bioma no es nada. (￣ε￣＠) */
    public static boolean aire(long v) {
        return (v & (MASCARA_BLOQUE << DESP_BLOQUE)) == 0L;
    }

    /** Cambia solo el bloque y deja bioma y luz como estaban. (o_-) */
    public static long conBloque(long v, int bloque) {
        if (bloque < 0 || bloque > MAX_BLOQUE) {
            throw new IllegalArgumentException("bloque fuera de 20 bits: " + bloque);
        }

        return (v & ~(MASCARA_BLOQUE << DESP_BLOQUE)) | ((long) bloque << DESP_BLOQUE);
    }

    /** Cambia solo el bioma. (o_-) */
    public static long conBioma(long v, int bioma) {
        if (bioma < 0 || bioma > MAX_BIOMA) {
            throw new IllegalArgumentException("bioma fuera de 9 bits: " + bioma);
        }

        return (v & ~((long) MASCARA_BIOMA << DESP_BIOMA)) | ((long) bioma << DESP_BIOMA);
    }

    /** Cambia solo la luz. (o_-) */
    public static long conLuz(long v, int luz) {
        if (luz < 0 || luz > MAX_LUZ) {
            throw new IllegalArgumentException("luz fuera de 8 bits: " + luz);
        }

        return (v & ~((long) MASCARA_LUZ << DESP_LUZ)) | ((long) luz << DESP_LUZ);
    }

    /**
     * El orden de "quien se queda" al bajar resolucion (mip y voxelizacion): opacidad primero,
     * luego el id. Es la regla de `Mipper.java` de Voxy, y la razon de que un arbol no desaparezca
     * al pasar de 1 bloque a 4: la hoja es mas opaca que el aire de al lado, aunque este en el
     * medio de la celda. (⌒‿⌒)
     *
     * @param opacoA  si el voxel A debe ganar por si mismo (piedra, tierra, tronco...)
     * @param opacoB  idem para B
     */
    public static long preferido(long a, boolean opacoA, long b, boolean opacoB) {
        if (opacoA != opacoB) {
            return opacoA ? a : b;
        }
        if (aire(a) != aire(b)) {
            return aire(a) ? b : a;
        }

        return bloque(a) >= bloque(b) ? a : b;
    }
}
