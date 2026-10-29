// [DELTA] (2026-10-29) - Module: neoforge
//
// L1 DEL LOD: EL PRODUCTOR. Convierte el CAMPO en celdas de LOD, sin generar un solo chunk.
//
// POR QUE ESTO ES LO UNICO QUE NADIE MAS PUEDE HACER: Distant Horizons y Voxy son CONSUMIDORES:
// reciben chunks ya generados y los degradan. Nosotros generamos el mundo, asi que la celda de LOD
// se puede sacar DIRECTAMENTE del campo de densidad a la resolucion que pida el anillo. No hay
// chunk 1:1 que degradar, no hay base de datos de la que leer.
//
// EL PRIMITIVO: `OrganelliumCoralCuadro.superficie(x, z, ajustes, cache)` da la altura de la
// superficie de UNA columna evaluando el router de densidad. Es calculo puro: no toca chunks, no
// pide al servidor, no bloquea. Se puede llamar desde un hilo de fondo.
//
// EL COSTE MANDA EL DISENO: `superficie` hace ~49 evaluaciones EXACTAS de densidad por columna
// (documentado en `OrganelliumCoralRinon:42`). Por eso:
//   - se comparte UN cache (`SuperficiesDeMemoria`) para toda la rejilla, no uno por celda;
//   - se produce por ANILLOS y en hilo de fondo, nunca de golpe en el tick;
//   - el numero de muestras por celda es configurable (1 = centro, 2 = 4 esquinas).
//
// QUE PRODUCE CADA CELDA (12 B):
//   techo  Y de la superficie mas alta de la celda   (la cara que se dibuja)
//   suelo  Y de la superficie mas baja de la celda   (el faldon del acantilado)
//   agua   nivel del mar si la celda esta inundada, -1 si no
//
// LO QUE TODAVIA NO PRODUCE: el bloque superficial y el tinte de bioma (hacen falta para el color),
// y la SEGUNDA superficie de verdad (overhang: aire DEBAJO del solido). Hoy `suelo` es "la superficie
// mas baja de la celda", que da el faldon del acantilado pero no un arco. Se anade en L1.1; el
// contrato de la celda no cambia porque el campo ya esta reservado. (o_-)
//
// DETERMINISMO: solo depende de (x, z) y la semilla. Misma semilla = misma rejilla.
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Productor de celdas de LOD desde el campo de densidad. Ver la cabecera del fichero.
 *
 * <p>Vive en el paquete {@code gpu} porque `superficie` y `Ajustes` son de visibilidad de paquete
 * en {@link OrganelliumCoralCuadro}. Moverlo a un paquete propio obligaria a abrir esa superficie
 * publica, y no hay razon: aqui solo se usa el evaluador de campo.</p>
 */
public final class LodProductor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-LOD");

    /**
     * Sonda del productor. Material de desarrollo (regla del 29-10): apagada por defecto y
     * guardada en el punto de llamada, asi que C2 la borra cuando esta off. (μ_μ)
     */
    public static final boolean SONDA = Boolean.getBoolean("organellium.lod.sonda");

    /** Bytes por celda en memoria: techo + suelo + agua. */
    public static final int BYTES_POR_CELDA = 12;

    private static final AtomicInteger CENSO = new AtomicInteger();

    private LodProductor() {
    }

    /**
     * Una celda de LOD.
     *
     * @param techo Y de la superficie mas alta muestreada en la celda
     * @param suelo Y de la superficie mas baja muestreada (el faldon del acantilado)
     * @param agua  nivel del agua si la celda esta bajo el mar, {@code -1} si esta seca
     */
    public record Celda(int techo, int suelo, int agua) {

        /** Celda sin terreno: no se dibuja. */
        public static final Celda VACIA = new Celda(Integer.MIN_VALUE, Integer.MIN_VALUE, -1);

        public boolean vacia() {
            return this.techo == Integer.MIN_VALUE;
        }
    }

    /**
     * Rejilla de celdas de un anillo.
     *
     * @param baseX  X del mundo de la esquina (0,0) de la rejilla
     * @param baseZ  Z del mundo de la esquina (0,0)
     * @param paso   bloques por celda (16, 32 o 64: la resolucion del anillo)
     * @param nX     celdas en X
     * @param nZ     celdas en Z
     */
    public record Rejilla(int baseX, int baseZ, int paso, int nX, int nZ, Celda[] celdas) {

        public Celda en(int ix, int iz) {
            if (ix < 0 || iz < 0 || ix >= this.nX || iz >= this.nZ) {
                return Celda.VACIA;
            }
            return this.celdas[ix + this.nX * iz];
        }

        public long bytes() {
            return (long) this.celdas.length * BYTES_POR_CELDA;
        }

        /** Coordenada de mundo del CENTRO de la celda (para depurar y para el culling). */
        public double centroX(int ix) {
            return this.baseX + (ix + 0.5d) * this.paso;
        }

        public double centroZ(int iz) {
            return this.baseZ + (iz + 0.5d) * this.paso;
        }
    }

    // ---------------------------------------------------------------- agregacion PURA (testeable)

    /**
     * Techo de la celda: la superficie mas ALTA de las muestras.
     *
     * <p>Se redondea hacia abajo porque una altura de 63,99 significa que el bloque solido mas alto
     * empieza en 63: redondear hacia arriba pondria el quad un bloque por encima del terreno.</p>
     */
    public static int techoDe(double[] muestras) {
        double max = Double.NEGATIVE_INFINITY;
        for (double s : muestras) {
            if (s > max) {
                max = s;
            }
        }
        return max == Double.NEGATIVE_INFINITY ? Integer.MIN_VALUE : (int) Math.floor(max);
    }

    /** Suelo de la celda: la superficie mas BAJA de las muestras (el faldon del acantilado). */
    public static int sueloDe(double[] muestras) {
        double min = Double.POSITIVE_INFINITY;
        for (double s : muestras) {
            if (s < min) {
                min = s;
            }
        }
        return min == Double.POSITIVE_INFINITY ? Integer.MIN_VALUE : (int) Math.floor(min);
    }

    /**
     * Nivel de agua de la celda: el nivel del mar si el terreno queda por debajo, {@code -1} si no.
     *
     * <p>Es la regla del acuifero en los oceanos: por debajo del nivel del mar el agua llena hasta
     * el. No modela lagos colgados ni rios (eso es V4).</p>
     */
    public static int aguaDe(int techo, int nivelMar) {
        if (techo == Integer.MIN_VALUE) {
            return -1;
        }
        return techo < nivelMar ? nivelMar : -1;
    }

    // ------------------------------------------------------------------------- produccion (campo)

    /**
     * ¿Esta el centro de esta celda dentro del hueco interior? PURA, para poder probarla.
     *
     * <p>Chebyshev (cuadrado) y con `<` estricto: el borde del hueco NO se salta, porque la celda
     * del borde es justo la que hace de costura con el anillo de dentro.</p>
     */
    public static boolean enHueco(int cxi, int czi, int centroX, int centroZ, int huecoDesde) {
        if (huecoDesde <= 0) {
            return false;
        }
        return Math.max(Math.abs(cxi - centroX), Math.abs(czi - centroZ)) < huecoDesde;
    }

    /**
     * Produce una rejilla de celdas desde el campo.
     *
     * <p><b>Hilo</b>: pensado para un hilo de fondo. `superficie` es calculo puro (router de
     * densidad) y el cache se crea aqui, asi que no comparte estado con nadie.</p>
     *
     * @param ajustes    ajustes del generador (salida de `Ajustes.de`)
     * @param baseX      X del mundo de la esquina
     * @param baseZ      Z del mundo de la esquina
     * @param paso       bloques por celda (la resolucion del anillo)
     * @param nX         celdas en X
     * @param nZ         celdas en Z
     * @param nivelMar   nivel del mar del generador (`NoiseGeneratorSettings.seaLevel()`)
     * @param muestras   1 = solo el centro; 2 = las 4 esquinas (da el faldon del acantilado)
     */
    public static Rejilla producir(OrganelliumCoralCuadro.Ajustes ajustes,
                                   int baseX, int baseZ, int paso, int nX, int nZ,
                                   int nivelMar, int muestras) {
        return producir(ajustes, baseX, baseZ, paso, nX, nZ, nivelMar, muestras, 0, 0, 0);
    }

    /**
     * Igual que la version anterior pero **saltando el hueco interior**.
     *
     * <p>POR QUE: cada anillo se produce como un cuadrado centrado en el jugador, y el interior de
     * un anillo grueso ya lo cubre el anillo fino. Sin el hueco, el anillo A tira el 25 % de su
     * trabajo y los tres juntos ~35 %, todo en `superficie` (que son ~49 evaluaciones exactas de
     * densidad por columna). El ahorro es real y no cambia ni un pixel: esas celdas no se dibujan
     * porque las tapa el anillo de dentro. (x_x)</p>
     *
     * <p>El hueco es **Chebyshev** (cuadrado, no circulo) porque asi encaja exacto con la rejilla de
     * celdas: una celda se salta entera o no se salta, no hay medias celdas.</p>
     *
     * @param huecoDesde    radio en bloques del hueco; {@code 0} = sin hueco
     * @param huecoCentroX  X del mundo del centro del hueco (el jugador)
     * @param huecoCentroZ  Z del mundo del centro del hueco
     */
    public static Rejilla producir(OrganelliumCoralCuadro.Ajustes ajustes,
                                   int baseX, int baseZ, int paso, int nX, int nZ,
                                   int nivelMar, int muestras,
                                   int huecoDesde, int huecoCentroX, int huecoCentroZ) {
        if (ajustes == null || nX <= 0 || nZ <= 0 || paso <= 0) {
            return new Rejilla(baseX, baseZ, paso, 0, 0, new Celda[0]);
        }

        long t0 = System.nanoTime();
        Celda[] celdas = new Celda[nX * nZ];
        // UN cache para TODA la rejilla: la superficie de una columna se reusa entre celdas
        // vecinas. Con un cache por celda se tiraria el ahorro (y `superficie` son ~49
        // evaluaciones exactas por columna). (x_x)
        var donde = new OrganelliumCoralRinon.SuperficiesDeMemoria(ajustes.memoria());
        double[] buf = new double[muestras >= 2 ? 4 : 1];
        int llenas = 0;
        int saltadas = 0;

        for (int iz = 0; iz < nZ; iz++) {
            for (int ix = 0; ix < nX; ix++) {
                int wx = baseX + ix * paso;
                int wz = baseZ + iz * paso;

                // Hueco interior: la celda la tapa el anillo de dentro, no se muestrea.
                if (huecoDesde > 0) {
                    int cxi = wx + (paso >> 1);
                    int czi = wz + (paso >> 1);

                    if (enHueco(cxi, czi, huecoCentroX, huecoCentroZ, huecoDesde)) {
                        celdas[ix + nX * iz] = Celda.VACIA;
                        saltadas++;
                        continue;
                    }
                }

                if (muestras >= 2) {
                    // Las 4 esquinas de la celda: el max da el techo y el min el faldon.
                    buf[0] = OrganelliumCoralCuadro.superficie(wx, wz, ajustes, donde);
                    buf[1] = OrganelliumCoralCuadro.superficie(wx + paso, wz, ajustes, donde);
                    buf[2] = OrganelliumCoralCuadro.superficie(wx, wz + paso, ajustes, donde);
                    buf[3] = OrganelliumCoralCuadro.superficie(wx + paso, wz + paso, ajustes, donde);
                } else {
                    buf[0] = OrganelliumCoralCuadro.superficie(
                            wx + (paso >> 1), wz + (paso >> 1), ajustes, donde);
                }

                int techo = techoDe(buf);
                int suelo = sueloDe(buf);
                celdas[ix + nX * iz] = new Celda(techo, suelo, aguaDe(techo, nivelMar));

                if (techo != Integer.MIN_VALUE) {
                    llenas++;
                }
            }
        }

        Rejilla r = new Rejilla(baseX, baseZ, paso, nX, nZ, celdas);

        // Sonda de desarrollo: coste y tamaño del anillo. Sin esto no hay puerta L1.
        if (SONDA && CENSO.incrementAndGet() <= 32) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            LOGGER.info("[lod] base=({},{}) paso={} celdas={} llenas={} saltadas={} bytes={} ms={} muestras={}",
                    baseX, baseZ, paso, celdas.length, llenas, saltadas, r.bytes(), ms, muestras);
        }

        return r;
    }
}
