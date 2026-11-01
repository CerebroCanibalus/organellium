// [DELTA] (2026-10-31) - Module: neoforge
//
// EL PEDIDO DE CELDAS POR LA RED (C2S): el cliente dice que celdas quiere tener en su almacen.
//
// QUE ES: una lista de celdas (64x64 bloques, X y Z) en el formato `PedidoLod.clave`: X en los 32
// altos, Z en los 32 bajos. Son 8 bytes por celda: una corona de 100 celdas son 800 bytes, muy
// por debajo del limite de 32 KB de vanilla para un payload SERVERBOUND.
//
// POR QUE NO PIDE EL SERVIDOR: el servidor no sabe que celdas dibuja el LOD de cada jugador (el
// LOD dibuja una CORONA que depende de donde acaban los chunks del CLIENTE, no de los del
// servidor). Si el servidor empujase todas sus celdas, cada cliente recibiria el mundo entero.
// Distant Horizons hace lo mismo: el cliente pide y el servidor contesta. (o_-)
//
// EL LADO DEL SERVIDOR: `PedidoLod.publicarPorJugador` guarda la lista POR JUGADOR (en un
// servidor dedicado cada jugador tiene su propio LOD) y `Deposito` la consulta para NO tirar el
// nivel 0 de esas celdas. (⌒‿⌒)
package team.visceral.organellium.worldgen.sync;

import java.util.Arrays;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * La lista de celdas que el cliente quiere a nivel 0. Ver la cabecera del fichero.
 */
public record CeldasPedidasPayload(long[] celdas) implements CustomPacketPayload {

    /** El tipo del payload (el id que viaja en la red). (o_-) */
    public static final CustomPacketPayload.Type<CeldasPedidasPayload> TIPO =
            new CustomPacketPayload.Type<>(
                    ResourceLocation.fromNamespaceAndPath("organellium", "celdas_pedidas"));

    /**
     * [DELTA] (2026-10-31) TOPE DE CELDAS POR PEDIDO: 512.
     *
     * <p>Un pedido son 8 bytes por celda: 512 celdas son 4 KB. El tope existe para que un cliente
     * roto no pueda pedir el mundo entero (que serian millones de celdas). (o_-)</p>
     */
    public static final int MAX_CELDAS = 512;

    /** El codec: un varint de cuantos y un `long` por celda. (o_-) */
    public static final StreamCodec<FriendlyByteBuf, CeldasPedidasPayload> CODEC =
            StreamCodec.of(
                    (buf, payload) -> {
                        long[] celdas = payload.celdas();
                        buf.writeVarInt(celdas.length);
                        for (long c : celdas) {
                            buf.writeLong(c);
                        }
                    },
                    buf -> {
                        int n = buf.readVarInt();
                        if (n < 0 || n > MAX_CELDAS) {
                            throw new IllegalArgumentException("pedido de " + n + " celdas: el tope es "
                                    + MAX_CELDAS + " (o_O)");
                        }
                        long[] celdas = new long[n];
                        for (int i = 0; i < n; i++) {
                            celdas[i] = buf.readLong();
                        }
                        return new CeldasPedidasPayload(celdas);
                    });

    public CeldasPedidasPayload {
        celdas = celdas == null ? new long[0] : celdas.clone();
    }

    @Override
    public CustomPacketPayload.Type<CeldasPedidasPayload> type() {
        return TIPO;
    }

    /** Cuantas celdas pide. (o_-) */
    public int cuantas() {
        return this.celdas.length;
    }

    /** Las celdas como conjunto (para el `PedidoLod`). (o_-) */
    public java.util.Set<Long> comoConjunto() {
        // [DELTA] (2026-10-31) A LO BRAZO: `Arrays.asList(long[])` es `List<long[]>`, no
        // `List<Long>` (un `long[]` no es un `Long[]`). (x_x)
        java.util.Set<Long> salida = new java.util.HashSet<>();

        for (long c : this.celdas) {
            salida.add(c);
        }

        return salida;
    }
}
