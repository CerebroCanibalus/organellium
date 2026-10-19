// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/**
 * [DELTA] L2d: la POSICION del <b>emisor COLOCADO</b> mas cercano alrededor del jugador.
 *
 * <p><b>Por que</b>: hasta ahora la unica fuente de luz coloreada era el item EN LA MANO. Una fogata
 * o una linterna de mar puestas en el suelo iluminaban por el motor de vanilla (blanca) pero no
 * teñian nada => el resultado "queda mal" en cuanto el jugador mira una fuente colocada. Esto cierra
 * esa brecha con la MISMA maquinaria (color por textura + {@link DynLightState} + el termino que ya
 * esta en los 4 shaders).</p>
 *
 * <p><b>Costo</b>: el escaneo se hace SOLO cuando el jugador cambia de BLOQUE (no por frame, no por
 * tick) sobre una caja de {@code (2*8+1) x (2*4+1) x (2*8+1) = 2601} posiciones. Caminando a
 * ~5 bloques/s eso es un escaneo cada ~200 ms => despreciable. Fuera de chunks cargados no se mira
 * nada (y no se fuerza carga).</p>
 *
 * <p><b>Prioridad</b>: esto NO decide contra la mano; el llamador consulta la mano primero y solo
 * cae aca si la mano no emite. Es la conducta predecible: tu luz manda sobre la del entorno.</p>
 */
public final class WorldLightSource {

    /** Alcance horizontal en bloques: el radio de la luz (8) redondeado a la caja. */
    private static final int HORIZONTAL = 8;
    /** Alcance vertical. Menor que el horizontal a proposito: el terreno es ancho, no alto. */
    private static final int VERTICAL = 4;

    private static final BlockPos.MutableBlockPos CURSOR = new BlockPos.MutableBlockPos();

    private static int lastX = Integer.MIN_VALUE;
    private static int lastY = Integer.MIN_VALUE;
    private static int lastZ = Integer.MIN_VALUE;
    private static boolean cached = false;
    private static BlockPos nearest = null;

    private WorldLightSource() {
    }

    /**
     * La posicion del emisor colocado mas cercano (por distancia euclidea al jugador), o {@code null}
     * si no hay ninguno. Cacheada por posicion de BLOQUE del jugador.
     */
    public static BlockPos nearest(ClientLevel level, Player player) {
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        if (cached && px == lastX && py == lastY && pz == lastZ) {
            return nearest;
        }
        lastX = px;
        lastY = py;
        lastZ = pz;
        cached = true;

        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = -VERTICAL; dy <= VERTICAL; dy++) {
            for (int dx = -HORIZONTAL; dx <= HORIZONTAL; dx++) {
                for (int dz = -HORIZONTAL; dz <= HORIZONTAL; dz++) {
                    CURSOR.set(px + dx, py + dy, pz + dz);
                    if (!level.hasChunkAt(CURSOR)) {
                        continue;
                    }
                    // getLightEmission() es una propiedad del BlockState => funciona con CUALQUIER
                    // bloque de CUALQUIER mod sin ninguna lista hardcodeada (mismo criterio que la mano).
                    if (level.getBlockState(CURSOR).getLightEmission() <= 0) {
                        continue;
                    }
                    double d = (double) dx * dx + (double) dy * dy + (double) dz * dz;
                    if (d < bestDist) {
                        bestDist = d;
                        // immutable(): el CURSOR se reusa, la posicion elegida tiene que sobrevivir.
                        best = CURSOR.immutable();
                    }
                }
            }
        }
        nearest = best;
        return best;
    }
}
