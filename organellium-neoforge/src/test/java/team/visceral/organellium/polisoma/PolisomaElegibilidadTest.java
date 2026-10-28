// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: PUERTA DE ELEGIBILIDAD del plan.
//
// POR QUE ESTA BANDERA EXISTE Y NO ES PARANOIA: `OreFeature.canPlaceOre` consume azar en dos casos
// y en los dos el numero de sorteos depende de cuantos bloques se visitan:
//   - `discardChanceOnAirExposure > 0`  =>  un `nextFloat()` por bloque candidato;
//   - un `RuleTest` que no sea `TagMatchTest` (p.ej. `RandomBlockMatchTest`) => azar por bloque.
// En el camino de Polisoma la FORMA la decide la CBRNG, asi que la visita cambia; si el predicado
// consumiera azar, el `RandomSource` compartido del chunk quedaria en otra posicion y se moveria
// el chunk ENTERO, no solo las menas. Por eso esa clase de configs DECLINA y las resuelve el camino
// de siempre. (x_x)
//
// La comprobacion de "esto consume azar" NO se reimplementa: se reusa `OreTagTables.exportable` de
// Ribosoma (el encargo lo pide: no duplicar lo que Ribosoma ya tiene). (mu_mu)
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.RandomBlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class PolisomaElegibilidadTest {

    private static final TagKey<Block> REEMPLAZABLES = TagKey.create(Registries.BLOCK,
            ResourceLocation.fromNamespaceAndPath("minecraft", "stone_ore_replaceables"));

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    private static OreConfiguration config(boolean tagTest, float discard, int size) {
        var target = tagTest
                ? new TagMatchTest(REEMPLAZABLES)
                : new RandomBlockMatchTest(Blocks.STONE, 0.5F);
        return new OreConfiguration(List.of(
                OreConfiguration.target(target, Blocks.DIAMOND_ORE.defaultBlockState())),
                size, discard);
    }

    @Test
    void laMenaNormalEsElegible() {
        // TagMatchTest + discard 0 = la config de casi todas las menas del juego. (o_o)
        assertTrue(PolisomaP0.elegible(config(true, 0.0F, 9)),
                "una mena normal tiene que poder entrar al plan");
    }

    @Test
    void conDescarteNoEsElegible() {
        assertFalse(PolisomaP0.elegible(config(true, 0.3F, 9)),
                "un discard != 0 consume azar por bloque: NO puede entrar");
        assertFalse(PolisomaP0.elegible(config(true, 1.0F, 9)));
    }

    @Test
    void conRuleTestQueConsumeAzarNoEsElegible() {
        assertFalse(PolisomaP0.elegible(config(false, 0.0F, 9)),
                "RandomBlockMatchTest consume nextFloat: NO puede entrar");
    }

    @Test
    void unSizeNoPositivoNoEsElegible() {
        // size 0 haria un `(float) 0` y una vena vacia: que lo decida el camino de siempre. (mu_mu)
        assertFalse(PolisomaP0.elegible(config(true, 0.0F, 0)));
    }

    @Test
    void sinTargetsNoEsElegible() {
        OreConfiguration vacia = new OreConfiguration(List.of(), 9, 0.0F);
        assertFalse(PolisomaP0.elegible(vacia), "sin targets no hay nada que colocar");
    }

    @Test
    void unaConfigNulaNoEsElegible() {
        assertFalse(PolisomaP0.elegible(null), "una config nula no puede entrar al plan");
    }

    @Test
    void conVariosTargetsTagMatchSigueSiendoElegible() {
        // Piedra + deepslate es la otra forma normal de una mena. (o_-)
        OreConfiguration dos = new OreConfiguration(List.of(
                OreConfiguration.target(new TagMatchTest(REEMPLAZABLES),
                        Blocks.DIAMOND_ORE.defaultBlockState()),
                OreConfiguration.target(new TagMatchTest(REEMPLAZABLES),
                        Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState())), 9, 0.0F);
        assertTrue(PolisomaP0.elegible(dos), "dos tags puros siguen siendo elegibles");
    }

    @Test
    void lasBanderasSeLeenVigentes() {
        // Landmine 18: si esto fuera un `static final` horneado, el A/B correria dos veces el
        // mismo brazo. Se conmutan EN CALIENTE. (o_O)
        for (String flag : new String[]{PolisomaFlags.PLAN, PolisomaFlags.SONDA,
                PolisomaFlags.HEIGHTMAP_PAR}) {
            System.clearProperty(flag);
            assertFalse(Boolean.getBoolean(flag), "la bandera " + flag + " debe nacer OFF");
            System.setProperty(flag, "true");
            try {
                assertTrue(Boolean.getBoolean(flag), "la bandera " + flag + " no se lee");
            } finally {
                System.clearProperty(flag);
            }
        }
        System.clearProperty(PolisomaFlags.HEIGHTMAP_PAR);
        assertFalse(PolisomaFlags.heightmapPar());
    }
}