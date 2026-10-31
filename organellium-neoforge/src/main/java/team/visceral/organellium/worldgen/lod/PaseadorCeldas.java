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
        if (radioMin > radioMax) {
            return new int[0]; // anillo invertido: vacio, no es un error (o_-)
        }
        // Celdas candidatas: el cuadrado completo [-radioMax..radioMax]^2 alrededor del centro. (⌒‿⌒)
        java.util.List<int[]> candidatas = new java.util.ArrayList<>();
        for (int dx = -radioMax; dx <= radioMax; dx++) {
            for (int dz = -radioMax; dz <= radioMax; dz++) {
                int ax = dx < 0 ? -dx : dx;
                int az = dz < 0 ? -dz : dz;
                int radio = ax > az ? ax : az; // max(|dx|, |dz|), sin division entera (o_-)
                if (radio < radioMin || radio > radioMax) {
                    continue;
                }
                candidatas.add(new int[] { cx + dx, cz + dz, dx, dz });
            }
        }
        // Orden por distancia euclidea al centro (dx*dx + dz*dz) ascendente; desempate estable:
        // primero x menor, luego z menor. (μ_μ)
        candidatas.sort((a, b) -> {
            long da = (long) a[2] * a[2] + (long) a[3] * a[3];
            long db = (long) b[2] * b[2] + (long) b[3] * b[3];
            if (da != db) return da < db ? -1 : 1;
            if (a[0] != b[0]) return a[0] < b[0] ? -1 : 1;
            return a[1] < b[1] ? -1 : 1;
        });
        int[] out = new int[candidatas.size() * 2];
        for (int i = 0; i < candidatas.size(); i++) {
            out[i * 2] = candidatas.get(i)[0];
            out[i * 2 + 1] = candidatas.get(i)[1];
        }
        return out; // orden de cercania, sin repetidos (o_O)
    }
}
