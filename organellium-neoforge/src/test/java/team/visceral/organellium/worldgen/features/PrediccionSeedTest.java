// [DELTA] (2026-10-28) - Module: neoforge
//
// LA PUERTA DE LA PREDICCION: que el RNG se reconstruya EXACTO.
//
// Todo el diseno de la ventana depende de una sola afirmacion: dado (semilla de decoracion, indice,
// paso) se puede reconstruir el MISMO estado de RNG que tiene vanilla justo antes de colocar una
// PlacedFeature. Si esto no fuera exacto, la prediccion daria posiciones plausibles y falsas — que es
// el peor fallo posible (landmine 5). Por eso se prueba aqui, con el codigo de verdad, no con una
// copia de la formula.
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.junit.jupiter.api.Test;

class PrediccionSeedTest {

    /** `setDecorationSeed` resiembra con la semilla del nivel: el estado inicial del RNG da igual. (o_-) */
    @Test
    void laSemillaDeDecoracionNoDependeDelEstadoInicial() {
        WorldgenRandom a = new WorldgenRandom(new XoroshiroRandomSource(987654321L));
        WorldgenRandom b = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decoA = a.setDecorationSeed(424242L, -128, 256);
        long decoB = b.setDecorationSeed(424242L, -128, 256);
        assertEquals(decoA, decoB, "la decoracion debe ser funcion de (semilla, x, z)");
    }

    /** `setFeatureSeed(d, i, k)` resiembra: un RNG recien creado con el mismo seed da lo mismo. (^o^) */
    @Test
    void laSemillaDeFeatureSeReconstruyeIgualQueVanilla() {
        WorldgenRandom vanilla = new WorldgenRandom(new XoroshiroRandomSource(987654321L));
        long deco = vanilla.setDecorationSeed(424242L, -128, 256);
        vanilla.setFeatureSeed(deco, 7, 9);

        WorldgenRandom nuestro = new WorldgenRandom(new XoroshiroRandomSource(0L));
        nuestro.setFeatureSeed(deco, 7, 9);

        for (int i = 0; i < 32; i++) {
            assertEquals(vanilla.nextLong(), nuestro.nextLong(), "nextLong " + i);
            assertEquals(vanilla.nextInt(), nuestro.nextInt(), "nextInt " + i);
        }
    }

    /** Y que dos features distintas NO se contaminan: cada una resiembra desde cero. (mu_mu) */
    @Test
    void dosFeaturesNoSeContaminanEntreSi() {
        WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long deco = rng.setDecorationSeed(424242L, 64, -64);

        rng.setFeatureSeed(deco, 3, 5);
        long primero = rng.nextLong();

        // Se gasta el RNG como lo haria una feature entera...
        for (int i = 0; i < 500; i++) {
            rng.nextLong();
        }

        // ...y la siguiente feature vuelve a empezar en el mismo sitio.
        rng.setFeatureSeed(deco, 3, 5);
        assertEquals(primero, rng.nextLong(), "setFeatureSeed debe resiembrar");
    }
}
