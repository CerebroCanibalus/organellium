// [DELTA] (2026-10-28) - Module: neoforge
//
// LA PIRAMIDE, ATACADA DE VERDAD: no se quita el radio, se BAJA EL ESTADO.
//
// QUE DESCUBRIO EL VOLCADO DE HILOS (28/10, corridas G3-G12): en `WorldGenRegion.getChunk`
//
//     int i = center.getPos().getChessboardDistance(x, z);
//     ChunkStatus st = i >= generatingStep.directDependencies().size() ? null
//                      : generatingStep.directDependencies().get(i);
//     ... if (st == null) -> CrashReport.forThrowable(...) -> throw
//
// **`directDependencies()` no es solo la dependencia: ES LA GEOMETRIA DE LA REGION.** Su `size()`
// es el radio permitido y `get(i)` es el estado permitido a esa distancia. Al quitar
// `addRequirement(SS, 8)` el array paso de 9 entradas a 1, o sea que **cualquier vecino a distancia
// >= 1 cayo en `[out of cache bounds]` y lanzo**. Y cada lanzamiento construye un `CrashReport`
// completo que consulta el hardware por WMI (oshi/COM): ~3 s de CPU. Diez corridas fueron eso.
//
// EL ARREGLO: se mantiene el radio (la geometria no se toca) y se baja el ESTADO exigido a los
// vecinos de `STRUCTURE_STARTS` a `EMPTY`. Consecuencias, todas buenas:
//   - la region sigue teniendo radio 8 => ningun acceso de vecino se sale del cache
//   - el vecino solo tiene que EXISTIR (EMPTY), no haber calculado sus estructuras
//   - el `ChunkMap` deja de arrastrar 289 chunks hasta SS; basta con crearlos
//   - y los datos que si hacen falta (starts, biomas) ya se sirven del producto/indice
//
// Es la separacion de dos cosas que vanilla metio en un solo campo: **geometria** y **computo**.
//
// Kill switch: -Dorganellium.piramide.ss8=false (default true = vanilla exacto). (x_x)
package team.visceral.organellium.worldgen.piramide;

import java.util.concurrent.atomic.AtomicInteger;

/** Estado y contabilidad del ataque a la piramide. (^o^) */
public final class PiramideSS8 {

    /** true = vanilla exacto (SS exigido a radio 8). false = se exige EMPTY (el radio NO cambia). */
    public static final boolean CANDADO = Boolean.parseBoolean(
            System.getProperty("organellium.piramide.ss8", "true"));

    /** Cuantos requisitos se rebajaron: la PRUEBA de que el mixin hizo trabajo. */
    private static final AtomicInteger REBAJADOS = new AtomicInteger();
    /** Cuantos `addRequirement` se vieron en total (para saber si engancho en el arranque). */
    private static final AtomicInteger VISTOS = new AtomicInteger();

    private PiramideSS8() {
    }

    /**
     * Decide si ESTE requisito se rebaja. Se llama desde el builder en el arranque de la clase
     * `ChunkPyramid`, antes de que exista nada del mod. (o_-)
     */
    public static boolean rebajar(Object status, int radio) {
        VISTOS.incrementAndGet();
        if (CANDADO) {
            return false;
        }
        if (radio != 8) {
            return false;
        }
        if (status != net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS) {
            return false;
        }
        REBAJADOS.incrementAndGet();
        return true;
    }

    public static int rebajados() {
        return REBAJADOS.get();
    }

    public static int vistos() {
        return VISTOS.get();
    }

    public static String resumen() {
        return "candado=" + CANDADO + " (ss8->empty8) vistos=" + VISTOS.get()
                + " rebajados=" + REBAJADOS.get();
    }
}