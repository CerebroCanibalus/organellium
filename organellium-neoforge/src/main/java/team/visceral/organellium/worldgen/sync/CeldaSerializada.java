// [DELTA] (2026-10-31) - Module: neoforge
//
// EL FORMATO DE UNA CELDA POR LA RED: el `Cuadro` del kombinat, serializado.
//
// QUE ES: los bytes que viajan del servidor al cliente para que el cliente tenga la celda en SU
// almacen. El formato es el del `Empaquetado` (el de vanilla: `SimpleBitStorage` por seccion de
// 16^3) mas la paleta, con UNA compression: las secciones UNIFORMES no viajan sus bits, solo su
// valor. (o_-)
//
// POR QUE LA COMPRESION: una celda son 64x64x384 bloques = 384 secciones de 16^3. Con el terreno en
// la mitad de abajo, mas de la mitad de las secciones son AIRE (uniformes). Sus bits son todos
// cero y no dice NADA: quitarlos es la diferencia entre ~1,2 MB y ~350 KB por celda. MEDIDO en
// `CeldaSerializadaTest`. (o_O)
//
// LA PALETA: se manda el id del REGISTRO de blockstates (`Block.BLOCK_STATE_REGISTRY`), no el del
// LOD. POR QUE: el id del LOD (`PaletaLod`) es 0 para CUALQUIER aire (el aire, el aire de cueva y
// el aire del vacio son el mismo 0), asi que con el id del LOD dos entradas distintas de la
// paleta se fundirian en una y los indices se corrergian: el terreno salia mal sin un solo error.
// El id del REGISTRO es inyectivo (un id por estado), asi que la paleta se reconstruye con los
// MISMOS indices y el mismo orden. (x_x)
//
// POR QUE NO SE MANDA EL `BlockState`: porque el `BlockState` no tiene un formato compacto, y el
// id del registro es lo que usa vanilla para serializar los chunks: el mismo contrato (si el
// cliente no tiene el mod del servidor, esa celda no se puede dibujar). (o_-)
package team.visceral.organellium.worldgen.sync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Cuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Empaquetado;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Paleta;

/**
 * Serializa una celda del kombinat y la reconstruye. Ver la cabecera del fichero.
 */
public final class CeldaSerializada {

    /**
     * [DELTA] (2026-10-31) EL TAMANO DE UNA PIEZA: 64 KB.
     *
     * <p>POR QUE 64 KB Y NO MAS: el limite de vanilla para un payload CLIENTBOUND es 1 MB
     * (`ClientboundCustomPayloadPacket.MAX_PAYLOAD_SIZE = 1048576`) y el de SERVERBOUND son 32 KB
     * (`ServerboundCustomPayloadPacket.MAX_PAYLOAD_SIZE = 32767`). 64 KB esta muy por debajo del
     * limite de ida y no hay ninguno de vuelta (el cliente solo manda la lista de celdas, que son
     * unos cientos de bytes). (o_-)</p>
     */
    public static final int TAMANO_PIEZA = 64 * 1024;

    /**
     * [DELTA] (2026-10-31) TOPE DE BYTES POR CELDA: 4 MB.
     *
     * <p>Es un tope de SEGURIDAD, no una medida: una celda real son ~350 KB (MEDIDO) y 4 MB deja
     * el margen de sobra para un mundo con muchos mas estados. Sin este tope, un servidor roto (o
     * un cliente malicioso) podria pedir que el cliente reserve 4 GB con un solo paquete. (x_x)</p>
     */
    public static final int MAX_BYTES_CELDA = 4 * 1024 * 1024;

    private CeldaSerializada() {
    }

    /**
     * Serializa la celda. Solo sirve con el camino EMPAQUETADO (el del juego): el camino por bloque
     * (`ids`) no tiene un formato de red.
     *
     * @throws IllegalArgumentException si la celda no viene empaquetada
     */
    public static byte[] escribir(Cuadro cuadro) {
        Empaquetado e = cuadro.secciones();
        if (e == null) {
            throw new IllegalArgumentException("la celda no viene empaquetada: no hay red para el "
                    + "camino por bloque (o_O)");
        }
        if (e.longs() == null) {
            throw new IllegalArgumentException("la celda empaquetada no tiene los bits (o_O)");
        }

        Paleta paleta = cuadro.paleta();
        int[] idsRegistro = new int[paleta.tamano()];
        for (int i = 0; i < idsRegistro.length; i++) {
            BlockState estado = paleta.estado(i);
            int id = Block.BLOCK_STATE_REGISTRY.getId(estado);
            if (id < 0) {
                throw new IllegalStateException("estado fuera del registro: " + estado);
            }
            idsRegistro[i] = id;
        }

        int nSecciones = e.secX() * e.secY() * e.secZ();
        int longsPorSeccion = e.longsPorSeccion();

        // Los bits de las secciones NO uniformes, en orden de seccion. (o_-)
        int nBits = 0;
        for (int sec = 0; sec < nSecciones; sec++) {
            if (e.uniforme()[sec] < 0) {
                nBits += longsPorSeccion;
            }
        }
        long[] bits = new long[nBits];
        int pos = 0;
        for (int sec = 0; sec < nSecciones; sec++) {
            if (e.uniforme()[sec] >= 0) {
                continue;
            }
            System.arraycopy(e.longs(), sec * longsPorSeccion, bits, pos, longsPorSeccion);
            pos += longsPorSeccion;
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeInt(cuadro.startX());
            out.writeInt(cuadro.startY());
            out.writeInt(cuadro.startZ());
            out.writeInt(cuadro.blocksX());
            out.writeInt(cuadro.blocksY());
            out.writeInt(cuadro.blocksZ());
            out.writeInt(e.secX());
            out.writeInt(e.secY());
            out.writeInt(e.secZ());
            out.writeInt(e.bits());
            out.writeInt(longsPorSeccion);
            out.writeInt(idsRegistro.length);
            for (int id : idsRegistro) {
                out.writeInt(id);
            }
            out.writeInt(nSecciones);
            escribir(out, e.uniforme(), nSecciones);
            escribir(out, e.noAire(), nSecciones);
            escribir(out, e.ticking(), nSecciones);
            escribir(out, e.tickingFluido(), nSecciones);
            escribir(out, e.fluidoCuenta(), nSecciones);
            out.writeInt(nBits);
            for (long b : bits) {
                out.writeLong(b);
            }
        } catch (IOException io) {
            throw new UncheckedIOException(io);
        }
        return bos.toByteArray();
    }

    /**
     * Reconstruye la celda. Los bytes tienen que venir de {@link #escribir(Cuadro)}: el formato es
     * el que esta ahi, no un contrato de vanilla.
     *
     * @throws IllegalStateException si el cliente no tiene el bloque de alguna entrada de la paleta
     */
    public static Cuadro leer(byte[] datos) {
        if (datos == null || datos.length == 0) {
            throw new IllegalArgumentException("celda vacia (o_O)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(datos))) {
            int startX = in.readInt();
            int startY = in.readInt();
            int startZ = in.readInt();
            int blocksX = in.readInt();
            int blocksY = in.readInt();
            int blocksZ = in.readInt();
            int secX = in.readInt();
            int secY = in.readInt();
            int secZ = in.readInt();
            int bits = in.readInt();
            int longsPorSeccion = in.readInt();

            int nPaleta = in.readInt();
            int[] idsRegistro = new int[nPaleta];
            for (int i = 0; i < nPaleta; i++) {
                idsRegistro[i] = in.readInt();
            }
            Paleta paleta = new Paleta();
            for (int idRegistro : idsRegistro) {
                BlockState estado = Block.BLOCK_STATE_REGISTRY.byId(idRegistro);
                if (estado == null) {
                    throw new IllegalStateException("el cliente no tiene el blockstate " + idRegistro
                            + ": el servidor tiene mods que el cliente no (o_O)");
                }
                paleta.id(estado);
            }

            int nSecciones = in.readInt();
            int[] uniforme = leer(in, nSecciones);
            int[] noAire = leer(in, nSecciones);
            int[] ticking = leer(in, nSecciones);
            int[] tickingFluido = leer(in, nSecciones);
            int[] fluidoCuenta = leer(in, nSecciones);

            int nBits = in.readInt();
            long[] bitsDatos = new long[nBits];
            for (int i = 0; i < nBits; i++) {
                bitsDatos[i] = in.readLong();
            }

            // Los bits vuelven a su sitio: la seccion `sec` usa los longs `sec*longsPorSeccion`. (o_-)
            long[] longs = new long[nSecciones * longsPorSeccion];
            int pos = 0;
            for (int sec = 0; sec < nSecciones; sec++) {
                if (uniforme[sec] >= 0) {
                    continue;
                }
                System.arraycopy(bitsDatos, pos, longs, sec * longsPorSeccion, longsPorSeccion);
                pos += longsPorSeccion;
            }

            Empaquetado e = new Empaquetado(secX, secY, secZ, bits, longsPorSeccion, longs,
                    uniforme, noAire, ticking, tickingFluido, fluidoCuenta);
            return new Cuadro(startX, startY, startZ, blocksX, blocksY, blocksZ, paleta, null, e);
        } catch (IOException io) {
            throw new UncheckedIOException(io);
        }
    }

    /** Cuantas piezas ocupa una celda de {@code largoTotal} bytes. (o_-) */
    public static int piezasDe(int largoTotal) {
        if (largoTotal <= 0) {
            return 0;
        }
        return (largoTotal + TAMANO_PIEZA - 1) / TAMANO_PIEZA;
    }

    private static void escribir(DataOutputStream out, int[] valores, int n) throws IOException {
        for (int i = 0; i < n; i++) {
            out.writeInt(valores[i]);
        }
    }

    private static int[] leer(DataInputStream in, int n) throws IOException {
        int[] v = new int[n];
        for (int i = 0; i < n; i++) {
            v[i] = in.readInt();
        }
        return v;
    }
}
