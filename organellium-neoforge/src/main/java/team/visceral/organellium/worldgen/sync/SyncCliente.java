// [DELTA] (2026-10-31) - Module: neoforge
//
// EL LADO DEL CLIENTE DEL SINCRONIZADOR DEL LOD.
//
// QUE ES: el tick que PIDE las celdas, la recepcion de las piezas y el volcado al almacen del
// cliente.
//
// POR QUE ES UNA CLASE APARTE: aqui se toca `net.minecraft.client.*`, que NO existe en un servidor
// dedicado. Si el servidor cargara esta clase, el verificador de la JVM pediria
// `net.minecraft.client.Minecraft` y reventaria con `NoClassDefFoundError` al arrancar el
// servidor. Por eso `SincronizadorLod` (que es de los dos lados) no la menciona: la registra solo
// con una referencia a metodo dentro del guard de la dist. (x_x)
//
// EL PEDIDO: sale de `PedidoLod`, que ya publica `FuenteAlmacen` con las celdas que el LOD va a
// dibujar. Se compara con el ultimo enviado y solo se manda si CAMBIO, y como mucho una vez cada
// 20 ticks (1 s): un pedido cada frame seria 20 veces el ancho de banda para el mismo dato. (o_-)
//
// SINGLE-PLAYER: el cliente detecta el servidor local (`isLocalServer`) y NO pide nada: el
// servidor integrado comparte JVM, el almacen ya esta relleno por la via directa y un paquete
// seria trabajo para nada. (⌒‿⌒)
package team.visceral.organellium.worldgen.sync;

import java.util.Arrays;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.worldgen.almacen.Deposito;
import team.visceral.organellium.worldgen.almacen.PedidoLod;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

/**
 * El lado del cliente del sincronizador del LOD. Ver la cabecera del fichero.
 */
@EventBusSubscriber(modid = Organellium.MODID,
        value = net.neoforged.api.distmarker.Dist.CLIENT)
public final class SyncCliente {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Sync");

    /** [DELTA] (2026-10-31) Ticks entre dos pedidos (1 s). (o_-) */
    private static final int TICKS_ENTRE_PEDIDOS = 20;

    /** [DELTA] (2026-10-31) Ticks entre dos sondas (5 s). (o_-) */
    private static final int CADA_SONDA = 100;

    /** Lo que se pidio la ultima vez (para no mandar lo mismo). (o_-) */
    private static Set<Long> ultimoEnviado = Set.of();

    private static int tick;
    private static int ultimoEnvio;

    private SyncCliente() {
    }

    /** [DELTA] (2026-10-31) EL TICK DEL CLIENTE: pide lo que falta y purga lo caducado. (o_-) */
    @SubscribeEvent
    public static void onTick(ClientTickEvent.Post evento) {
        tick++;

        // [DELTA] (2026-10-31) EL ALMACEN DEL CLIENTE TIENE QUE EXISTIR. `FuenteAlmacen.construir()`
        // sale ANTES de publicar el pedido si `Deposito.ver()` es null, y sin pedido el cliente no
        // pide nada, el servidor no manda nada y el almacen sigue vacio: un deadlock. Se rompe
        // creando el almacen del cliente (en single-player es el MISMO que el del servidor, asi que
        // no cambia nada). (x_x)
        Deposito.almacen();

        // [DELTA] (2026-10-31) LAS CELDAS A MEDIAS SE TIRAN POR TIMEOUT: sin esto, una celda que
        // se perdio en el camino se queda ocupando memoria para siempre. (o_-)
        SincronizadorLod.reensamblador().purgar(System.currentTimeMillis());

        if (!servidorLocal()) {
            Set<Long> actuales = PedidoLod.celdas();
            if (!actuales.equals(ultimoEnviado) && tick - ultimoEnvio >= TICKS_ENTRE_PEDIDOS) {
                enviar(actuales);
            }
        }

        if (tick % CADA_SONDA == 0) {
            LOGGER.info("[sync] {}", SincronizadorLod.resumen());
        }
    }

    /** [DELTA] (2026-10-31) LLEGA UNA PIEZA: se junta y, cuando esta la celda entera, se vuelca. (o_-) */
    public static void recibirCelda(CeldaPayload payload, IPayloadContext ctx) {
        if (servidorLocal()) {
            return;   // single-player: la via directa ya lo puso (o_-)
        }
        Reensamblador.Completa completa =
                SincronizadorLod.reensamblador().recibir(payload, System.currentTimeMillis());
        if (completa == null) {
            return;   // todavia faltan piezas (o_-)
        }
        OrganelliumCoralEscritura.Cuadro cuadro;
        try {
            cuadro = CeldaSerializada.leer(completa.datos());
        } catch (Throwable t) {
            LOGGER.warn("[sync] la celda ({},{}) llego pero no se pudo reconstruir: {}",
                    (int) (completa.celda() >> 32), (int) completa.celda(), t.toString());
            return;
        }
        SincronizadorLod.contarRecibida(completa.datos().length);
        // [DELTA] (2026-10-31) EL VOLCADO VA POR EL HILO DEL DEPOSITO: el mismo que en el
        // servidor, para que el cliente tenga tambien los MIPS (niveles 1 y 2) y no solo el nivel 0.
        // (o_-)
        Deposito.recibir(cuadro);
    }

    /** [DELTA] (2026-10-31) EL PEDIDO: la lista de celdas del LOD, tal cual esta publicada. (o_-) */
    private static void enviar(Set<Long> celdas) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getConnection() == null) {
            return;   // en el menu no hay servidor (o_-)
        }
        long[] arreglo = new long[celdas.size()];
        int i = 0;
        for (Long c : celdas) {
            arreglo[i++] = c;
        }
        if (arreglo.length > CeldasPedidasPayload.MAX_CELDAS) {
            LOGGER.warn("[sync] el pedido tiene {} celdas y se mandan {} (el tope es {})",
                    celdas.size(), CeldasPedidasPayload.MAX_CELDAS, CeldasPedidasPayload.MAX_CELDAS);
            arreglo = Arrays.copyOf(arreglo, CeldasPedidasPayload.MAX_CELDAS);
        }
        PacketDistributor.sendToServer(new CeldasPedidasPayload(arreglo));
        ultimoEnviado = celdas;
        ultimoEnvio = tick;
        SincronizadorLod.contarPedida(arreglo.length);
    }

    /**
     * [DELTA] (2026-10-31) ESTAMOS EN UN SERVIDOR LOCAL?
     *
     * <p>`Minecraft.isLocalServer()` es `true` en single-player (el servidor integrado). La
     * conexion en memoria (`Connection.isMemoryConnection()`) es el mismo caso por otro lado: un
     * servidor local (el integrado o el de una LAN abierta por el propio juego) habla con el
     * cliente por dentro de la JVM. En los dos casos NO hay red que usar. (o_-)</p>
     */
    public static boolean servidorLocal() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return false;
        }
        if (mc.isLocalServer()) {
            return true;
        }
        ClientPacketListener listener = mc.getConnection();
        return listener != null && listener.getConnection().isMemoryConnection();
    }

    /** [DELTA] (2026-10-31) Lo que se pidio la ultima vez (para las pruebas). (o_-) */
    public static Set<Long> ultimoEnviado() {
        return ultimoEnviado;
    }
}
