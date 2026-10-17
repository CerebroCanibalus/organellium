// [DELTA] Organellium (2026-10-18) - Module: glue
//
// CORREDOR DE PRE-GENERACION POR DELANTE DEL JUGADOR (F1b.3 -> F1b.11).
//
// POR QUE EXISTE (medido, no opinion)
// ==================================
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
//    MEDIDO: live 42,8/48,2 -> 60,6/55,4 ch/s (+27%) subiendo cores_avg 7,7 -> 10,5: usa CPU
//    OCIOSA, no hace trampa con la metrica. Banda 272 = +13% mas.
//
// QUE HACE (F1b.11: es FEATURE, no solo instrumento)
// ==================================================
// Mantiene una banda de tickets a nivel FULL POR DELANTE del jugador, EN LA DIRECCION DE AVANCE,
// y la corre con el jugador. Una banda POR JUGADOR online. Los chunks del corredor NO dependen
// del frente actual => son trabajo independiente para el pool. Efecto: sube el paralelismo, sube
// la tasa de generacion, y la guarda de flujo del harness deja de bloquear al jugador.
//
// DIRECCION (F1b.11): el eje lo decide el avance entre chunks y se CONSERVA si el jugador no se
// movio. El default es +X, que es EXACTAMENTE el paseo del harness `live` => las mediciones
// historicas siguen siendo validas SIN volver a correrlas. La version +X-only era un instrumento:
// un jugador real que camina en -X o en Z no recibia nada (y pregenerar solo al este es un mundo
// asimetrico). Por eso ahora el corredor sirve en un juego real.
//
// DONDE CORRE: handler del GAME BUS (ServerTickEvent.Post), para TODOS los niveles y TODOS los
// jugadores. En el harness el efecto es identico (1 jugador, +X), asi que el instrumento no
// cambio de significado (^o^)
//
// Flags (default OFF = cero impacto en el juego):
//   -Dorganellium.live.corridor=true|false     (kill switch)
//   -Dorganellium.live.corridor.ahead=N        (chunks por delante del jugador, default 10)
//   -Dorganellium.live.corridor.width=N        (grosor de la banda en la direccion, default 8)
//   -Dorganellium.live.corridor.half=N         (media anchura lateral, default 8 => 17 de ancho)
//
// LANDMINE: los tickets se tocan SOLO desde el hilo del servidor (addRegionTicket/removeRegionTicket
// no son thread-safe por si mismos). El handler del game bus corre ahi; por eso NO hay API publica
// para tickear desde otro hilo (o_O)
package team.visceral.organellium.glue;

import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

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

    /**
     * [DELTA] F1b.11: instancia UNICA. La comparten el handler del game bus y el harness (dos
     * instancias = dos juegos de tickets sobre los mismos chunks = doble banda sin querer).
     */
    public static final LiveCorridor INSTANCE = new LiveCorridor();

    /**
     * Estado de la banda de UN jugador. Antes era un solo juego de campos: con 2+ jugadores el
     * segundo pedia y liberaba la banda del primero (bug real de la version instrumento).
     */
    private static final class Band {
        final HashSet<Long> held = new HashSet<>();
        /**
         * Nivel DONDE VIVE la banda. LANDMINE (cazado por el smoke): sin esto, tickear el Nether
         * (0 jugadores) podaba la banda del Overworld y la liberaba EN EL NIVEL EQUIVOCADO =>
         * banda viva menos de un tick + fuga de tickets en el Overworld (o_O)
         */
        ServerLevel level;
        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        /** Direccion dominante de avance. Default +X = el paseo del harness (medicion intacta). */
        int dirX = 1;
        int dirZ = 0;
        int added;
        int removed;
    }

    private final Map<UUID, Band> bands = new HashMap<>();

    public static boolean enabled() {
        return ENABLED;
    }

    public static int bandSize() {
        return WIDTH * (2 * HALF + 1);
    }

    /**
     * [DELTA] F1b.11: el corredor ahora corre en el game bus (feature), no solo dentro del harness.
     * Gated por el flag: con OFF esto es una rama muerta por tick.
     */
    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        if (!ENABLED) {
            return;
        }
        for (ServerLevel level : event.getServer().getAllLevels()) {
            tick(level);
        }
    }

    /**
     * Un paso por nivel: mantiene la banda de cada jugador online y LIBERA la de los que ya no
     * estan (logout o cambio de dimension). Sin esa liberacion los tickets quedan vivos para
     * siempre (^_^;)
     */
    public void tick(ServerLevel level) {
        if (!ENABLED || level == null) {
            return;
        }
        HashSet<UUID> online = new HashSet<>();
        for (ServerPlayer p : level.players()) {
            online.add(p.getUUID());
            tickPlayer(level, p);
        }
        // Poda SOLO las bandas de ESTE nivel cuyos jugadores ya no estan (logout o cambio de
        // dimension). Las de otros niveles las poda su propio tick: la poda global era el bug (^_^;)
        if (bands.size() > online.size()) {
            Iterator<Map.Entry<UUID, Band>> it = bands.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Band> e = it.next();
                if (e.getValue().level == level && !online.contains(e.getKey())) {
                    release(level, e.getValue());
                    it.remove();
                }
            }
        }
    }

    /** Solo recalcula la banda cuando el jugador cambio de chunk (evita churn de tickets por tick). */
    private void tickPlayer(ServerLevel level, ServerPlayer p) {
        Band b = bands.computeIfAbsent(p.getUUID(), k -> new Band());
        b.level = level;
        int cx = p.chunkPosition().x;
        int cz = p.chunkPosition().z;
        if (cx == b.lastChunkX && cz == b.lastChunkZ) {
            return;
        }

        // 1) Direccion: el avance desde el chunk anterior decide el eje. Si no se movio, se conserva.
        if (b.lastChunkX != Integer.MIN_VALUE) {
            int dx = cx - b.lastChunkX;
            int dz = cz - b.lastChunkZ;
            if (dx != 0 || dz != 0) {
                if (Math.abs(dx) >= Math.abs(dz)) {
                    b.dirX = Integer.signum(dx);
                    b.dirZ = 0;
                } else {
                    b.dirX = 0;
                    b.dirZ = Integer.signum(dz);
                }
            }
        }
        b.lastChunkX = cx;
        b.lastChunkZ = cz;

        var src = level.getChunkSource();
        int px = -b.dirZ;   // perpendicular = rotacion 90 de la direccion de avance
        int pz = b.dirX;

        // 2) Liberar lo que quedo fuera de la banda (el jugador avanzo o giro).
        Iterator<Long> it = b.held.iterator();
        while (it.hasNext()) {
            long k = it.next();
            int x = ChunkPos.getX(k);
            int z = ChunkPos.getZ(k);
            if (!inBand(x - cx, z - cz, px, pz, b)) {
                src.removeRegionTicket(CORRIDOR_TICKET, new ChunkPos(x, z), 0, new ChunkPos(x, z));
                it.remove();
                b.removed++;
            }
        }

        // 3) Pedir lo nuevo de la banda (proyeccion sobre el avance y sobre el lateral).
        for (int fwd = AHEAD; fwd < AHEAD + WIDTH; fwd++) {
            for (int side = -HALF; side <= HALF; side++) {
                int x = cx + fwd * b.dirX + side * px;
                int z = cz + fwd * b.dirZ + side * pz;
                long k = ChunkPos.asLong(x, z);
                if (b.held.add(k)) {
                    src.addRegionTicket(CORRIDOR_TICKET, new ChunkPos(x, z), 0, new ChunkPos(x, z));
                    b.added++;
                }
            }
        }
    }

    /** Pertenencia a la banda en coordenadas RELATIVAS al jugador (proyeccion sobre los ejes). */
    private static boolean inBand(int dx, int dz, int px, int pz, Band b) {
        int fwd = dx * b.dirX + dz * b.dirZ;
        int side = dx * px + dz * pz;
        return fwd >= AHEAD && fwd < AHEAD + WIDTH && Math.abs(side) <= HALF;
    }

    private void release(ServerLevel level, Band b) {
        // Siempre el nivel de la banda: liberar en el nivel del llamador dejaba tickets huerfanos
        ServerLevel target = b.level != null ? b.level : level;
        if (target == null) {
            b.held.clear();
            return;
        }
        var src = target.getChunkSource();
        for (long k : b.held) {
            src.removeRegionTicket(CORRIDOR_TICKET,
                    new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), 0,
                    new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)));
        }
        b.held.clear();
    }

    /** Libera TODOS los tickets. Idempotente (kill switch / fin de corrida). */
    public void clear(ServerLevel level) {
        if (level != null) {
            for (Band b : bands.values()) {
                release(level, b);
            }
        }
        bands.clear();
    }

    /** Linea de maquina: sin esto, "no pidio nada" y "pidio y no se nota" son indistinguibles. */
    public String report() {
        if (!ENABLED) {
            return "[LiveCorridor] OFF";
        }
        StringBuilder dirs = new StringBuilder();
        int held = 0;
        int added = 0;
        int removed = 0;
        for (Band b : bands.values()) {
            if (dirs.length() > 0) {
                dirs.append(',');
            }
            dirs.append(b.dirX != 0 ? (b.dirX > 0 ? "+X" : "-X") : (b.dirZ > 0 ? "+Z" : "-Z"));
            held += b.held.size();
            added += b.added;
            removed += b.removed;
        }
        return String.format(Locale.ROOT,
                "[LiveCorridor] enabled ahead=%d width=%d half=%d nivel=%d banda=%d chunks |"
                        + " jugadores=%d direcciones=[%s] tickets puestos=%d liberados=%d vivos=%d",
                AHEAD, WIDTH, HALF, LEVEL, bandSize(), bands.size(), dirs, added, removed, held);
    }

    public void logReport() {
        LOGGER.info("{}", report());
    }
}
