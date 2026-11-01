// [DELTA] (2026-10-31) - Module: neoforge
//
// EL SINCRONIZADOR DEL LOD: el puente entre el servidor y el cliente para el almacen de voxels.
//
// EL PROBLEMA QUE RESUELVE: el `Almacen` es un `static` de clase. El servidor lo rellena (`Deposito`
// -> `Voxelizador.volcar`) y el cliente lo lee (`Deposito.ver()`). En single-player el servidor
// integrado comparte JVM con el cliente, asi que el cliente ve los datos. En un servidor DEDICADO
// son dos JVM: el almacen del cliente esta VACIO y el LOD no tiene nada que dibujar. (x_x)
//
// EL DISENO (el de Distant Horizons: el cliente PIDE, el servidor RESPONDE):
//   C2S  `CeldasPedidasPayload`: el cliente manda la lista de celdas (64x64 bloques) que el LOD va
//        a dibujar. La lista sale de `PedidoLod`, que ya publica `FuenteAlmacen`.
//   S2C  `CeldaPayload`: el servidor manda la celda troceada en piezas de 64 KB.
//
// EL PEDIDO TAMBIEN CONSERVA EL NIVEL 0 EN EL SERVIDOR: `PedidoLod` es un `static` por JVM, asi que
// en el servidor dedicado hace falta una tabla POR JUGADOR. `PedidoLod.pedida` consulta las dos
// (la del cliente y la de cada jugador), asi que `Deposito` no cambia ni una linea. (⌒‿⌒)
//
// SINGLE-PLAYER NO CAMBIA NADA: el servidor comprueba `isMemoryConnection()` antes de mandar y el
// cliente comprueba `isLocalServer()` antes de pedir. La via directa (el almacen compartido) sigue
// siendo la que manda, y la cache del servidor no se toca nunca (serializar una celda son ~350 KB
// de trabajo que en single-player no los quiere nadie). (o_-)
//
// LA LOSA QUE SE DEDICA AL SERVIDOR DEDICADO: el mod se declaraba `dist = Dist.CLIENT`, asi que en
// un servidor dedicado no se cargaba: sin mod no hay bus de mods, sin bus no hay payloads, y sin
// payloads no hay red. El mod ahora se carga en LOS DOS LADOS y lo que es del cliente (el render,
// las opciones, el Vulkan) queda bajo el guard de la dist. Ver `docs/architecture/
// sync-multijugador.md`. (o_O)
//
// ESTA CLASE NO PUEDE TOCAR NADA DEL CLIENTE: el servidor dedicado no tiene `net.minecraft.client.*`
// y el verificador de la JVM carga las clases que ve en las firmas. Por eso los contadores y el
// reensamblador viven AQUI (que es de los dos lados) y lo unico de cliente es `SyncCliente`. (x_x)
package team.visceral.organellium.worldgen.sync;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.worldgen.almacen.PedidoLod;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

/**
 * El sincronizador del LOD entre servidor y cliente. Ver la cabecera del fichero.
 */
@EventBusSubscriber(modid = Organellium.MODID,
        value = net.neoforged.api.distmarker.Dist.DEDICATED_SERVER)
public final class SincronizadorLod {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Sync");

    /** [DELTA] (2026-10-31) LA VERSION DE LA RED. (o_-) */
    public static final String VERSION = "1";

    /** [DELTA] (2026-10-31) Cuantos ticks hay entre dos sondas (5 s). (o_-) */
    public static final int CADA_SONDA = 100;

    /** [DELTA] (2026-10-31) Pide al kombinat las celdas que el cliente quiere y el servidor no tiene. (o_-) */
    private static final boolean PEDIR_AL_KOMBINAT =
            !"false".equalsIgnoreCase(System.getProperty("organellium.lod.sync.producir", "true"));

    /** [DELTA] (2026-10-31) Cuantas celdas se piden al kombinat de golpe (por pedido). (o_-) */
    private static final int LOTE_PRODUCIR =
            Math.max(1, Integer.getInteger("organellium.lod.sync.producir.lote", 4));

    // ---- LOS CONTADORES (los dos lados, para que la sonda se pueda comparar) ----

    /** Celdas pedidas (servidor: celdas pedidas por los jugadores; cliente: celdas pedidas). (o_-) */
    private static final AtomicLong PEDIDAS = new AtomicLong();
    /** Celdas respondidas (servidor: celdas mandadas). (o_-) */
    private static final AtomicLong RESPONDIDAS = new AtomicLong();
    /** Celdas recibidas (cliente). (o_-) */
    private static final AtomicLong RECIBIDAS = new AtomicLong();
    /** Bytes enviados (servidor). (o_-) */
    private static final AtomicLong BYTES_ENVIADOS = new AtomicLong();
    /** Bytes recibidos (cliente). (o_-) */
    private static final AtomicLong BYTES_REcibIDOS = new AtomicLong();
    /** Fallos al serializar o al reconstruir una celda. (o_-) */
    private static final AtomicLong FALLOS = new AtomicLong();

    /** La cache de celdas serializadas del servidor. (o_-) */
    private static final CacheCeldas CACHE = new CacheCeldas();

    /** El reensamblador del cliente (vive aqui para que el servidor no cargue la clase de cliente). (o_-) */
    private static final Reensamblador REENSAMBLADOR = new Reensamblador();

    /** El estado por jugador (servidor). (o_-) */
    private static final ConcurrentHashMap<UUID, EstadoJugador> JUGADORES = new ConcurrentHashMap<>();

    private SincronizadorLod() {
    }

    /** El estado de un jugador en el servidor: que pide, que le mandamos, que falta. (o_-) */
    private static final class EstadoJugador {
        final Set<Long> pedidas = ConcurrentHashMap.newKeySet();
        final Set<Long> enviadas = ConcurrentHashMap.newKeySet();
        final Set<Long> pendientes = ConcurrentHashMap.newKeySet();
        volatile ServerPlayer jugador;
    }

    // ------------------------------------------------------------------ REGISTRO

    /**
     * [DELTA] (2026-10-31) EL REGISTRO DE LOS PAYLOADS.
     *
     * <p>Se registra en el bus de MODS (`RegisterPayloadHandlersEvent`), que es donde NeoForge
     * 21.1 los declara. El `playToClient` SOLO se registra en el cliente: el metodo del cliente
     * (`SyncCliente`) es de la clase de cliente, y el servidor dedicado no tiene
     * `net.minecraft.client.*` (referenciarlo ahi es un `NoClassDefFoundError`). (x_x)</p>
     */
    public static void registrar(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar r = event.registrar(VERSION);
        r.playToServer(CeldasPedidasPayload.TIPO, CeldasPedidasPayload.CODEC,
                SincronizadorLod::recibirPedido);
        if (FMLEnvironment.dist.isClient()) {
            r.playToClient(CeldaPayload.TIPO, CeldaPayload.CODEC, SyncCliente::recibirCelda);
        }
    }

    // ------------------------------------------------------------------ SERVIDOR

    /**
     * [DELTA] (2026-10-31) LLEGA EL PEDIDO DEL CLIENTE.
     *
     * <p>Se guarda POR JUGADOR (cada jugador tiene su LOD y su corona) y se contesta con las
     * celdas que el servidor ya tiene. Las que todavia no estan, se quedan pendientes: se mandan
     * en cuanto el kombinat las produce. (o_-)</p>
     */
    private static void recibirPedido(CeldasPedidasPayload payload, IPayloadContext ctx) {
        if (!(ctx.player() instanceof ServerPlayer jugador)) {
            return;
        }
        // [DELTA] (2026-10-31) SINGLE-PLAYER: el servidor integrado comparte JVM con el cliente, la
        // via directa ya ha puesto la celda en el almacen y mandarla otra vez solo gastaria ancho de
        // banda. `isMemoryConnection()` es `true` justo para el jugador local. (o_-)
        if (jugador.connection != null && jugador.connection.getConnection().isMemoryConnection()) {
            return;
        }

        Set<Long> claves = payload.comoConjunto();
        PEDIDAS.addAndGet(claves.size());

        PedidoLod.publicarPorJugador(jugador.getUUID(), claves);

        EstadoJugador est = JUGADORES.computeIfAbsent(jugador.getUUID(), k -> new EstadoJugador());
        est.jugador = jugador;
        est.pedidas.retainAll(claves);
        est.pendientes.retainAll(claves);

        int pedidos = 0;
        for (Long clave : claves) {
            if (est.enviadas.contains(clave)) {
                continue;
            }
            byte[] datos = CACHE.obtener(clave);
            if (datos == null) {
                est.pendientes.add(clave);
                if (PEDIR_AL_KOMBINAT && pedidos < LOTE_PRODUCIR) {
                    pedidos++;
                    pedirAlKombinat(jugador, clave);
                }
                continue;
            }
            enviarCelda(jugador, clave, datos);
            est.enviadas.add(clave);
            est.pendientes.remove(clave);
        }
    }

    /**
     * [DELTA] (2026-10-31) EL KOMBINAT TIENE QUE PRODUCIR LA CELDA.
     *
     * <p>El cliente pide las celdas de su corona, que estan MAS ALLA de los chunks: sin pedirla, el
     * kombinat no las genera y el servidor no tiene nada que mandar. Se pide con el metodo que ya
     * usa el paseador (`pedirCeldaParaLod`). (o_-)</p>
     */
    private static void pedirAlKombinat(ServerPlayer jugador, long clave) {
        try {
            if (!(jugador.level() instanceof net.minecraft.server.level.ServerLevel level)) {
                return;
            }
            int cx = (int) (clave >> 32);
            int cz = (int) clave;
            OrganelliumCoralEnganche.pedirCeldaParaLod(level, cx * 64, cz * 64);
        } catch (Throwable t) {
            long n = FALLOS.incrementAndGet();
            if (n <= 3) {
                LOGGER.warn("[sync] no se pudo pedir la celda ({},{}) al kombinat: {}",
                        (int) (clave >> 32), (int) clave, t.toString());
            }
        }
    }

    /**
     * [DELTA] (2026-10-31) LA CELDA SALE: se trocea en piezas de 64 KB y se mandan. (o_-)
     */
    private static void enviarCelda(ServerPlayer jugador, long clave, byte[] datos) {
        int piezas = CeldaSerializada.piezasDe(datos.length);
        for (int i = 0; i < piezas; i++) {
            int offset = i * CeldaSerializada.TAMANO_PIEZA;
            int largo = Math.min(CeldaSerializada.TAMANO_PIEZA, datos.length - offset);
            byte[] trozo = new byte[largo];
            System.arraycopy(datos, offset, trozo, 0, largo);
            PacketDistributor.sendToPlayer(jugador,
                    new CeldaPayload(clave, i, piezas, datos.length, trozo));
        }
        RESPONDIDAS.incrementAndGet();
        BYTES_ENVIADOS.addAndGet(datos.length);
    }

    /**
     * [DELTA] (2026-10-31) EL KOMBINAT PRODUJO UNA CELDA: si alguien la habia pedido, se manda.
     *
     * <p>La llama el hilo escritor del `Deposito` (el servidor), justo despues de volcar la celda
     * en el almacen. (o_-)</p>
     */
    public static void publicarCelda(OrganelliumCoralEscritura.Cuadro cuadro) {
        if (cuadro == null || JUGADORES.isEmpty()) {
            return;   // nadie ha pedido nada: no se serializa ni se guarda (o_-)
        }
        try {
            publicarCeldaInterna(cuadro);
        } catch (Throwable t) {
            // [DELTA] (2026-10-31) NUNCA ROMPE EL ALMACEN: esto corre en el hilo escritor del
            // `Deposito`, y una excepcion ahi seria "el hilo del almacen murio" => el LOD entero
            // se queda sin datos. Se cuenta y se sigue. (o_O)
            long n = FALLOS.incrementAndGet();
            if (n <= 3) {
                LOGGER.warn("[sync] la celda no se pudo anunciar: {}", t.toString());
            }
        }
    }

    private static void publicarCeldaInterna(OrganelliumCoralEscritura.Cuadro cuadro) {
        long clave = PedidoLod.claveDeBloque(cuadro.startX(), cuadro.startZ());
        if (!PedidoLod.pedidaPorAlguien(clave)) {
            return;   // nadie la quiere: no se serializa (o_-)
        }
        byte[] datos;
        try {
            datos = CeldaSerializada.escribir(cuadro);
        } catch (Throwable t) {
            long n = FALLOS.incrementAndGet();
            if (n <= 3) {
                LOGGER.warn("[sync] no se pudo serializar la celda ({},{}): {}",
                        (int) (clave >> 32), (int) clave, t.toString());
            }
            return;
        }
        CACHE.poner(clave, datos);

        for (EstadoJugador est : JUGADORES.values()) {
            if (!est.pedidas.contains(clave) || est.enviadas.contains(clave)) {
                continue;
            }
            ServerPlayer jugador = est.jugador;
            if (jugador == null) {
                continue;
            }
            enviarCelda(jugador, clave, datos);
            est.enviadas.add(clave);
            est.pendientes.remove(clave);
        }
    }

    /** El jugador se va: su pedido y su lista de envios se borran. (o_-) */
    @SubscribeEvent
    public static void onSalir(PlayerEvent.PlayerLoggedOutEvent evento) {
        UUID id = evento.getEntity().getUUID();
        JUGADORES.remove(id);
        PedidoLod.limpiarPorJugador(id);
    }

    /** El jugador entra: su pedido empieza vacio. (o_-) */
    @SubscribeEvent
    public static void onEntrar(PlayerEvent.PlayerLoggedInEvent evento) {
        UUID id = evento.getEntity().getUUID();
        PedidoLod.limpiarPorJugador(id);
        JUGADORES.remove(id);
    }

    /** [DELTA] (2026-10-31) LA SONDA DEL SERVIDOR: cada 5 s. (o_-) */
    @SubscribeEvent
    public static void onTickServidor(ServerTickEvent.Post evento) {
        if (evento.getServer().getTickCount() % CADA_SONDA != 0) {
            return;
        }
        LOGGER.info("[sync] {}", resumen());
    }

    // ------------------------------------------------------------------ LA SONDA

    /** [DELTA] (2026-10-31) LA SONDA `[sync]`: TODOS los numeros, de los dos lados. (o_-) */
    public static String resumen() {
        int pendientes = 0;
        for (EstadoJugador est : JUGADORES.values()) {
            pendientes += est.pendientes.size();
        }
        return String.format("lado=%s jugadores=%d pedidas=%d respondidas=%d recibidas=%d"
                        + " bytesEnviados=%d bytesRecibidos=%d enVuelo=%d reensambladas=%d"
                        + " timeout=%d rechazadas=%d msReensamblado=%d pendientes=%d"
                        + " cache=%d/%d cacheBytes=%d fallos=%d",
                FMLEnvironment.dist.isClient() ? "cliente" : "servidor",
                JUGADORES.size(), PEDIDAS.get(), RESPONDIDAS.get(), RECIBIDAS.get(),
                BYTES_ENVIADOS.get(), BYTES_REcibIDOS.get(), REENSAMBLADOR.enVuelo(),
                REENSAMBLADOR.celdasCompletas(), REENSAMBLADOR.timeouts(),
                REENSAMBLADOR.rechazadas(), REENSAMBLADOR.msReensamblado(), pendientes,
                CACHE.celdas(), CACHE.maxCeldas(), CACHE.bytes(), FALLOS.get());
    }

    // ---- lo que el lado del cliente actualiza (el servidor lo deja en 0) ----

    /** Celdas recibidas en el cliente. (o_-) */
    public static void contarRecibida(long bytes) {
        RECIBIDAS.incrementAndGet();
        BYTES_REcibIDOS.addAndGet(bytes);
    }

    /** Celdas que el cliente ha pedido. (o_-) */
    public static void contarPedida(long celdas) {
        PEDIDAS.addAndGet(celdas);
    }

    /** El reensamblador del cliente (para las pruebas y para el lado del cliente). (o_-) */
    public static Reensamblador reensamblador() {
        return REENSAMBLADOR;
    }

    /** La cache de celdas del servidor (para las pruebas). (o_-) */
    public static CacheCeldas cache() {
        return CACHE;
    }

    /** Los jugadores con pedido (para las pruebas). (o_-) */
    public static Set<UUID> jugadores() {
        return Collections.unmodifiableSet(JUGADORES.keySet());
    }
}
