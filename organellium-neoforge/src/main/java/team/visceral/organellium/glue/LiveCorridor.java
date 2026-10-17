// [DELTA] Organellium (2026-10-18) - Module: glue
//
// CORREDOR DE PRE-GENERACION POR DELANTE DEL JUGADOR (F1b.3 / el ataque del objetivo).
//
// POR QUE EXISTE (medido hoy, no opinion)
// =======================================
// 1) El pipeline de worldgen esta LIMITADO POR DEPENDENCIA, no por CPU ni memoria:
//    - pregen r14: parallelism 2,46-3,21 de 6 hilos => el pool esta ~1/3 ocupado.
//    - live: hilo server 96,6% ocioso, cola `worldgen` VACIA, ~0,94 nucleos de 6 -- y el jugador
//      espera 78% de los ticks (guarda de flujo: avanza solo si x+1+lookahead esta FULL).
//    - d_client (A/B pareado, repeats 2): view 8 => 85,7 ch/s (parallelism 2,675);
//      view 2 => 34,55 ch/s (parallelism 0,77). MENOS demanda = MENOS paralelismo = MENOS tasa.
//      Y e_view: view 12 => 86,5 (peor que view 8) => el optimo de demanda ya esta en 8.
// 2) La barrera de capa (radii 8 de SS/SR/BIOMES/NOISE/SURFACE/CARVERS, VERIFICADA: relajarla
//    crashea) obliga a que el bloque en vuelo sea CONTIGUO. Con una demanda de una sola region
//    contigua, los chunks estan en estados SIMILARES (lockstep) y el pool queda ocioso.
// 3) => La palanca que nunca se probo EN REGIMEN LIVE: darle al pipeline una SEGUNDA demanda
//    INDEPENDIENTE, por delante del frente. Eso es este corredor.
//
// QUE HACE
// ========
// Mantiene una banda de tickets a nivel FULL por delante del jugador (dx en [AHEAD, AHEAD+WIDTH),
// dz en [-HALF, HALF]), y la corre con el jugador. Los chunks del corredor NO dependen del frente
// actual => son trabajo independiente para el pool. Efecto esperado: sube el paralelismo, sube la
// tasa de generacion, y la guarda de flujo del harness deja de bloquear al jugador.
//
// POR QUE EN `glue` Y NO EN `worldgen`: es instrumento de harness, no feature de producto todavia
// (default OFF). Su contrato es el mismo que el driver de pregen: tickets propios, sin timeout,
// liberados al terminar.
//
// Flags (default OFF = el harness live se comporta EXACTO como antes):
//   -Dorganellium.live.corridor=true|false     (kill switch)
//   -Dorganellium.live.corridor.ahead=N        (chunks por delante del jugador, default 10)
//   -Dorganellium.live.corridor.width=N        (grosor de la banda en X, default 8)
//   -Dorganellium.live.corridor.half=N         (media anchura en Z, default 8 => 17 de ancho)
//
// LANDMINE: los tickets se tocan SOLO desde el hilo del servidor (LiveBenchmark.onServerTickPost
// corre ahi). addRegionTicket/removeRegionTicket no son thread-safe por si mismos.
package team.visceral.organellium.glue;

import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;

public final class LiveCorridor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LiveCorridor");

    /** Ticket propio (NO el del driver de pregen: no comparten estado). */
    private static final TicketType<ChunkPos> CORRIDOR_TICKET =
            TicketType.create("organellium_corridor", Comparator.comparingLong(ChunkPos::toLong));

    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.live.corridor", "false"));
    private static final int AHEAD = Math.max(1, Integer.getInteger("organellium.live.corridor.ahead", 10));
    private static final int WIDTH = Math.max(1, Integer.getInteger("organellium.live.corridor.width", 8));
    private static final int HALF = Math.max(0, Integer.getInteger("organellium.live.corridor.half", 8));

    /** Nivel 33 = FULL sin ticking (worldgen puro): el mismo que usa el driver de pregen. */
    private static final int LEVEL = ChunkLevel.byStatus(ChunkStatus.FULL);

    private final HashSet<Long> held = new HashSet<>();
    private int lastPlayerChunkX = Integer.MIN_VALUE;
    private int lastPlayerChunkZ = Integer.MIN_VALUE;
    private int added;
    private int removed;

    public static boolean enabled() {
        return ENABLED;
    }

    public static int bandSize() {
        return WIDTH * (2 * HALF + 1);
    }

    /**
     * Un paso del corredor. Corre en el HILO DEL SERVIDOR. Solo recalcula la banda cuando el
     * jugador cambio de chunk (evita churn de tickets por tick).
     */
    public void tick(ServerLevel level, int playerChunkX, int playerChunkZ) {
        if (!ENABLED || level == null) {
            return;
        }
        if (playerChunkX == lastPlayerChunkX && playerChunkZ == lastPlayerChunkZ) {
            return;
        }
        lastPlayerChunkX = playerChunkX;
        lastPlayerChunkZ = playerChunkZ;

        var src = level.getChunkSource();

        // 1) Liberar lo que quedo fuera de la banda (el jugador avanzo).
        var it = held.iterator();
        while (it.hasNext()) {
            long k = it.next();
            int x = ChunkPos.getX(k);
            int z = ChunkPos.getZ(k);
            boolean inBand = (x - playerChunkX) >= AHEAD && (x - playerChunkX) < AHEAD + WIDTH
                    && Math.abs(z - playerChunkZ) <= HALF;
            if (!inBand) {
                src.removeRegionTicket(CORRIDOR_TICKET, new ChunkPos(x, z), 0, new ChunkPos(x, z));
                it.remove();
                removed++;
            }
        }

        // 2) Pedir lo nuevo de la banda.
        for (int dx = AHEAD; dx < AHEAD + WIDTH; dx++) {
            for (int dz = -HALF; dz <= HALF; dz++) {
                int x = playerChunkX + dx;
                int z = playerChunkZ + dz;
                long k = ChunkPos.asLong(x, z);
                if (held.add(k)) {
                    src.addRegionTicket(CORRIDOR_TICKET, new ChunkPos(x, z), 0, new ChunkPos(x, z));
                    added++;
                }
            }
        }
    }

    /** Libera TODOS los tickets. Idempotente (kill switch / fin de corrida). */
    public void clear(ServerLevel level) {
        if (level != null) {
            var src = level.getChunkSource();
            for (long k : held) {
                src.removeRegionTicket(CORRIDOR_TICKET,
                        new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), 0,
                        new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)));
            }
        }
        held.clear();
        lastPlayerChunkX = Integer.MIN_VALUE;
        lastPlayerChunkZ = Integer.MIN_VALUE;
    }

    /** Linea de maquina: sin esto, "no pidio nada" y "pidio y no se nota" son indistinguibles. */
    public String report() {
        if (!ENABLED) {
            return "[LiveCorridor] OFF";
        }
        return String.format(Locale.ROOT,
                "[LiveCorridor] enabled ahead=%d width=%d half=%d nivel=%d banda=%d chunks |"
                        + " tickets puestos=%d liberados=%d vivos=%d",
                AHEAD, WIDTH, HALF, LEVEL, bandSize(), added, removed, held.size());
    }

    public void logReport() {
        LOGGER.info("{}", report());
    }
}
