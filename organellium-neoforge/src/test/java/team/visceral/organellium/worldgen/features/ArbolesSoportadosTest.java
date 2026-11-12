// [DELTA] (2026-11-11) - Module: neoforge
//
// LA PUERTA DE "QUE ARBOLES VAN A LA GPU" (landmine 101). El camino GPU solo reproduce el algoritmo
// de vanilla de `StraightTrunkPlacer` + {Blob, Spruce, Pine}. Todo lo demas lo dibuja vanilla entero,
// y eso lo tiene que saber el PREDICTOR antes de pedir el lote: si se entera despues, el chunk paga
// las dos vias (MEDIDO: 60,5 -> 43,7 ch/s).
//
// Esta puerta mide la REGLA con placers sueltos (sin mundo, sin config, sin RNG): si alguien anade un
// planificador al port, tiene que venir aqui; si alguien mete uno sin portarlo, se cae. (^o^)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.level.levelgen.feature.foliageplacers.AcaciaFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.BlobFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.DarkOakFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FancyFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.PineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.ForkingTrunkPlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.StraightTrunkPlacer;
import org.junit.jupiter.api.Test;

class ArbolesSoportadosTest {

    // [DELTA] (2026-11-11) `TrunkPlacer.<clinit>` inicializa su `Codec` y ese toca los registros:
    // sin el arranque de vanilla el test no llega ni a construir un placer (el sintoma es
    // `ExceptionInInitializerError`). Va en un bloque estatico ANTES de los campos, que se
    // inicializan en orden textual. (x_x)
    static {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static final StraightTrunkPlacer RECTO = new StraightTrunkPlacer(4, 2, 0);
    private static final ForkingTrunkPlacer HORQUILLA = new ForkingTrunkPlacer(5, 2, 2);
    private static final BlobFoliagePlacer BLOB =
            new BlobFoliagePlacer(ConstantInt.of(2), ConstantInt.of(0), 3);

    @Test
    void losTresPortadosConTroncoRectoSonSoportados() {
        assertTrue(ArbolesConector.soportado(RECTO, BLOB), "roble/abedul (Blob) tiene que ir a la GPU");
        assertTrue(ArbolesConector.soportado(RECTO,
                        new SpruceFoliagePlacer(ConstantInt.of(1), ConstantInt.of(0), ConstantInt.of(2))),
                "abeto (Spruce) tiene que ir a la GPU");
        assertTrue(ArbolesConector.soportado(RECTO,
                        new PineFoliagePlacer(ConstantInt.of(1), ConstantInt.of(0), ConstantInt.of(0))),
                "pino (Pine) tiene que ir a la GPU");
    }

    @Test
    void cualquierOtraCopaQuedaFuera() {
        assertFalse(ArbolesConector.soportado(RECTO,
                        new AcaciaFoliagePlacer(ConstantInt.of(2), ConstantInt.of(0))),
                "acacia no esta portada: la tiene que dibujar vanilla");
        assertFalse(ArbolesConector.soportado(RECTO,
                        new DarkOakFoliagePlacer(ConstantInt.of(1), ConstantInt.of(0))),
                "roble oscuro no esta portado");
        assertFalse(ArbolesConector.soportado(RECTO,
                        new FancyFoliagePlacer(ConstantInt.of(2), ConstantInt.of(0), 4)),
                "roble grande no esta portado");
        // OJO: `FancyFoliagePlacer` y `BushFoliagePlacer` HEREDAN de `BlobFoliagePlacer`. Si la regla
        // usara `instanceof`, los dos se colarian y saldrian con la forma del roble normal. (x_x)
        assertFalse(ArbolesConector.soportado(RECTO,
                        new net.minecraft.world.level.levelgen.feature.foliageplacers.BushFoliagePlacer(
                                ConstantInt.of(1), ConstantInt.of(0), 1)),
                "el arbusto hereda de Blob pero no es Blob: no puede colarse");
    }

    @Test
    void cualquierOtroTroncoQuedaFuera() {
        assertFalse(ArbolesConector.soportado(HORQUILLA, BLOB),
                "acacia usa ForkingTrunkPlacer: aunque la copa fuera Blob, no esta portado");
    }
}
