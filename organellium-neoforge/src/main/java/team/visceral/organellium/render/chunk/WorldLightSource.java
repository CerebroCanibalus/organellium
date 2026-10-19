// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;
import java.util.function.Predicate;

/**
 * [DELTA] L2d: los emisores COLOCADOS mas cercanos alrededor del jugador (fogata, linterna de mar,
 * glowstone en el suelo).
 *
 * <p><b>Por que</b>: la unica fuente de luz coloreada era el item EN LA MANO. Una fogata puesta en
 * el suelo iluminaba por el motor de vanilla (blanca) pero no tenia color propio => el resultado
 * "queda mal" en cuanto el jugador mira una fuente colocada. Esto cierra esa brecha con la MISMA
 * maquinaria (color por textura + {@link DynLightState} + el termino que ya esta en los shaders).</p>
 *
 * <p>[DELTA] L2-Vulkan MULTI-FUENTE (2026-10-19): antes devolvia <b>UN</b> emisor y con 2+ luces el
 * emisor <b>SALTABA</b> de una a otra (parpadeo / apagado: el bug que reporto el General). Ahora
 * devuelve las <b>K mas cercanas</b> (hasta {@link DynLightState#MAX_SOURCES}) ordenadas por
 * distancia, y el shader ACUMULA sus aportes en vez de competir.</p>
 *
 * <p><b>Costo</b>: el escaneo se hace SOLO cuando el jugador cambia de BLOQUE (no por frame, no por
 * tick) y el alcance esta TOPEADO (ver {@link #SCAN_HORIZONTAL_CAP}) => ~18,5k posiciones, ~0,5 ms
 * cada ~200 ms caminando (5 bloques/s). Fuera de chunks cargados no se mira nada (y no se fuerza
 * carga). El alcance del ESCANEO (donde se BUSCAN fuentes) es independiente del RADIO de la luz
 * (cuanto ILUMINA cada fuente): escanear el radio entero (hasta 512) es imposible, y una fuente
 * dentro del alcance igual ilumina hasta su radio.</p>
 *
 * <p><b>Prioridad</b>: esto NO decide contra la mano; el llamador consulta la mano primero y solo
 * cae aca si la mano no emite. Es la conducta predecible: tu luz manda sobre la del entorno.</p>
 */
public final class WorldLightSource {

    /**
     * Tope horizontal del escaneo (bloques). El alcance pedido es `min(radio, esto)`.
     *
     * <p>[DELTA] L3 (2026-10-19): era 16 y se SUBIO a 64 al cambiar el escaneo a por-SECCION con
     * {@link #HAS_EMITTER}. Motivo medido: con 16, una antorcha colocada a 17 bloques NO era candidata
     * y su luz CORTABA EN SECO (reportado: "la luz tiene un rango en el que desaparece"). Con el
     * filtro por seccion el costo pasa de por-bloque (~139k posiciones a radio 32 => ~3,7 ms de tiron
     * al cruzar un bloque) a por-seccion (~125 secciones, la mayoria descartadas por `maybeHas`).
     * ⊘se puede seguir al radio hasta 512: a 512 son ~274k secciones (~27 ms) => hay techo, y 64 lo
     * declara en vez de mentir.
     */
    private static final int SCAN_HORIZONTAL_CAP = 64;
    /** Tope vertical. Menor que el horizontal a proposito: el terreno es ancho, no alto. */
    private static final int SCAN_VERTICAL_CAP = 32;

    /**
     * [DELTA] L3: filtro barato de SECCION. {@code maybeHas} recorre la PALETA del contenedor
     * paletizado (unas pocas entradas), ⊘los 4096 bloques: una seccion sin emisores se descarta
     * ENTERA. Es el mismo test que usa el motor de luz de vanilla, y es lo que hace pagable un
     * escaneo grande.
     */
    private static final Predicate<BlockState> HAS_EMITTER = state -> state.getLightEmission() > 0;

    private static final BlockPos.MutableBlockPos CURSOR = new BlockPos.MutableBlockPos();

    private static int lastX = Integer.MIN_VALUE;
    private static int lastY = Integer.MIN_VALUE;
    private static int lastZ = Integer.MIN_VALUE;
    private static boolean cached = false;

    /** Resultado reusado: hasta `k` posiciones; las ranuras no usadas quedan en {@code null}. */
    private static BlockPos[] nearest = new BlockPos[0];
    /** Distancia al cuadrado paralela a {@link #nearest} (mantiene el orden ascendente). */
    private static float[] nearestDist = new float[0];

    private WorldLightSource() {
    }

    /**
     * Las posiciones de los hasta {@code k} emisores colocados mas cercanos (por distancia euclidea
     * al jugador), ordenadas de mas cerca a mas lejos. El arreglo devuelto se reusa y sus ranuras no
     * usadas son {@code null}. Cacheada por posicion de BLOQUE del jugador.
     */
    public static BlockPos[] nearestK(ClientLevel level, Player player, int k) {
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        if (cached && px == lastX && py == lastY && pz == lastZ
                && nearest.length == k && nearestDist.length == k) {
            return nearest;
        }
        lastX = px;
        lastY = py;
        lastZ = pz;
        cached = true;

        if (nearest.length != k) {
            nearest = new BlockPos[k];
            nearestDist = new float[k];
        }
        Arrays.fill(nearestDist, Float.MAX_VALUE);
        Arrays.fill(nearest, null);
        int count = 0;

        int horiz = horizontalReach();
        int vert = verticalReach();
        // [DELTA] L3: escaneo POR SECCION. Antes era por bloque (dx,dy,dz) => el costo crecia cubico
        // y el tope tenia que quedarse en 16 (=> la luz CORTABA EN SECO a 17 bloques, reportado).
        // Ahora se recorre la rejilla de SECCIONES y se descarta entera cada una sin emisores con
        // `maybeHas`; los 4096 bloques solo se tocan en las secciones que SI tienen alguno.
        int minSx = SectionPos.blockToSectionCoord(px - horiz);
        int maxSx = SectionPos.blockToSectionCoord(px + horiz);
        int minSy = SectionPos.blockToSectionCoord(py - vert);
        int maxSy = SectionPos.blockToSectionCoord(py + vert);
        int minSz = SectionPos.blockToSectionCoord(pz - horiz);
        int maxSz = SectionPos.blockToSectionCoord(pz + horiz);
        for (int sx = minSx; sx <= maxSx; sx++) {
            for (int sz = minSz; sz <= maxSz; sz++) {
                // requireChunk = false: NUNCA se fuerza la carga de un chunk (misma regla que antes).
                ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
                if (!(access instanceof LevelChunk chunk)) {
                    continue;
                }
                for (int sy = minSy; sy <= maxSy; sy++) {
                    int index = level.getSectionIndexFromSectionY(sy);
                    if (index < 0 || index >= chunk.getSectionsCount()) {
                        continue;
                    }
                    LevelChunkSection section = chunk.getSection(index);
                    if (section == null || section.hasOnlyAir() || !section.maybeHas(HAS_EMITTER)) {
                        continue;
                    }
                    count = scanSection(section, sx, sy, sz, px, py, pz, k, count);
                }
            }
        }
        return nearest;
    }

    /**
     * Escanea los 16^3 bloques de UNA seccion que ya paso el filtro {@link #HAS_EMITTER} e inserta sus
     * emisores en el top-k ordenado por distancia.
     *
     * @return el nuevo {@code count}
     */
    private static int scanSection(LevelChunkSection section, int sx, int sy, int sz,
                                   int px, int py, int pz, int k, int count) {
        int baseX = SectionPos.sectionToBlockCoord(sx);
        int baseY = SectionPos.sectionToBlockCoord(sy);
        int baseZ = SectionPos.sectionToBlockCoord(sz);
        for (int ly = 0; ly < 16; ly++) {
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    // getLightEmission() es una propiedad del BlockState => funciona con CUALQUIER
                    // bloque de CUALQUIER mod sin ninguna lista hardcodeada (mismo criterio que la mano).
                    if (section.getBlockState(lx, ly, lz).getLightEmission() <= 0) {
                        continue;
                    }
                    int dx = baseX + lx - px;
                    int dy = baseY + ly - py;
                    int dz = baseZ + lz - pz;
                    float d2 = (float) (dx * dx + dy * dy + dz * dz);
                    // El array esta lleno y este candidato es peor que el ultimo: no entra.
                    if (count == k && d2 >= nearestDist[k - 1]) {
                        continue;
                    }
                    // Insercion ordenada: desplaza hacia atras los que estan mas lejos.
                    int i = (count < k) ? count : k - 1;
                    while (i > 0 && nearestDist[i - 1] > d2) {
                        nearestDist[i] = nearestDist[i - 1];
                        nearest[i] = nearest[i - 1];
                        i--;
                    }
                    nearestDist[i] = d2;
                    // immutable(): CURSOR se reusa, la posicion elegida tiene que sobrevivir.
                    CURSOR.set(baseX + lx, baseY + ly, baseZ + lz);
                    nearest[i] = CURSOR.immutable();
                    if (count < k) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    /**
     * Alcance horizontal del escaneo: sigue al radio configurado pero TOPEADO por COSTO. El radio
     * minimo ya es 32, asi que en la practica queda en {@link #SCAN_HORIZONTAL_CAP}.
     */
    private static int horizontalReach() {
        return Math.min((int) DynLightState.radius(), SCAN_HORIZONTAL_CAP);
    }

    /** Alcance vertical: la mitad del horizontal, con su propio tope. */
    private static int verticalReach() {
        return Math.min((int) (DynLightState.radius() * 0.5f), SCAN_VERTICAL_CAP);
    }
}
