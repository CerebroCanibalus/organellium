// [DELTA] (2026-10-30) - Module: neoforge
//
// EL ANILLO DEL PASEADOR DE CELDAS.
//
// POR QUE EXISTE: el almacen solo tiene lo que producen los CHUNKS al pedirlos, y el LOD existe para
// dibujar MAS ALLA de la distancia de render, donde no hay chunk. Sin alguien que pida celdas por
// delante del jugador, el anillo lejano del LOD sale vacio y parece un fallo del renderer. Esto es
// solo la ARITMETICA de que celdas pedir; el paseador (el hilo, el presupuesto y el hook) va aparte.
//
// POR QUE ES UN ANILLO Y NO UN DISCO CUALQUIERA: el orden importa. Se piden primero las celdas
// CERCANAS porque son las que el jugador va a ver antes, y porque si el presupuesto se agota a mitad
// (que se agota: una celda cuesta ~130 ms) lo que falta tiene que ser lo de fuera, no un agujero
// pegado al jugador. (o_O)
//
// LA CONVENCION DE SALIDA: pares planos [x0, z0, x1, z1, ...] en celdas (no chunks). Un `long` por
// celda empaquetando x y z es la trampa de `ChunkPos.asLong`, que mete X en los 32 BAJOS: aqui no se
// empaqueta nada, que el fallo no se pueda cometer. (x_x)
package team.visceral.organellium.worldgen.lod;

/**
 * Las celdas de un anillo alrededor de un centro, en orden de cercania. Ver la cabecera del fichero.
 */
public final class PaseadorCeldas {

    private PaseadorCeldas() {
    }

    /**
     * Las celdas del anillo cuadrado {@code [radioMin, radioMax]} alrededor de {@code (cx, cz)}.
     *
     * <p>El anillo es CUADRADO (como el area de chunks de vanilla), no circular: cubrir un circulo
     * con una rejilla deja esquinas sin pedir y el LOD se ve cortado en diagonal. (o_-)</p>
     *
     * @return pares planos {@code [x0, z0, x1, z1, ...]}, ordenados por distancia al centro de menor
     *         a mayor; {@code radioMin > radioMax} devuelve un array vacio
     */
    public static int[] anillo(int cx, int cz, int radioMin, int radioMax) {
        throw new UnsupportedOperationException("A3: el anillo del paseador");
    }
}
