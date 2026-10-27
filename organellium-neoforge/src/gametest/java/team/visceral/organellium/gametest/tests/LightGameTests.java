// [DELTA] Organellium (2026-10-19) - gametests del sistema de luz RENDER-ONLY.
package team.visceral.organellium.gametest.tests;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import team.visceral.organellium.gametest.util.TestUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Gametests del sistema de luz RENDER-ONLY de Organellium.
 *
 * <p>El sistema de luz propio (campo de irradiancia + lightmap del cielo + DDA por
 * pixel) es EXCLUSIVAMENTE de render: el motor de luz del CPU (el de vanilla) no se
 * toca. Eso es lo que garantiza que (a) el save no cambia, (b) los mods que dependen
 * de la luz del CPU siguen viendo la misma luz y (c) el mundo se ve igual que en
 * vanilla.</p>
 *
 * <p>Estos tests miden la luz del CPU (la de vanilla) DESPUES de que nuestro sistema
 * ha tenido tiempo de correr. Si alguna vez el campo se colara en el mundo, o el
 * motor del CPU se tocara, estos tests se rompen.</p>
 *
 * <p><b>API usada (verificada contra el jar de MC 1.21.1 + NeoForge, no de
 * memoria):</b></p>
 * <ul>
 *   <li>{@code Level.getBrightness(LightLayer, BlockPos)}: default de
 *       {@code BlockAndTintGetter} (NO existe en {@code Level} directamente).</li>
 *   <li>{@code Level.getLightEmission(BlockPos)}: default de {@code BlockGetter}.</li>
 *   <li><b>{@code LevelLightEngine.runLightUpdates()} NO sirve en el server</b>:
 *       NeoForge 1.21.1 usa {@code ThreadedLevelLightEngine}, cuyo
 *       {@code runLightUpdates()} lanza {@code UnsupportedOperationException} por
 *       diseno (la propagacion va en un hilo de trabajo). Por eso estos tests
 *       ESPERAN a que la luz se asiente en vez de forzarla.</li>
 * </ul>
 */
public class LightGameTests {

    /** Emision de la antorcha en vanilla: 14 (nivel de luz de bloque en su celda). */
    private static final int TORCH_EMISSION = 14;

    /** Centro de la escena (coordenadas RELATIVAS a la estructura del gametest). */
    private static final BlockPos SCENE_CENTER = new BlockPos(4, 1, 4);

    /** Radio de la plataforma de piedra (suelo opaco) que sostiene la antorcha. */
    private static final int PLATFORM_RADIUS = 2;

    /** Extension de la region que se instantanea para comprobar que el mundo no cambia. */
    private static final int SNAPSHOT_X = 5;
    private static final int SNAPSHOT_Y = 4;
    private static final int SNAPSHOT_Z = 5;
    private static final BlockPos SNAPSHOT_MIN = new BlockPos(2, 0, 2);

    // =========================================================================
    // 1) La luz de BLOQUE del CPU es la de vanilla.
    // =========================================================================

    /**
     * La luz de bloque de una antorcha es exactamente la de vanilla.
     *
     * <p>Regla de MC: la antorcha EMITE 14 (su propia celda) y cada bloque de
     * distancia resta 1. O sea: celda de la antorcha 14, a 1 bloque 13, a 2
     * bloques 12. (El enunciado original de la tarea decia "14 a distancia 1 y 13
     * a distancia 2"; contando la celda de la antorcha como el primer eslabon de la
     * cadena, esas son las cifras de vanilla. El test comprueba la cadena COMPLETA
     * para que no dependa de como se numeren las distancias.)</p>
     */
    @GameTest
    public static void testGameplayLightIsVanilla(GameTestHelper helper) {
        // Suelo opaco: sin el, la luz de la antorcha se escaparia hacia abajo y las
        // cifras no serian las de vanilla (el aire de abajo tambien recibiria luz).
        buildPlatform(helper);
        helper.setBlock(SCENE_CENTER, Blocks.TORCH);

        helper.succeedWhen(() -> {
            int atSource = blockLight(helper, SCENE_CENTER);
            int at1 = blockLight(helper, SCENE_CENTER.above());
            int at2 = blockLight(helper, SCENE_CENTER.above().above());

            // El motor de luz del server es THREADED: la propagacion va en un hilo de
            // trabajo, asi que al principio los valores siguen a 0. Se espera.
            if (atSource < TORCH_EMISSION || at1 <= 0 || at2 <= 0) {
                throw new GameTestAssertException(
                        "la luz todavia no se ha propagado: " + atSource + "/" + at1 + "/" + at2);
            }

            // Ya se puede juzgar (el framework reintenta en cada tick y, si agota el
            // tiempo, reporta el fallo con este mismo mensaje).
            helper.assertTrue(atSource == TORCH_EMISSION,
                    "la antorcha debe emitir " + TORCH_EMISSION + ", se midio " + atSource);
            helper.assertTrue(at1 == TORCH_EMISSION - 1,
                    "a 1 bloque de distancia debe haber " + (TORCH_EMISSION - 1) + ", se midio " + at1);
            helper.assertTrue(at2 == TORCH_EMISSION - 2,
                    "a 2 bloques de distancia debe haber " + (TORCH_EMISSION - 2) + ", se midio " + at2);

            // La regla de vanilla es "cada bloque resta 1": se comprueba la RELACION,
            // que es lo que importa si algun dia cambia la regla de propagacion.
            helper.assertTrue(atSource - at1 == 1 && at1 - at2 == 1,
                    "la luz debe bajar de 1 en 1 por bloque: " + atSource + "," + at1 + "," + at2);

            // La emision del bloque es 14 por definicion (no depende del motor).
            helper.assertTrue(
                    helper.getLevel().getLightEmission(helper.absolutePos(SCENE_CENTER)) == TORCH_EMISSION,
                    "la emision de la antorcha debe ser " + TORCH_EMISSION);
        });
    }

    // =========================================================================
    // 2) La luz de CIELO de vanilla sigue viva (el lightmap es la autoridad).
    // =========================================================================

    /**
     * La luz de cielo de vanilla sigue viva: en campo abierto da 15 y al poner un
     * techo opaco encima el valor justo debajo baja.
     *
     * <p><b>skyAccess=true es OBLIGATORIO aqui</b>: el framework de gametests, con
     * su valor por defecto (false), mete un techo de {@code BARRIER} sobre la
     * estructura (eso es lo que hace {@code encaseStructure} cuando
     * {@code skyAccess=false}). Con ese techo el cielo dentro del area NO da 15 y la
     * asercion seria falsa por construccion.</p>
     */
    @GameTest(skyAccess = true)
    public static void testSkyLightColumn(GameTestHelper helper) {
        // Celda de cielo abierta, en la parte alta del area de test.
        BlockPos probe = new BlockPos(4, 1, 4);
        // 0 = esperando el cielo abierto, 1 = con el techo puesto, 2 = sin techo.
        int[] stage = {0};

        helper.succeedWhen(() -> {
            int sky = skyLight(helper, probe);

            if (stage[0] == 0) {
                // El cielo abierto tiene que dar 15 (a la espera de que el motor
                // threaded termine de recomputar la columna).
                if (sky < 15) {
                    throw new GameTestAssertException("el cielo abierto todavia no da 15, da " + sky);
                }
                // Techo opaco justo encima: la luz de cielo de debajo tiene que bajar.
                helper.setBlock(probe.above(), Blocks.STONE);
                stage[0] = 1;
                throw new GameTestAssertException("techo puesto, esperando a que el cielo baje");
            }

            if (stage[0] == 1) {
                if (sky >= 15) {
                    throw new GameTestAssertException(
                            "con el techo puesto el cielo todavia no ha bajado, sigue en " + sky);
                }
                // Y no puede ser negativa ni inventada: tiene que seguir siendo un
                // nivel de luz valido de vanilla (0..15).
                helper.assertTrue(sky >= 0 && sky <= 15,
                        "la luz de cielo debe seguir en el rango 0..15, se midio " + sky);
                // Quitar el techo: el cielo de vanilla no puede quedar "gastado".
                helper.setBlock(probe.above(), Blocks.AIR);
                stage[0] = 2;
                throw new GameTestAssertException("techo quitado, esperando a que el cielo vuelva a 15");
            }

            // stage 2: sin techo, el cielo tiene que volver a 15.
            helper.assertTrue(sky == 15,
                    "al quitar el techo la luz de cielo debe volver a 15, se midio " + sky);
        });
    }

    // =========================================================================
    // 3) El campo de irradiancia NO muta el mundo (el save no se toca).
    // =========================================================================

    /**
     * El campo de irradiancia es RENDER-ONLY: despues de que el sistema de luz
     * corra, los estados de bloque alrededor NO han cambiado y el nivel de luz del
     * CPU tampoco.
     *
     * <p>Este es el invariante del "save no se toca": si el campo escribiera en el
     * mundo, el guardado dejaria de ser el de vanilla y los mods que dependen del
     * mundo se romperian.</p>
     */
    @GameTest
    public static void testLightFieldDoesNotMutateWorld(GameTestHelper helper) {
        // Escena con antorcha: sin fuente de luz el sistema no tendria nada que
        // hornear y el test no probaria nada.
        buildPlatform(helper);
        helper.setBlock(SCENE_CENTER, Blocks.TORCH);

        List<BlockPos> cells = snapshotCells();
        List<BlockState> statesBefore = new ArrayList<>();
        List<Integer> lightBefore = new ArrayList<>();
        int[] stage = {0};

        helper.succeedWhen(() -> {
            if (stage[0] == 0) {
                // Espera a que la luz del CPU se asiente (motor threaded): si se
                // instantanea antes, la comparacion "antes/despues" seria falsa.
                if (blockLight(helper, SCENE_CENTER) < TORCH_EMISSION) {
                    throw new GameTestAssertException("la luz todavia no se ha propagado");
                }
                // Instantanea ANTES de que corra el cliente.
                capture(helper, cells, statesBefore, lightBefore);

                // El campo se hornea en el hilo de RENDER del cliente. El barrier de
                // TestUtils fuerza al cliente a procesar lo que le mandamos y el sleep
                // le da tiempo de hornear el campo con la escena nueva.
                TestUtils.clientBarrier();
                TestUtils.sleepForMillis(750);
                TestUtils.clientBarrier();
                stage[0] = 1;
                throw new GameTestAssertException("el cliente corrio; comparando el mundo");
            }

            // Instantanea DESPUES: tiene que ser IDENTICA.
            List<BlockState> statesAfter = new ArrayList<>();
            List<Integer> lightAfter = new ArrayList<>();
            capture(helper, cells, statesAfter, lightAfter);

            for (int i = 0; i < cells.size(); i++) {
                // En vanilla el BlockState es una instancia CANONICA por (bloque,
                // propiedades), asi que equals() compara bloque + propiedades de verdad.
                helper.assertTrue(statesBefore.get(i).equals(statesAfter.get(i)),
                        "el bloque " + cells.get(i) + " cambio: "
                                + statesBefore.get(i) + " -> " + statesAfter.get(i));
            }

            for (int i = 0; i < cells.size(); i++) {
                helper.assertTrue(lightBefore.get(i).equals(lightAfter.get(i)),
                        "la luz de bloque en " + cells.get(i) + " cambio: "
                                + lightBefore.get(i) + " -> " + lightAfter.get(i));
            }

            // Y la luz sigue siendo la de vanilla (invariante del CPU, no del render).
            helper.assertTrue(blockLight(helper, SCENE_CENTER) == TORCH_EMISSION,
                    "la luz de la antorcha debe seguir siendo " + TORCH_EMISSION);
        });
    }

    // =========================================================================
    // 4) La luz del CPU no fluctua con el tiempo.
    // =========================================================================

    /**
     * El nivel de luz del CPU en un punto NO fluctua con el tiempo: se muestrea la
     * misma celda cada 4 ticks durante ~20 ticks y todos los valores deben ser
     * iguales.
     *
     * <p>Sirve contra cualquier regresion que metiese el sistema de luz dentro del
     * motor del CPU (por ejemplo, un "refresco" de luz por frame).</p>
     */
    @GameTest
    public static void testLightLevelStableOverTime(GameTestHelper helper) {
        buildPlatform(helper);
        helper.setBlock(SCENE_CENTER, Blocks.TORCH);

        int[] samples = new int[6];
        int[] taken = {0};
        int[] initial = {-1};

        helper.succeedWhen(() -> {
            if (initial[0] < 0) {
                // Espera a que la luz se asiente antes de empezar a muestrear (si no,
                // la primera muestra seria 0 y el test fallaria sin motivo).
                int value = blockLight(helper, SCENE_CENTER);
                if (value < TORCH_EMISSION) {
                    throw new GameTestAssertException("la luz todavia no se ha propagado: " + value);
                }
                initial[0] = value;
            }

            // Una muestra cada 4 ticks (el runnable se llama en cada tick).
            if (helper.getTick() % 4L == 0L && taken[0] < samples.length) {
                samples[taken[0]++] = blockLight(helper, SCENE_CENTER);
            }

            if (taken[0] < samples.length) {
                throw new GameTestAssertException("muestreando (" + taken[0] + "/" + samples.length + ")");
            }

            // Ya hay muestras suficientes: se juzgan.
            for (int i = 0; i < samples.length; i++) {
                helper.assertTrue(samples[i] == initial[0],
                        "la luz de bloque fluctuo en la muestra " + i + ": inicial=" + initial[0]
                                + " ahora=" + samples[i]);
            }
        });
    }

    // =========================================================================
    // 5) Las entidades NO meten luz en el motor del CPU.
    // =========================================================================

    /**
     * Una entidad (un zombie) NO modifica el nivel de luz del CPU alrededor: nuestro
     * sistema es render-only y las entidades no emiten luz de bloque en vanilla.
     *
     * <p>Se usa {@code spawnWithNoFreeWill} para que el zombie no se mueva: si se
     * moviera, la celda medida podria cambiar por el vacio de la antorcha y la
     * asercion seria fragil.</p>
     */
    @GameTest
    public static void testNoLightForEntitiesFromOurSystem(GameTestHelper helper) {
        buildPlatform(helper);
        helper.setBlock(SCENE_CENTER, Blocks.TORCH);

        // Celda a 2 bloques de la antorcha: es la que va a " contaminar" la entidad.
        BlockPos probe = new BlockPos(6, 1, 4);
        // Zombie al lado de la antorcha (con soporte: la plataforma llega hasta x=6).
        helper.spawnWithNoFreeWill(EntityType.ZOMBIE, probe);

        helper.succeedWhen(() -> {
            int value = blockLight(helper, probe);
            // Espera a que la luz se asiente (el zombie no emite luz, asi que el
            // valor final tiene que ser el de vanilla: 14 - 2 = 12).
            if (value == 0) {
                throw new GameTestAssertException("la luz todavia no se ha propagado: " + value);
            }
            // El valor tiene que seguir siendo el de vanilla (14 - 2 = 12).
            helper.assertTrue(value == TORCH_EMISSION - 2,
                    "la luz a 2 bloques debe ser " + (TORCH_EMISSION - 2) + ", se midio " + value);
            // Y la fuente tampoco se ha movido ni ha cambiado.
            helper.assertTrue(blockLight(helper, SCENE_CENTER) == TORCH_EMISSION,
                    "la luz de la antorcha debe seguir siendo " + TORCH_EMISSION);
        });
    }

    // =========================================================================
    // Utilidades compartidas por los tests.
    // =========================================================================

    /**
     * Plataforma de piedra opaca bajo la antorcha. Sin suelo opaco la luz se
     * escaparia hacia abajo y las cifras de vanilla no serian comparables.
     */
    private static void buildPlatform(GameTestHelper helper) {
        for (int dx = -PLATFORM_RADIUS; dx <= PLATFORM_RADIUS; dx++) {
            for (int dz = -PLATFORM_RADIUS; dz <= PLATFORM_RADIUS; dz++) {
                helper.setBlock(new BlockPos(SCENE_CENTER.getX() + dx, 0, SCENE_CENTER.getZ() + dz), Blocks.STONE);
            }
        }
    }

    /** Luz de BLOQUE (la del CPU, la de vanilla) en una posicion relativa. */
    private static int blockLight(GameTestHelper helper, BlockPos relative) {
        return helper.getLevel().getBrightness(LightLayer.BLOCK, helper.absolutePos(relative));
    }

    /** Luz de CIELO (la del CPU, la de vanilla) en una posicion relativa. */
    private static int skyLight(GameTestHelper helper, BlockPos relative) {
        return helper.getLevel().getBrightness(LightLayer.SKY, helper.absolutePos(relative));
    }

    /** Celdas (relativas) que se instantanean para comprobar que el mundo no cambia. */
    private static List<BlockPos> snapshotCells() {
        List<BlockPos> cells = new ArrayList<>();
        for (int x = 0; x < SNAPSHOT_X; x++) {
            for (int y = 0; y < SNAPSHOT_Y; y++) {
                for (int z = 0; z < SNAPSHOT_Z; z++) {
                    cells.add(new BlockPos(SNAPSHOT_MIN.getX() + x, SNAPSHOT_MIN.getY() + y, SNAPSHOT_MIN.getZ() + z));
                }
            }
        }
        return cells;
    }

    /** Rellena las listas con el estado de bloque y la luz de bloque de cada celda. */
    private static void capture(GameTestHelper helper, List<BlockPos> cells,
                                List<BlockState> states, List<Integer> light) {
        for (BlockPos cell : cells) {
            BlockPos absolute = helper.absolutePos(cell);
            states.add(helper.getLevel().getBlockState(absolute));
            light.add(helper.getLevel().getBrightness(LightLayer.BLOCK, absolute));
        }
    }
}
