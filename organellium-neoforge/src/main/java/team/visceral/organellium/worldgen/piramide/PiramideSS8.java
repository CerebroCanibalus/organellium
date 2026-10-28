// [DELTA] (2026-10-28) - Module: neoforge
//
// LA PIRAMIDE, ATACADA: quitar el candado `STRUCTURE_STARTS @ 8` de la cascada.
//
// QUE DICE LA TABLA (verificada en `build/_extract/.../chunk/status/ChunkPyramid.java`, 28/10):
//
//     STRUCTURE_REFERENCES  addRequirement(SS, 8)
//     BIOMES                addRequirement(SS, 8)
//     NOISE                 addRequirement(SS, 8) + BIOMES @1
//     SURFACE               addRequirement(SS, 8) + BIOMES @1
//     CARVERS               addRequirement(SS, 8)
//     FEATURES              addRequirement(SS, 8) + CARVERS @1
//
// **SEIS steps consecutivos exigen el anillo de 17x17 en SS.** No es un requisito de references:
// es el candado de TODA la cascada, y explica de una vez `parallelism=1.00`, el gap de 8,58 s en
// `SS->SR`, que quitar el trabajo de SR fuera NEUTRO (16,2 vs 16,1 s) y que mas hilos no compren.
// La cadena no se solapa POR DISENO: SS de todo el mundo y solo despues el resto.
//
// QUE HACE ESTE MIXIN: si `-Dorganellium.piramide.ss8=false`, se SALTA ese requisito. El step queda
// exigiendo solo a su padre (SR @0 para BIOMES, etc.), o sea **tu propio chunk**. Efecto esperado:
// cada chunk avanza en cuanto termina SU SS, sin esperar 288 vecinos.
//
// QUE SE PIERDE, DECLARADO ANTES DE MEDIR (esto es lo importante):
//   - El **beardifier** de NOISE usa datos de estructuras cercanas para el offset de densidad. Sin
//     el anillo, ese offset puede faltar => el terreno CAMBIA cerca de estructuras.
//   - Si algo pide un vecino en SS que ya no esta agendado, `getChunk` LANCE y la tarea falle:
//     el sintoma es atasco o excepcion, no lentitud.
// Por eso la bandera nace en `true` (vanilla exacto) y esto es un EXPERIMENTO con puerta, no un
// cambio de comportamiento. Y por eso se publica `[piramide]` al arrancar: sin esa linea no se
// podria distinguir "no hace nada" de "no se aplico" (landmine 30, tres veces hoy). (x_x)
package team.visceral.organellium.worldgen.piramide;

import java.util.concurrent.atomic.AtomicInteger;

/** Estado y contabilidad del ataque a la piramide. (^o^) */
public final class PiramideSS8 {

    /** true = vanilla exacto (candado puesto). false = se quitan los `SS @ 8`. */
    public static final boolean CANDADO = Boolean.parseBoolean(
            System.getProperty("organellium.piramide.ss8", "true"));

    /** Cuantos requisitos se saltaron: la PRUEBA de que el mixin hizo trabajo, no solo que aplico. */
    private static final AtomicInteger SALTADOS = new AtomicInteger();
    /** Cuantos `addRequirement` se vieron en total (para saber si engancho en el arranque). */
    private static final AtomicInteger VISTOS = new AtomicInteger();

    private PiramideSS8() {
    }

    /**
     * Decide si ESTE requisito se salta. Se llama desde el builder en el arranque de la clase
     * `ChunkPyramid`, antes de que exista nada del mod. (o_-)
     */
    public static boolean saltar(Object status, int radio) {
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
        SALTADOS.incrementAndGet();
        return true;
    }

    public static int saltados() {
        return SALTADOS.get();
    }

    public static int vistos() {
        return VISTOS.get();
    }

    public static String resumen() {
        return "candado=" + CANDADO + " vistos=" + VISTOS.get() + " saltados=" + SALTADOS.get();
    }
}