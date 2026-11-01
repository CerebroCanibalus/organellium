// [DELTA] (2026-10-31) - Module: neoforge
//
// UNA PIEZA DE UNA CELDA (S2C): el servidor manda la celda troceada.
//
// QUE ES: un trozo de los bytes que produce `CeldaSerializada.escribir`. La celda se trocea porque
// el limite de vanilla para un payload CLIENTBOUND es 1 MB (`ClientboundCustomPayloadPacket`:
// `MAX_PAYLOAD_SIZE = 1048576`) y una celda con sus bits puede pasar de eso (MEDIDO: ~350 KB con
// la compression de las secciones uniformes, ~1,2 MB sin ella). Trocear a 64 KB deja cada paquete
// muy por debajo del limite y ademas permite que las piezas se envien en paralelo. (o_-)
//
// EL REENSAMBLADO: el cliente junta las piezas por `indice` (todas del mismo tamano menos la
// ultima) y, cuando estan todas, las pasa por `CeldaSerializada.leer`. La pieza va con su
// INDICE y no con su posicion porque asi el cliente no tiene que suponer el tamano: el tamano de
// la pieza lo fija el servidor (`CeldaSerializada.TAMANO_PIEZA`) y el indice basta. (x_x)
package team.visceral.organellium.worldgen.sync;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Una pieza de la celda que el servidor manda al cliente. Ver la cabecera del fichero.
 */
public record CeldaPayload(long celda, int indice, int piezas, int largoTotal, byte[] datos)
        implements CustomPacketPayload {

    /** El tipo del payload (el id que viaja en la red). (o_-) */
    public static final CustomPacketPayload.Type<CeldaPayload> TIPO =
            new CustomPacketPayload.Type<>(
                    ResourceLocation.fromNamespaceAndPath("organellium", "celda"));

    /** El codec: los numeros y luego los bytes de la pieza. (o_-) */
    public static final StreamCodec<FriendlyByteBuf, CeldaPayload> CODEC =
            StreamCodec.of(
                    (buf, payload) -> {
                        buf.writeLong(payload.celda());
                        buf.writeVarInt(payload.indice());
                        buf.writeVarInt(payload.piezas());
                        buf.writeVarInt(payload.largoTotal());
                        buf.writeVarInt(payload.datos().length);
                        buf.writeBytes(payload.datos());
                    },
                    buf -> {
                        long celda = buf.readLong();
                        int indice = buf.readVarInt();
                        int piezas = buf.readVarInt();
                        int largoTotal = buf.readVarInt();
                        int largo = buf.readVarInt();
                        if (largo < 0 || largo > CeldaSerializada.TAMANO_PIEZA) {
                            throw new IllegalArgumentException("pieza de " + largo + " bytes: el tope es "
                                    + CeldaSerializada.TAMANO_PIEZA + " (o_O)");
                        }
                        byte[] datos = new byte[largo];
                        buf.readBytes(datos);
                        return new CeldaPayload(celda, indice, piezas, largoTotal, datos);
                    });

    public CeldaPayload {
        datos = datos == null ? new byte[0] : datos.clone();
    }

    @Override
    public CustomPacketPayload.Type<CeldaPayload> type() {
        return TIPO;
    }

    /** La celda en coordenadas de celda de 64 bloques (X en los 32 altos). (o_-) */
    public int celdaX() {
        return (int) (this.celda >> 32);
    }

    /** La celda en coordenadas de celda de 64 bloques (Z en los 32 bajos). (o_-) */
    public int celdaZ() {
        return (int) this.celda;
    }
}
