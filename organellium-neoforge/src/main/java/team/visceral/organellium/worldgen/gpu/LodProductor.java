// [DELTA] (2026-10-29) - Module: neoforge
//
// L1 DEL LOD: EL PRODUCTOR. Convierte las instantaneas de CHUNK REAL en celdas de LOD.
//
// [DELTA] (2026-10-30) EL CAMPO DE DENSIDAD SE RETIRO. Esta capa nacio evaluando el campo
// (`OrganelliumCoralCuadro.superficie`, ~49 evaluaciones exactas por columna) porque nadie mas podia:
// DH y Voxy son consumidores y nosotros generamos. Se retiro por una razon medida: el campo y el
// chunk no coinciden en la costa. Un sesgo de 3-5 bloques basta para que `aguaDe` (techo < nivelMar)
// convierta un bosque en oceano, y eso se lee como un bug, no como un LOD. Un LOD que adivina donde
// no hay dato es indistinguible de un error, y lo fue durante dias. (x_x)
//
// LA TECNICA AHORA ES DE DATO REAL, CON EL GIRO QUE NOS DEJA POR DEBAJO DE DISTANT HORIZONS:
//
//   DH (voxel): guarda la COLUMNA ENTERA de cada chunk (blockstate por seccion, luz, bioma) en una
//               base de datos POR NIVEL de detalle, y luego MALLA voxels por seccion. Coste:
//               ~8-16 B por columna y por nivel, mas un buffer de malla por seccion, mas disco.
//
//   NOSOTROS (altura): UN `short` por columna (512 B por chunk, en RAM, sin persistencia), y los
//               niveles de detalle NO se duplican: todos los anillos muestrean LA MISMA instantanea
//               con un `paso` distinto. Es la idea del mipmap, pero el nivel se elige AL MUESTREAR
//               en vez de hornearse. Coste: 2 B por columna, un array, cero disco, cero duplicacion
//               por nivel. Y el que llena ese array es `LodChunkLoader`, que pide los chunks a
//               `ChunkStatus.SURFACE` (sin carvers, sin features, sin luz, sin entidades): una
//               fraccion del coste de un chunk entero, que es lo que DH no puede hacer.
//
//   La perdida aceptada: sin overhangs a partir del borde de los chunks. A 200+ bloques no se
//   distingue, y es lo que nos compra el orden de magnitud.
//
// QUE PRODUCE CADA CELDA:
//   techo  Y de la superficie mas alta de la celda   (la cara que se dibuja)
//   suelo  Y de la superficie mas baja de la celda   (el canto del escalon)
//   agua   nivel del mar si la celda esta inundada, -1 si no
//
// EL FALDON: con `suelo = techo` cada escalon de altura entre celdas vecinas dejaba un hueco lateral
// (las "placas flotantes" de las capturas). `suelo` es el minimo REAL de las columnas de la celda y
// el mesher lo usa como prisma, asi que el escalon queda tapado por su propio canto. Cuesta 0
// muestras: el barrido de `muestrear` ya pasaba por esas columnas.
//
// DETERMINISMO: solo depende de lo capturado. Mismos chunks = misma rejilla.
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

    /**
     * Bytes por celda en memoria: techo + suelo + agua + material + tinte (5 campos de 32 bits).
     *
     * <p>[DELTA] (2026-10-29) L1.1: era 12 con tres campos. Se declara 28 y no 20 porque un record
     * de 5 enteros lleva la cabecera del objeto; el numero se usa para la sonda de tamano, no para
     * reservar, asi que lo que importa es que no mienta a la baja. (o_-)</p>
     */
    public static final int BYTES_POR_CELDA = 28;

    private static final AtomicInteger CENSO = new AtomicInteger();

    private LodProductor() {
    }

    /**
     * Una celda de LOD.
     *
     * @param techo    Y de la superficie mas alta muestreada en la celda
     * @param suelo    Y de la superficie mas baja muestreada (el faldon del acantilado)
     * @param agua     nivel del agua si la celda esta bajo el mar, {@code -1} si esta seca
     * @param material que textura se pinta (ver {@link LodMateriales}), o
     *                 {@link LodMateriales#SIN_MATERIAL} si no habia resolvedor de bioma
     * @param tinte    color 0xRRGGBB con el que se multiplica la textura
     */
    public record Celda(int techo, int suelo, int agua, byte material, int tinte) {

        /** Celda sin terreno: no se dibuja. */
        public static final Celda VACIA = new Celda(Integer.MIN_VALUE, Integer.MIN_VALUE, -1,
                LodMateriales.SIN_MATERIAL, LodMateriales.BLANCO);

        /**
         * [DELTA] (2026-10-29) L1.1: constructor sin material. Lo usan los tests y el camino que no
         * tiene bioma (servidor sin mundo), y deja la celda en el color provisional de antes. Existe
         * para que anadir el material no obligue a tocar a los que no lo necesitan. (o_-)
         */
        public Celda(int techo, int suelo, int agua) {
            this(techo, suelo, agua, LodMateriales.SIN_MATERIAL, LodMateriales.BLANCO);
        }

        public boolean vacia() {
            return this.techo == Integer.MIN_VALUE;
        }

        /** Hay material decidido: se puede pintar con textura en vez de con la rampa. (o_o) */
        public boolean tieneMaterial() {
            return this.material != LodMateriales.SIN_MATERIAL;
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
    /**
     * [DELTA] (2026-10-30) CORONA de un anillo: {@code hueco <= r < hasta}. PURA, para poder probarla.
     *
     * <p>Es la particion del plano entre anillos, y tiene que ser EXACTA: el hueco culla {@code r <
     * hueco} y este metodo culla {@code r >= hasta}, asi que pasar {@code hasta_k} como el {@code
     * hueco_{k+1}} del anillo siguiente no deja ni solape ni agujero.</p>
     *
     * <p>El bug que esto cierra: solo se cullaba el hueco, o sea que el borde de cada anillo era el
     * CUADRADO de su rejilla. El anillo {@code hasta=544 hueco=512} a paso 4 producia 22.516 celdas
     * donde la corona son 6.690 (las esquinas del cuadrado llegan a r=769) y el anillo siguiente
     * volvia a producirlas desde su propio hueco circular. Costaba 7,4 s por reconstruccion.</p>
     *
     * @param hastaRadio radio exterior en bloques; {@code 0} = sin tope
     */
    public static boolean enCorona(int cxi, int czi, int centroX, int centroZ,
                                   int huecoDesde, int hastaRadio) {
        if (huecoDesde <= 0 && hastaRadio <= 0) {
            return true;
        }

        long dx = (long) cxi - centroX;
        long dz = (long) czi - centroZ;
        long r2 = dx * dx + dz * dz;

        if (huecoDesde > 0 && r2 < (long) huecoDesde * huecoDesde) {
            return false;
        }

        return hastaRadio <= 0 || r2 < (long) hastaRadio * hastaRadio;
    }

    public static boolean enHueco(int cxi, int czi, int centroX, int centroZ, int huecoDesde) {
        if (huecoDesde <= 0) {
            return false;
        }

        // [DELTA] (2026-10-29, noche) CIRCULO, NO CUADRADO. Era Chebyshev y eso deja SIN TERRENO las
        // esquinas del cuadrado: los chunks reales se cargan en un CIRCULO de radio `vista`, asi que
        // la esquina del hueco cuadrado (a vista*1.41 bloques) no tiene ni chunk ni LOD => cielo.
        // Medido en la captura: parches palidos con forma de esquina. Ahora el hueco es euclideo y
        // sigue el mismo contorno que la carga de chunks. El borde exacto no se salta (< estricto):
        // esa celda hace de costura con el anillo de dentro. (x_x)
        long dx = cxi - centroX;
        long dz = czi - centroZ;

        return dx * dx + dz * dz < (long) huecoDesde * huecoDesde;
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
    /**
     * [DELTA] (2026-10-30) CULL EXTERIOR. Sin el, cada anillo producia el CUADRADO de su rejilla
     * menos el circulo del hueco, no la corona: medido, el anillo `hasta=544 hueco=512` (paso 4)
     * declaraba 6.690 celdas de corona y producia **22.516**, porque las esquinas del cuadrado
     * llegan a r=769. Y el anillo siguiente volvia a producir esa misma zona desde su propio hueco
     * circular, asi que la escalera se solapaba consigo misma (28.618 y luego 52.011 celdas) y la
     * banda fina costaba 7,4 s en un solo tick.
     *
     * <p>La particion tiene que ser exacta para no dejar costura: este metodo culla {@code r >=
     * hasta} y el hueco culla {@code r < hueco}. Como cada anillo pasa {@code hasta_k} como su
     * propio {@code hueco_{k+1}}, la union es el plano sin solape y sin agujero. (x_x)</p>
     *
     * @param hastaRadio radio exterior en bloques; {@code 0} = sin tope (comportamiento anterior)
     */
    public static Rejilla producir(OrganelliumCoralCuadro.Ajustes ajustes,
                                   int baseX, int baseZ, int paso, int nX, int nZ,
                                   int nivelMar,
                                   int huecoDesde, int huecoCentroX, int huecoCentroZ,
                                   int hastaRadio) {
        if (ajustes == null || nX <= 0 || nZ <= 0 || paso <= 0) {
            return new Rejilla(baseX, baseZ, paso, 0, 0, new Celda[0]);
        }

        long t0 = System.nanoTime();
        Celda[] celdas = new Celda[nX * nZ];
        // [DELTA] (2026-10-30) Salida de la instantanea: [0] techo (maximo), [1] suelo (minimo).
        // El suelo NO es decorativo: es el faldon que tapa el escalon entre celdas vecinas.
        int[] snChunk = new int[3];
        // [DELTA] (2026-10-30) Cuantas celdas salieron del chunk REAL y no del campo. Es el numero
        // que dice si la segunda pasada esta sirviendo de algo. (o_-)
        int reales = 0;
        int llenas = 0;
        // [DELTA] (2026-10-30) Rango de alturas del anillo. Es lo que separa "ahi hay agua de verdad"
        // de "la altura esta mal": si hMin~-1 y hMax~1 en un anillo de 8.000 celdas, las instantaneas
        // estan vacias y todo cae bajo el nivel del mar, que es exactamente un oceano falso. (x_x)
        int hMin = Integer.MAX_VALUE;
        int hMax = Integer.MIN_VALUE;
        long hSum = 0;
        long hN = 0;
        int saltadas = 0;
        // [DELTA] (2026-10-29) L1.1: censo de materiales del anillo. Es la unica forma de saber que
        // el material se decidio y no salio todo HIERBA por un bioma nulo. (o_-)
        int[] materiales = new int[LodMateriales.N];

        for (int iz = 0; iz < nZ; iz++) {
            for (int ix = 0; ix < nX; ix++) {
                int wx = baseX + ix * paso;
                int wz = baseZ + iz * paso;

                // Hueco interior: la celda la tapa el anillo de dentro, no se muestrea. Y tope
                // exterior: la celda es del anillo de fuera. Los dos tests comparten centro y se
                // calculan una vez (ver `enCorona`). (o_-)
                if (huecoDesde > 0 || hastaRadio > 0) {
                    int cxi = wx + (paso >> 1);
                    int czi = wz + (paso >> 1);

                    if (!enCorona(cxi, czi, huecoCentroX, huecoCentroZ, huecoDesde, hastaRadio)) {
                        celdas[ix + nX * iz] = Celda.VACIA;
                        saltadas++;
                        continue;
                    }
                }

                int techo;
                int suelo;

                // [DELTA] (2026-10-30) UNA SOLA FUENTE: EL CHUNK REAL, ESTILO DISTANT HORIZONS.
                //
                // El campo de densidad se retiro entero (pintaba agua donde habia bosque, terraplenes
                // falsos y placas flotantes). Ahora la celda solo existe si hay instantanea de chunk;
                // si no la hay queda VACIA y NO se inventa terreno. Eso hace que el borde del LOD
                // sea el borde real de lo cargado, que es lo unico honesto: un LOD que adivina es
                // indistinguible de un bug, y lo fue. (x_x)
                if (!SnapshotChunks.muestrear(wx, wz, paso, snChunk)) {
                    celdas[ix + nX * iz] = Celda.VACIA;
                    saltadas++;
                    continue;
                }

                techo = snChunk[0];
                suelo = snChunk[1];
                reales++;

                int agua = aguaDe(techo, nivelMar);

                if (techo != Integer.MIN_VALUE) {
                    if (techo < hMin) {
                        hMin = techo;
                    }

                    if (techo > hMax) {
                        hMax = techo;
                    }

                    hSum += techo;
                    hN++;
                }

                // [DELTA] (2026-10-29) L1.1: material y tinte de la celda. UNA consulta de bioma por
                // celda (el centro), no cuatro: el material es del bioma, no de la esquina. Si no hay
                // resolvedor (servidor sin mundo, o el productor sin `Ajustes.de`) la celda queda
                // SIN_MATERIAL y se pinta con la rampa de siempre. (o_-)
                byte material = LodMateriales.SIN_MATERIAL;
                int tinte = LodMateriales.BLANCO;
                int cx = wx + (paso >> 1);
                int cz = wz + (paso >> 1);

                // [DELTA] (2026-10-30) PRIMERO EL BLOQUE, DESPUES EL BIOMA. `snChunk[2]` es el
                // material del bloque superficial de la columna mas alta de la celda, leido del
                // chunk real. Si no decide (arena de playa, badlands, bloques raros) se cae al bioma
                // de siempre, que es el camino que ya estaba probado. (o_-)
                if (agua >= 0 && techo < agua) {
                    material = LodMateriales.AGUA;
                } else if (snChunk[2] >= 0) {
                    material = (byte) snChunk[2];
                }

                if (ajustes.bioma() != null) {
                    var bioma = ajustes.bioma().en(cx, cz, techo);

                    if (material < 0) {
                        material = LodMateriales.materialDe(bioma, techo, agua, nivelMar);
                    }

                    tinte = LodMateriales.tinteDe(material, bioma, cx, cz);
                }

                if (material >= 0 && material < materiales.length) {
                    materiales[material]++;
                }

                celdas[ix + nX * iz] = new Celda(techo, suelo, agua, material, tinte);

                if (techo != Integer.MIN_VALUE) {
                    llenas++;
                }
            }
        }

        Rejilla r = new Rejilla(baseX, baseZ, paso, nX, nZ, celdas);

        // Sonda de desarrollo: coste y tamaño del anillo. Sin esto no hay puerta L1.
        // [DELTA] (2026-10-30) TOPE 200 Y NO 32. Con 32 el censo se agotaba en las PRIMERAS
        // reconstrucciones, asi que los numeros que se leian no eran los de la posicion de la foto: la
        // sonda decia `hierba=5830 agua=2732` mientras la captura era un mar. Un instrumento que
        // muestrea otro momento es peor que no tenerlo. (x_x)
        if (SONDA && CENSO.incrementAndGet() <= 200) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            LOGGER.info("[lod] base=({},{}) paso={} celdas={} llenas={} saltadas={} bytes={} ms={} mat={} reales={} h={}..{} media={}",
                    baseX, baseZ, paso, celdas.length, llenas, saltadas, r.bytes(), ms,
                    censo(materiales), reales, hMin, hMax, hN == 0 ? "-" : String.valueOf(hSum / hN));
        }

        return r;
    }

    /**
     * [DELTA] (2026-10-29) L1.1: censo de materiales en una linea (`hierba=1200 arena=300 ...`).
     *
     * <p>Existe porque el fallo silencioso de esta capa es que el bioma salga {@code null} y TODAS
     * las celdas caigan en la rampa provisional: el LOD se ve, y se ve mal, sin un error en el log.
     * Con esta linea se ve de un golpe que materiales se decidieron. (o_O)</p>
     */
    static String censo(int[] materiales) {
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < materiales.length; i++) {
            if (materiales[i] <= 0) {
                continue;
            }

            if (sb.length() > 0) {
                sb.append(' ');
            }

            sb.append(LodMateriales.nombre((byte) i)).append('=').append(materiales[i]);
        }

        return sb.length() == 0 ? "ninguno" : sb.toString();
    }
}
