// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.BlockPos;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.ChunkEvent;

/**
 * [DELTA] EL VIGILANTE DEL TOPE: un invariante de vanilla que <b>no depende del coral</b>.
 *
 * <p>POR QUE EXISTE (hipotesis del General, 2026-10-26): llevamos el dia entero dentro del coral y
 * eso sesga. Si el fallo esta FUERA (los mixins de worldgen que tocan el camino de VANILLA:
 * {@code fill.vector}, {@code aquifer.highair}, {@code fill.cellbounds}, {@code fill.lerp3hoist}),
 * cualquier arreglo dentro del coral no lo va a mover. Este vigilante lo decide con un numero.
 *
 * <p>EL INVARIANTE: en el overworld normal, por encima de y=300 <b>no hay nada solido</b>. El
 * {@code slide} del {@code postProcess} fuerza el techo a {@code topValue = -0,078125} (aire) y
 * ningun terreno legitimo llega ahi. Si aparece un bloque no-aire por encima de 300, es un bug, y
 * el vigilante dice EN QUE CHUNK y A QUE ALTURA.
 *
 * <p>Se engancha a {@code ChunkEvent.Load}: da igual si el chunk lo escribio el coral o vanilla.
 * Gateado por {@code organellium.gpu.profiling} (el unico flag que se ha verificado que llega al
 * JVM del juego). (o_O)
 */
@EventBusSubscriber(modid = team.visceral.organellium.Organellium.MODID,
        bus = EventBusSubscriber.Bus.GAME)
public final class VigilanteTope {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El unico flag verificado que llega al JVM del juego. */
    private static final boolean ON = Boolean.getBoolean("organellium.gpu.profiling");

    /** Tope de chunks escaneados: el sondeo no puede costar mas que el juego. */
    private static final int TOPE_CHUNKS = 600;

    private static final java.util.concurrent.atomic.AtomicInteger VISTOS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger CON_BLOQUE =
            new java.util.concurrent.atomic.AtomicInteger();

    private VigilanteTope() {
    }

    @SubscribeEvent
    public static void alCargar(ChunkEvent.Load e) {
        if (!ON) {
            return;
        }
        if (VISTOS.incrementAndGet() > TOPE_CHUNKS) {
            return;
        }
        try {
            var c = e.getChunk();
            int malos = 0;
            int maxY = Integer.MIN_VALUE;
            int mx = 0;
            int mz = 0;
            int minX = c.getPos().getMinBlockX();
            int minZ = c.getPos().getMinBlockZ();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    for (int y = 300; y < 320; y++) {
                        if (!c.getBlockState(new BlockPos(minX + x, y, minZ + z)).isAir()) {
                            malos++;
                            if (y > maxY) {
                                maxY = y;
                                mx = minX + x;
                                mz = minZ + z;
                            }
                        }
                    }
                }
            }
            if (malos > 0) {
                CON_BLOQUE.incrementAndGet();
                LOGGER.warn("[W-GPU tope] chunk({},{}) TIENE {} bloques sobre y=300, maxY={}"
                                + " en ({},{}) [vistos={} conBloque={}]",
                        c.getPos().x, c.getPos().z, malos, maxY, mx, mz,
                        VISTOS.get(), CON_BLOQUE.get());
            } else if (VISTOS.get() % 100 == 0) {
                LOGGER.info("[W-GPU tope] {} chunks escaneados, {} con bloque sobre y=300",
                        VISTOS.get(), CON_BLOQUE.get());
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU tope] sonda fallo: {}", t.toString());
        }
    }
}
