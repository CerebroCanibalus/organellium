// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL EXTRACTOR: del almacen al chunk sin perder ni transponer nada.
//
// Lo que se prueba aqui y no en un mundo (porque en un mundo el fallo se ve como "cuevas donde
// habia montanas" y nadie sabe por que):
//   1. el patron llega INTACTO bloque a bloque (el reindexado 32^3 -> 16^3 es la trampa)
//   2. las 8 subsecciones no se mezclan entre si
//   3. una seccion vacia no inventa bloques
//   4. el ancho en bits es el que vanilla espera al serializar (si no, el chunk se corrompe)
//   5. el destino se SOBRESCRIBE entero (no solo lo no-aire) (o_O)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

class ExtractorTest {

    // OJO: NADA de campos `static` que toquen `Blocks`. El `<clinit>` de la clase corre ANTES del
    // `@BeforeAll`, asi que `Blocks` se inicializaria sin bootstrap => `BuiltInRegistries` revienta
    // y queda envenenado para TODO el JVM (el siguiente test recibe NoClassDefFoundError). (x_x)
    private static BlockState[] cinco() {
        return new BlockState[] {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
        };
    }

    @BeforeAll
    static void arrancarVanilla() {
        // El registro de blockstates lo llena TestBootstrap (sin FML queda vacio y getId da -1).
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static PalettedContainer<BlockState> contenedor() {
        return new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
    }

    private static long voxel(BlockState e) {
        return Voxel.de(PaletaLod.id(e), 0, 0);
    }

    /** El patron llega bloque a bloque. Si el reindexado esta mal, esto lo dice en el primer voxel. (x_x) */
    @Test
    void elPatronLlegaIntacto() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    int k = ((x >> 2) + (y >> 2) + (z >> 2)) % cinco().length;
                    s.poner(x, y, z, voxel(cinco()[k]));
                }
            }
        }

        PalettedContainer<BlockState> c = contenedor();
        Extractor.extraer(s, 0, 0, 0, c);

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int k = ((x >> 2) + (y >> 2) + (z >> 2)) % cinco().length;
                    assertSame(cinco()[k], c.get(x, y, z),
                            "bloque en (" + x + "," + y + "," + z + ")");
                }
            }
        }
    }

    /** Las 8 subsecciones (2x2x2) no se mezclan: cada una con su bloque y sin rastro de las otras. (o_O) */
    @Test
    void lasOchoSubseccionesNoSeMezclan() {
        BlockState[] ocho = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.COBBLESTONE.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
        };

        LodSeccion s = new LodSeccion(0, 0, 0, 0);

        for (int sy = 0; sy < Extractor.SECCIONES_POR_LADO; sy++) {
            for (int sz = 0; sz < Extractor.SECCIONES_POR_LADO; sz++) {
                for (int sx = 0; sx < Extractor.SECCIONES_POR_LADO; sx++) {
                    BlockState e = ocho[(sy << 2) | (sz << 1) | sx];
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                s.poner(sx * 16 + x, sy * 16 + y, sz * 16 + z, voxel(e));
                            }
                        }
                    }
                }
            }
        }

        for (int sy = 0; sy < Extractor.SECCIONES_POR_LADO; sy++) {
            for (int sz = 0; sz < Extractor.SECCIONES_POR_LADO; sz++) {
                for (int sx = 0; sx < Extractor.SECCIONES_POR_LADO; sx++) {
                    BlockState esperado = ocho[(sy << 2) | (sz << 1) | sx];
                    PalettedContainer<BlockState> c = contenedor();
                    Extractor.extraer(s, sx, sy, sz, c);

                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                assertSame(esperado, c.get(x, y, z),
                                        "subseccion (" + sx + "," + sy + "," + sz + ") en ("
                                                + x + "," + y + "," + z + ")");
                            }
                        }
                    }
                }
            }
        }
    }

    /** Una seccion vacia no inventa bloques: todo aire y paleta de valor unico. (o_-) */
    @Test
    void unaSeccionVaciaNoInventaBloques() {
        PalettedContainer<BlockState> c = contenedor();
        Extractor.extraer(new LodSeccion(0, 0, 0, 0), 1, 1, 1, c);

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertTrue(c.get(x, y, z).isAir(), "no es aire en (" + x + "," + y + "," + z + ")");
                }
            }
        }
        assertEquals(0, c.data.configuration().bits(), "todo aire = paleta de valor unico (0 bits)");
    }

    /**
     * El ancho en bits es el que vanilla SERIALIZA, no el minimo. Valores fijados a mano (no
     * calculados con la misma llamada que usa el codigo) para que el test no sea tautologico. (x_x)
     */
    @Test
    void elAnchoEnBitsEsElQueVanillaEspera() {
        int[][] casos = {
            {1, 0},   // un solo estado -> SINGLE_VALUE (0 bits)
            {2, 4},   // 2..16 -> LINEAR (4 bits)
            {5, 4},
            {17, 5},  // 17+ -> HASHMAP (5 bits y subiendo)
        };

        for (int[] caso : casos) {
            int distintos = caso[0];
            int bitsEsperados = caso[1];

            LodSeccion s = new LodSeccion(0, 0, 0, 0);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int k = (x + y * 16 + z * 256) % distintos;
                        s.poner(x, y, z, voxel(estadoPorIndice(k)));
                    }
                }
            }

            PalettedContainer<BlockState> c = contenedor();
            Extractor.extraer(s, 0, 0, 0, c);

            assertEquals(bitsEsperados, c.data.configuration().bits(),
                    "con " + distintos + " estados distintos");
        }
    }

    /** El destino se sobrescribe ENTERO: si el extractor solo escribiera lo no-aire, quedaria basura. (o_O) */
    @Test
    void sobrescribeElDestinoEntero() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    s.poner(x, y, z, voxel(Blocks.STONE.defaultBlockState()));
                }
            }
        }

        PalettedContainer<BlockState> c = contenedor();
        // Basura previa: todo grava.
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    c.set(x, y, z, Blocks.GRAVEL.defaultBlockState());
                }
            }
        }

        Extractor.extraer(s, 0, 0, 0, c);

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertSame(Blocks.STONE.defaultBlockState(), c.get(x, y, z),
                            "no se sobrescribio (" + x + "," + y + "," + z + ")");
                }
            }
        }
    }

    /** 17 estados distintos para el caso HASHMAP. (o_-) */
    private static BlockState estadoPorIndice(int k) {
        BlockState[] base = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.COBBLESTONE.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.CLAY.defaultBlockState(),
            Blocks.TERRACOTTA.defaultBlockState(),
            Blocks.OAK_PLANKS.defaultBlockState(),
            Blocks.SPRUCE_PLANKS.defaultBlockState(),
            Blocks.BIRCH_PLANKS.defaultBlockState(),
            Blocks.NETHERRACK.defaultBlockState(),
            Blocks.END_STONE.defaultBlockState(),
        };
        return base[k % base.length];
    }
}
