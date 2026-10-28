// [DELTA] (2026-10-28) ADR-0024: PUERTA DEL APLICADOR DE CARVERS POR RESOLUTOR DE CELDAS.
//
// QUE SE AFIRMA (dos capas, y las dos importan):
//   1. INVARIANTE: sobre el MISMO mundo sintetico y la MISMA lista de posiciones, el camino nuevo
//      deja los MISMOS bloques, la MISMA mascara de tallado, las MISMAS tres cuentas por seccion y
//      las MISMAS heightmaps que el camino viejo. Se compara bloque a bloque, no "el chunk se ve
//      bien". (o_O)
//   2. LA ESCENA EJERCITA LO DIFICIL: que la igualdad no sea la igualdad de dos caminos que no
//      hicieron nada. El test comprueba que de verdad se tallo, que el material superior se aplico
//      (y que el carver DESPUES lo pisa: la prioridad es "el ultimo gana"), que el agua del acuifero
//      bloquea un tallado posterior, que la lava sale por nivel, que la mascara se marca aunque el
//      bloque no sea reemplazable, y que un duplicado de posicion se salta. (^o^)
//
// POR QUE SE PUEDE PROBAR SIN JUEGO: `CarveApply` solo usa del `CarvingContext` dos cosas:
// `lavaLevel.resolveY(ctx)` (que lee `getMinGenY`) y `topMaterial` (la regla de superficie). Las dos
// se sustituyen por un contexto de verdad con las dos piezas controladas (mismo patron que
// `CarveGpuTest`: config con proveedores CONSTANTES). El acuifero es una implementacion de la
// interfaz, determinista y sin estado. (mu_mu)
//
// La paridad con VANILLA (no con el camino viejo) no se prueba aqui: eso es la corrida en juego.
// (o_-)
package team.visceral.organellium.worldgen.carver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class CarveApplyResolutorTest {

    private static final int MIN_Y = 0;
    private static final int ALTURA = 64;
    /** La hierba: es lo que pone `mutado` a true en el camino viejo. (o_-) */
    private static final int SUPERFICIE = 59;
    /** La tierra: es lo que el material superior reemplaza. (o_-) */
    private static final int TIERRA = 58;
    /** Nivel de lava del carver de prueba. (o_-) */
    private static final int LAVA = 5;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    /**
     * [DELTA] Los bloques de la escena se piden EN METODO, nunca en un campo estatico: los estaticos
     * de la clase corren ANTES de `TestBootstrap.vanilla()` y `Blocks.<clinit>` necesita el arranque
     * de vanilla (medido: `ExceptionInInitializerError` en la primera corrida). (x_x)
     */
    private static BlockState arena() {
        return Blocks.SAND.defaultBlockState();
    }

    private static BlockState agua() {
        return Blocks.WATER.defaultBlockState();
    }

    // ================================================================== escena (o_-)

    /** Config de cuevas con proveedores CONSTANTES: sin alturas reales ni ruido. (mu_mu) */
    private static CaveCarverConfiguration config() {
        return new CaveCarverConfiguration(
                1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)),
                ConstantFloat.of(0.1F),
                VerticalAnchor.absolute(LAVA),
                HolderSet.direct(Blocks.STONE.builtInRegistryHolder(),
                        Blocks.DIRT.builtInRegistryHolder(),
                        Blocks.GRASS_BLOCK.builtInRegistryHolder(),
                        // [DELTA] la ARENA va en el reemplazable A PROPOSITO: es el material que
                        // pone `topMaterial` y en vanilla tambien es reemplazable, asi que existe
                        // un caso real en el que el carver PISA el material superior. Sin esto la
                        // prueba no distinguiria "el ultimo gana" de "el primero gana". (x_x)
                        Blocks.SAND.builtInRegistryHolder()),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(0.0F));
    }

    /** Una seccion vacia de verdad (aire), la misma que crea el chunk. (^-^) */
    private static LevelChunkSection seccionVacia() {
        return new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY,
                Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES), null);
    }

    /**
     * El chunk de prueba: terreno PLANO con una capa de tierra y una de hierba, bedrock en y=0 y un
     * bedrock suelto en (8,50,8) para el caso "no reemplazable". Las heightmaps de worldgen se
     * PRIMAN antes del tallado: asi el test mira lo que de verdad pasa en un chunk a medio generar.
     * (o_O)
     */
    private static ProtoChunk chunk() {
        LevelChunkSection[] secciones = new LevelChunkSection[ALTURA / 16];
        for (int i = 0; i < secciones.length; i++) {
            secciones[i] = seccionVacia();
        }
        ProtoChunk chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, secciones,
                new ProtoChunkTicks<>(), new ProtoChunkTicks<>(),
                LevelHeightAccessor.create(MIN_Y, ALTURA), null, null);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = MIN_Y; y < ALTURA; y++) {
                    seccion(chunk, y).setBlockState(x, y & 15, z, terreno(x, y, z));
                }
            }
        }
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG));
        return chunk;
    }

    private static BlockState terreno(int x, int y, int z) {
        if (y == MIN_Y || (x == 8 && y == 50 && z == 8)) {
            return Blocks.BEDROCK.defaultBlockState();
        }
        if (y < TIERRA) {
            return Blocks.STONE.defaultBlockState();
        }
        if (y == TIERRA) {
            return Blocks.DIRT.defaultBlockState();
        }
        if (y == SUPERFICIE) {
            return Blocks.GRASS_BLOCK.defaultBlockState();
        }
        return Blocks.AIR.defaultBlockState();
    }

    private static LevelChunkSection seccion(ProtoChunk chunk, int y) {
        return chunk.getSection(chunk.getSectionIndex(y));
    }

    /**
     * El acuifero de la prueba: AIRE casi siempre, AGUA en la franja 38..42 y NULL en y=30 (la rama
     * en la que el carver NO escribe aunque la mascara ya este marcada). (o_-)
     */
    private static Aquifer acuifero() {
        return new Aquifer() {
            @Override
            public BlockState computeSubstance(DensityFunction.FunctionContext contexto, double d) {
                int y = contexto.blockY();
                if (y == 30) {
                    return null;
                }
                return y >= 38 && y <= 42 ? agua() : Blocks.AIR.defaultBlockState();
            }

            @Override
            public boolean shouldScheduleFluidUpdate() {
                return true;
            }
        };
    }

    // ================================================================== contexto sintetico (o_o)

    /**
     * El `CarvingContext` de verdad con las DOS piezas que el aplicador usa controladas: el
     * generador solo aporta `getMinY`/`getGenDepth` (el constructor de `WorldGenerationContext`
     * llama a los dos y a nada mas) y `topMaterial` se sustituye por una regla fija: ARENA en las
     * columnas pares, AGUA en las impares (el agua ejercita la marca de post-proceso de la rama del
     * material superior). (^o^)
     */
    private static CarvingContext contexto() {
        // [DELTA] CarvingContext exige un NoiseBasedChunkGenerator (no un ChunkGenerator): se
        // instancia con settings NULL (el constructor solo guarda el Holder y un proveedor
        // perezoso) y se sobrescriben las alturas que el contexto consulta. (o_O)
        NoiseBasedChunkGenerator generador = new NoiseBasedChunkGenerator(null, null) {
            @Override
            public int getMinY() {
                return MIN_Y;
            }

            @Override
            public int getGenDepth() {
                return ALTURA;
            }

            @Override
            public int getSeaLevel() {
                return 63;
            }
        };
        return new CarvingContext(generador, null, LevelHeightAccessor.create(MIN_Y, ALTURA), null,
                null, null) {
            @Override
            public Optional<BlockState> topMaterial(Function<BlockPos, Holder<Biome>> biomas,
                                                    ChunkAccess chunk, BlockPos pos,
                                                    boolean fluido) {
                return Optional.of(((pos.getX() + pos.getZ()) & 1) == 0 ? arena() : agua());
            }
        };
    }

    // ================================================================== la lista de posiciones (^o^)

    /**
     * La escena del test, escrita a mano y EN ESTE ORDEN (el orden ES el contrato):
     * <ul>
     *   <li>(5,5): hierba y DESPUES tierra =&gt; el material superior (arena) tiene que ser PISADO
     *       por el tallado posterior (la prioridad es "el ultimo gana");</li>
     *   <li>(6,7): hierba y DESPUES tierra, columna IMPAR =&gt; el material superior es AGUA, que no
     *       es reemplazable =&gt; el tallado de la tierra NO ocurre (el espejo tiene que verla);</li>
     *   <li>(7,7): la MISMA posicion dos veces =&gt; la mascara salta la segunda;</li>
     *   <li>(8,50): BEDROCK =&gt; no reemplazable: mascara marcada, sin escritura;</li>
     *   <li>(9,30): el acuifero devuelve null =&gt; mascara marcada, sin escritura;</li>
     *   <li>(10,4): LAVA por nivel;</li>
     *   <li>(11,40): AGUA del acuifero;</li>
     *   <li>(14,62): AIRE (no reemplazable) =&gt; mascara marcada, sin escritura;</li>
     *   <li>(12,12) y (13,13): columnas que cruzan fronteras de seccion (15|16 y 31|32).</li>
     * </ul>
     * (o_O)
     */
    private static long[] escena() {
        List<Long> posiciones = new ArrayList<>();
        posiciones.add(BlockPos.asLong(5, SUPERFICIE, 5));
        posiciones.add(BlockPos.asLong(5, TIERRA, 5));
        posiciones.add(BlockPos.asLong(6, SUPERFICIE, 7));
        posiciones.add(BlockPos.asLong(6, TIERRA, 7));
        posiciones.add(BlockPos.asLong(7, SUPERFICIE, 7));
        posiciones.add(BlockPos.asLong(7, SUPERFICIE, 7));
        posiciones.add(BlockPos.asLong(8, 50, 8));
        posiciones.add(BlockPos.asLong(9, 30, 9));
        posiciones.add(BlockPos.asLong(10, 4, 10));
        posiciones.add(BlockPos.asLong(11, 40, 11));
        posiciones.add(BlockPos.asLong(14, 62, 14));
        for (int y = 14; y <= 18; y++) {
            posiciones.add(BlockPos.asLong(12, y, 12));
        }
        for (int y = 30; y <= 33; y++) {
            posiciones.add(BlockPos.asLong(13, y, 13));
        }
        long[] salida = new long[posiciones.size()];
        for (int i = 0; i < salida.length; i++) {
            salida[i] = posiciones.get(i);
        }
        return salida;
    }

    // ================================================================== puertas (mu_mu)

    /**
     * LA PUERTA PRINCIPAL: mismo mundo sintetico, misma lista, dos caminos = mismo resultado en
     * TODO lo que el camino viejo deja escrito: bloques, mascara, cuentas y heightmaps. (^o^)
     */
    @Test
    void elResolutorDejaElMismoMundoQueElCaminoSecuencial() {
        CarverConfiguration cfg = config();
        CarvingContext ctx = contexto();
        Aquifer acuifero = acuifero();
        long[] posiciones = escena();
        Function<BlockPos, Holder<Biome>> biomas = pos -> null;

        ProtoChunk viejo = chunk();
        ProtoChunk nuevo = chunk();
        CarvingMask mascaraVieja = viejo.getOrCreateCarvingMask(GenerationStep.Carving.AIR);
        CarvingMask mascaraNueva = nuevo.getOrCreateCarvingMask(GenerationStep.Carving.AIR);

        boolean talloViejo = conBandera(null, () -> CarveApply.aplicar(posiciones, cfg, ctx, viejo,
                biomas, acuifero, mascaraVieja));
        boolean talloNuevo = conBandera("true", () -> CarveApply.aplicar(posiciones, cfg, ctx, nuevo,
                biomas, acuifero, mascaraNueva));

        assertEquals(talloViejo, talloNuevo, "el valor de retorno de carveEllipsoid");
        assertTrue(talloViejo, "la escena no tallo NADA: la prueba no estaria probando nada (x_x)");

        // 1) BLOQUES: los 65.536 del chunk (16x16x64), sin muestrear. (o_-)
        for (int y = MIN_Y; y < ALTURA; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    assertEquals(viejo.getBlockState(pos), nuevo.getBlockState(pos),
                            "bloque distinto en " + pos);
                }
            }
        }

        // 2) MASCARA: los bits CRUDOS (el BitSet), no una muestra. (o_-)
        assertArrayEquals(mascaraVieja.toArray(), mascaraNueva.toArray(),
                "la mascara de tallado no es la misma");

        // 3) CUENTAS por seccion: las tres de vanilla. (o_-)
        for (int i = 0; i < viejo.getSectionsCount(); i++) {
            LevelChunkSection a = viejo.getSection(i);
            LevelChunkSection b = nuevo.getSection(i);
            String donde = "seccion " + i;
            assertEquals(a.nonEmptyBlockCount, b.nonEmptyBlockCount, donde + ": no vacios");
            assertEquals(a.tickingBlockCount, b.tickingBlockCount, donde + ": tick de bloque");
            assertEquals(a.tickingFluidCount, b.tickingFluidCount, donde + ": tick de fluido");
        }

        // 4) HEIGHTMAPS: las de worldgen, columna a columna (el camino viejo las mantiene en
        //    ProtoChunk.setBlockState y el resolutor las tiene que dejar igual). (o_-)
        int columnas = 0;
        for (Heightmap.Types tipo : EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG)) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    assertEquals(viejo.getHeight(tipo, x, z), nuevo.getHeight(tipo, x, z),
                            tipo + " distinta en (" + x + "," + z + ")");
                    columnas++;
                }
            }
        }
        assertTrue(columnas > 0, "no se comparo ni una columna de heightmap (x_x)");
    }

    /**
     * LA ESCENA EJERCITA LO DIFICIL: sin estas comprobaciones, la igualdad de arriba podria ser la
     * igualdad de dos caminos que no hicieron nada (la trampa de la puerta muerta). (o_O)
     */
    @Test
    void laEscenaEjercitaLaPrioridadElEspejoYLaMascara() {
        CarverConfiguration cfg = config();
        CarvingContext ctx = contexto();
        long[] posiciones = escena();
        ProtoChunk chunk = chunk();
        CarvingMask mascara = chunk.getOrCreateCarvingMask(GenerationStep.Carving.AIR);

        boolean tallo = conBandera("true", () -> CarveApply.aplicar(posiciones, cfg, ctx, chunk,
                pos -> null, acuifero(), mascara));
        assertTrue(tallo, "no tallo nada");

        // (5,5): la arena del material superior fue PISADA por el tallado posterior => AIRE. (x_x)
        assertEquals(Blocks.AIR.defaultBlockState(), chunk.getBlockState(new BlockPos(5, TIERRA, 5)),
                "el carver tiene que pisar el material superior (prioridad: el ULTIMO gana)");
        assertEquals(Blocks.AIR.defaultBlockState(),
                chunk.getBlockState(new BlockPos(5, SUPERFICIE, 5)), "la hierba se tallo");

        // (6,7): el material superior fue AGUA => el tallado posterior NO ocurre (agua no es
        // reemplazable) y el bloque se queda en agua. (x_x)
        assertEquals(agua(), chunk.getBlockState(new BlockPos(6, TIERRA, 7)),
                "el espejo tiene que ver el agua que escribio el material superior");

        // (7,7): la segunda oferta de la MISMA posicion la salta la mascara; el material superior
        // (arena, columna par) se queda porque no hay tallado posterior. (o_-)
        assertEquals(arena(), chunk.getBlockState(new BlockPos(7, TIERRA, 7)),
                "el material superior tiene que quedar (ninguna escritura posterior)");

        // (8,50): bedrock => mascara marcada y bloque INTACTO. (o_-)
        assertTrue(mascara.get(8, 50, 8), "la mascara se marca aunque el bloque no sea reemplazable");
        assertEquals(Blocks.BEDROCK.defaultBlockState(), chunk.getBlockState(new BlockPos(8, 50, 8)),
                "el bedrock no es reemplazable");

        // (9,30): acuifero null => mascara marcada y bloque INTACTO. (o_-)
        assertTrue(mascara.get(9, 30, 9), "la mascara se marca aunque el acuifero devuelva null");
        assertEquals(Blocks.STONE.defaultBlockState(), chunk.getBlockState(new BlockPos(9, 30, 9)),
                "sin sustancia no se escribe");

        // (14,62): aire => mascara marcada y nada que escribir. (o_-)
        assertTrue(mascara.get(14, 62, 14), "la mascara se marca sobre el aire");

        // LAVA por nivel y AGUA del acuifero. (o_-)
        assertEquals(Blocks.LAVA.defaultBlockState(), chunk.getBlockState(new BlockPos(10, 4, 10)),
                "por debajo del nivel de lava se pone LAVA");
        assertEquals(agua(), chunk.getBlockState(new BlockPos(11, 40, 11)),
                "la franja 38..42 del acuifero es agua");

        // Las columnas que cruzan fronteras de seccion se tallaron de verdad. (x_x)
        for (int y = 14; y <= 18; y++) {
            assertTrue(mascara.get(12, y, 12), "mascara en (12," + y + ",12)");
        }
        assertEquals(Blocks.AIR.defaultBlockState(), chunk.getBlockState(new BlockPos(12, 16, 12)),
                "el bloque en la seccion de arriba se tallo");
    }

    /**
     * La GEOMETRIA DE VERDAD del oraculo (CarveGraph) sobre el mismo mundo: es la escena grande, la
     * que hace que la instalacion por secciones toque muchas secciones de golpe. (^o^)
     */
    @Test
    void laCuevaDelOraculoDejaElMismoMundo() {
        CarverConfiguration cfg = config();
        CarvingContext ctx = contexto();
        Aquifer acuifero = acuifero();
        long[] posiciones = CarveGraph.cuevasEnOrden((CaveCarverConfiguration) cfg, 4242L, 0, 0,
                MIN_Y, ALTURA, rng -> 32);
        assertTrue(posiciones.length > 64, "el oraculo no emitio geometria suficiente (x_x)");

        ProtoChunk viejo = chunk();
        ProtoChunk nuevo = chunk();
        CarvingMask mascaraVieja = viejo.getOrCreateCarvingMask(GenerationStep.Carving.AIR);
        CarvingMask mascaraNueva = nuevo.getOrCreateCarvingMask(GenerationStep.Carving.AIR);
        Function<BlockPos, Holder<Biome>> biomas = pos -> null;

        boolean talloViejo = conBandera(null, () -> CarveApply.aplicar(posiciones, cfg, ctx, viejo,
                biomas, acuifero, mascaraVieja));
        boolean talloNuevo = conBandera("true", () -> CarveApply.aplicar(posiciones, cfg, ctx, nuevo,
                biomas, acuifero, mascaraNueva));
        assertEquals(talloViejo, talloNuevo, "el valor de retorno");
        assertTrue(talloViejo, "la cueva no tallo nada (x_x)");

        int distintos = 0;
        for (int y = MIN_Y; y < ALTURA; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (viejo.getBlockState(pos) != nuevo.getBlockState(pos)) {
                        distintos++;
                    }
                }
            }
        }
        assertEquals(0, distintos, "bloques distintos entre los dos caminos");
        assertArrayEquals(mascaraVieja.toArray(), mascaraNueva.toArray(), "mascara distinta");
        for (int i = 0; i < viejo.getSectionsCount(); i++) {
            assertEquals(viejo.getSection(i).nonEmptyBlockCount, nuevo.getSection(i).nonEmptyBlockCount,
                    "cuenta de no vacios en la seccion " + i);
            assertEquals(viejo.getSection(i).tickingFluidCount, nuevo.getSection(i).tickingFluidCount,
                    "cuenta de fluidos con tick en la seccion " + i);
        }
    }

    /**
     * OFF = el camino de siempre y el resolutor NI SE TOCA. Es el kill-switch, y se comprueba por el
     * contador de camino, no por el resultado (el resultado tiene que ser igual por diseno). (o_-)
     */
    @Test
    void conLaBanderaApagadaElResolutorNoSeUsa() {
        long antes = CarveApplyResolutor.CHUNKS.get();
        ProtoChunk chunk = chunk();
        CarvingMask mascara = chunk.getOrCreateCarvingMask(GenerationStep.Carving.AIR);
        boolean tallo = conBandera(null, () -> CarveApply.aplicar(escena(), config(), contexto(),
                chunk, pos -> null, acuifero(), mascara));
        assertTrue(tallo, "el camino viejo tiene que seguir tallando");
        assertEquals(antes, CarveApplyResolutor.CHUNKS.get(),
                "con la bandera apagada el resolutor no puede ejecutarse");
        // Y la bandera se LEE VIGENTE: con ON el contador se mueve en la MISMA JVM. (o_O)
        ProtoChunk otro = chunk();
        conBandera("true", () -> CarveApply.aplicar(escena(), config(), contexto(), otro, pos -> null,
                acuifero(), otro.getOrCreateCarvingMask(GenerationStep.Carving.AIR)));
        assertNotEquals(antes, CarveApplyResolutor.CHUNKS.get(),
                "con la bandera encendida el resolutor tiene que ejecutarse");
    }

    // ================================================================== utilidades (x_x)

    /** Ejecuta el cuerpo con la bandera puesta (o quitada) y la DEJA como estaba. (mu_mu) */
    private static <T> T conBandera(String valor, Supplier<T> cuerpo) {
        String antes = System.getProperty(CarveApplyResolutor.FLAG);
        if (valor == null) {
            System.clearProperty(CarveApplyResolutor.FLAG);
        } else {
            System.setProperty(CarveApplyResolutor.FLAG, valor);
        }
        try {
            return cuerpo.get();
        } finally {
            if (antes == null) {
                System.clearProperty(CarveApplyResolutor.FLAG);
            } else {
                System.setProperty(CarveApplyResolutor.FLAG, antes);
            }
        }
    }
}