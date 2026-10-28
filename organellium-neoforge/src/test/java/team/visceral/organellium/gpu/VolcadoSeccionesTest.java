// [DELTA] Organellium (2026-10-28) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.ticks.ProtoChunkTicks;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.block.Block;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumNoiseVolcado;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] PUERTA DE G2-bis: <b>el volcado POR SECCIONES da el mismo mundo que el camino actual</b>.
 *
 * <p>QUE SE PRUEBA (y por que asi): el volcado nuevo es una COPIA, no una generacion, asi que la
 * unica pregunta que importa es si los dos caminos dejan el mismo bloque en la misma posicion. Se
 * comparan sobre el MISMO cuadro:
 * <ul>
 *   <li>leyenda A: el camino actual ({@code enSeccion}, un {@code set} por bloque);</li>
 *   <li>leyenda B: el camino nuevo ({@code volcarSeccion}, empaqueta la seccion y la instala).</li>
 * </ul>
 * Y se comparan tres cosas, no una: los 4.096 bloques de cada seccion, las TRES cuentas de vanilla
 * ({@code nonEmptyBlockCount}, {@code tickingBlockCount}, {@code tickingFluidCount}) y la lista de
 * posiciones con fluido (que es lo que el llamador marca para el post-proceso). (o_o)</p>
 *
 * <p>LO QUE NO SE COMPARA, Y POR QUE: el ancho en bits del {@code PalettedContainer} en memoria. Los
 * dos caminos pueden acabar con una representacion distinta (el viejo crece desde 4 bits lineales,
 * el nuevo entra con el ancho de serializacion) y eso NO es un cambio de mundo: vanilla recalcula el
 * ancho al escribir ({@code pack}) y toda lectura pasa por {@code get}. Lo que se guarda y lo que se
 * ve es identico, y es lo que se afirma aqui. (o_O)</p>
 *
 * <p>NO NECESITA GPU: el volcado es CPU pura. El producto de la GPU (secciones ya empaquetadas) se
 * prueba en {@code SeccionEmpaquetadaTest} y en la paridad del residente. (^o^)</p>
 */
class VolcadoSeccionesTest {

    private static final int BX = 32;
    private static final int BY = 32;
    private static final int BZ = 32;

    private static final String FLAG = "organellium.noise.volcado";
    private static final String FLAG_SONDA = "organellium.noise.volcado.probe";

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /**
     * [DELTA] La paleta de la celda del test: 20 estados reales =&gt; 5 bits (paleta de hashmap), que
     * es el caso caro y el que puede romperse (un indice mal empaquetado baraja los bloques).
     *
     * <p>El ORDEN de la lista ES el id (0 = aire ... 19 = hierba corta): el test no puede cambiarlo
     * sin cambiar la escena. (mu_mu)</p>
     */
    private static List<BlockState> estados() {
        List<BlockState> l = new ArrayList<>();
        l.add(Blocks.AIR.defaultBlockState());
        l.add(Blocks.STONE.defaultBlockState());
        l.add(Blocks.WATER.defaultBlockState());
        l.add(Blocks.LAVA.defaultBlockState());
        l.add(Blocks.DIRT.defaultBlockState());
        l.add(Blocks.GRASS_BLOCK.defaultBlockState());
        l.add(Blocks.SAND.defaultBlockState());
        l.add(Blocks.GRAVEL.defaultBlockState());
        l.add(Blocks.DEEPSLATE.defaultBlockState());
        l.add(Blocks.CLAY.defaultBlockState());
        l.add(Blocks.BEDROCK.defaultBlockState());
        l.add(Blocks.ANDESITE.defaultBlockState());
        l.add(Blocks.DIORITE.defaultBlockState());
        l.add(Blocks.GRANITE.defaultBlockState());
        l.add(Blocks.TUFF.defaultBlockState());
        l.add(Blocks.CALCITE.defaultBlockState());
        l.add(Blocks.SNOW_BLOCK.defaultBlockState());
        l.add(Blocks.PACKED_ICE.defaultBlockState());
        l.add(Blocks.SANDSTONE.defaultBlockState());
        l.add(Blocks.SHORT_GRASS.defaultBlockState());
        return l;
    }

    /** [DELTA] La paleta del cuadro en el MISMO orden (el id de la paleta ES el indice). (o_o) */
    private static OrganelliumCoralEscritura.Paleta paleta() {
        OrganelliumCoralEscritura.Paleta p = new OrganelliumCoralEscritura.Paleta();
        for (BlockState e : estados()) {
            p.id(e);
        }
        return p;
    }

    /**
     * [DELTA] La escena: ocho secciones que prueban cada caso que puede romperse.
     * <pre>
     *   (cx=0,cz=0,sy=0) todo piedra                  -> UNIFORME, no aire
     *   (cx=1,cz=0,sy=0) el patron de los 20 id       -> todos los ids, 5 bits de verdad
     *   (cx=0,cz=1,sy=0) agua abajo / aire arriba     -> FLUIDOS (orden de la lista)
     *   (cx=1,cz=1,sy=0) piedra con UNA esquina rara  -> uniforme FALSO (el que enganya)
     *   (cx=0,cz=0,sy=1) todo agua                    -> UNIFORME con fluido y cuenta DOBLE
     *   (cx=1,cz=0,sy=1) aire                         -> AIRE SOBRE AIRE (se saltea)
     *   (cx=0,cz=1,sy=1) lava abajo / aire            -> fluido que NO es agua
     *   (cx=1,cz=1,sy=1) el patron otra vez           -> el orden de secciones no cambia nada (o_O)
     * </pre>
     */
    private static byte[] escena() {
        byte[] ids = new byte[BX * BY * BZ];
        for (int z = 0; z < BZ; z++) {
            for (int y = 0; y < BY; y++) {
                for (int x = 0; x < BX; x++) {
                    int cx = x >> 4;
                    int cz = z >> 4;
                    int sy = y >> 4;
                    int id;
                    if (cx == 0 && cz == 1 && sy == 0) {
                        id = (y & 15) < 8 ? 2 : 0;
                    } else if (cx == 0 && cz == 1 && sy == 1) {
                        id = (y & 15) < 4 ? 3 : 0;
                    } else if (cx == 0 && cz == 0 && sy == 1) {
                        id = 2;
                    } else if (cx == 1 && cz == 0 && sy == 1) {
                        id = 0;
                    } else if (cx == 0 && cz == 0 && sy == 0) {
                        id = 1;
                    } else if (cx == 1 && cz == 1 && sy == 0) {
                        id = (x == 23 && y == 3 && z == 19) ? 7 : 1;
                    } else {
                        id = (x * 7 + y * 3 + z * 5) % 20;
                    }
                    ids[x + BX * (y + BY * z)] = (byte) id;
                }
            }
        }
        return ids;
    }

    /** [DELTA] Una seccion vacia de verdad (aire), la misma que crea el chunk. (^-^) */
    private static LevelChunkSection seccionVacia() {
        return new LevelChunkSection(new PalettedContainer<>(
                Block.BLOCK_STATE_REGISTRY,
                Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES), null);
    }

    /**
     * [DELTA] El chunk de prueba: un {@code ProtoChunk} con las secciones YA puestas.
     *
     * <p>POR QUE asi: el constructor corto de vanilla crea las secciones con el registro de biomas, y
     * un JUnit no tiene {@code Registry<Biome>} real (misma razon que en {@code ProductoTest}). Si las
     * secciones se pasan hechas, el registro no se toca y el chunk sigue siendo el de verdad: el
     * volcado no lee biomas. (o_O)</p>
     */
    private static ProtoChunk chunk(ChunkPos pos, int minY, int altura) {
        LevelChunkSection[] secciones = new LevelChunkSection[altura / 16];
        for (int i = 0; i < secciones.length; i++) {
            secciones[i] = seccionVacia();
        }
        return new ProtoChunk(pos, UpgradeData.EMPTY, secciones, new ProtoChunkTicks<Block>(),
                new ProtoChunkTicks<Fluid>(), LevelHeightAccessor.create(minY, altura), null, null);
    }

    /** [DELTA] Ejecuta el cuerpo con la bandera puesta, y la DEJA como estaba pase lo que pase. (mu_mu) */
    private static <T> T conFlag(String clave, String valor, Supplier<T> cuerpo) {
        String antes = System.getProperty(clave);
        if (valor == null) {
            System.clearProperty(clave);
        } else {
            System.setProperty(clave, valor);
        }
        try {
            return cuerpo.get();
        } finally {
            if (antes == null) {
                System.clearProperty(clave);
            } else {
                System.setProperty(clave, antes);
            }
        }
    }

    /**
     * [DELTA] LA PUERTA PRINCIPAL: seccion por seccion, los dos caminos dejan el MISMO mundo.
     *
     * <p>Se comparan los 4.096 bloques, las tres cuentas y la lista de fluidos de las OCHO secciones
     * del cuadro, recorridas de abajo arriba igual que el camino nuevo (el orden de secciones es
     * parte del contrato: una seccion con las coordenadas cruzadas solo falla lejos de la diagonal).
     * (^o^)</p>
     */
    @Test
    void elVolcadoPorSeccionesDejaElMismoMundo() {
        OrganelliumCoralEscritura.Paleta paleta = paleta();
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, 0, 0, BX, BY, BZ, paleta, escena());

        int secciones = 0;
        for (int ySeccion = 0; ySeccion < BY; ySeccion += 16) {
            for (int zBase = 0; zBase < BZ; zBase += 16) {
                for (int xBase = 0; xBase < BX; xBase += 16) {
                    String donde = "seccion(xBase=" + xBase + ",y=" + ySeccion + ",zBase=" + zBase
                            + ")";
                    LevelChunkSection vieja = seccionVacia();
                    LevelChunkSection nueva = seccionVacia();
                    List<BlockPos> fluidosViejos = new ArrayList<>();
                    List<BlockPos> fluidosNuevos = new ArrayList<>();
                    OrganelliumCoralEscritura.enSeccion(cuadro, vieja, xBase, ySeccion, zBase,
                            fluidosViejos);
                    OrganelliumNoiseVolcado.volcarSeccion(cuadro, nueva, xBase, ySeccion, zBase,
                            fluidosNuevos);

                    assertEquals(0, bloquesDistintos(vieja, nueva), donde + ": bloques distintos");
                    assertEquals(noAire(vieja), noAire(nueva), donde + ": cuenta de no-aire");
                    assertEquals(tickBloque(vieja), tickBloque(nueva),
                            donde + ": cuenta de bloques con tick aleatorio");
                    assertEquals(tickFluido(vieja), tickFluido(nueva),
                            donde + ": cuenta de fluidos con tick aleatorio");
                    assertEquals(fluidosViejos, fluidosNuevos,
                            donde + ": posiciones con fluido (mismo orden)");
                    secciones++;
                }
            }
        }
        assertEquals(8, secciones, "un cuadro de 32x32x32 tiene 8 secciones");
    }

    /**
     * [DELTA] Las cuentas del camino nuevo tienen que ser LAS DE VANILLA, no una formula parecida.
     *
     * <p>Se leen las cuentas que dejo el volcado, se pide a vanilla que las recalcule
     * ({@code recalcBlockCounts}) sobre el contenedor ya instalado y tienen que salir los mismos
     * numeros. Es el unico juez valido del "dos veces por el agua" y del tick aleatorio. (x_x)</p>
     */
    @Test
    void lasCuentasSonLasDeVanilla() {
        OrganelliumCoralEscritura.Paleta paleta = paleta();
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, 0, 0, BX, BY, BZ, paleta, escena());
        for (int ySeccion = 0; ySeccion < BY; ySeccion += 16) {
            for (int zBase = 0; zBase < BZ; zBase += 16) {
                for (int xBase = 0; xBase < BX; xBase += 16) {
                    LevelChunkSection nueva = seccionVacia();
                    OrganelliumNoiseVolcado.volcarSeccion(cuadro, nueva, xBase, ySeccion, zBase,
                            null);
                    int noAireAntes = noAire(nueva);
                    int tickAntes = tickBloque(nueva);
                    int tickFluidoAntes = tickFluido(nueva);
                    nueva.recalcBlockCounts();
                    String donde = "seccion(xBase=" + xBase + ",y=" + ySeccion + ",zBase=" + zBase
                            + ")";
                    assertEquals(noAireAntes, noAire(nueva), donde + ": no-aire vs vanilla");
                    assertEquals(tickAntes, tickBloque(nueva), donde + ": tick de bloque vs vanilla");
                    assertEquals(tickFluidoAntes, tickFluido(nueva),
                            donde + ": tick de fluido vs vanilla");
                }
            }
        }
    }

    /**
     * [DELTA] EL CHUNK ENTERO con la bandera: OFF es el camino de siempre y ON deja lo mismo.
     *
     * <p>Aqui se prueba ademas la propiedad que hace util la bandera: OFF devuelve EXACTAMENTE la
     * llamada vieja (se compara contra {@code OrganelliumCoralEscritura.volcar} a pelo) y ON llega al
     * mismo chunk. (o_o)</p>
     */
    @Test
    void elChunkEnteroQuedaIgualPorLosDosCaminos() {
        OrganelliumCoralEscritura.Paleta paleta = paleta();
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, 0, 0, BX, BY, BZ, paleta, escena());
        ChunkPos pos = new ChunkPos(0, 0);

        ProtoChunk apagado = chunk(pos, 0, BY);
        ProtoChunk encendido = chunk(pos, 0, BY);
        ProtoChunk referencia = chunk(pos, 0, BY);

        List<BlockPos> fApagado = conFlag(FLAG, "false",
                () -> OrganelliumNoiseVolcado.volcar(cuadro, apagado));
        List<BlockPos> fEncendido = conFlag(FLAG, "true",
                () -> OrganelliumNoiseVolcado.volcar(cuadro, encendido));
        List<BlockPos> fReferencia = OrganelliumCoralEscritura.volcar(cuadro, referencia);

        assertEquals(fReferencia, fApagado, "con la bandera OFF el volcado es el de siempre");
        assertEquals(fReferencia, fEncendido, "con la bandera ON los fluidos son los mismos");

        int malos = 0;
        for (int s = 0; s < referencia.getSectionsCount(); s++) {
            LevelChunkSection a = referencia.getSection(s);
            LevelChunkSection b = encendido.getSection(s);
            malos += bloquesDistintos(a, b);
            assertEquals(noAire(a), noAire(b), "seccion " + s + ": cuenta de no-aire del chunk");
            assertEquals(tickBloque(a), tickBloque(b),
                    "seccion " + s + ": cuenta de tick de bloque del chunk");
            assertEquals(tickFluido(a), tickFluido(b),
                    "seccion " + s + ": cuenta de tick de fluido del chunk");
        }
        assertEquals(0, malos, malos + " bloques del chunk no son los mismos");
        // [DELTA] OJO: el volcado NO marca el chunk (`setUnsaved`), y no debe hacerlo: eso es del
        // LLAMADOR (`servir` lo hace justo despues). El unico camino que lo marca por dentro es el
        // empaquetado (`volcarEmpaquetado`), y es redundante con el llamador, no un contrato. (o_o)
        assertTrue(apagado.isUnsaved() == referencia.isUnsaved(),
                "los dos caminos tienen que coincidir en si el chunk queda marcado");
    }

    /** [DELTA] La bandera se lee EN CADA LLAMADA (no horneada al cargar la clase); la sonda tambien. (^-^) */
    @Test
    void laBanderaYLaSondaSeLeenEnCadaLlamada() {
        OrganelliumCoralEscritura.Paleta paleta = paleta();
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, 0, 0, BX, BY, BZ, paleta, escena());
        long chunksAntes = OrganelliumNoiseVolcado.CHUNKS.get();
        ChunkPos pos = new ChunkPos(0, 0);

        conFlag(FLAG_SONDA, null, () -> {
            conFlag(FLAG, "false", () -> OrganelliumNoiseVolcado.volcar(cuadro, chunk(pos, 0, BY)));
            assertEquals(chunksAntes, OrganelliumNoiseVolcado.CHUNKS.get(),
                    "con la sonda apagada el camino nuevo no cuenta NADA (L5)");
            conFlag(FLAG, "true", () -> OrganelliumNoiseVolcado.volcar(cuadro, chunk(pos, 0, BY)));
            assertEquals(chunksAntes, OrganelliumNoiseVolcado.CHUNKS.get(),
                    "sin la sonda, el volcado nuevo tampoco escribe contadores");
            return null;
        });

        conFlag(FLAG_SONDA, "true", () -> {
            conFlag(FLAG, "true", () -> OrganelliumNoiseVolcado.volcar(cuadro, chunk(pos, 0, BY)));
            assertEquals(chunksAntes + 1, OrganelliumNoiseVolcado.CHUNKS.get(),
                    "con la sonda encendida y el volcado nuevo, se cuenta UN chunk");
            assertTrue(OrganelliumNoiseVolcado.SECCIONES.get() > 0,
                    "la sonda tiene que contar secciones instaladas");
            assertTrue(OrganelliumNoiseVolcado.BLOQUES.get() > 0,
                    "la sonda tiene que contar bloques volcados");
            return null;
        });
    }

    /**
     * [DELTA] LA SECCION A MEDIAS: si el cuadro no cubre la seccion entera, el camino nuevo DELEGA en
     * el viejo, porque instalar la seccion completa borraria lo que hay FUERA del cuadro (el camino
     * actual lo deja intacto). Se prueba con un cuadro desplazado (startY=8, 24 de alto) y con las
     * secciones del chunk ya llenas de grava: si la delegacion faltara, la grava desapareceria. (mu_mu)
     */
    @Test
    void laSeccionAMediasDelegaYQuedaIdentica() {
        int altura = 24;
        OrganelliumCoralEscritura.Paleta paleta = paleta();
        byte[] ids = new byte[BX * altura * BZ];
        for (int z = 0; z < BZ; z++) {
            for (int y = 0; y < altura; y++) {
                for (int x = 0; x < BX; x++) {
                    ids[x + BX * (y + altura * z)] = (byte) (y < 8 ? 1 : (y < 14 ? 4 : 0));
                }
            }
        }
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, 8, 0, BX, altura, BZ, paleta, ids);

        ChunkPos pos = new ChunkPos(0, 0);
        ProtoChunk apagado = chunk(pos, 0, 48);
        ProtoChunk encendido = chunk(pos, 0, 48);
        for (ProtoChunk c : List.of(apagado, encendido)) {
            for (int s = 0; s < c.getSectionsCount(); s++) {
                LevelChunkSection seccion = c.getSection(s);
                for (int i = 0; i < 4096; i++) {
                    seccion.setBlockState(i & 15, i >> 8, (i >> 4) & 15,
                            Blocks.GRAVEL.defaultBlockState());
                }
                seccion.recalcBlockCounts();
            }
        }

        OrganelliumCoralEscritura.volcar(cuadro, apagado);
        conFlag(FLAG, "true", () -> OrganelliumNoiseVolcado.volcar(cuadro, encendido));

        int malos = 0;
        for (int s = 0; s < apagado.getSectionsCount(); s++) {
            LevelChunkSection a = apagado.getSection(s);
            LevelChunkSection b = encendido.getSection(s);
            malos += bloquesDistintos(a, b);
            assertEquals(noAire(a), noAire(b),
                    "seccion " + s + ": cuenta de no-aire con el cuadro desplazado");
        }
        assertEquals(0, malos, malos + " bloques distintos con el cuadro desplazado");
    }

    // [DELTA] Las tres cuentas de la seccion, leidas por su campo (AT de la casa). (o_o)
    private static int noAire(LevelChunkSection s) {
        return s.nonEmptyBlockCount;
    }

    private static int tickBloque(LevelChunkSection s) {
        return s.tickingBlockCount;
    }

    private static int tickFluido(LevelChunkSection s) {
        return s.tickingFluidCount;
    }

    /** [DELTA] Cuantos de los 4.096 bloques no coinciden entre dos secciones. (x_x) */
    private static int bloquesDistintos(LevelChunkSection a, LevelChunkSection b) {
        int malos = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (a.getBlockState(x, y, z) != b.getBlockState(x, y, z)) {
                        malos++;
                    }
                }
            }
        }
        return malos;
    }
}