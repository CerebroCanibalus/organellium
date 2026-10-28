// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: buffer de secciones resueltas.
//
// ESTA ES LA PIEZA QUE CUMPLE ADR-0023 s1-bis y ADR-0024. No hay lista de escrituras ni bucle de
// aplicacion: hay un buffer por SECCION con `(clave de orden, estadoId)` por celda y gana la clave
// MAYOR (`ofrecerUltimo` = `atomic_max`). "Ultimo gana" sin ejecutar en orden.
//
// El resolutor NO se reimplementa: es `worldgen.celdas.ResolutorCeldas`, ya commiteado y con su
// propia puerta (`ResolutorCeldasTest`). Polisoma es una INSTANCIA suya (ADR-0024 s2.1). Duplicar
// el resolutor seria tener dos sitios donde arreglar un indice mal calculado, y ADR-0024 s3 dice
// justo lo contrario: un patron, no tres codigos. (o_o)
//
// FORMATO DE SALIDA: paleta + indices por celda + empaquetado `SimpleBitStorage` con el ANCHO QUE
// VANILLA SERIALIZA (`OrganelliumCoralEscritura.bitsDe`, que sale de
// `Strategy.SECTION_STATES.getConfiguration`). El ancho no es libre: al LEER, vanilla lo deduce del
// byte de bits; escribir otro corrompe la seccion al guardarla (landmine documentada en
// `instalarEn`). (x_x)
//
// Y UNA COSA QUE EL DISENO TIENE QUE DECIR EN VOZ ALTA: **el `memcpy` solo es legal con cobertura
// TOTAL de la seccion**. Una vena de mena toca decenas de celdas de 4.096, asi que la seccion casi
// nunca queda completa: ahi el instalador tendra que superponer celda a celda sobre el contenido
// previo, y eso NO es un memcpy. `SeccionResuelta.completa()` publica la cobertura para que nadie
// tenga que suponerla; el camino rapido se reserva para las secciones que si lo cumplan. (mu_mu)
package team.visceral.organellium.polisoma;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.SectionPos;
import net.minecraft.util.SimpleBitStorage;
import team.visceral.organellium.worldgen.celdas.ResolutorCeldas;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

public final class PolisomaBuffer {

    /** Celdas de una seccion (16x16x16). (o_-) */
    public static final int CELDAS_SECCION = 4096;

    /** Seccion ya resuelta, en el formato que consume el instalador. (o_O) */
    public record SeccionResuelta(int seccionX, int seccionY, int seccionZ,
                                  int[] paleta,
                                  short[] indices,
                                  int tocadas,
                                  int bits,
                                  long[] longs) {

        /** true si TODAS las celdas de la seccion tienen candidato (unico caso en que el memcpy
         * es legal sin superponer). (mu_mu) */
        public boolean completa() {
            return this.tocadas == CELDAS_SECCION;
        }

        /** true si toda la seccion acaba con el MISMO estado (caso barato de vanilla: 0 bits). (o_-) */
        public boolean uniforme() {
            return this.bits == 0;
        }
    }

    private final Map<Long, ResolutorCeldas.Seccion> secciones = new LinkedHashMap<>();
    private int ofertas;

    /**
     * Una celda candidata. `claveOrden` es la clave TOTAL de ADR-0023 s1-bis: si llega otra oferta
     * para la misma celda, gana la mayor.
     *
     * <p>El indice dentro de la seccion es el de Minecraft, `x + 16z + 256y` con las coordenadas
     * locales: el MISMO que usa `PalettedContainer` y el que espera `SimpleBitStorage`. (o_O)
     */
    public void ofrecer(int x, int y, int z, int claveOrden, int estadoId) {
        int sx = x >> 4;
        int sy = y >> 4;
        int sz = z >> 4;
        long claveSeccion = SectionPos.asLong(sx, sy, sz);
        ResolutorCeldas.Seccion seccion = this.secciones.get(claveSeccion);
        if (seccion == null) {
            seccion = new ResolutorCeldas.Seccion(CELDAS_SECCION);
            this.secciones.put(claveSeccion, seccion);
        }
        int celda = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        seccion.ofrecerUltimo(celda, claveOrden, estadoId);
        this.ofertas++;
    }

    /** Ofertas recibidas (incluye las que perdieron la resolucion). (o_-) */
    public int ofertas() {
        return this.ofertas;
    }

    /**
     * [DELTA] (2026-10-28) SIEMBRA con el estado PREVIO (ADR-0023 s2-bis). Rellena las 4096 celdas
     * de una seccion con `orden = 0`, de forma que:
     * <ul>
     *   <li>la seccion queda COMPLETA por construccion (el `memcpy` es legal siempre);</li>
     *   <li>cualquier feature (con `orden >= 1`) pisa el terreno, que es lo que hace vanilla.</li>
     * </ul>
     * Sin esto, una vena que toca 40 celdas de 4096 deja la seccion incompleta y el instalador
     * tendria que superponer celda a celda: la deuda que venimos a pagar. (^o^)
     *
     * @param estadoPorCelda estado actual (id) de la celda con indice `x + 16z + 256y`
     */
    public void sembrar(int seccionX, int seccionY, int seccionZ,
                        java.util.function.IntUnaryOperator estadoPorCelda) {
        long claveSeccion = SectionPos.asLong(seccionX, seccionY, seccionZ);
        ResolutorCeldas.Seccion seccion = this.secciones.get(claveSeccion);
        if (seccion == null) {
            seccion = new ResolutorCeldas.Seccion(CELDAS_SECCION);
            this.secciones.put(claveSeccion, seccion);
        }
        for (int celda = 0; celda < CELDAS_SECCION; celda++) {
            seccion.ofrecerUltimo(celda, 0, estadoPorCelda.applyAsInt(celda));
        }
        this.ofertas += CELDAS_SECCION;
    }

    /** Secciones tocadas (las que tienen al menos un candidato). (mu_mu) */
    public int secciones() {
        return this.secciones.size();
    }

    /**
     * Resuelve TODAS las secciones y las devuelve en orden DETERMINISTA de coordenada de seccion
     * (no de insercion: dos emisiones con el mismo contenido y distinto orden de llegada tienen que
     * dar la misma lista). (^o^)
     */
    public List<SeccionResuelta> resolver() {
        List<Long> claves = new ArrayList<>(this.secciones.keySet());
        claves.sort(null);
        List<SeccionResuelta> salida = new ArrayList<>(claves.size());
        for (long clave : claves) {
            salida.add(resolverUna(clave, this.secciones.get(clave)));
        }
        return salida;
    }

    /** Resuelve una seccion: resolutor -> paleta + indices -> empaquetado del ancho de vanilla. (o_-) */
    private static SeccionResuelta resolverUna(long claveSeccion, ResolutorCeldas.Seccion seccion) {
        ResolutorCeldas.Resuelta resuelta = seccion.resolver();
        int[] paleta = resuelta.paleta();
        short[] indices = resuelta.indices();
        int bits = OrganelliumCoralEscritura.bitsDe(paleta.length);
        long[] longs = null;
        if (bits > 0) {
            SimpleBitStorage almacen = new SimpleBitStorage(bits, CELDAS_SECCION);
            for (int c = 0; c < CELDAS_SECCION; c++) {
                if (indices[c] >= 0) {
                    almacen.set(c, indices[c]);
                }
            }
            longs = almacen.getRaw().clone();
        }
        return new SeccionResuelta(
                SectionPos.x(claveSeccion),
                SectionPos.y(claveSeccion),
                SectionPos.z(claveSeccion),
                paleta, indices, resuelta.celdasTocadas(), bits, longs);
    }
}