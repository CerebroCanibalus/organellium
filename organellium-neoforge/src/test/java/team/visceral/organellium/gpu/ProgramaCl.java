// [DELTA] (2026-11-03) - Module: neoforge
//
// LA ESPERA DE LAS PUERTAS BIT-EXACTAS.
//
// POR QUE EXISTE ESTO. `OrganelliumGpuDfKernels.prepare` NO BLOQUEA (a proposito: con la cache de
// binarios fria un worker de worldgen se quedaba dentro de `clBuildProgram` minutos). Agenda el
// build en `organellium-dfcl-builder` y vuelve. Las tres puertas bit-exactas hacian
// `prepare(compiled)` y en la linea siguiente `evalTree(...)`: si el build todavia no habia
// terminado, `evalTree` devuelve null (el camino de "no listo" que usa el juego para caer a CPU) y
// la puerta se ponia ROJA por una carrera, no por un valor.
//
// MEDIDO el 2026-11-03: `OverworldTreeBitExactTest.endToEndFinalDensityMatchesJavaBitExact` fallo
// con `evalTree null` con el ARBOL SIN TOCAR (`organellium.gpu.aligerar=off`) y paso en cuanto otro
// test del mismo JVM habia construido el mismo programa antes. Es el patron de la landmine 60 (un
// fallo que depende de quien corrio antes) aplicado a una PUERTA, que es lo peor que puede pasar:
// una puerta que miente sobre el terreno.
//
// La cura NO es un `sleep` a ojo: se espera a `listo(compiled)` (que es la condicion real) con un
// plazo largo y un mensaje que dice QUE programa no llego. Si el build falla de verdad, la puerta
// sigue roja. (^o^)
package team.visceral.organellium.gpu;

import static org.junit.jupiter.api.Assertions.assertTrue;

import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels;

final class ProgramaCl {

    private ProgramaCl() {
    }

    /** [DELTA] Espera a que el programa del arbol este construido (o falla con el nombre). (o_-) */
    static void esperar(OrganelliumDfClCompiler.Compiled c) {
        OrganelliumGpuDfKernels.prepare(c);
        long plazo = System.nanoTime() + 180_000_000_000L;
        while (!OrganelliumGpuDfKernels.listo(c) && System.nanoTime() < plazo) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(OrganelliumGpuDfKernels.listo(c),
                "el programa CL del arbol no llego en 180 s (key="
                        + OrganelliumGpuDfKernels.keyOf(c) + ", " + c.kernelSource.length()
                        + " chars): el build asincrono fallo o no arranco");
    }
}
