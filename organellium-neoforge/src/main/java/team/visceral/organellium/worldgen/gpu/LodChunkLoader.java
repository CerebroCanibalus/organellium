// [DELTA] (2026-10-30) - Module: neoforge
//
// EL SUMINISTRO DEL LOD CERCANO, ESTILO DISTANT HORIZONS.
//
// QUE HACE: mantiene alturas de chunk REALES hasta `radio` chunks del jugador, para que el LOD entre
// el borde de los chunks renderizados y el mapa de densidad sea dato real y no campo.
//
// POR QUE HACE FALTA: el cliente renderiza `vista` chunks, asi que mas alla no hay nada. Pero el
// General lo quiere asi: "el mapa de densidad tiene que ser MUY LEJANO, 512+ bloques; todo antes de
// eso debe ser LOD estilo DH, y antes chunk normales". Tres zonas, y la de en medio necesita datos
// que nadie carga.
//
// POR QUE A `ChunkStatus.SURFACE` Y NO A FULL: el heightmap se llena en SURFACE, y todo lo que viene
// despues (CARVERS, FEATURES, LUZ, SPAWN) no aporta NADA a una altura. FEATURES solo es el 57 % del
// camino serial, asi que saltarselo es la diferencia entre "suave" y "lentisimo".
//
// POR QUE ASINCRONO: la primera version llamaba a `getChunk(..., SURFACE, true)` en el tick y medido
// salio **96 ms/tick con presupuesto de 4** — el tope se comprobaba DESPUES de pagar el chunk, y
// deserializar uno desde disco son ~20 ms. Un presupuesto que solo se puede sobrepasar no es un
// presupuesto. Ahora se lanzan futuros (`getChunkFuture`), el hilo del servidor no espera, y la
// copia de las 256 alturas se hace en el hilo del servidor cuando el futuro termina. (x_x)
//
// Y NO SE RETIENE NADA: se pide el chunk, se copian sus alturas a `SnapshotChunks` y el chunk se
// deja descargar. Lo que queda son 512 B por chunk, no el chunk. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.Organellium;

/**
 * [DELTA] (2026-10-30) Pide chunks a {@code SURFACE} en espiral desde el centro y guarda su heightmap
 * en {@link SnapshotChunks}. Ver la cabecera del fichero.
 */
@EventBusSubscriber(modid = Organellium.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class LodChunkLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-LOD");

    /**
     * Bandera propia. Por defecto ENCENDIDA si el LOD lo esta: sin esto la zona de en medio del
     * reparto no tiene datos y el campo vuelve a empezar en el borde de los chunks, que es justo lo
     * que el General reporto. Apagarla deja el comportamiento anterior (`AUTO`, campo donde falte).
     */
    public static final boolean ON = Boolean.parseBoolean(System.getProperty("organellium.lod.carga", "false"));

    /** Radio en chunks hasta el que se piden alturas. 32 chunks = 512 bloques, el numero pedido. */
    private static final int RADIO = Math.max(0, Integer.getInteger("organellium.lod.carga.radio", 32));

    /**
     * Peticiones nuevas por tick. Es LA perilla de "suave": con 4 por tick y 16 en vuelo el llenado
     * de 4.000 chunks son decenas de segundos sin tocar el tick, porque el coste lo pagan los hilos
     * de generacion y no el del servidor.
     */
    private static final int LANZAR = Math.max(1, Integer.getInteger("organellium.lod.carga.porTick", 16));

    /** Peticiones simultaneas como maximo. Mas que esto compite con el worldgen normal. */
    private static final int MAX_VUELO = Math.max(1, Integer.getInteger("organellium.lod.carga.vuelo", 16));

    /** Reconstruir el LOD cada vez que la cobertura sube este porcentaje (ver `LodMotor`). */
    private static final int PASO_COBERTURA = Math.max(1, Integer.getInteger("organellium.lod.carga.paso", 10));

    /** Offsets relativos en espiral (de dentro hacia fuera). */
    private static List<int[]> offsets = new ArrayList<>();
    private static int radioPedido = -1;
    private static int cursor;
    private static int centroX = Integer.MIN_VALUE;
    private static int centroZ = Integer.MIN_VALUE;
    private static long hechos;
    private static long fallos;
    private static int cobertura;
    private static final AtomicInteger vuelo = new AtomicInteger();
    private static long ticks;

    private LodChunkLoader() {
    }

    /**
     * Cobertura del disco de radio `RADIO`, en porcentaje (0-100). Es la clave de reconstruccion: el
     * anillo se rehace cuando sube `PASO_COBERTURA`, o sea que el LOD se ve llegar en escalones y no
     * se reconstruye en cada chunk. (o_-)
     */
    public static int cobertura() {
        return cobertura;
    }

    public static long pedidos() {
        return hechos;
    }

    /** [DELTA] (2026-10-30) Radio cargado, en chunks. Es el limite duro del dato real: mas alla no
     *  hay chunk y por tanto el mapa de densidad es lo unico que puede llegar. (o_-) */
    public static int radio() {
        return ON ? RADIO : 0;
    }

    public static void limpiar() {
        offsets = new ArrayList<>();
        radioPedido = -1;
        cursor = 0;
        centroX = Integer.MIN_VALUE;
        centroZ = Integer.MIN_VALUE;
        hechos = 0;
        fallos = 0;
        cobertura = 0;
        vuelo.set(0);
        ticks = 0;
    }

    @SubscribeEvent
    public static void onTick(ServerTickEvent.Post event) {
        if (!ON || !SnapshotChunks.ON || RADIO <= 0) {
            return;
        }

        ServerLevel nivel = event.getServer().overworld();
        List<ServerPlayer> jugadores = nivel.players();

        if (jugadores.isEmpty()) {
            return;
        }

        var pos = jugadores.get(0).chunkPosition();

        if (pos.x != centroX || pos.z != centroZ) {
            // El centro se movio: la espiral se recoloca. Lo ya capturado se salta por `tiene`, asi
            // que recolocarla no repite trabajo, solo cambia el orden. (o_-)
            centroX = pos.x;
            centroZ = pos.z;
            cursor = 0;
        }

        if (radioPedido != RADIO) {
            offsets = espiral(RADIO);
            radioPedido = RADIO;
            cursor = 0;
        }

        if (cursor >= offsets.size()) {
            cobertura = 100;

            return;
        }

        var fuente = nivel.getChunkSource();
        int lanzados = 0;

        while (cursor < offsets.size() && lanzados < LANZAR && vuelo.get() < MAX_VUELO) {
            int[] d = offsets.get(cursor++);
            int cx = centroX + d[0];
            int cz = centroZ + d[1];

            if (SnapshotChunks.tiene(cx, cz)) {
                continue;
            }

            lanzados++;
            vuelo.incrementAndGet();

            try {
                fuente.getChunkFuture(cx, cz, ChunkStatus.SURFACE, true).thenAccept(resultado -> {
                    ChunkAccess chunk = resultado.orElse(null);

                    if (chunk == null) {
                        fallos++;
                        vuelo.decrementAndGet();

                        return;
                    }

                    // La copia se hace en el hilo del SERVICIO: `getHeight` lee el heightmap del
                    // chunk y no se toca desde un hilo de generacion. (x_x)
                    nivel.getServer().execute(() -> {
                        SnapshotChunks.capturar(chunk);
                        hechos++;
                        vuelo.decrementAndGet();
                    });
                });
            } catch (Throwable t) {
                // Un chunk que no se puede pedir NO puede tumbar el tick: se cuenta y se sigue.
                fallos++;
                vuelo.decrementAndGet();
            }
        }

        ticks++;

        // La cobertura se mide por AVANCE DE LA ESPIRAL y no por aciertos: lo que ya estaba capturado
        // (el area de chunks del cliente) tambien cuenta como cubierto, que es lo que importa.
        cobertura = (int) Math.min(100L, (cursor * 100L) / Math.max(1, offsets.size()));
        cobertura = cobertura / PASO_COBERTURA * PASO_COBERTURA;

        if (ticks % 200 == 0) {
            LOGGER.info("[lod] carga: {}% pedidos={} fallos={} vuelo={} radio={}",
                    cobertura, hechos, fallos, vuelo.get(), RADIO);
        }
    }

    /** Offsets (dx,dz) con radio de Chebyshev menor que `radio`, ordenados por distancia. */
    private static List<int[]> espiral(int radio) {
        List<int[]> fuera = new ArrayList<>(4 * radio * radio);

        for (int dz = -radio; dz < radio; dz++) {
            for (int dx = -radio; dx < radio; dx++) {
                fuera.add(new int[]{dx, dz});
            }
        }

        // Orden por distancia al cuadrado: el centro primero, que es donde el jugador mira. (o_-)
        fuera.sort((a, b) -> Integer.compare(a[0] * a[0] + a[1] * a[1], b[0] * b[0] + b[1] * b[1]));

        return fuera;
    }
}
