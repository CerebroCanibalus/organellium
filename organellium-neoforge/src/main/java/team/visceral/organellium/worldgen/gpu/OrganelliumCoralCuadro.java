// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import team.visceral.organellium.worldgen.Sondas;
import team.visceral.organellium.worldgen.corazon.G0;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;

import java.util.List;
import java.util.function.Predicate;

/**
 * [DELTA] I4: EL CUADRO DE LA CELDA (el encadenado completo del coral).
 *
 * <p>ESTA CLASE ES LA QUE CONVIERTE "6 kernels" EN "un trozo de mundo":
 * <pre>
 *   medula (la GPU)            el campo por bloque
 *     + bigote (la CPU)        la barba de las estructuras (solo dentro de sus cajas)
 *   -&gt; corona (la GPU)         la iso-altura por columna
 *   -&gt; monda (la GPU)          roca / aire
 *   -&gt; riÃƒÆ’Ã‚Â±on (la GPU)          agua / lava / nada
 *   -&gt; componer               la base (un id de paleta por bloque)
 *   -&gt; reglas (la GPU)         la piel (hierba, tierra, grava...)
 *   = CUADRO                   la paleta + un id por bloque
 * </pre>
 *
 * <p>LAS TABLAS DE LAS REGLAS SON DE VANILLA TAL CUAL: {@code surfaceDepth} y
 * {@code surfaceSecondary} salen del {@code SurfaceSystem} del mundo
 * ({@code RandomState.surfaceSystem()}), el {@code minSurfaceLevel} es el del
 * {@code SurfaceRules.Context} (los 4 niveles de superficie de la celda de 16 con su lerp2), el
 * bit de {@code steep} usa el heightmap del CHUNK (con su recorte 0..15, como vanilla) y el de
 * {@code temperature} el bioma de la columna.
 *
 * <p>LA CORONA DE LAS REGLAS NO ES LA DE LA MONDA (landmine medida en C4): la maquina de estados
 * arranca en {@code WORLD_SURFACE_WG + 1} = el bloque mas alto <b>con el agua dentro</b> =&gt; aqui
 * se recalcula sobre la base ya compuesta (una pasada barata) y no se reusa la de la monda.
 */
public final class OrganelliumCoralCuadro {

    private OrganelliumCoralCuadro() {
    }

    /**
     * [DELTA] El bioma de una columna (el {@code BiomeManager} o los biomas del chunk).
     *
     * <p>[DELTA] (2026-10-26) AHORA LLEVA LA Y. Vanilla no muestrea el bioma de una columna "a una
     * altura": lo resuelve EN LA Y DEL BLOQUE que esta evaluando
     * ({@code SurfaceRules.Context.updateY -> biomeGetter.apply(pos.set(x, y, z))}, y `updateY` se
     * llama dentro del bucle de bloques de `SurfaceSystem.buildSurface`). Con la Y fija al nivel
     * del mar, una playa a y=70 cuyo bioma a y=63 es badlands recibia las reglas de la MESA (el
     * sintoma reportado) y una montana recibia la superficie del bioma de la costa. (¬_¬)
     */
    public interface BiomaDeColumna {
        net.minecraft.core.Holder<Biome> en(int x, int z, int y);
    }

    /** [DELTA] Todo lo que el cuadro necesita del mundo (se arma UNA vez por mundo). */
    /**
     * [DELTA] (2026-10-26) LA RESOLUCION DEL LATTICE, EN UN SOLO SITIO.
     *
     * <p>POR QUE EXISTE: `cellW`/`cellH` los usan CUATRO componentes (la `Cell` -> `slotParams` ->
     * `upsample`; `Ajustes.cellHeight` -> el tablero y las tablas; y `Parametros` del rinon). Si se
     * cambia en uno solo se DESINCRONIZAN y el terreno sale mal **sin un solo error**. Aqui hay una
     * unica funcion y todos leen de ella.
     *
     * <p>EL FLAG: {@code -Dorganellium.coral.cellW=8 -Dorganellium.coral.cellH=16} (vanilla: 4 y 8).
     * Es un **intercambio de calidad**: el lattice pasa de 17x17x49 = 14.161 puntos a 9x9x25 =
     * 2.025 => **7x menos trabajo de arbol**, a cambio de una interpolacion mas gruesa (mas error
     * entre esquinas, terreno un poco mas "cuadriculado" en pendientes).
     *
     * <p>CUIDADO: `cellW` TIENE que dividir a `blocksX` (64) y `cellH` a la altura de la celda, o
     * la geometria del lattice deja de cuadrar. (⌒‿⌒)
     */
    public static int cellW(net.minecraft.world.level.levelgen.NoiseSettings s) {
        return Math.max(1, Integer.getInteger("organellium.coral.cellW", s.getCellWidth()));
    }

    /** [DELTA] (2026-10-26) Ver {@link #cellW}. */
    public static int cellH(net.minecraft.world.level.levelgen.NoiseSettings s) {
        return Math.max(1, Integer.getInteger("organellium.coral.cellH", s.getCellHeight()));
    }

    public record Ajustes(RandomState estado, NoiseRouter router, PositionalRandomFactory azar,
                          OrganelliumGpuRinon.AguaGlobal global,
                          int minY, int altura, int cellHeight,
                          Object reglas, int minGenY, int genDepth,
                          OrganelliumCoralEscritura.Paleta paleta,
                          double threshold, int banda,
                          BiomaDeColumna bioma,
                          OrganelliumCoralRinon.Memoria memoria) {

        /** [DELTA] Los ajustes a partir de los del generador (vanilla). */
        public static Ajustes de(RandomState estado, NoiseGeneratorSettings ajustes, Object reglas,
                                 OrganelliumCoralEscritura.Paleta paleta, double threshold,
                                 int banda, BiomaDeColumna bioma) {
            var params = OrganelliumCoralRinon.parametros(ajustes);
            return new Ajustes(estado, estado.router(), estado.aquiferRandom(), params.global(),
                    params.minY(), params.altura(), params.cellHeight(), reglas,
                    params.minY(), params.altura(), paleta, threshold, banda, bioma,
                    new OrganelliumCoralRinon.Memoria());
        }
    }

    /**
     * [DELTA] El cuadro de una celda, o {@code null} si el esqueleto aun no esta (se PIDE y la CPU
     * no espera: lo decide el {@code OrganelliumCoral.Session}).
     */
    public static OrganelliumCoralEscritura.Cuadro producir(OrganelliumCoral.Session sesion,
                                                            StructureManager sm, Ajustes a) {
        // [DELTA] (2026-10-22) LA RUTA CRITICA SE DECLARA: mientras esto corre, la onda de
        // esqueletos cede la GPU (ver CUADROS_EN_VUELO). (^o^)
        OrganelliumGpuRegionProducer.CUADROS_EN_VUELO.incrementAndGet();
        int prioAnterior = OrganelliumGpuDispatcher.entrarCuadro();
        try {
            return producirInterno(sesion, sm, a);
        } finally {
            OrganelliumGpuDispatcher.salir(prioAnterior);
            OrganelliumGpuRegionProducer.CUADROS_EN_VUELO.decrementAndGet();
        }
    }

    private static OrganelliumCoralEscritura.Cuadro producirInterno(
            OrganelliumCoral.Session sesion, StructureManager sm, Ajustes a) {
        // [DELTA] (2026-10-23) EL CAMINO RESIDENTE: el campo NO vuelve a la CPU.
        return producirResidente(sesion, a);
    }

    /**
     * [DELTA] (2026-10-23) LA CADENA RESIDENTE (el campo NO toca la CPU): es la unica via de
     * produccion del Corazon y del camino a demanda.
     *
     * @return {@code null} si el esqueleto no esta (se PIDE: la CPU no espera).
     */
    public static OrganelliumCoralEscritura.Cuadro producirResidente(
            OrganelliumCoral.Session sesion, Ajustes a) {
        if (!OrganelliumCoralGpu.RESIDENTE) {
            float[] medula = sesion.medula();
            return medula == null ? null : ensamblar(sesion.cell(), medula, null, a);
        }
        return ensamblarResidente(sesion, a);
    }

    /**
     * [DELTA] (2026-10-23) EL CUADRO ENTERO EN LA GPU (el pipeline residente).
     *
     * <p>LA CADENA, TAL CUAL, SIN QUE EL CAMPO TOQUE LA CPU:
     * <pre>
     *   medula (sesion)  -&gt; corona -&gt; monda -&gt; rinon -&gt; componer -&gt; reglas -&gt; topes -&gt; empaquetar
     * </pre>
     * Lo unico que vuelve al host son las tablas por columna de las reglas (4.096 ints), los topes
     * (4.096 ints) y las SECCIONES ya empaquetadas (el formato del juego).
     *
     * @return {@code null} si el esqueleto no esta (se PIDE: la CPU no espera).
     */
    private static OrganelliumCoralEscritura.Cuadro ensamblarResidente(
            OrganelliumCoral.Session sesion, Ajustes a) {
        long t0 = System.nanoTime();
        OrganelliumCoral.Cell celda = sesion.cell();
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int bx0 = celda.startX();
        int by0 = celda.minYCell() * celda.cellH();
        int bz0 = celda.startZ();

        OrganelliumCoralEscritura.Paleta paleta = a.paleta();
        int bits = OrganelliumCoralGpu.bitsDe(paleta.tamano());
        OrganelliumCoralGpu.Construccion cons =
                OrganelliumCoralGpu.construccion(dev, bx, by, bz, bits);
        long bufLat = cons.bufLat(sesion.fillerCount() * celda.latSize());
        long pMed = GpuPeajes.t0();   // [DELTA] 28/10 peaje: la medula por celda (x_x)
        boolean medOk = sesion.medulaEnGpu(bufLat, cons.bufField());
        GpuPeajes.hito(GpuPeajes.MEDULA, pMed);
        if (!medOk) {
            return null;
        }
        long t1 = System.nanoTime();
        return cadenaResidente(celda, a, cons, t0, t1);
    }

    /**
     * [DELTA] (2026-10-23) LA MISMA CADENA CON EL CAMPO YA SUBIDO: es la PUERTA de paridad del
     * camino residente (compara bloque a bloque contra {@link #ensamblar}, el camino por bloque).
     */
    public static OrganelliumCoralEscritura.Cuadro ensamblarResidentePruebas(
            OrganelliumCoral.Cell celda, float[] medula, Ajustes a) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int bits = OrganelliumCoralGpu.bitsDe(a.paleta().tamano());
        OrganelliumCoralGpu.Construccion cons = OrganelliumCoralGpu.construccion(dev,
                celda.blocksX(), celda.blocksY(), celda.blocksZ(), bits);
        long t0 = System.nanoTime();
        OrganelliumCoralGpu.subirCampo(dev, cons, medula);
        return cadenaResidente(celda, a, cons, t0, System.nanoTime());
    }

    /**
     * [DELTA] (2026-10-23) <b>SEMBRAR</b>: el cuerpo de {@link #ensamblarResidente} hasta
     * {@link #faseEnviar}, con el juego de buffers que diga {@code slotB}. Devuelve {@code null} si el
     * esqueleto no esta (la CPU no espera).
     *
     * <p>Con esto el latido puede tener UNA celda sembrada mientras cosecha la anterior: el
     * solapamiento es entre celdas, porque dentro las etapas son dependientes.
     */
    public static EnVuelo sembrarResidente(OrganelliumCoral.Session sesion, Ajustes a,
                                           boolean slotB) {
        long t0 = System.nanoTime();
        OrganelliumCoral.Cell celda = sesion.cell();
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int bits = OrganelliumCoralGpu.bitsDe(a.paleta().tamano());
        OrganelliumCoralGpu.Construccion cons = slotB
                ? OrganelliumCoralGpu.construccionB(dev, bx, by, bz, bits)
                : OrganelliumCoralGpu.construccion(dev, bx, by, bz, bits);
        long bufLat = cons.bufLat(sesion.fillerCount() * celda.latSize());
        // [DELTA] (2026-10-24) Hitos de SEMBRAR (diagnostico): `faseCosechar` ya probo 270 ms,
        // asi que los ~20 s por entrega estan AQUI (esqueleto, subida, corona, monda o enviar).
        StringBuilder repS = PROFILING ? new StringBuilder(128) : null;
        long hMed0 = hito(dev, "arranqueS", repS, 0);
        long pMed = GpuPeajes.t0();   // [DELTA] 28/10 peaje: la medula por celda (x_x)
        boolean medOk = sesion.medulaEnGpu(bufLat, cons.bufField());
        GpuPeajes.hito(GpuPeajes.MEDULA, pMed);
        if (!medOk) {
            return null;
        }
        long hMed1 = hito(dev, "medulaGpu", repS, hMed0);
        long t1 = System.nanoTime();
        EnVuelo vuelo = faseEnviar(celda, a, cons, t0, t1);
        if (PROFILING && repS != null) {
            hito(dev, "sembrarFin", repS, hMed1);
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] repartoSembrar celda({},{}) {}",
                    celda.startX(), celda.startZ(), repS);
        }
        return vuelo;
    }

    /**
     * [DELTA] (2026-10-23) <b>EN VUELO</b>: la fase de ENVIO hecha y la de COSECHA pendiente.
     * Es el estado intermedio del pipeline de dos celdas (el que permite que la GPU trabaje en la
     * celda N+1 mientras la CPU hace las tablas de la N).
     */
    public static final class EnVuelo {
        private final OrganelliumCoral.Cell celda;
        private final Ajustes a;
        private final OrganelliumCoralGpu.Construccion cons;
        private final OrganelliumCoralRinon.Tablero tablero;
        private final long t0;
        private final long t1;
        private final long t2;
        /** [DELTA] El barrido de superficies EN VUELO (su cola es propia: solapa de verdad). */
        private final OrganelliumCoralSuperficieGpu.Pendiente sup;
        /** [DELTA] (2026-10-28) La copia de alturas EN VUELO (ADR-0027 D1). */
        private final OrganelliumCoralGpu.CopiaAlturas alturas;

        private EnVuelo(OrganelliumCoral.Cell celda, Ajustes a,
                        OrganelliumCoralGpu.Construccion cons,
                        OrganelliumCoralRinon.Tablero tablero, long t0, long t1, long t2,
                        OrganelliumCoralSuperficieGpu.Pendiente sup,
                        OrganelliumCoralGpu.CopiaAlturas alturas) {
            this.celda = celda;
            this.a = a;
            this.cons = cons;
            this.tablero = tablero;
            this.t0 = t0;
            this.t1 = t1;
            this.t2 = t2;
            this.sup = sup;
            this.alturas = alturas;
        }

        /** La celda que se esta cociendo (para la sonda y para el que la pida). */
        public OrganelliumCoral.Cell celda() {
            return this.celda;
        }

        /** Cuanto lleva en vuelo desde el envio (para la sonda del pipeline). */
        public long msEnVuelo() {
            return (System.nanoTime() - this.t2) / 1_000_000L;
        }
    }

    /**
     * [DELTA] (2026-10-23) <b>FASE 1 - ENVIAR</b>: todo lo que NO necesita el tablero.
     *
     * <p>Corona y monda son GPU puras; el tablero de superficies se crea aqui. Separar esta fase es lo
     * que permite (a) encadenar la celda siguiente antes de cosechar esta, y (b) mover el barrido de
     * superficies a {@link OrganelliumCoralSuperficieGpu#enviar} (lectura NO bloqueante, ya probada por
     * `SuperficieAsyncTest`) sin tocar el resto de la cadena.
     *
     * <p><b>POR QUE NO SE PUEDE SOLAPAR MAS DENTRO DE UNA CELDA</b>: las etapas siguientes
     * (`tablasRinon`, `tablasDeReglas`) NECESITAN el tablero, asi que el solapamiento es entre celdas.
     */
    public static EnVuelo faseEnviar(OrganelliumCoral.Cell celda, Ajustes a,
                                     OrganelliumCoralGpu.Construccion cons, long t0, long t1) {
        // [DELTA] (2026-10-30, G0) El ENVIO de la celda: barba, corona, monda, tablero y el
        // barrido de superficies. Con la bandera apagada no se lee el reloj. (o_-)
        long g0 = G0.t0();
        // [DELTA] 28/10 peaje: denominador de los ratios. Va AQUI porque el camino vivo del
        // latido entra por `sembrarResidente` -> `faseEnviar`, no por `producir()`. (x_x)
        GpuPeajes.celda();
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        StringBuilder repF = PROFILING ? new StringBuilder(128) : null;
        long hF0 = hito(dev, "arranqueF", repF, 0);
        // [DELTA] (2026-10-26) LA BARBA DE LA CELDA, SI HAY ESTRUCTURAS. Antes estos dos kernels
        // recibian 0 (sin barba) y el chunk se CEDIA a vanilla cuando habia estructura: eso dejaba
        // terreno de vanilla pegado al del coral (montanas cortadas a la mitad, escalones).
        // Ahora la barba viaja al device y el chunk se sirve como cualquier otro. (￣ε￣＠)
        float[] barba = OrganelliumCoralBigote.tomar(celda);
        ULTIMA_BARBA = barba;
        // [DELTA] (2026-10-26) CENSO DE LA BARBA AQUI, donde esta en la mano (en el otro metodo es
        // null por hilo). La corona se calcula con `field + barba`: si la barba es positiva en lo
        // alto, la corona sube al techo y la monda rellena roca hasta ahi. Eso es el muro. (o_O)
        if (barba != null && SONDA_BARBA_N.incrementAndGet() <= 4) {
            int nzB = 0;
            float mxB = 0.0f;
            int mxQ = -1;
            // [DELTA] (2026-10-26) EL MAXIMO DE ARRIBA (y > 200) es el numero que decide: en el
            // techo el campo vale -0,025, asi que una barba de +0,027 basta para volver la columna
            // entera roca (la corona salta al techo y `monda` rellena todo). (o_O)
            float mxAlto = 0.0f;
            int mxAltoQ = -1;
            for (int q = 0; q < barba.length; q++) {
                if (barba[q] != 0.0f) {
                    nzB++;
                    if (Math.abs(barba[q]) > Math.abs(mxB)) {
                        mxB = barba[q];
                        mxQ = q;
                    }
                    int yy = a.minY() + (q / bx) % by;
                    if (yy > 200 && Math.abs(barba[q]) > Math.abs(mxAlto)) {
                        mxAlto = barba[q];
                        mxAltoQ = q;
                    }
                }
            }
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU barba] celda({},{}) noCero={} max={} en ({},{},{})"
                            + " | maxArriba(y>200)={} en ({},{},{})",
                    celda.startX(), celda.startZ(), nzB, mxB,
                    mxQ < 0 ? "-" : String.valueOf(celda.startX() + mxQ % bx),
                    mxQ < 0 ? "-" : String.valueOf(a.minY() + (mxQ / bx) % by),
                    mxQ < 0 ? "-" : String.valueOf(celda.startZ() + mxQ / (bx * by)),
                    mxAlto,
                    mxAltoQ < 0 ? "-" : String.valueOf(celda.startX() + mxAltoQ % bx),
                    mxAltoQ < 0 ? "-" : String.valueOf(a.minY() + (mxAltoQ / bx) % by),
                    mxAltoQ < 0 ? "-" : String.valueOf(celda.startZ() + mxAltoQ / (bx * by)));
        }
        long bufBarba = cons.bufBeard(barba);
        // [DELTA] (2026-10-29) V2 OCEANOS PROFUNDOS: el desplazamiento de la corona SE APLICA
        // AQUI, DESPUES del corona y ANTES de la monda. Por que ahi: la monda, el rinon y las
        // reglas leen la altura de la corona (bufHeights en VRAM / cons.alturas en host), y el
        // sesgo tiene que entrar ANTES de TODOS. Por que desplazando la ALTURA y no el campo: el
        // campo vive en ~[-1,+1] y un sesgo de -8 blocks lo deja todo negativo => corona sin
        // superficie (h=-1) => columna entera de agua; ver el Javadoc de OrganelliumOceano.
        // POR QUE EL CORONA SINCRONO ahi: la copia en vuelo de ADR-0027 espera el evento del
        // corona SIN ver el kernel del sesgo => cobraria alturas SIN sesgo. Con el sesgo
        // encendido se pierde esa copia en vuelo (coste real, una espera por celda SOLO ahi).
        // (.u.)
        int[] oceano = OrganelliumOceano.encendido() && a.bioma() != null
                ? OrganelliumOceano.pesos(celda.startX(), celda.startZ(), bx, bz, a)
                : null;
        OrganelliumCoralGpu.CopiaAlturas alturas = null;
        if (oceano == null) {
            // [DELTA] (2026-10-28, ADR-0027 D1) LA CORONA NO SE ESPERA AQUI: el kernel se encola
            // con evento y la copia va por la cola de descarga; se recoge en la cosecha, cuando
            // el host necesita las alturas. Con el flag apagado, `corona` bloqueante de siempre.
            alturas = OrganelliumCoralGpu.coronaAsync(dev, cons,
                    bufBarba, bx, by, bz, (float) a.threshold());
            if (alturas == null) {
                OrganelliumCoralGpu.corona(dev, cons, bufBarba, bx, by, bz,
                        (float) a.threshold());
            }
        } else {
            OrganelliumCoralGpu.corona(dev, cons, bufBarba, bx, by, bz, (float) a.threshold());
            OrganelliumOceano.bajarEnVram(dev, cons, oceano);
            OrganelliumOceano.bajarEnAlturas(cons.alturas, oceano);
        }
        long hF1 = hito(dev, "corona", repF, hF0);
        OrganelliumCoralGpu.monda(dev, cons, bufBarba, bx, by, bz, a.banda(), (float) a.threshold());
        long hF2 = hito(dev, "monda", repF, hF1);
        long t2 = System.nanoTime();
        var tablero = new OrganelliumCoralRinon.Tablero(celda.startX(), celda.startZ(), bx, bz,
                OrganelliumCoralRinon.HALO,
                4, (a.altura() / Math.max(1, a.cellHeight())) + 1, a.minY() + a.altura(),
                // [DELTA] (2026-11-03) EL CAMPO DEL MUNDO: el tablero deja de nacer vacio. Su halo
                // es el interior de las celdas vecinas, que ya lo calcularon. (^o^)
                OrganelliumCoralRinon.CAMPO_SUPERFICIE ? a.memoria().campo() : null);
        // [DELTA] (2026-10-23) EL BARRIDO AQUI, NO EN LA COSECHA: `enviar` usa SU PROPIA cola y
        // contexto, asi que la GPU barre esta celda MIENTRAS el hilo hace las tablas (CPU) de la
        // celda anterior. Es el unico solapamiento real (dentro de una celda las etapas dependen).
        // [DELTA] (2026-10-24) `funcion` FUERA de la llamada (para el reparto): si el
        // IdentityHashMap fallara por celda, sus 30 s saldrian aqui y no en `enviar`.
        // [DELTA] (2026-10-24) EL KERNEL LENTO NO ENTRA POR LA PUERTA DE ATRAS.
        // MEDIDO (EnvioTimingTest): el sweep (`barrido_superficie`, -cl-opt-disable, LWS=1)
        // cuesta ~11 s/81 col en frio; `enviar` lo encolaba siempre que PRECARGAR (default ON)
        // mientras `barrido` exige KERNEL_SUPERFICIE (default OFF): el mismo kernel vetado por
        // una puerta entraba por la otra, y cada JVM fresco lo pagaba entero (30 s/celda).
        // Ahora `enviar` exige LAS DOS: sin kernel, sup=null y la cosecha usa el batch (39 ms).
        OrganelliumCoralSuperficieGpu.Pendiente sup = null;
        long hTablero = hito(dev, "tablero", repF, hF2);
        if (OrganelliumCoralRinon.PRECARGAR && OrganelliumCoralRinon.KERNEL_SUPERFICIE) {
            OrganelliumDfClCompiler.Compiled densidadFn =
                    OrganelliumCoralSuperficieGpu.funcion(a.router());
            hito(dev, "funcion", repF, hTablero);
            sup = OrganelliumCoralSuperficieGpu.enviar(dev, densidadFn, tablero,
                    a.minY() + a.altura(), Math.max(1, a.cellHeight()),
                    (float) OrganelliumCoralRinon.UMBRAL_SUPERFICIE);
        }
        // [DELTA] (2026-10-24) Si enviar no encolo, que diga POR QUE (throttled): el async lleva
        // corridas sin ejecutarse y nadie lo cuenta (sup==null silencioso).
        if (sup == null && OrganelliumCoralRinon.PRECARGAR && SONDA_CUADRO.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] faseEnviar: sup=null (enviar no encolo: {})",
                    OrganelliumCoralSuperficieGpu.ultimoMotivo());
        }
        hito(dev, "enviar", repF, hF2);
        if (PROFILING && repF != null) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] repartoFase celda({},{}) {}",
                    celda.startX(), celda.startZ(), repF);
        }
        G0.marcar("enviar", g0);
        return new EnVuelo(celda, a, cons, tablero, t0, t1, t2, sup, alturas);
    }

    /** [DELTA] La cadena residente (el campo ya esta en {@code cons.bufField()}). */
    private static OrganelliumCoralEscritura.Cuadro cadenaResidente(
            OrganelliumCoral.Cell celda, Ajustes a,
            OrganelliumCoralGpu.Construccion cons, long t0, long t1) {
        return faseCosechar(faseEnviar(celda, a, cons, t0, t1));
    }

    /**
     * [DELTA] (2026-10-23) <b>FASE 2 - COSECHAR</b>: el tablero, las tablas (CPU), el rinon, las
     * reglas y el empaquetado. Misma secuencia que antes, con el estado recibido de la fase 1.
     */
    public static Pendiente faseCosecharEncolar(EnVuelo e) {
        // [DELTA] (2026-10-30, G0) La COSECHA hasta el despacho del empaquetado: superficies,
        // tablas del rinon, rinon, componer, reglas, topes y el encolado final. NO incluye la
        // espera del evento: esa la paga `Pendiente.cuadro()`. (o_-)
        long g0 = G0.t0();
        OrganelliumCoral.Cell celda = e.celda;
        Ajustes a = e.a;
        OrganelliumCoralGpu.Construccion cons = e.cons;
        OrganelliumCoralRinon.Tablero tablero = e.tablero;
        long t0 = e.t0;
        long t1 = e.t1;
        long t2 = e.t2;
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int bx0 = celda.startX();
        int by0 = celda.minYCell() * celda.cellH();
        int bz0 = celda.startZ();
        OrganelliumCoralEscritura.Paleta paleta = a.paleta();
        int bits = cons.bits();
        // [DELTA] (2026-10-24) El reparto arranca drenando lo que faseEnviar dejo en la cola
        // (corona+monda encoladas sin finish): ese "arrastre" tambien es coste de la celda.
        StringBuilder reparto = PROFILING ? new StringBuilder(128) : null;
        long hFase = hito(dev, "arranque", reparto, 0);
        long pSup = GpuPeajes.t0();
        // [DELTA] (2026-11-01, G0) LAS DOS CARAS DEL TABLERO, SEPARADAS. Con el barrido en vuelo
        // (`e.sup`) esto es una ESPERA pura: `recoger` hace `clWaitForEvents` y paga el kernel de
        // superficies entero. Sin el, es TRABAJO de CPU (la precarga). Meterlas en el mismo cajon
        // es lo que hace que "176 ms" no diga si hay que quitar una barrera o escribir mejor
        // codigo (L1). (o_O)
        long g0Sup = G0.t0();
        int precargadasTablero;
        // [DELTA] (2026-11-03) EL TABLERO EN LA MISMA SUMISION: con el flag, la mitad de HOST del
        // barrido se hace AQUI (sin GPU) y su lote grueso viaja en el `evalLotes` de las hojas; el
        // cierre (decision + refino + marcar) lo hace `rejillaEnDispositivo` antes de `plano()`.
        // Una espera menos por celda (landmine 87). (^o^)
        OrganelliumCoralRinon.TableroPendiente pend = null;
        if (e.sup != null) {
            precargadasTablero = OrganelliumCoralSuperficieGpu.recoger(e.sup);
            G0.marcarEspera("esperaSuperficies", g0Sup);
        } else if (OrganelliumCoralRinon.PRECARGAR && OrganelliumCoralRinon.SUMISION_TABLERO
                && OrganelliumCoralRinon.ENSAMBLE_RINON) {
            pend = OrganelliumCoralRinon.prepararBarrido(
                    new OrganelliumCoralRinon.Parametros(a.global(), a.minY(),
                            a.altura(), a.cellHeight()), tablero);
            precargadasTablero = 0;
            G0.marcar("precargarTablero", g0Sup);
        } else {
            precargadasTablero = OrganelliumCoralRinon.PRECARGAR
                    ? OrganelliumCoralRinon.precargarSuperficies(a.router(),
                            new OrganelliumCoralRinon.Parametros(a.global(), a.minY(),
                                    a.altura(), a.cellHeight()), tablero)
                    : 0;
            G0.marcar("precargarTablero", g0Sup);
        }
        GpuPeajes.hito(GpuPeajes.SUPERFICIES, pSup);
        long hSup = hito(dev, "superficies", reparto, hFase);
        if (SONDA_CUADRO.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] tablero: {} columnas ({} listas), {} precargadas",
                    tablero.columnas(), tablero.listas(), precargadasTablero);
        }
        // [DELTA] (2026-10-26) B1-FASE 1: con el flag, la rejilla se ensambla EN EL DEVICE y el
        // rinon consume sus buffers (los 3 uploads de tablas y el bucle CPU desaparecen).
        // Cualquier fallo (tablero incompleto, build, kernel) cae al camino CPU integro: los
        // valores son los mismos, el camino nuevo solo se salta idas y vueltas.
        // [DELTA] (2026-10-28, ADR-0027 D1) PRIMER USO DE LAS ALTURAS EN EL HOST: la copia lleva
        // desde faseEnviar solapando con el tablero y las superficies. Aqui se paga, una vez.
        if (e.alturas != null) {
            // [DELTA] (2026-11-01, G0) ESPERA: la copia de la corona lleva desde `faseEnviar`
            // solapando con el tablero; aqui se paga UNA vez. Si este numero es el grande, el muro
            // es el kernel de la corona y no la cosecha. (o_-)
            long g0Alt = G0.t0();
            OrganelliumCoralGpu.recogerAlturas(cons, e.alturas);
            G0.marcarEspera("esperaAlturas", g0Alt);
        }
        long pRin = GpuPeajes.t0();
        // [DELTA] (2026-11-01, G0) LA REJILLA DEL RINON, camino DEVICE. `rejillaEnDispositivo` es
        // la hermana de `tablasRinon` (el camino CPU): solo corre una de las dos, asi que en una
        // misma corrida aparece UNO de los dos nombres y se sabe cual esta puesto. Dentro lleva un
        // barrido de columnas faltantes y dos lotes de GPU con readback => por eso el tramo se
        // abre ANTES de la llamada y no se disfraza de "tablas". (o_O)
        long g0Rej = G0.t0();
        var rejillaDev = OrganelliumCoralRinon.ENSAMBLE_RINON
                ? OrganelliumCoralRinon.rejillaEnDispositivo(dev, a.router(), a.azar(),
                        new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                                a.cellHeight()), a.memoria(), tablero,
                        bx0, by0, bz0, bx, by, bz, topeDeLaCorona(cons.alturas, by0), pend)
                : null;
        G0.marcar("rejilla", g0Rej);
        if (pend != null && (rejillaDev == null || rejillaDev.tablero < 0)) {
            // [DELTA] (2026-11-03) LA SUMISION COMPARTIDA NO CERRO EL TABLERO (fallo del lote o
            // camino de CPU): se cierra por el de siempre para no dejar el tablero vacio, que es
            // lo que leeria `plano()`. Se paga el coste viejo, pero no se rompe nada. (x_x)
            precargadasTablero = OrganelliumCoralRinon.precargarSuperficies(a.router(),
                    new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                            a.cellHeight()), tablero);
        } else if (rejillaDev != null && rejillaDev.tablero >= 0) {
            precargadasTablero = rejillaDev.tablero;
        }
        long hTab;
        if (rejillaDev != null) {
            hTab = hito(dev, "tablasRinon", reparto, hSup);
            // [DELTA] (2026-11-01, G0) El despacho del rinon: aqui solo se ENCOLA (la cola
            // in-order no se espera hasta el drenaje de mas abajo). (o_-)
            long g0Rin = G0.t0();
            try {
                OrganelliumGpuRinon.calcularEnDispositivo(dev, rejillaDev.bufCentros,
                        rejillaDev.bufNiveles, rejillaDev.bufTipos,
                        rejillaDev.gsX, rejillaDev.gsY, rejillaDev.gsZ,
                        rejillaDev.minGX, rejillaDev.minGY, rejillaDev.minGZ,
                        a.global(), bx0, by0, bz0, bx, by, bz,
                        OrganelliumCoralRinon.barrera(a.router()), (float) a.threshold(),
                        cons.bufField(), cons.bufHeights(), cons.bufFluido());
            } finally {
                G0.marcar("rinon", g0Rin);
                org.lwjgl.opencl.CL10.clReleaseMemObject(rejillaDev.bufNiveles);
                org.lwjgl.opencl.CL10.clReleaseMemObject(rejillaDev.bufTipos);
                org.lwjgl.opencl.CL10.clReleaseMemObject(rejillaDev.bufCentros);
            }
        } else {
            var tablasRinon = OrganelliumCoralRinon.tablas(bx0, by0, bz0, bx, by, bz, a.router(),
                    a.azar(), new OrganelliumCoralRinon.Parametros(a.global(), a.minY(),
                            a.altura(), a.cellHeight()), a.memoria(),
                    topeDeLaCorona(cons.alturas, by0), tablero);
            hTab = hito(dev, "tablasRinon", reparto, hSup);
            // [DELTA] (2026-11-01, G0) Camino CPU: la rejilla ya la midio `tablas()` como
            // `tablasRinon`; aqui solo queda el despacho. (o_-)
            long g0Rin = G0.t0();
            OrganelliumGpuRinon.calcularEn(dev, tablasRinon, a.global(), bx0, by0, bz0, bx, by, bz,
                    OrganelliumCoralRinon.barrera(a.router()), (float) a.threshold(),
                    cons.bufField(), cons.bufHeights(), cons.bufFluido());
            G0.marcar("rinon", g0Rin);
        }
        GpuPeajes.hito(GpuPeajes.RINON, pRin);
        long hRin = hito(dev, "rinon", reparto, hTab);
        long t3 = System.nanoTime();

        // 4) la base: la monda + el rinon => un id de paleta por bloque, EN LA GPU.
        int idAire = paleta.id(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        int idRoca = paleta.id(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        int idAgua = paleta.id(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
        int idLava = paleta.id(net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState());
        long g0Com = G0.t0();
        OrganelliumCoralGpu.componer(dev, cons, idAire, idRoca, idAgua, idLava);
        G0.marcar("componer", g0Com);
        long hCom = hito(dev, "componer", reparto, hRin);
        long t4 = System.nanoTime();

        // 5) las reglas de superficie: las tablas por columna en la CPU (son decisiones
        // discretas y memoizables) y la maquina de estados en la GPU.
        long pReg = GpuPeajes.t0();
        // [DELTA] (2026-11-01, G0) LAS REGLAS ENTERAS: compilar el programa, las tablas (host o
        // device), `topes` y el despacho. Es el bloque de CPU mas grande que queda en la cosecha y
        // hasta ahora solo se veia con `gpu.profiling`, que cuesta -13,5 % de tasa. (o_-)
        long g0Reg = G0.t0();
        // [DELTA] (2026-11-01, G0) EL BLOQUE DE REGLAS, PARTIDO EN SUS CUATRO METODOS. Son 34 ms
        // por celda (medido) y hasta ahora eran UNA etiqueta: no se sabia si el coste era
        // compilar el programa, ensamblar las tablas por columna, `topes` o el despacho. Cuatro
        // sitios distintos, cuatro curas distintas. (o_O)
        long g0RegComp = G0.t0();
        var programa = OrganelliumCoralReglas.compilar(a.reglas(), paleta.idPorEstado(),
                a.minGenY(), a.genDepth());
        G0.marcar("reglasCompilar", g0RegComp);
        long t5a = System.nanoTime();
        // [DELTA] (2026-10-26) B1-FASE 1: con el flag, las tablas se ensamblan en el device y
        // `aplicarEnDispositivo` las consume SIN subirlas. Cualquier fallo cae al camino CPU
        // (mismos valores; el device solo evita el bucle y los 5 uploads).
        // [DELTA] (2026-10-29) V1-b: con la FRANJA encendida NO se usa el camino residente. Sus
        // tablas se suben una vez y no llevan vecino, asi que el dither no se aplicaria y el
        // mundo cambiaria de forma segun por donde pasara el chunk. Un solo camino, siempre el
        // de host, y el coste es el upload que ya se pagaba antes de la fase 1. (x_x)
        long g0RegTab = G0.t0();
        long[] tablasDev = OrganelliumCoralRinon.ENSAMBLE_RINON && !OrganelliumBiomas.encendido()
                ? tablasReglasEnDispositivo(bx0, bz0, bx, bz, cons.alturas, a,
                        programa.ruidosPorColumna(), tablero)
                : null;
        var tablasReglas = tablasDev == null
                ? tablasDeReglas(bx0, bz0, bx, bz, cons.alturas, a,
                        programa.ruidosPorColumna(), tablero)
                : null;
        // [DELTA] (2026-11-01, G0) EL NOMBRE DEL TRAMO DICE QUE CAMINO CORRIO. `tablasDev != null`
        // = la rejilla se ensambla EN EL DEVICE; `null` = el bucle de CPU integro. Son dos costes
        // distintos con dos curas distintas y una sola etiqueta los confundia: la primera version
        // de esta sonda decia `reglasTablas` y no se podia saber cual de los dos se estaba
        // midiendo (la franja de biomas, que veta el camino device, es 0 por DEFECTO => el device
        // es el que corre, y eso NO era evidente leyendo el numero). (x_x)
        G0.marcar(tablasDev != null ? "reglasTablasDev" : "reglasTablasCpu", g0RegTab);
        long t5b = System.nanoTime();
        long g0RegTop = G0.t0();
        OrganelliumCoralGpu.topes(dev, cons, bx, by, bz, idAire);
        G0.marcar("reglasTopes", g0RegTop);
        long hTop = hito(dev, "topes", reparto, hCom);
        long t5c = System.nanoTime();
        long g0RegAp = G0.t0();
        if (REGLAS && tablasDev != null) {
            try {
                OrganelliumCoralReglas.aplicarEnDispositivo(dev, programa,
                        tablasDev[0], tablasDev[1], tablasDev[2], tablasDev[3], tablasDev[4],
                        cons.bufIds(), cons.bufTopes(),
                        bx, by, bz, bx0, by0, bz0, idRoca, idAgua, idLava, idAire,
                        programa.ruidosPorColumna());
            } finally {
                for (long b : tablasDev) {
                    org.lwjgl.opencl.CL10.clReleaseMemObject(b);
                }
            }
        } else if (REGLAS) {
            OrganelliumCoralReglas.aplicarEn(dev, programa, tablasReglas, cons.bufIds(),
                    cons.bufTopes(), bx, by, bz, bx0, by0, bz0, idRoca, idAgua, idLava, idAire);
        }
        G0.marcar("reglasAplicar", g0RegAp);
        G0.marcar("reglas", g0Reg);
        GpuPeajes.hito(GpuPeajes.REGLAS, pReg);   // [DELTA] 28/10 peaje: tabla+topes+reglas (x_x)
        long hReg;
        if (OrganelliumCoralGpu.SIN_DRENES) {
            // [DELTA] (2026-10-26) EL UNICO DRENaje de la cadena: los kernels de la celda se
            // encolaron sin esperar (cola in-order) y aqui se esperan UNA vez. Antes cada etapa
            // pagaba el trabajo de las anteriores (`topes` 18-31 ms para 4.096 work-items).
            //
            // [DELTA] (2026-11-01, G0) ESTE ES EL NUMERO QUE MANDA, y por eso va como ESPERA: aqui
            // el host se queda parado mientras la GPU termina corona + monda + rinon + componer +
            // topes + reglas de la celda. Si este tramo se come `cosecharEncolar`, el muro es la
            // GPU y A6 (estructuras como pase) tiene que SUSTITUIR trabajo, no anadirlo; si no,
            // el muro es la CPU y hay margen para otro kernel. (o_O)
            long g0Dren = G0.t0();
            org.lwjgl.opencl.CL10.clFinish(dev.queue());
            G0.marcarEspera("esperaDrenes", g0Dren);
            hReg = hito(dev, "reglas+fin", reparto, hTop);
        } else {
            hReg = hito(dev, "reglas", reparto, hTop);
        }
        long t5d = System.nanoTime();
        // [DELTA] (2026-10-26) EL CAMPO `empaquetar` MENTIA. Se medía `t6 - t5d` con `t5d` puesto
        // AQUI (antes de las sondas, de las subidas y de todo lo que viene hasta el empaquetado):
        // 612 lineas de codigo bajo una etiqueta que decia "empaquetar". De ahi los 26-40 ms del
        // lattice normal y 53-101 en el grueso, con el kernel aislado en 3 ms y el HOST medido en
        // ~1,9 ms (tablas 12us + dispatch 135us + readbacks 1779us). Se parte en dos campos
        // disjuntos: `resto` (todo lo de en medio) y `empaquetar` (solo el empaquetado). (o_O)

        // [DELTA] (2026-10-26) SONDA "AGUA EN EL CIELO": cuenta los bloques de agua/lava que estan
        // POR ENCIMA de max(corona, nivel del mar). En un oceano legitimo la corona esta por debajo
        // del nivel del mar, asi que ese caso NO cuenta: lo que aqui se cuenta es agua flotando.
        // Es el instrumento que decide si el acuifero (o la superficie que se le pasa) esta mal.
        if (SONDA_AGUA_ON && SONDA_AGUA.incrementAndGet() <= 300) {
            try {
                java.nio.ByteBuffer ids = org.lwjgl.BufferUtils.createByteBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufIds(), true, 0L,
                        ids, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                int nivelMar = a.global().nivelAgua();
                long sobre = 0;
                int maxY = Integer.MIN_VALUE;
                int mxAgua = 0;
                int mzAgua = 0;
                int coronaMax = Integer.MIN_VALUE;
                for (int z = 0; z < bz; z++) {
                    for (int x = 0; x < bx; x++) {
                        int h = cons.alturas[x + bx * z];
                        if (h > coronaMax) {
                            coronaMax = h;
                        }
                        int lim = Math.max(h, nivelMar - by0);
                        for (int y = lim + 1; y < by; y++) {
                            int id = ids.get(x + bx * (y + by * z)) & 0xFF;
                            if (id == idAgua || id == idLava) {
                                sobre++;
                                if (by0 + y > maxY) {
                                    maxY = by0 + y;
                                    mxAgua = bx0 + x;
                                    mzAgua = bz0 + z;
                                }
                            }
                        }
                    }
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU agua] celda({},{}) aguaSobreCorona={} maxY={} en ({},{}) nivelMar={}"
                                + " coronaMax={} bloques={}",
                        bx0, bz0, sobre, maxY == Integer.MIN_VALUE ? "-" : String.valueOf(maxY),
                        mxAgua, mzAgua, nivelMar, by0 + coronaMax, bx * by * bz);
                // [DELTA] (2026-10-26) SONDA DE COSTURA, v2: usa la CORONA (`cons.alturas`), que es el
                // cruce de DENSIDAD por columna (sin fluidos ni reglas de superficie). Asi se mide la
                // GEOMETRIA: si dos celdas vecinas no coinciden aqui, el fallo es de la reticula o de
                // su origen. `topes` mezclaba agua y superficie (y el acuifero es por celda).
                int x0 = by0 + cons.alturas[0];
                int xN = by0 + cons.alturas[bx - 1];
                int z0 = by0 + cons.alturas[bx * (bz - 1)];
                int zN = by0 + cons.alturas[bx * bz - 1];
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU costura] celda({},{}) mundoX[{}..{}] mundoZ[{}..{}]"
                                + " corona x0={} xN={} z0={} zN={}",
                        bx0, bz0, bx0, bx0 + bx - 1, bz0, bz0 + bz - 1, x0, xN, z0, zN);
                // [DELTA] (2026-10-26) SIGNO DEL CAMPO: se lee el valor en el TOPE de la celda (aire
                // seguro) y en el FONDO (roca segura). Si top>0 el campo es densidad VANILLA (positivo
                // = aire); si top<0 es SOLIDEZ (positivo = roca). Corona/monda usan "> threshold =
                // roca" y el acuifero ("decidir") usa "> threshold = AIRE": uno de los dos esta
                // invertido y esta es la medida que lo decide. (o_O)
                java.nio.FloatBuffer campo = org.lwjgl.BufferUtils.createFloatBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufField(), true, 0L,
                        campo, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                float vTop = campo.get(bx * (by - 1) + 0);
                float vMid = campo.get(bx * (by / 2) + 0);
                float vBot = campo.get(0);
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU signo] celda({},{}) col(0,0): campo top={} mid={} bot={}"
                                + " (vanilla: top>0=aire | solidez: top<0)",
                        bx0, bz0, vTop, vMid, vBot);
            } catch (Throwable t) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU agua] sonda fallo: {}", t.toString());
            }
        }

        // [DELTA] (2026-10-26) CENSO DE LA CORONA Y DEL CAMPO. Va FUERA del gate de profiling a
        // proposito: una corrida NORMAL tambien lo deja en el log, que es donde el General mira el
        // terreno. Decide entre las dos familias de fallo, y son excluyentes:
        //   (a) el CAMPO esta sano y la CORONA lo aplana => el fallo es de corona/monda;
        //   (b) el campo esta DEGENERADO (pegado a cero, o sin variar en un eje) => la isosuperficie
        //       se vuelve vertical y salen muros, placas y agujas.
        // Un muro de 2 bloques infinito en Z es, literalmente, una corona que NO varia en Z: los
        // dos perfiles de abajo lo dicen sin ambiguedad. (o_O)
        // [DELTA] (2026-10-26) EL CENSO NO ERA "GRATIS, EN RAM": lleva un `clEnqueueReadBuffer`
        // BLOQUEANTE de 1,57 MB por celda y DOS recorridos completos de los 1.572.864 bloques en
        // Java (lineas ~715 y ~730) sobre un ByteBuffer off-heap. No tenia boolean gate, asi que
        // corriera en TODAS las celdas de TODAS las corridas: es el termino `resto` (media 101 ms
        // y mediana 24) que hacia que dos sesiones del mismo A/B salieran con signo opuesto.
        // Mismo error que `SONDA_AGUA` (landmine #9): medir el instrumento creyendo medir el
        // sistema. Apagado por defecto; `-Dorganellium.gpu.sonda.censo=true` lo enciende. (o_O)
        if (SONDA_CENSO_ON && SONDA_CENSO.incrementAndGet() <= 300) {
            int hMin = Integer.MAX_VALUE;
            int hMax = Integer.MIN_VALUE;
            int hSin = 0;
            long hSuma = 0L;
            for (int q = 0; q < bx * bz; q++) {
                int h = cons.alturas[q];
                if (h < 0) {
                    hSin++;
                    continue;
                }
                if (h < hMin) {
                    hMin = h;
                }
                if (h > hMax) {
                    hMax = h;
                }
                hSuma += h;
            }
            int hCon = bx * bz - hSin;
            StringBuilder cx = new StringBuilder();
            for (int x = 0; x < bx; x += 8) {
                cx.append(cons.alturas[x] < 0 ? "- " : (by0 + cons.alturas[x]) + " ");
            }
            StringBuilder cz = new StringBuilder();
            for (int z = 0; z < bz; z += 8) {
                cz.append(cons.alturas[bx * z] < 0 ? "- " : (by0 + cons.alturas[bx * z]) + " ");
            }
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU corona] celda({},{}) min={} max={} media={} sinSuperficie={} de {}",
                    bx0, bz0,
                    hMin == Integer.MAX_VALUE ? "-" : String.valueOf(by0 + hMin),
                    hMax == Integer.MIN_VALUE ? "-" : String.valueOf(by0 + hMax),
                    hCon == 0 ? "-" : String.valueOf(by0 + (hSuma / hCon)),
                    hSin, bx * bz);
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coronaX] celda({},{}) z={}: {}", bx0, bz0, bz0, cx);
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coronaZ] celda({},{}) x={}: {}", bx0, bz0, bx0, cz);
            // [DELTA] (2026-10-26) EL DETECTOR DE MUROS: un muro es una columna (o dos) con la
            // superficie muy distinta de su vecina. Se mide el salto entre columnas CONTIGUAS, que
            // es lo unico que un mapa de alturas puede producir como pared vertical. (o_O)
            int saltoX = 0;
            int saltoZ = 0;
            int dondeX = 0;
            int dondeZ = 0;
            int paresMalos = 0;
            for (int z = 0; z < bz; z++) {
                for (int x = 0; x < bx; x++) {
                    int h = cons.alturas[x + bx * z];
                    if (h < 0) {
                        continue;
                    }
                    if (x + 1 < bx) {
                        int h2 = cons.alturas[x + 1 + bx * z];
                        if (h2 >= 0) {
                            int d = Math.abs(h - h2);
                            if (d > saltoX) {
                                saltoX = d;
                                dondeX = bx0 + x;
                            }
                            if (d > 8) {
                                paresMalos++;
                            }
                        }
                    }
                    if (z + 1 < bz) {
                        int h2 = cons.alturas[x + bx * (z + 1)];
                        if (h2 >= 0) {
                            int d = Math.abs(h - h2);
                            if (d > saltoZ) {
                                saltoZ = d;
                                dondeZ = bz0 + z;
                            }
                        }
                    }
                }
            }
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU salto] celda({},{}) maxX={} (en x={}) maxZ={} (en z={})"
                            + " pares>8={} de {}",
                    bx0, bz0, saltoX, dondeX, saltoZ, dondeZ, paresMalos, bx * bz);
            // [DELTA] (2026-10-26) EL SALTO DE LA CORONA ES UN ARTEFACTO: con h en el techo,
            // `monda` cae entera en la regla del campo (y > h y y >= h-banda nunca se cumplen), asi
            // que un salto de 323 en `alturas` puede no cambiar NI UN BLOQUE. Lo que el General ve
            // son los BLOQUES: se mide el mapa de alturas de `ids` (el bloque final) y su salto
            // entre columnas contiguas. Este es el detector de muros DE VERDAD. (o_O)
            try {
                java.nio.ByteBuffer idsC = org.lwjgl.BufferUtils.createByteBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufIds(), true, 0L,
                        idsC, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                int sIdX = 0;
                int sIdZ = 0;
                int dIdX = 0;
                int dIdZ = 0;
                int malosId = 0;
                int aireTodo = 0;
                for (int z = 0; z < bz; z++) {
                    for (int x = 0; x < bx; x++) {
                        int hi = -1;
                        for (int y = by - 1; y >= 0; y--) {
                            if ((idsC.get(x + bx * (y + by * z)) & 0xFF) != 0) {
                                hi = y;
                                break;
                            }
                        }
                        if (hi < 0) {
                            aireTodo++;
                            continue;
                        }
                        if (x + 1 < bx) {
                            int h2 = -1;
                            for (int y = by - 1; y >= 0; y--) {
                                if ((idsC.get(x + 1 + bx * (y + by * z)) & 0xFF) != 0) {
                                    h2 = y;
                                    break;
                                }
                            }
                            int d = h2 < 0 ? 400 : Math.abs(hi - h2);
                            if (d > sIdX) {
                                sIdX = d;
                                dIdX = bx0 + x;
                            }
                            if (d > 8) {
                                malosId++;
                            }
                        }
                        if (z + 1 < bz) {
                            int h2 = -1;
                            for (int y = by - 1; y >= 0; y--) {
                                if ((idsC.get(x + bx * (y + by * (z + 1))) & 0xFF) != 0) {
                                    h2 = y;
                                    break;
                                }
                            }
                            int d = h2 < 0 ? 400 : Math.abs(hi - h2);
                            if (d > sIdZ) {
                                sIdZ = d;
                                dIdZ = bz0 + z;
                            }
                        }
                    }
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU muro] celda({},{}) BLOQUES: maxX={} (en x={}) maxZ={} (en z={})"
                                + " pares>8={} columnasVacias={}",
                        bx0, bz0, sIdX, dIdX, sIdZ, dIdZ, malosId, aireTodo);

                // [DELTA] (2026-10-26) HISTOGRAMA DEL BLOQUE SUPERIOR: si la superficie sale "toda
                // tierra plana" (reporte del General) se ve aqui de golpe, por id y por nombre. Es
                // el instrumento que distingue "las reglas no pintan nada" de "pintan tierra en
                // todos los biomas". (o_O)
                int[] hist = new int[256];
                for (int z = 0; z < bz; z++) {
                    for (int x = 0; x < bx; x++) {
                        int hi = -1;
                        for (int y = by - 1; y >= 0; y--) {
                            if ((idsC.get(x + bx * (y + by * z)) & 0xFF) != 0) {
                                hi = y;
                                break;
                            }
                        }
                        if (hi >= 0) {
                            hist[idsC.get(x + bx * (hi + by * z)) & 0xFF]++;
                        }
                    }
                }
                StringBuilder histTxt = new StringBuilder();
                for (int k = 0; k < 6; k++) {
                    int mejorId = -1;
                    int mejorN = 0;
                    for (int q = 0; q < hist.length; q++) {
                        if (hist[q] > mejorN) {
                            mejorN = hist[q];
                            mejorId = q;
                        }
                    }
                    if (mejorId < 0) {
                        break;
                    }
                    histTxt.append(paleta.estado(mejorId).getBlock().toString()
                            .replace("Block{minecraft:", "").replace("}", ""))
                            .append('=').append(mejorN).append(' ');
                    hist[mejorId] = 0;
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU superficie] celda({},{}) topes mas comunes: {}", bx0, bz0, histTxt);

                // [DELTA] (2026-10-26) DETECTOR DE SUPERFICIE ROJA (el bug de la playa): cuenta las
                // columnas cuyo bloque MAS ALTO es arena roja o terracota, y da la PRIMERA con sus
                // coordenadas y su bioma. Asi el bug se encuentra solo, sin que el General tenga que
                // pasarme la semilla ni la coordenada: juega, pisa una playa, y sale en el log. (o_O)
                int rojos = 0;
                int rxR = 0;
                int ryR = 0;
                int rzR = 0;
                String nomR = "";
                for (int z = 0; z < bz; z++) {
                    for (int x = 0; x < bx; x++) {
                        int hi = -1;
                        for (int y = by - 1; y >= 0; y--) {
                            if ((idsC.get(x + bx * (y + by * z)) & 0xFF) != 0) {
                                hi = y;
                                break;
                            }
                        }
                        if (hi < 0) {
                            continue;
                        }
                        var st = paleta.estado(idsC.get(x + bx * (hi + by * z)) & 0xFF);
                        if (st.is(net.minecraft.world.level.block.Blocks.RED_SAND)
                                || st.is(net.minecraft.world.level.block.Blocks.ORANGE_TERRACOTTA)
                                || st.is(net.minecraft.world.level.block.Blocks.TERRACOTTA)
                                || st.is(net.minecraft.world.level.block.Blocks.RED_TERRACOTTA)) {
                            rojos++;
                            if (rojos == 1) {
                                rxR = bx0 + x;
                                ryR = by0 + hi;
                                rzR = bz0 + z;
                                nomR = st.getBlock().toString();
                            }
                        }
                    }
                }
                if (rojos > 0) {
                    // [DELTA] (2026-10-26) MUESTREAR VARIAS, NO SOLO LA PRIMERA. El bioma de la
                    // primera columna roja puede estar en el BORDE (una playa junto a una meseta) y
                    // hacia parecer bug lo que es correcto: en badlands el `red_sand` ES lo que toca.
                    // Lo que hay que ver es si las columnas rojas caen en biomas que NO son meseta.
                    StringBuilder muestra = new StringBuilder();
                    int malas = 0;
                    int vistas = 0;
                    for (int z = 0; z < bz && vistas < 6; z += 7) {
                        for (int x = 0; x < bx && vistas < 6; x += 7) {
                            int hi = -1;
                            for (int y = by - 1; y >= 0; y--) {
                                if ((idsC.get(x + bx * (y + by * z)) & 0xFF) != 0) {
                                    hi = y;
                                    break;
                                }
                            }
                            if (hi < 0) {
                                continue;
                            }
                            var st2 = paleta.estado(idsC.get(x + bx * (hi + by * z)) & 0xFF);
                            if (!st2.is(net.minecraft.world.level.block.Blocks.RED_SAND)
                                    && !st2.is(net.minecraft.world.level.block.Blocks.ORANGE_TERRACOTTA)
                                    && !st2.is(net.minecraft.world.level.block.Blocks.TERRACOTTA)
                                    && !st2.is(net.minecraft.world.level.block.Blocks.RED_TERRACOTTA)) {
                                continue;
                            }
                            vistas++;
                            String bm = "?";
                            try {
                                if (a.bioma() != null) {
                                    bm = a.bioma().en(bx0 + x, bz0 + z, by0 + hi).unwrapKey()
                                            .map(k -> k.location().getPath()).orElse("?");
                                }
                            } catch (Throwable ignored) {
                                // sonda
                            }
                            if (!bm.equals("badlands") && !bm.equals("eroded_badlands")
                                    && !bm.equals("wooded_badlands")) {
                                malas++;
                                // [DELTA] (2026-10-26) LA MASCARA DE ESTA MISMA COLUMNA. Es el dato
                                // que distingue las dos causas: si el bit de badlands viene ENCENDIDO
                                // en un `beach`, el fallo esta en la mascara (`TablaBiomas` /
                                // `predicadoDeBioma`); si viene APAGADO y aun sale red_sand, el fallo
                                // esta en la EVALUACION del kernel de reglas. (o_O)
                                long[] mc = MASCARA_CELDA;
                                if (mc != null && MASCARA_X == bx0 && MASCARA_Z == bz0) {
                                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                                            "[W-GPU rojo] columna({},{}) y={} bioma={} mascara={}",
                                            bx0 + x, bz0 + z, by0 + hi, bm,
                                            Long.toBinaryString(mc[x + bx * z]));
                                }
                            }
                            muestra.append(bm).append(' ');
                        }
                    }
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                            "[W-GPU rojo] celda({},{}) ROJA={} muestra de biomas: {} | FUERA de"
                                    + " meseta={}/{}",
                            bx0, bz0, rojos, muestra, malas, vistas);
                }
            } catch (Throwable t) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU muro] sonda fallo: {}", t.toString());
            }
            // [DELTA] (2026-10-26) CENSO DE LA BARBA. La barba se SUMA al campo en `corona` y en
            // `monda`: si es positiva por encima del terreno, la CORONA SUBE y la monda rellena
            // roca hasta ahi => un muro de piedra sobre el suelo, que es lo que se ve. Vanilla da
            // barba POSITIVA debajo del suelo de la estructura (para apoyarla) y NEGATIVA encima
            // (para no enterrarla). Si aqui sale positiva muy por encima de la corona, es eso. (o_O)
            float[] b = ULTIMA_BARBA; if (b != null) {
                float mnB = Float.MAX_VALUE;
                float mxB = -Float.MAX_VALUE;
                int nzB = 0;
                int yMinB = Integer.MAX_VALUE;
                int yMaxB = Integer.MIN_VALUE;
                int xMinB = Integer.MAX_VALUE;
                int xMaxB = Integer.MIN_VALUE;
                int zMinB = Integer.MAX_VALUE;
                int zMaxB = Integer.MIN_VALUE;
                for (int q = 0; q < b.length; q++) {
                    float v = b[q];
                    if (v == 0.0f) {
                        continue;
                    }
                    nzB++;
                    if (v < mnB) {
                        mnB = v;
                    }
                    if (v > mxB) {
                        mxB = v;
                    }
                    int x = q % bx;
                    int y = (q / bx) % by;
                    int z = q / (bx * by);
                    yMinB = Math.min(yMinB, by0 + y);
                    yMaxB = Math.max(yMaxB, by0 + y);
                    xMinB = Math.min(xMinB, bx0 + x);
                    xMaxB = Math.max(xMaxB, bx0 + x);
                    zMinB = Math.min(zMinB, bz0 + z);
                    zMaxB = Math.max(zMaxB, bz0 + z);
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU barba] celda({},{}) noCero={} de {} min={} max={}"
                                + " y=[{}..{}] x=[{}..{}] z=[{}..{}]",
                        bx0, bz0, nzB, b.length,
                        nzB == 0 ? "-" : String.valueOf(mnB),
                        nzB == 0 ? "-" : String.valueOf(mxB),
                        nzB == 0 ? "-" : String.valueOf(yMinB),
                        nzB == 0 ? "-" : String.valueOf(yMaxB),
                        nzB == 0 ? "-" : String.valueOf(xMinB),
                        nzB == 0 ? "-" : String.valueOf(xMaxB),
                        nzB == 0 ? "-" : String.valueOf(zMinB),
                        nzB == 0 ? "-" : String.valueOf(zMaxB));
            }
        }
        // [DELTA] (2026-10-26) LA COLUMNA DEL MURO, Y POR Y: campo, barba, suma, mascara y bloque.
        // Es la unica forma de saber QUIEN puso la roca en el aire: si `barba` es grande donde el
        // campo es negativo, el muro es de la barba; si `roca=0` y `id` no es aire, el que escribe
        // de mas son las reglas de superficie. (o_O)
        // [DELTA] (2026-10-26) AUTOCONTENIDA: calcula aqui el peor salto (4096 columnas, gratis) y
        // vuelca esa columna. No depende de flags que no llegan ni de coordenadas que hay que
        // adivinar: la primera celda con muro se vuelca sola. (o_O)
        int saltoX = 0;
        int saltoZ = 0;
        int dondeX = 0;
        int zDeX = 0;
        int dondeZ = 0;
        int xDeZ = 0;
        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int h = cons.alturas[x + bx * z];
                if (h < 0) {
                    continue;
                }
                if (x + 1 < bx) {
                    int h2 = cons.alturas[x + 1 + bx * z];
                    if (h2 >= 0 && Math.abs(h - h2) > saltoX) {
                        saltoX = Math.abs(h - h2);
                        dondeX = bx0 + x;
                        zDeX = bz0 + z;
                    }
                }
                if (z + 1 < bz) {
                    int h2 = cons.alturas[x + bx * (z + 1)];
                    if (h2 >= 0 && Math.abs(h - h2) > saltoZ) {
                        saltoZ = Math.abs(h - h2);
                        dondeZ = bz0 + z;
                        xDeZ = bx0 + x;
                    }
                }
            }
        }
        if ((saltoX > 100 || saltoZ > 100) && SONDA_COLUMNA.incrementAndGet() <= 3) {
            try {
                // La barba vive en `faseEnviar`; se recupera por celda (solo diagnostico).
                float[] barba = ULTIMA_BARBA;
                int lx = Math.max(0, Math.min(bx - 1, (saltoZ >= saltoX ? xDeZ : dondeX) - bx0));
                int lz = Math.max(0, Math.min(bz - 1, (saltoZ >= saltoX ? dondeZ : zDeX) - bz0));
                java.nio.ByteBuffer ids = org.lwjgl.BufferUtils.createByteBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufIds(), true, 0L,
                        ids, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                java.nio.FloatBuffer fld =
                        org.lwjgl.BufferUtils.createFloatBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufField(), true, 0L,
                        fld, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                int h = cons.alturas[lx + bx * lz];
                int ly = h < 0 ? by / 2 : h;
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU columna] ({},{},{}) celda({},{}) corona={} (local {})"
                                + " threshold={} saltoX={} saltoZ={}",
                        bx0 + lx, by0 + ly, bz0 + lz, bx0, bz0,
                        h < 0 ? "-" : String.valueOf(by0 + h), h, a.threshold(), saltoX, saltoZ);
                int desde = Math.max(0, Math.min(by - 1, ly) - 22);
                int hasta = Math.min(by, Math.max(0, ly) + 22);
                // [DELTA] (2026-10-26) LAS DOS COLUMNAS DEL SALTO, EN PARALELO. El muro es la
                // frontera entre dos columnas contiguas: una a -4 y la otra a 319. Verlas juntas,
                // todo el alto, dice en que Y exacta divergen y quien tiene razon. (o_O)
                int lzB = Math.min(bz - 1, lz + 1);
                for (int y = 0; y < by; y += 8) {
                    int qa = lx + bx * (y + by * lz);
                    int qb = lx + bx * (y + by * lzB);
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                            "[W-GPU par] y={} A(z={})={} rocaA={} | B(z={})={} rocaB={}",
                            by0 + y, bz0 + lz, fld.get(qa),
                            (fld.get(qa) > a.threshold()) ? 1 : 0,
                            bz0 + lzB, fld.get(qb),
                            (fld.get(qb) > a.threshold()) ? 1 : 0);
                }
                // [DELTA] (2026-10-26) LA ULTIMA FILA, INCLUIDA. La corona salta a local 383 (mundo
                // 319) y el barrido anterior terminaba en 382: me cortaba justo la respuesta. Y la
                // interpolacion de esa fila usa j=47 (local 376) y j=48 (local 384 => y=320, FUERA
                // del mundo): si el lattice de j=48 esta mal, solo se nota aqui. (o_O)
                for (int y = Math.max(0, by - 10); y < by; y++) {
                    int qa = lx + bx * (y + by * lz);
                    int qb = lx + bx * (y + by * lzB);
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                            "[W-GPU ultima] y={} A: campo={} roca={} id={} | B: campo={} roca={}"
                                    + " id={}",
                            by0 + y,
                            fld.get(qa), (fld.get(qa) > a.threshold()) ? 1 : 0, ids.get(qa) & 0xFF,
                            fld.get(qb), (fld.get(qb) > a.threshold()) ? 1 : 0,
                            ids.get(qb) & 0xFF);
                }
                for (int y = desde; y < hasta; y++) {
                    int q = lx + bx * (y + by * lz);
                    float v = fld.get(q);
                    float b = barba == null ? 0.0f : barba[q];
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                            "[W-GPU columna] y={} campo={} barba={} suma={} roca={} id={}",
                            by0 + y, v, b, v + b, (v + b) > a.threshold() ? 1 : 0,
                            ids.get(q) & 0xFF);
                }
            } catch (Throwable t) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU columna] sonda fallo: {}", t.toString());
            }
        }
        // [DELTA] (2026-10-26) OTRA SONDA SIN GATE: 6 MB de readback BLOQUEANTE mas un recorrido de
        // los 1.572.864 floats, en las DOS PRIMERAS CELDAS de cada corrida. Son exactamente las celdas
        // que salen con `resto` = 260 ms y se comen ~0,5 s de un pregen de 6 s. Apagada por defecto;
        // `-Dorganellium.gpu.sonda.campo=true`. (¬_¬)
        if (SONDA_CAMPO_ON && SONDA_CENSO_CAMPO.incrementAndGet() <= 2) {
            try {
                java.nio.FloatBuffer campo =
                        org.lwjgl.BufferUtils.createFloatBuffer(bx * by * bz);
                org.lwjgl.opencl.CL10.clEnqueueReadBuffer(dev.queue(), cons.bufField(), true, 0L,
                        campo, (org.lwjgl.PointerBuffer) null, (org.lwjgl.PointerBuffer) null);
                int nCampo = bx * by * bz;
                double suma = 0.0;
                int ceros = 0;
                int casi = 0;
                float mn = Float.MAX_VALUE;
                float mx = -Float.MAX_VALUE;
                for (int q = 0; q < nCampo; q++) {
                    float v = campo.get(q);
                    suma += v;
                    if (v == 0.0f) {
                        ceros++;
                    }
                    if (Math.abs(v) < 1.0e-3f) {
                        casi++;
                    }
                    if (v < mn) {
                        mn = v;
                    }
                    if (v > mx) {
                        mx = v;
                    }
                }
                int yM = by / 2;
                int zM = bz / 2;
                int xM = bx / 2;
                StringBuilder px = new StringBuilder();
                for (int x = 0; x < bx; x += 8) {
                    px.append(String.format("%.2f ", campo.get(x + bx * (yM + by * zM))));
                }
                StringBuilder pz = new StringBuilder();
                for (int z = 0; z < bz; z += 8) {
                    pz.append(String.format("%.2f ", campo.get(xM + bx * (yM + by * z))));
                }
                StringBuilder py = new StringBuilder();
                for (int y = 0; y < by; y += 32) {
                    py.append(String.format("%.2f ", campo.get(xM + bx * (y + by * zM))));
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU campo] celda({},{}) min={} max={} media={} ceros={} casiCero={}"
                                + " de {}",
                        bx0, bz0, mn, mx, (float) (suma / nCampo), ceros, casi, nCampo);
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU campoX] celda({},{}) y={} z={}: {}",
                        bx0, bz0, by0 + yM, bz0 + zM, px);
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU campoY] celda({},{}) x={} z={}: {}",
                        bx0, bz0, bx0 + xM, bz0 + zM, py);
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU campoZ] celda({},{}) x={} y={}: {}",
                        bx0, bz0, bx0 + xM, by0 + yM, pz);
            } catch (Throwable t) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU campo] sonda fallo: {}", t.toString());
            }
        }

        // 6) EL EMPAQUETADO: ids => long[] (el formato de SimpleBitStorage) + las cuentas de
        // vanilla. La CPU ya no recorre un solo bloque.
        //
        // [DELTA] (2026-10-26) ENCOLAR SIN ESPERAR. `empaquetar` era el ULTIMO paso y ademas el
        // punto donde se pagaba toda la espera de la celda (cola in-order). Ahora se encola y se
        // devuelve un `Pendiente`: el productor lo completa cuando la GPU ya termino, que para
        // entonces es gratis porque ha estado haciendo otra cosa.
        long t5e = System.nanoTime();
        // [DELTA] (2026-11-01, G0) LAS CUENTAS: CPU pura (4 tablas de estados) mas las 6
        // asignaciones directas de la celda. Va aparte porque es lo unico de la cola de la cosecha
        // que se puede atacar sin tocar la GPU. (o_-)
        long g0Cue = G0.t0();
        int[][] cuentas = OrganelliumCoralGpu.tablasDeCuentas(paleta.estados());
        java.nio.ByteBuffer staging =
                org.lwjgl.BufferUtils.createByteBuffer(cons.longs.length * 8);
        java.nio.IntBuffer[] cuentasInt = new java.nio.IntBuffer[5];
        int secTotalCuadro = cons.secTotal();
        for (int i = 0; i < cuentasInt.length; i++) {
            cuentasInt[i] = org.lwjgl.BufferUtils.createIntBuffer(secTotalCuadro);
        }
        G0.marcar("cuentas", g0Cue);
        long pEmp = GpuPeajes.t0();
        // [DELTA] (2026-11-01, G0) El ENCOLADO del empaquetado (no la espera: esa es `empaquetar`,
        // que la paga `Pendiente.cuadro()` en otra ronda). (o_-)
        long g0Emp = G0.t0();
        long evento = OrganelliumCoralGpu.empaquetarEncolar(dev, cons, bx, by, bz,
                cuentas[0], cuentas[1], cuentas[2], cuentas[3], staging, cuentasInt);
        G0.marcar("encolarEmpaquetar", g0Emp);
        GpuPeajes.hito(GpuPeajes.EMPAQUETAR, pEmp);
        hito(dev, "empaquetar", reparto, hReg);
        String perfil = GpuPerfil.volcar(dev.queue());
        if (PROFILING && reparto != null) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] repartoGPU celda({},{}) {} | perfil {} | {}",
                    bx0, bz0, reparto, perfil,
                    OrganelliumGpuDfKernels.diagnostico());
        }
        long t6 = System.nanoTime();
        if (Sondas.ON && SONDA_CUADRO.incrementAndGet() <= 512) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] cuadro residente({},{}): medula={} corona+monda={} rinon={}"
                            + " componer={} compilar={} tabla={} topes={} reglas={} resto={}"
                            + " empaquetar={} total={} (ms) bits={} secciones={}",
                    bx0, bz0, (t1 - t0) / 1_000_000L, (t2 - t1) / 1_000_000L,
                    (t3 - t2) / 1_000_000L, (t4 - t3) / 1_000_000L, (t5a - t4) / 1_000_000L,
                    (t5b - t5a) / 1_000_000L,
                    (t5c - t5b) / 1_000_000L, (t5d - t5c) / 1_000_000L, (t5e - t5d) / 1_000_000L,
                    (t6 - t5e) / 1_000_000L,
                    (t6 - t0) / 1_000_000L, bits, secTotalCuadro);
        }
        G0.marcar("cosecharEncolar", g0);
        return new Pendiente(bx0, by0, bz0, bx, by, bz, paleta, cons, staging, cuentasInt, evento);
    }

    /**
     * [DELTA] (2026-10-26) UNA CELDA COSECHADA PERO SIN ESPERAR. Guarda lo que hace falta para
     * construir el {@code Cuadro} cuando la GPU haya terminado. {@link #cuadro()} es la unica
     * espera, y con el pipeline esta ya cumplida.
     */
    public static final class Pendiente {
        private final int bx0;
        private final int by0;
        private final int bz0;
        private final int bx;
        private final int by;
        private final int bz;
        private final OrganelliumCoralEscritura.Paleta paleta;
        private final OrganelliumCoralGpu.Construccion cons;
        private final java.nio.ByteBuffer staging;
        private final java.nio.IntBuffer[] cuentas;
        private final long evento;

        Pendiente(int bx0, int by0, int bz0, int bx, int by, int bz,
                  OrganelliumCoralEscritura.Paleta paleta, OrganelliumCoralGpu.Construccion cons,
                  java.nio.ByteBuffer staging, java.nio.IntBuffer[] cuentas, long evento) {
            this.bx0 = bx0;
            this.by0 = by0;
            this.bz0 = bz0;
            this.bx = bx;
            this.by = by;
            this.bz = bz;
            this.paleta = paleta;
            this.cons = cons;
            this.staging = staging;
            this.cuentas = cuentas;
            this.evento = evento;
        }

        /** El `Cuadro` de la celda. Espera al evento (que con el pipeline ya esta cumplido). */
        public OrganelliumCoralEscritura.Cuadro cuadro() {
            // [DELTA] (2026-10-30, G0) LA ESPERA REAL de la celda: el evento del empaquetado en la
            // GPU mas las cuentas que vuelven. Es el unico punto donde el productor se bloquea, y
            // por eso se mide aparte de `cosecharEncolar`. (o_-)
            // [DELTA] (2026-11-01, G0) Va como ESPERA: `empaquetarCosechar` es un
            // `clWaitForEvents` mas la copia de 5 arrays de secciones (trivial al lado de la
            // barrera). Si este numero crece, se quita la barrera, no se optimiza codigo. (o_O)
            long g0 = G0.t0();
            var emp = OrganelliumCoralGpu.empaquetarCosechar(this.cons, this.staging, this.evento,
                    this.cuentas);
            G0.marcarEspera("esperaEmpaquetar", g0);
            return new OrganelliumCoralEscritura.Cuadro(this.bx0, this.by0, this.bz0,
                    this.bx, this.by, this.bz, this.paleta, null, emp);
        }
    }

    /** [DELTA] El camino de siempre: encolar + esperar (identico a lo de antes). */
    public static OrganelliumCoralEscritura.Cuadro faseCosechar(EnVuelo e) {
        return faseCosecharEncolar(e).cuadro();
    }

    /**
     * [DELTA] El encadenado (sin la sesion: tambien sirve para las puertas).
     *
     * @param medula la sustancia por bloque (la medula)
     * @param barba  la correccion de la barba (o {@code null})
     */
    /** [DELTA] (2026-10-22) El contador del desglose de coste (throttled: las 8 primeras celdas). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_CUADRO =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-10-26) La sonda "agua en el cielo" TIENE SU PROPIO FLAG
     * (`-Dorganellium.gpu.sonda.agua=true`), separado de `profiling`.
     *
     * <p>POR QUE: hacia un `clEnqueueReadBuffer` de <b>1,57 MB</b> (todo `bufIds`) MAS un bucle
     * Java sobre 1,57 M bloques, y lo hacia en las primeras 300 celdas. Colgada de `profiling`
     * contagiaba TODA la medicion de la celda: los 111-224 ms del reparto incluian el instrumento.
     * `profiling` queda solo para los `hito` (que son `nanoTime`, coste ~0). (o_O)
     */
    private static final boolean SONDA_AGUA_ON =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.sonda.agua", "false"));

    /** [DELTA] (2026-10-26) Cuantas lineas de la sonda "agua en el cielo" se emiten. */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_AGUA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Cuantas coronas se vuelcan (la geometria que se VE: gratis, en RAM). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_CENSO =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-10-26) EL GATE QUE FALTABA. Ver el bloque: el censo hace un readback bloqueante
     * de 1,57 MB y dos escaneos de la celda entera en Java. `-Dorganellium.gpu.sonda.censo=true`.
     * Default OFF: el diagnostico no puede estar dentro de la medicion. (μ_μ)
     */
    private static final boolean SONDA_CENSO_ON =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.sonda.censo", "false"));

    /** [DELTA] (2026-10-26) Cuantos CAMPOS se vuelcan (6 MB de lectura de VRAM por celda: 2). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_CENSO_CAMPO =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-10-26) Gate de la sonda de CAMPO: 6 MB de readback bloqueante + recorrido de
     * 1.572.864 floats. Iba sin interruptor en las dos primeras celdas de cada corrida.
     * `-Dorganellium.gpu.sonda.campo=true`. Default OFF. (¬_¬)
     */
    private static final boolean SONDA_CAMPO_ON =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.sonda.campo", "false"));

    /** [DELTA] (2026-10-26) Cuantas barras se censan (gratis, en RAM). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_BARBA_N =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Cuantas veces se caza el bit 3 en un bioma que no es badlands. */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_BIT3 =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Cuantas mascaras se vuelcan con su bioma (la arena roja). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_MASCARA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Cuantos biomas de piel se vuelcan (el sintoma de la arena roja). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_BIOMA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-29) Cuantas celdas vuelcan el reparto del dither (8). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_DITHER =
            new java.util.concurrent.atomic.AtomicInteger();
    
    /** [DELTA] (2026-10-26) Kill-switch de las REGLAS DE SUPERFICIE (biseccion, default ON). */
    private static final boolean REGLAS =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.reglas", "true"));

    /**
     * [DELTA] (2026-11-01) LOS RUIDOS DE COLUMNA NO BAJAN AL HOST. <b>ON por defecto desde el
     * 11-11</b> (era OFF "hasta su A/B"; el A/B se hizo y paga).
     *
     * <p>Con la bandera, el lote de DFCL que da `gSup`/`gSupSec`/`gNodos` se queda en VRAM y el
     * kernel de reglas lo copia en el device esperando al EVENTO del lote. Ese readback era
     * **la ULTIMA espera grande de la celda**: de los cinco round-trips que se suponian, cuatro
     * ya estaban fusionados y este solo medía 18-31 ms/celda (G0, 11-11).
     *
     * <p><b>MEDIDO (A/B pareado, 3 reps, misma sesion, r8, 512 chunks)</b>:
     * {@code esperaRuidosCol} 17,9-31,2 -> <b>0</b>, {@code reglas} 34,7-48,0 -> 18,9-22,3,
     * {@code cosecharEncolar} 48,2-67,0 -> 35,7-38,7 y la tasa 54,2 -> <b>62,0 ch/s (+14,4 %)</b>.
     * Es LATENCIA de host parado, no computo: el device nunca se paro (landmine 82).
     *
     * <p>Requiere precision fp64: en fp32 el kernel de tablas leeria `double` de un buffer de
     * `float`, asi que el camino se APAGA solo (y lo dice, una vez, con nombre propio). Tambien se
     * apaga solo a los 2 fallos (landmine 81: el respaldo de CPU cuesta una celda doble). (^o^)
     */
    private static final boolean RUIDOS_VRAM = OrganelliumFlags.getBoolean(
            "organellium.reglas.ruidos.vram", true);

    /** [DELTA] (2026-11-01) Fallos del camino de VRAM (a los 2 se apaga: ver landmine 81). (x_x) */
    private static final java.util.concurrent.atomic.AtomicInteger FALLOS_VRAM =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-11-11) QUE CAMINO CORRIO, DICHO UNA VEZ (L9). Sin esta linea, "ruidos en VRAM"
     * y "ruidos bajando al host" se distinguen solo por un tramo del `[g0]` que puede no estar
     * encendido. Y el silencio tiene DOS causas distintas: fp32 (el kernel leeria floats como
     * doubles) o los fallos. (o_-)
     */
    private static final java.util.concurrent.atomic.AtomicBoolean AVISO_VRAM =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** [DELTA] (2026-11-01) El camino de VRAM se apago solo para el resto del proceso. (o_-) */
    private static volatile boolean VRAM_APAGADO = false;

    /** [DELTA] (2026-10-26) Cuantas COLUMNAS con muro se vuelcan (12 MB de VRAM cada una: 3). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_COLUMNA =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [DELTA] (2026-10-26) SONDA DE COLUMNA: {@code -Dorganellium.coral.sonda=x,y,z} vuelca una
     * columna vertical (campo, barba, mascara y bloque final) de la celda que la contiene.
     *
     * <p>POR QUE: con la retícula, la interpolación, el campo y la corona ya verificados contra
     * vanilla, lo único que puede poner roca EN EL AIRE es la barba o las reglas de superficie. Y
     * "roca en el aire" es, literalmente, el muro que reporta el General. Esta sonda dice cual de
     * las dos es, Y por Y, en la coordenada exacta del muro. (o_O)
     */
    private static final int[] SONDA_COL = sondaCol();

    /** [DELTA] (2026-10-26) La barba de la celda que esta procesando ESTE hilo (solo la sonda).
     *  `static` a secas era una carrera: varias celdas vuelan en paralelo y la ultima en escribir
     *  ganaba, asi que la guarda por celda fallaba casi siempre. (o_O) */
    private static volatile float[] ULTIMA_BARBA;

    private static int[] sondaCol() {
        String s = System.getProperty("organellium.coral.sonda", "");
        if (s.isEmpty()) {
            return null;
        }
        String[] p = s.split(",");
        if (p.length != 3) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()),
                    Integer.parseInt(p[2].trim())};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** [DELTA] (2026-10-26) Mapa de bioma 4x4x4 por hilo, reutilizado entre celdas (ver `hostPorColumna`). */
    private static final ThreadLocal<java.util.Map<Long, Integer>> BIOMAS_CELDA =
            ThreadLocal.withInitial(java.util.HashMap::new);

    /**
     * [DELTA] (2026-10-26) REPARTO SOLO-CPU. Los hitos con `clFinish` atribuian pero
     * serializaban (ms/celda 129 -> 418 solo por medir): ahora la verdad GPU sale de
     * `GpuPerfil` (eventos + UN drenaje) y el hito es solo CPU.
     */
    static final boolean PROFILING =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.profiling", "false"));

    /**
     * [DELTA] Hito SOLO-CPU (ver `GpuPerfil` para la GPU real).
     */
    private static long hito(OrganelliumGpuDevice dev, String etapa, StringBuilder reparto,
                             long anterior) {
        if (!PROFILING) {
            return anterior;
        }
        long ahora = System.nanoTime();
        if (reparto != null && anterior != 0) {
            reparto.append(etapa).append('=').append((ahora - anterior) / 1_000_000L).append("ms ");
        }
        return ahora;
    }

    public static OrganelliumCoralEscritura.Cuadro ensamblar(OrganelliumCoral.Cell celda,
                                                             float[] medula, float[] barba,
                                                             Ajustes a) {
        long tIni = System.nanoTime();
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int bx0 = celda.startX();
        int by0 = celda.minYCell() * celda.cellH();
        int bz0 = celda.startZ();
        int n = bx * by * bz;

        // [DELTA] (2026-10-29) V2: el camo NO se sesga (el sesgo de densidad mata la corona:
        // mirar el Javadoc de OrganelliumOceano); el desplazamiento entra en las ALTURAS, mas
        // abajo, DESPUES de la corona y antes de la monda. (o_O)
        float[] campo = medula;

        // 1) la corona (la iso-altura por columna).
        long t1 = System.nanoTime();
        int[] alturas = new int[bx * bz];
        OrganelliumGpuCorona.calcular(dev, campo, barba, bx, by, bz, a.threshold(), alturas);
        // [DELTA] (2026-10-29) V2 OCEANOS: el desplazamiento ENTRO DESPUES del corona (alturas)
        // y ANTES de monda/rinon/reglas. El camino por bloques (y el espejo de CPU) aplican el
        // MISMO entero en Java; el residente lo aplica en VRAM con el kernel. (o_O)
        OrganelliumOceano.bajarEnAlturas(alturas, OrganelliumOceano.pesos(bx0, bz0, bx, bz, a));

        long t2 = System.nanoTime();
        // 2) la monda (roca / aire).
        byte[] roca = new byte[n];
        OrganelliumGpuMonda.calcular(dev, campo, barba, alturas, bx, by, bz, a.banda(),
                a.threshold(), roca);

        // 3) el riÃƒÆ’Ã‚Â±on (agua / lava / nada): las tablas son de vanilla, memoizadas.
        long t3 = System.nanoTime();
        var tablasRinon = OrganelliumCoralRinon.tablas(bx0, by0, bz0, bx, by, bz, a.router(),
                a.azar(), new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                        a.cellHeight()), a.memoria(), topeDeLaCorona(alturas, by0));
        byte[] fluido = new byte[n];
        OrganelliumGpuRinon.calcular(dev, campo, tablasRinon, a.global(), bx0, by0, bz0,
                bx, by, bz, OrganelliumCoralRinon.barrera(a.router()), (float) a.threshold(),
                fluido);

        // 4) la base: un id de paleta por bloque.
        long t4 = System.nanoTime();
        OrganelliumCoralEscritura.Paleta paleta = a.paleta();
        int idAire = paleta.id(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        int idRoca = paleta.id(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        int idAgua = paleta.id(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
        int idLava = paleta.id(net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState());
        byte[] ids = OrganelliumCoralEscritura.componer(roca, fluido, idAire, idRoca, idAgua,
                idLava);
        var cuadro = new OrganelliumCoralEscritura.Cuadro(bx0, by0, bz0, bx, by, bz, paleta, ids);

        // 5) las reglas de superficie (la piel), sobre la base ya compuesta.
        long t5 = System.nanoTime();
        var programa = OrganelliumCoralReglas.compilar(a.reglas(), paleta.idPorEstado(),
                a.minGenY(), a.genDepth());
        long t5a = System.nanoTime();
        var tablasReglas = tablasDeReglas(cuadro, alturas, a, programa.ruidosPorColumna());
        long t5b = System.nanoTime();
        int[] topes = topesDelMundo(cuadro, idAire);
        long t5c = System.nanoTime();
        OrganelliumCoralReglas.aplicar(dev, programa, tablasReglas, ids, topes, bx, by, bz,
                bx0, by0, bz0, idRoca, idAgua, idLava, idAire);
        long t5d = System.nanoTime();
        // [DELTA] (2026-10-22) EL DESGLOSE del coste de una celda: el instrumento que faltaba (el
        // volcado de hilos mostro' QUIEN espera, no QUIEN se gasta el tiempo). Throttled a 8.
        if (Sondas.ON && SONDA_CUADRO.incrementAndGet() <= 512) {
            long t6 = System.nanoTime();
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] cuadro celda({},{}): corona={} monda={} rinon={}"
                            + " tabla={} reglas={} total={} (ms) | reglas: compilar={} tablas={}"
                            + " topes={} kernel={}",
                    celda.startX(), celda.startZ(),
                    (t2 - t1) / 1_000_000L, (t3 - t2) / 1_000_000L, (t4 - t3) / 1_000_000L,
                    (t5 - t4) / 1_000_000L, (t6 - t5) / 1_000_000L, (t6 - tIni) / 1_000_000L,
                    (t5a - t5) / 1_000_000L, (t5b - t5a) / 1_000_000L,
                    (t5c - t5b) / 1_000_000L, (t5d - t5c) / 1_000_000L);
        }
        return cuadro;
    }

    /**
     * [DELTA] (2026-10-22) TABLA POR BIOMA: la mascara de reglas se calcula UNA VEZ POR BIOMA.
     *
     * <p>POR QUE (el coste real de `tablasDeReglas`, 44-231 ms): el bucle llamaba
     * {@code predicadoDeBioma(nodo).test(clave)} por CADA NODO y CADA COLUMNA (4.096 x ~30 = hasta
     * 123.000 pruebas de tag por celda) mas un {@code new BlockPos} por columna para
     * {@code coldEnoughToSnow}. Nada de eso depende de la columna: depende del BIOMA (la mascara)
     * y del bioma+y (la temperatura). Con la tabla, el bucle queda en LECTURAS de array. (âŒ’â€¿âŒ’)
     */
    static final class TablaBiomas {
        private final java.util.List<Object> nodos;
        private final java.util.Map<Object, Integer> ids = new java.util.HashMap<>(64);
        private final java.util.List<Long> mascaras = new java.util.ArrayList<>(64);
        private final java.util.List<net.minecraft.core.Holder<Biome>> holders =
                new java.util.ArrayList<>(64);

        TablaBiomas(java.util.List<Object> nodos) {
            this.nodos = nodos;
        }

        /** @return el id de la mascara de ese bioma (la primera vez la calcula). */
        int id(net.minecraft.core.Holder<Biome> bioma) {
            Object clave = bioma.unwrapKey().orElse(null);
            Object llave = clave != null ? clave : bioma;
            Integer ya = this.ids.get(llave);
            if (ya != null) {
                return ya;
            }
            int nuevo = this.holders.size();
            long mascara = 0;
            for (int i = 0; i < this.nodos.size(); i++) {
                if (clave != null && OrganelliumCoralReglas.predicadoDeBioma(
                        this.nodos.get(i)).test((net.minecraft.resources.ResourceKey<Biome>) clave)) {
                    mascara |= 1L << i;
                }
            }
            this.ids.put(llave, nuevo);
            this.holders.add(bioma);
            this.mascaras.add(mascara);
            // [DELTA] (2026-10-26) CAZAR EL BIT 3 (badlands) EN UN BIOMA QUE NO LO ES. El volcado
            // del arbol dice que bit=3 = [badlands, eroded_badlands, wooded_badlands] y la mascara
            // de un `beach` sale con el bit 3 encendido. Aqui se ve si el predicado devuelve true
            // (fallo del predicado) o si el bit sale de otro indice (fallo de orden). (o_O)
            if (Boolean.getBoolean("organellium.gpu.profiling") && clave != null
                    && (mascara & (1 << 3)) != 0
                    && !clave.toString().contains("badlands")
                    && SONDA_BIT3.incrementAndGet() <= 8) {
                StringBuilder que = new StringBuilder();
                for (int i = 0; i < this.nodos.size() && i < 40; i++) {
                    if ((mascara & (1 << i)) != 0) {
                        que.append(i).append(' ');
                    }
                }
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU bit3] bioma={} tiene el bit 3 (badlands) ENCENDIDO; bits={}"
                                + " nodos={} | predicado(nodos[3])={} nodo3={}",
                        clave, que, this.nodos.size(),
                        OrganelliumCoralReglas.predicadoDeBioma(this.nodos.get(3))
                                .test((net.minecraft.resources.ResourceKey<Biome>) clave),
                        this.nodos.get(3).getClass().getSimpleName());
            }
            return nuevo;
        }

        long mascara(int id) {
            return this.mascaras.get(id);
        }

        /**
         * [DELTA] (2026-10-26) B1: las mascaras en un array por id (el device necesita la tabla
         * completa; el camino CPU las pide por columna). `id < 0` o fuera de rango => 0.
         */
        long[] mascarasPorId() {
            long[] out = new long[this.mascaras.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = this.mascaras.get(i);
            }
            return out;
        }

        boolean frio(int id, net.minecraft.core.BlockPos pos) {
            return this.holders.get(id).value().coldEnoughToSnow(pos);
        }
    }

    /**
     * [DELTA] (2026-10-23) EL TOPE DE LA REJILLA DEL ACUIFERO: el bloque mas alto que puede tener
     * sustancia negativa en TODA la celda (el maximo de la corona).
     *
     * <p>Si alguna columna NO tiene corona ({@code -1} = todos sus bloques con sustancia &lt;=
     * umbral), esa columna consulta la rejilla en TODA su altura =&gt; no se recorta nada.
     */
    static int topeDeLaCorona(int[] alturas, int by0) {
        int max = -1;
        for (int h : alturas) {
            if (h < 0) {
                return Integer.MAX_VALUE;
            }
            if (h > max) {
                max = h;
            }
        }
        return by0 + max;
    }

    /** [DELTA] vanilla: la altura del bloque mas alto no-aire por columna (el {@code WORLD_SURFACE_WG}). */
    static int[] topesDelMundo(OrganelliumCoralEscritura.Cuadro cuadro, int idAire) {
        int[] topes = new int[cuadro.blocksX() * cuadro.blocksZ()];
        for (int z = 0; z < cuadro.blocksZ(); z++) {
            for (int x = 0; x < cuadro.blocksX(); x++) {
                int tope = -1;
                for (int y = cuadro.blocksY() - 1; y >= 0; y--) {
                    if ((cuadro.ids()[cuadro.indice(x, y, z)] & 0xFF) != idAire) {
                        tope = y;
                        break;
                    }
                }
                topes[x + cuadro.blocksX() * z] = tope;
            }
        }
        return topes;
    }

    /** [DELTA] Las tablas POR COLUMNA de las reglas (vanilla al pie de la letra). */
    static OrganelliumCoralReglas.Tablas tablasDeReglas(
            OrganelliumCoralEscritura.Cuadro cuadro, int[] alturas, Ajustes a, int ruidosPorCol) {
        return tablasDeReglas(cuadro.startX(), cuadro.startZ(), cuadro.blocksX(), cuadro.blocksZ(),
                alturas, a, ruidosPorCol);
    }

    /**
     * [DELTA] (2026-10-23) Las tablas POR COLUMNA sin el {@code Cuadro}: el camino residente no
     * tiene ids (los tiene la GPU) y estas tablas solo necesitan la GEOMETRIA.
     */
    static OrganelliumCoralReglas.Tablas tablasDeReglas(
            int baseX, int baseZ, int bx, int bz, int[] alturas, Ajustes a, int ruidosPorCol) {
        return tablasDeReglas(baseX, baseZ, bx, bz, alturas, a, ruidosPorCol,
                new OrganelliumCoralRinon.SuperficiesDeMemoria(a.memoria()));
    }

    /** [DELTA] (2026-10-23) Con el TABLERO de la celda: las 25 esquinas salen del mismo sitio. */
    static OrganelliumCoralReglas.Tablas tablasDeReglas(
            int baseX, int baseZ, int bx, int bz, int[] alturas, Ajustes a, int ruidosPorCol,
            OrganelliumCoralRinon.Superficies donde) {
        var sistema = a.estado().surfaceSystem();
        List<Object> nodosBioma = OrganelliumCoralReglas.nodosDeBioma(a.reglas());
        List<Object> nodosRuido = OrganelliumCoralReglas.nodosDeRuido(a.reglas());
        int n = bx * bz;
        int[] profundidad = new int[n];
        float[] secundario = new float[n];
        int[] minSuperficie = new int[n];
        long[] bits = new long[n];
        // [DELTA] (2026-10-29) V1-b: los dos arrays del dither, solo si la franja esta encendida.
        // Con franja=0 quedan null y el kernel sigue con UNA sola evaluacion, como siempre. (o_-)
        long[] bitsVecino = OrganelliumBiomas.encendido() ? new long[n] : null;
        byte[] peso = OrganelliumBiomas.encendido() ? new byte[n] : null;
        float[] ruidos = new float[n * Math.max(1, ruidosPorCol)];
        // [DELTA] (2026-10-22) EL BIOMA SE CACHEA POR QUART (x>>2, z>>2).
        // POR QUE (medido): `a.bioma().en(wx,wz)` es `BiomeSource.getNoiseBiome` = 6 ruidos de
        // clima + la busqueda multi-noise del datapack = ~20-30 us. Se llamaba UNA vez por COLUMNA
        // (4.096 en una celda de 64x64 = 118-243 ms, el 40% del coste de la celda), pero el bioma
        // solo cambia cada 4 bloques => en la celda hay 256 quart-posiciones distintas => cache
        // por quart = 16x menos consultas, y los VALORES son identicos (no cambia la paridad).
        // [DELTA] (2026-10-23) EL BIOMA POR QUART EN UN ARRAY DENSO (no un HashMap<Long,Integer>).
        // POR QUE: el cache era `Map<Long,Integer>` => 4.096 `Long` EMPAQUETADOS por celda (uno por
        // columna) mas el hash de un long. La rejilla de quart de la celda es FIJA (bx/4 x bz/4:
        // 256 en una celda de 64x64), asi que un `int[]` con -1 = "sin resolver" hace lo mismo con
        // CERO asignaciones y una lectura de array.
        int quartX = bx / 4;
        int quartZ = bz / 4;        int[] biomasQuart = new int[quartX * quartZ];
        java.util.Arrays.fill(biomasQuart, -1);
        // [DELTA] (2026-10-23) UN SOLO BlockPos MUTABLE para `coldEnoughToSnow`: eran 4.096
        // objetos por celda (uno por columna) solo para LEER tres enteros.
        net.minecraft.core.BlockPos.MutableBlockPos posTemp =
                new net.minecraft.core.BlockPos.MutableBlockPos();
        // [DELTA] (2026-10-22) la tabla por BIOMA (una mascara por bioma, no por columna).
        TablaBiomas tablaBiomas = new TablaBiomas(nodosBioma);
        // [DELTA] (2026-10-22) LOS NODOS DE RUIDO SE RESUELVEN UNA VEZ POR CELDA, no por columna:
        // `ruidoDe(...)` hacia un `getOrCreateNoise` (busqueda en mapa del registro) DENTRO del
        // bucle de 4.096 columnas. La evaluacion del ruido sigue siendo por columna (es la de
        // vanilla), pero la resolucion del nodo ya no se repite.
        int nNodosRuido = Math.min(nodosRuido.size(), ruidosPorCol);
        net.minecraft.world.level.levelgen.synth.NormalNoise[] ruidosNodo =
                new net.minecraft.world.level.levelgen.synth.NormalNoise[nNodosRuido];
        for (int i = 0; i < nNodosRuido; i++) {
            ruidosNodo[i] = OrganelliumCoralReglas.ruidoDe(nodosRuido.get(i),
                    a.estado()::getOrCreateNoise);
        }

        // [DELTA] (2026-10-22) P1: LOS RUIDOS DE COLUMNA EN LA GPU (un dispatch por ruido).
        // Tabla por columna; si la GPU no esta (o algo falla) queda null y el bucle usa CPU.
        int nCols = bx * bz;
        int[] colX = new int[nCols];
        int[] colZ = new int[nCols];
        for (int z = 0, i = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++, i++) {
                colX[i] = baseX + x;
                colZ[i] = baseZ + z;
            }
        }
        Object ss = sistema;
        // [DELTA] (2026-10-22) B2: LAS ESQUINAS DE `minSurfaceLevel` SE CALCULAN UNA VEZ.
        // POR QUE (medido): el bucle pedia 4 `superficie(...)` por COLUMNA = 16.384 llamadas por
        // celda, cuando las esquinas son de 16x16 y la celda de 64x64 => solo 5x5 = 25 distintas.
        // Cada llamada hace QuartPos + asLong + un acceso SINCRONIZADO a la Memoria (compartida
        // entre hilos): era el grueso de los 44-177 ms de esta fase (el kernel GPU son 12-19).
        int celdasX = bx / 16 + 1;
        int celdasZ = bz / 16 + 1;
        int celdaBaseX = baseX >> 4;
        int celdaBaseZ = baseZ >> 4;
        double[] esquinas = new double[celdasX * celdasZ];
        for (int cz = 0; cz < celdasZ; cz++) {
            for (int cx = 0; cx < celdasX; cx++) {
                esquinas[cz * celdasX + cx] = superficie((celdaBaseX + cx) << 4,
                        (celdaBaseZ + cz) << 4, a, donde);
            }
        }
        // [DELTA] (2026-10-22) UNA pasada para TODOS los ruidos de columna (superficie, secundaria
        // y los de las reglas): antes eran N dispatches serializados y eso era el grueso de
        // `tablas` (35-101 ms con el bioma en 6-9). (^o^)
        java.util.List<net.minecraft.world.level.levelgen.synth.NormalNoise> pedidos =
                new java.util.ArrayList<>(2 + nNodosRuido);
        pedidos.add(OrganelliumCoralRuidosGpu.superficie(ss));
        pedidos.add(OrganelliumCoralRuidosGpu.secundaria(ss));
        for (int i = 0; i < nNodosRuido; i++) {
            pedidos.add(ruidosNodo[i]);
        }
        long pRui = GpuPeajes.t0();
        java.util.List<double[]> varias = OrganelliumCoralRuidosGpu.columnasVarias(
                pedidos, colX, colZ);
        GpuPeajes.hito(GpuPeajes.TABLA_RUIDOS, pRui);
        double[] gSup = varias == null ? null : varias.get(0);
        double[] gSupSec = varias == null ? null : varias.get(1);
        net.minecraft.world.level.levelgen.PositionalRandomFactory azar = OrganelliumCoralRuidosGpu.azar(ss);
        double[][] gNodos = new double[nNodosRuido][];
        for (int i = 0; i < nNodosRuido; i++) {
            gNodos[i] = varias == null ? null : varias.get(2 + i);
        }
        // [DELTA] (2026-10-22) DESGLOSE INTERNO de la fase de reglas: cuanto es BIOMA (registro),
        // cuanto el JITTER (PRNG posicional por columna) y cuanto el resto de la tabla.
        long nBioma = 0L;
        long nJitter = 0L;
        if (nCols > 0 && (gSup == null || gSupSec == null)) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                    "[W-GPU coral] P1: la GPU no dio los ruidos de superficie (disp={} sup={}"
                            + " sec={} ss={} cols={} noiseSup={} noiseSec={}); reglas en CPU",
                    OrganelliumCoralRuidosGpu.disponible(), gSup != null, gSupSec != null,
                    ss == null ? "null" : ss.getClass().getSimpleName(), colX.length,
                    OrganelliumCoralRuidosGpu.superficie(ss) != null,
                    OrganelliumCoralRuidosGpu.secundaria(ss) != null);
        }
        // [DELTA] (2026-10-26) B1: la parte HOST del bucle (jitter, bioma por quart y frio) se
        // extrae a `hostPorColumna` para que el camino CPU y el camino device usen LA MISMA
        // fuente (mismo orden de consulta al registro => mismos valores bit a bit).
        HostReglas host = hostPorColumna(baseX, baseZ, bx, bz, alturas, a, azar, quartX,
                tablaBiomas, nCols);
        nBioma += host.biomaNs;
        nJitter += host.jitterNs;
        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int col = x + bx * z;
                int wx = baseX + x;
                int wz = baseZ + z;
                double jit = host.jit[col];
                profundidad[col] = gSup != null
                        ? (int) (gSup[col] * 2.75 + 3.0 + jit)
                        : sistema.getSurfaceDepth(wx, wz);
                secundario[col] = gSupSec != null ? (float) gSupSec[col]
                        : (float) sistema.getSurfaceSecondary(wx, wz);

                // vanilla: Context.getMinSurfaceLevel (4 niveles de la celda de 16 + lerp2)
                int celdaX = (wx >> 4) - celdaBaseX;
                int celdaZ = (wz >> 4) - celdaBaseZ;
                double s00 = esquinas[celdaZ * celdasX + celdaX];
                double s10 = esquinas[celdaZ * celdasX + celdaX + 1];
                double s01 = esquinas[(celdaZ + 1) * celdasX + celdaX];
                double s11 = esquinas[(celdaZ + 1) * celdasX + celdaX + 1];
                double l = Mth.floor(Mth.lerp2((double) (float) (wx & 15) / 16.0,
                        (double) (float) (wz & 15) / 16.0, s00, s10, s01, s11));
                minSuperficie[col] = (int) l + profundidad[col] - 8;

                int idBioma = host.quartIds[col];
                long mascara = 0;
                if (idBioma < 0) {
                    avisarSinBioma();
                } else {
                    mascara = tablaBiomas.mascara(idBioma);
                    if (host.frio[col] != 0) {
                        mascara |= 1L << OrganelliumCoralReglas.BIT_TEMPERATURA;
                    }
                }
                if (esPendiente(baseX, baseZ, bx, bz, alturas, x, z, wx, wz)) {
                    mascara |= 1L << OrganelliumCoralReglas.BIT_PENDIENTE;
                }
                bits[col] = mascara;

                // [DELTA] (2026-10-29) V1-b: MASCARA DEL VECINO + PESO, aqui y no en otro sitio
                // porque aqui ya estan la tabla de mascaras y el id de bioma de la columna. El
                // vecino lo calculo `hostPorColumna`, que es quien tiene el cache de bioma para
                // mirar a +-4 bloques. Solo con la franja encendida. (o_-)
                if (bitsVecino != null && host.vecino != null) {
                    int idVecino = host.vecino[col];
                    bitsVecino[col] = idVecino >= 0 ? tablaBiomas.mascara(idVecino) : 0L;
                    peso[col] = host.peso[col];
                }
                // [DELTA] (2026-10-26) LA MASCARA Y EL BIOMA DE LA MISMA COLUMNA. Si una columna
                // `beach` trae el bit de badlands encendido, el fallo esta en la mascara
                // (`TablaBiomas`/`predicadoDeBioma`); si viene apagado y aun sale red_sand, el fallo
                // esta en la EVALUACION del kernel de reglas. (o_O)
                if (Boolean.getBoolean("organellium.gpu.profiling")
                        && SONDA_MASCARA.incrementAndGet() <= 40 && a.bioma() != null) {
                    try {
                        String bmM = a.bioma().en(wx, wz, alturas[col]).unwrapKey()
                                .map(k -> k.location().getPath()).orElse("?");
                        org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                                "[W-GPU mascara] columna({},{}) y={} bioma={} bits={}",
                                wx, wz, alturas[col], bmM, Long.toBinaryString(mascara));
                    } catch (Throwable ignored) {
                        // sonda
                    }
                }

                for (int i = 0; i < nNodosRuido; i++) {
                    ruidos[col * ruidosPorCol + i] = gNodos[i] != null
                            ? (float) gNodos[i][col]
                            : (float) ruidosNodo[i].getValue((double) wx, 0.0, (double) wz);
                }
            }
        }
        if (SONDA_CUADRO.get() > 0 && SONDA_CUADRO.get() <= 8) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU coral] reglas/desglose cols={} bioma={} jitter={} (ms)",
                    nCols, nBioma / 1_000_000L, nJitter / 1_000_000L);
        }
        // [DELTA] (2026-10-26) SONDA: la mascara de ESTA celda queda accesible para el detector de
        // superficie roja, que corre despues (misma cadena, mismo hilo). Sin esto se comparaban
        // columnas de celdas distintas y la conclusion salia al reves. (o_O)
        if (Boolean.getBoolean("organellium.gpu.profiling")) {
            MASCARA_CELDA = bits;
            MASCARA_X = baseX;
            MASCARA_Z = baseZ;
        }
        // [DELTA] (2026-10-29) SONDA DEL DITHER, con FLAG PROPIO y en el punto de llamada: si no
        // hay numero, la capa esta SIN MEDIR y "el dither funciona" seria una opinion. Publica
        // cuantas columnas tienen vecino distinto y cuantas tienen MASCARA distinta (si el peso
        // es alto pero la mascara es igual, el dither elige entre dos cosas identicas y no pinta
        // nada: es el modo de fallo que este test acaba de cazar). (mu_mu)
        if (bitsVecino != null && Boolean.getBoolean("organellium.biomas.sonda")
                && SONDA_DITHER.incrementAndGet() <= 8) {
            int conPeso = 0;
            int mascaraDistinta = 0;

            for (int i = 0; i < n; i++) {
                if (peso[i] > 0) {
                    conPeso++;
                }

                if (bitsVecino[i] != bits[i]) {
                    mascaraDistinta++;
                }
            }

            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU dither] celda({},{}) cols={} conPeso={} mascaraDistinta={} nodos={}",
                    baseX, baseZ, n, conPeso, mascaraDistinta, nodosBioma.size());
        }

        return new OrganelliumCoralReglas.Tablas(profundidad, secundario, minSuperficie, bits,
                ruidos, Math.max(1, ruidosPorCol), bitsVecino, peso);    }

    /** [DELTA] (2026-10-26) La mascara de la ultima celda tabulada (solo para la sonda). */
    private static volatile long[] MASCARA_CELDA;
    private static volatile int MASCARA_X = Integer.MIN_VALUE;
    private static volatile int MASCARA_Z = Integer.MIN_VALUE;

    /**
     * [DELTA] (2026-10-26) B1: la parte HOST de las tablas de reglas (jitter posicional, bioma
     * por quart y frio por columna). Una sola fuente para el camino CPU y el device: el orden
     * de consulta al registro es el MISMO (columna a columna, cache por quart) => valores
     * identicos. `bioma` null => ids -1 (las reglas de bioma no se aplican, como siempre).
     */
    record HostReglas(double[] jit, int[] quartIds, byte[] frio, long jitterNs, long biomaNs,
                      // [DELTA] (2026-10-29) V1: id del bioma VECINO dominante y peso de frontera
                      // por columna (0..255). Null cuando `organellium.biomas.franja` = 0, que es
                      // el default: con la franja apagada no se paga ni una consulta de mas y el
                      // mundo sale igual que antes. (o_-)
                      int[] vecino, byte[] peso) {
    }

    /**
     * [DELTA] (2026-10-29) CLAVE DEL CACHE DE BIOMA, en coordenadas ABSOLUTAS.
     *
     * <p>Empaqueta los tres quarts (x, z, y) en un {@code long}: 24 + 24 + 16 bits. Sirve para
     * CUALQUIER coordenada del mundo (no solo las de la celda), que es lo que necesita la sonda
     * del vecino del dither. El limite de 24 bits son 8,4 M de quarts = 33,5 M de bloques por
     * eje, mas que la frontera del mundo (30 M), asi que no hay colisiones. (o_-)</p>
     */
    static long claveBioma(int wx, int wz, int y) {
        long qx = (wx >> 2) & 0xFFFFFFL;
        long qz = (wz >> 2) & 0xFFFFFFL;
        long qy = (y >> 2) & 0xFFFFL;
        return (qx << 40) | (qz << 16) | qy;
    }

    private static HostReglas hostPorColumna(int baseX, int baseZ, int bx, int bz, int[] alturas,
                                             Ajustes a, net.minecraft.world.level.levelgen
                                                     .PositionalRandomFactory azar,
                                             int quartX, TablaBiomas tablaBiomas, int nCols) {
        double[] jit = new double[nCols];
        int[] quartIds = new int[nCols];
        byte[] frio = new byte[nCols];
        // [DELTA] La cache POR QUART se queda: `en(wx,wz)` cuesta 20-30 us (6 ruidos + busqueda
        // multi-noise) y por columna serian 4.096 consultas por celda (118-243 ms medidos). Se
        // resuelve en el MISMO orden que siempre (columna a columna) => mismos valores.
        int quartZ = bz > 0 ? (nCols / Math.max(1, bx)) / 4 : 0;
        // [DELTA] (2026-10-26) CACHE POR CELDA DE BIOMA 4x4x4 (la resolucion REAL de vanilla), no por
        // columna 4x4 sin Y. POR QUE: `BiomeManager.getBiome` cuantiza tambien la Y (`(y-2)>>2`), asi
        // que en un acantilado, una playa o una frontera de meseta las 16 columnas de un quart caen en
        // celdas de bioma DISTINTAS. Guardar una sola por quart (la de su primera columna) aplicaba la
        // regla del bioma equivocado a las demas => bandas de 4 bloques: la mesa en la playa y las
        // alturas cambiando por parches. Ahora la clave incluye la celda de Y de cada columna, o sea
        // el valor es el de vanilla para esa columna por construccion. (｀・ω・´)
        // [DELTA] (2026-10-26) El mapa de biomas es POR HILO y se REUTILIZA: con cache por celda
        // 4x4x4 son miles de entradas por celda, o sea basura en cada una si se aloca aqui. Mismo
        // patron que la arena y el scratch. (⌒‿⌒)
        java.util.Map<Long, Integer> biomasCelda = BIOMAS_CELDA.get();
        biomasCelda.clear();
        net.minecraft.core.BlockPos.MutableBlockPos posTemp =
                new net.minecraft.core.BlockPos.MutableBlockPos();
        long nJitter = 0L;
        long nBioma = 0L;
        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                int col = x + bx * z;
                int wx = baseX + x;
                int wz = baseZ + z;
                long tj = System.nanoTime();
                jit[col] = azar != null ? azar.at(wx, 0, wz).nextDouble() * 0.25 : 0.0;
                nJitter += System.nanoTime() - tj;
                long tb = System.nanoTime();
                int idBioma = -1;
                if (a.bioma() != null) {
                    // [DELTA] (2026-10-29) CLAVE ABSOLUTA (antes era relativa a la celda).
                    // POR QUE: el vecino del dither mira a +-4 bloques y puede caer FUERA de la
                    // celda; con la clave relativa `(wx-baseX)>>2` da negativo y acertaba en la
                    // fila de al lado => el dither usaba el bioma de una columna cualquiera y
                    // salia un terreno plausible y falso, sin un solo error en el log. (x_x)
                    long claveBioma = claveBioma(wx, wz, alturas[col]);
                    Integer ya = biomasCelda.get(claveBioma);
                    idBioma = ya != null ? ya : -1;
                    if (ya == null) {
                        idBioma = tablaBiomas.id(a.bioma().en(wx, wz, alturas[col]));
                        biomasCelda.put(claveBioma, idBioma);
                        // [DELTA] (2026-10-26) SONDA DEL BIOMA DE LA PIEL: el sintoma que reporta el
                        // General es "la arena de playa sale arena roja", o sea que estas columnas
                        // resuelven BADLANDS donde vanilla resuelve BEACH. El fuzz ya se verifico
                        // fiel (`-2`, 8 esquinas, distanciaFiddle) y la clave del cache ya lleva la
                        // Y, asi que lo que hay que ver es QUE bioma sale y en QUE Y. (o_O)
                        // [DELTA] (2026-10-29) Gate de desarrollo: esta sonda corria por CADA fallo
                        // de cache de bioma (miles por celda) sin guardar. Con `Sondas` apagado el
                        // atomico desaparece del codigo compilado. (x_x)
                        if (Sondas.ON && SONDA_BIOMA.incrementAndGet() <= 10) {
                            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                                    "[W-GPU bioma] columna({},{}) y={} -> {}",
                                    wx, wz, alturas[col],
                                    a.bioma().en(wx, wz, alturas[col]).unwrapKey()
                                            .map(k -> k.location().toString()).orElse("?"));
                        }
                    }
                }
                nBioma += System.nanoTime() - tb;
                quartIds[col] = idBioma;
                if (idBioma >= 0) {
                    posTemp.set(wx, alturas[col] + 1, wz);
                    frio[col] = (byte) (tablaBiomas.frio(idBioma, posTemp) ? 1 : 0);
                }
            }
        }
        // [DELTA] (2026-10-29) SONDA DE LA FRONTERA, guardada EN EL PUNTO DE LLAMADA: con la
        // bandera apagada C2 pliega `FronteraSonda.ON` y no queda ni la invocacion. Se engancha
        // AQUI porque `alturas` es la corona por columna y ya esta calculada en este punto. (o_-)
        if (FronteraSonda.ON) {
            FronteraSonda.medir(alturas, bx, bz, baseX, baseZ);
        }

        // [DELTA] (2026-10-29) V1: VECINO Y PESO DE FRONTERA por columna. Solo con la franja
        // encendida (default 0 = apagado). El coste es casi cero porque la consulta a +-4 bloques
        // cae en la MISMA clave del cache `biomasCelda` de arriba. (o_-)
        int[] vecino = null;
        byte[] peso = null;

        if (OrganelliumBiomas.encendido() && a.bioma() != null) {
            vecino = new int[nCols];
            peso = new byte[nCols];

            // [DELTA] (2026-10-29) EL ANCHO DE LA FRANJA ES LA DISTANCIA DE LA SONDA. Antes la
            // sonda estaba clavada en PASO (4) y el deslizador "ancho de la frontera" (0-16) solo
            // servia para encender y apagar: un control que miente es peor que no tenerlo. Ahora
            // franja=4 mira a 4 bloques y franja=16 mira a 16, o sea que la banda de mezcla mide
            // lo que el jugador pidio. Se redondea a multiplos de 4 porque el bioma de vanilla se
            // cuantiza cada 4 bloques y mirar a 6 seria preguntar dos veces lo mismo. (o_-)
            int paso = Math.max(OrganelliumBiomas.PASO,
                    (OrganelliumBiomas.franja() / OrganelliumBiomas.PASO) * OrganelliumBiomas.PASO);

            for (int z = 0; z < bz; z++) {
                for (int x = 0; x < bx; x++) {
                    int col = x + bx * z;
                    int propio = quartIds[col];

                    if (propio < 0) {
                        vecino[col] = -1;
                        continue;
                    }

                    int wx = baseX + x;
                    int wz = baseZ + z;
                    int y = alturas[col];
                    int distintos = 0;
                    int primerVecino = -1;

                    // Los 4 vecinos a `paso` bloques, que es el ancho de la franja. Con paso=4 son
                    // los cuatro puntos cardinales del quart de al lado, que es donde vanilla
                    // cambia de bioma. (o_-)
                    for (int d = 0; d < 4; d++) {
                        int nx = wx + (d == 0 ? paso : (d == 1 ? -paso : 0));
                        int nz = wz + (d == 2 ? paso : (d == 3 ? -paso : 0));
                        long clave = claveBioma(nx, nz, y);
                        Integer ya = biomasCelda.get(clave);
                        int idVecino;

                        if (ya != null) {
                            idVecino = ya;
                        } else {
                            // [DELTA] (2026-10-29) En el borde de la celda el vecino NO esta en
                            // el cache: hay que preguntarlo. Es solo el anillo del borde y solo
                            // con la franja encendida; antes se leia una fila equivocada y el
                            // dither mezclaba biomas que no tocan. (mu_mu)
                            idVecino = tablaBiomas.id(a.bioma().en(nx, nz, y));
                            biomasCelda.put(clave, idVecino);
                        }

                        if (idVecino >= 0 && idVecino != propio) {
                            distintos++;

                            if (primerVecino < 0) {
                                primerVecino = idVecino;
                            }
                        }
                    }

                    vecino[col] = primerVecino;
                    peso[col] = (byte) OrganelliumBiomas.peso(distintos);
                }
            }

            // [DELTA] (2026-10-29) V1-c: suavizado de la corona. Va DESPUES de tener el peso y
            // MODIFICA `alturas`, que es la altura del terreno: es la pieza que quita el escalon
            // que el dither no tapa. Apagada por defecto. (o_-)
            if (OrganelliumBiomas.corona()) {
                OrganelliumBiomas.suavizarCorona(alturas, bx, bz, peso);
            }
        }

        return new HostReglas(jit, quartIds, frio, nJitter, nBioma, vecino, peso);
    }

    /**
     * [DELTA] (2026-10-26) B1-FASE 1: las tablas de reglas EN EL DEVICE. Mismo contrato que
     * `tablasDeReglas` (mismos valores) pero devuelve los 5 buffers en VRAM para
     * `aplicarEnDispositivo`; null = fallback al camino CPU (que sigue intacto).
     *
     * <p>Lo unico que NO va al device: el bioma (registro/datapack), el frio (vanilla con su
     * cache de temperatura) y el jitter (PRNG). Medidos en 3-4 ms + ~0 + ~0: son baratos y no
     * son aritmetica vectorizable. Todo el resto (profundidad, esquinas, pendiente, bits y
     * ruidos) si va.
     */
    static long[] tablasReglasEnDispositivo(int baseX, int baseZ, int bx, int bz, int[] alturas,
                                            Ajustes a, int ruidosPorCol,
                                            OrganelliumCoralRinon.Superficies donde) {
        // [DELTA] (2026-10-26) CENSO DEL CUBO `tabla` (23-184 ms): antes se medía entero y no se
        // sabía qué parte era arbol, rejilla, ruidos, bioma o kernel. Con estas 5 marcas el censo
        // dice cuál manda y deja de adivinar. (o_O)
        long tCpuReglas = GpuPeajes.t0();   // [DELTA] 28/10: prologo de CPU por celda (x_x)
        long c0 = System.nanoTime();
        var sistema = a.estado().surfaceSystem();
        List<Object> nodosBioma = OrganelliumCoralReglas.nodosDeBioma(a.reglas());
        List<Object> nodosRuido = OrganelliumCoralReglas.nodosDeRuido(a.reglas());
        int nCols = bx * bz;
        int quartX = bx / 4;
        TablaBiomas tablaBiomas = new TablaBiomas(nodosBioma);
        int nNodosRuido = Math.min(nodosRuido.size(), ruidosPorCol);
        int rpc = Math.max(1, ruidosPorCol);
        net.minecraft.world.level.levelgen.synth.NormalNoise[] ruidosNodo =
                new net.minecraft.world.level.levelgen.synth.NormalNoise[nNodosRuido];
        for (int i = 0; i < nNodosRuido; i++) {
            ruidosNodo[i] = OrganelliumCoralReglas.ruidoDe(nodosRuido.get(i),
                    a.estado()::getOrCreateNoise);
        }
        long c1 = System.nanoTime();
        // [DELTA] (2026-11-01, G0) EL PROLOGO DE CPU del camino device, que es DONDE SE VA el
        // tiempo: listas de nodos por reflexion, `ruidoDe` por nodo, los arrays de columna y las
        // `esquinas` (una `superficie()` por celda de 16 bloques). Reusa el `c0` del censo de
        // `gpu.profiling` para no leer el reloj dos veces. (o_O)
        G0.marcar("reglasPro", c0);
        int[] colX = new int[nCols];
        int[] colZ = new int[nCols];
        for (int z = 0, i = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++, i++) {
                colX[i] = baseX + x;
                colZ[i] = baseZ + z;
            }
        }
        Object ss = sistema;
        int celdasX = bx / 16 + 1;
        int celdasZ = bz / 16 + 1;
        int celdaBaseX = baseX >> 4;
        int celdaBaseZ = baseZ >> 4;
        double[] esquinas = new double[celdasX * celdasZ];
        for (int cz = 0; cz < celdasZ; cz++) {
            for (int cx = 0; cx < celdasX; cx++) {
                esquinas[cz * celdasX + cx] = superficie((celdaBaseX + cx) << 4,
                        (celdaBaseZ + cz) << 4, a, donde);
            }
        }
        java.util.List<net.minecraft.world.level.levelgen.synth.NormalNoise> pedidos =
                new java.util.ArrayList<>(2 + nNodosRuido);
        pedidos.add(OrganelliumCoralRuidosGpu.superficie(ss));
        pedidos.add(OrganelliumCoralRuidosGpu.secundaria(ss));
        for (int i = 0; i < nNodosRuido; i++) {
            pedidos.add(ruidosNodo[i]);
        }
        GpuPeajes.hito(GpuPeajes.TABLA_CPU, tCpuReglas);
        long pRui = GpuPeajes.t0();
        // [DELTA] (2026-10-28, ADR-0027 E3) DOS CAMINOS, y el de siempre NO se toca:
        //  - sin `lote.async`: `columnasVarias` (bloqueante) y LUEGO `hostPorColumna`, igual que
        //    antes de este cambio (el orden importa: se midio romper la paridad al reordenarlo).
        //  - con `lote.async`: encolar -> `hostPorColumna` -> una sola lectura (el solape).
        // [DELTA] (2026-11-01) Y UN TERCERO, que es el que quita la espera: con `ruidosVram` el lote
        // NO SE LEE. Medido (G0): `esperaRuidosCol` = 19 ms/celda de host PARADO bajando 24 KB que
        // el kernel de reglas vuelve a subir. Con el lote en VRAM el host solo despacha y la espera
        // la hace la GPU en el `event_wait_list` de las copias (L1: se quita la barrera). (o_O)
        boolean ruidosVram = RUIDOS_VRAM && !VRAM_APAGADO && !OrganelliumDfClCompiler.FP32;
        // [DELTA] (2026-11-11) EL CAMINO EFECTIVO, DICHO UNA VEZ (L9). Tres causas distintas de
        // que esto salga `false` (flag apagado, fp32, fallos previos) y ninguna deja rastro hoy:
        // el tramo `reglasRuidosVram` solo aparece con `-Dorganellium.g0=true`. (o_-)
        if (AVISO_VRAM.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU reglas] ruidos de columna: pedido={} apagadoPorFallos={} fp32={}"
                            + " => camino={}",
                    RUIDOS_VRAM, VRAM_APAGADO, OrganelliumDfClCompiler.FP32,
                    ruidosVram ? "vram (sin readback)" : "readback al host");
        }
        OrganelliumGpuDfKernels.Lote ruidosEnVuelo =
                (OrganelliumGpuDfKernels.LOTE_ASYNC || ruidosVram)
                        ? OrganelliumCoralRuidosGpu.columnasVariasEncolar(pedidos, colX, colZ,
                                ruidosVram)
                        : null;
        if (ruidosEnVuelo == null) {
            ruidosVram = false;
        }
        java.util.List<double[]> varias = null;
        HostReglas host;
        if (ruidosEnVuelo == null) {
            // [DELTA] (2026-11-01, G0) RUIDOS: un lote de DFCL en GPU con readback. Si este numero
            // manda, la cura es meter el lote en la cadena (no leerlo aqui); si manda
            // `reglasHostCol`, la cura es la CPU. (o_O)
            long g0Rui = G0.t0();
            varias = OrganelliumCoralRuidosGpu.columnasVarias(pedidos, colX, colZ);
            G0.marcarEspera("esperaRuidosCol", g0Rui);
            GpuPeajes.hito(GpuPeajes.TABLA_RUIDOS, pRui);
            long pHost = GpuPeajes.t0();
            long g0Host = G0.t0();
            host = hostPorColumna(baseX, baseZ, bx, bz, alturas, a,
                    OrganelliumCoralRuidosGpu.azar(ss), quartX, tablaBiomas, nCols);
            G0.marcar("reglasHostCol", g0Host);
            GpuPeajes.hito(GpuPeajes.TABLA_HOST, pHost);
        } else {
            GpuPeajes.hito(GpuPeajes.TABLA_RUIDOS, pRui);
            long pHost = GpuPeajes.t0();
            long g0Host = G0.t0();
            host = hostPorColumna(baseX, baseZ, bx, bz, alturas, a,
                    OrganelliumCoralRuidosGpu.azar(ss), quartX, tablaBiomas, nCols);
            G0.marcar("reglasHostCol", g0Host);
            GpuPeajes.hito(GpuPeajes.TABLA_HOST, pHost);
            long g0Rui = G0.t0();
            if (ruidosVram) {
                // [DELTA] (2026-11-01) AQUI NO SE ESPERA. El tramo se marca como TRABAJO porque
                // solo comprueba que el lote existe y publica el evento; si algun dia este numero
                // sube, es que se colo una lectura. (o_-)
                G0.marcar("reglasRuidosVram", g0Rui);
            } else {
                varias = OrganelliumGpuDfKernels.recogerLote(ruidosEnVuelo);
                G0.marcarEspera("esperaRuidosCol", g0Rui);
            }
        }
        if (!ruidosVram && varias == null) {
            return null;
        }
        // [DELTA] (2026-11-01, G0) El total de la pareja, que es lo que se solapa en el camino
        // async: `reglasRuidosHost` <= `reglasHostCol` + `esperaRuidosCol` (el solape es la
        // diferencia). Se publica para que la resta sea visible y no haya que suponerla. (o_-)
        G0.marcar("reglasRuidosHost", c1);
        long c3 = System.nanoTime();
        double[] gSup = null;
        double[] gSupSec = null;
        double[] gNodos = null;
        if (!ruidosVram) {
            gSup = varias.get(0);
            gSupSec = varias.get(1);
            gNodos = new double[Math.max(1, nNodosRuido) * nCols];
            for (int i = 0; i < nNodosRuido; i++) {
                System.arraycopy(varias.get(2 + i), 0, gNodos, i * nCols, nCols);
            }
        }
        long c4 = System.nanoTime();
        // [DELTA] (2026-11-01, G0) El empaquetado de los ruidos en UN array plano (arraycopy por
        // nodo). Barato pero es el unico trozo de CPU que queda entre los ruidos y el kernel. (o_-)
        G0.marcar("reglasEmpaquetar", c3);
        // [DELTA] (2026-10-26) EL KERNEL INDEXA EL BIOMA POR **COLUMNA**, NO POR QUART.
        // EL BUG QUE ARREGLA (el de la arena roja en parches cuadrados): aqui se COLAPSABA el
        // bioma a un valor por quart tomando la PRIMERA columna
        //   quartIds[qz*quartX+qx] = host.quartIds[(qx<<2) + bx*(qz<<2)]
        // y el kernel lo leia con indice de quart. Pero `BiomeManager.getBiome` cuantiza TAMBIEN la
        // Y (`(y-2)>>2`), asi que las 16 columnas de un quart caen en celdas de bioma DISTINTAS en
        // acantilados, playas y fronteras de meseta (lo dice el comentario de `hostPorColumna`).
        // Resultado medido con la sonda: `red_sand` en biomas `forest`, `plains` y `beach` (464,
        // 1493, 661, 290 columnas por celda) en cuadrados de 4x4 = la regla de badlands aplicada a
        // biomas que no lo son. El camino CPU (`host.quartIds[col]`) siempre estuvo bien; el de GPU
        // es el que estaba roto. (o_O)
        int[] quartIds = host.quartIds;
        long[] mascaras = tablaBiomas.mascarasPorId();
        int maxId = 0;
        for (int id : quartIds) {
            if (id > maxId) {
                maxId = id;
            }
        }
        // La tabla se indexa por id: se rellena hasta el mayor id usado y lo que falte queda 0
        // (mismo valor que un id sin mascara en el camino CPU).
        long[] tabla = new long[Math.max(1, Math.max(mascaras.length, maxId + 1))];
        System.arraycopy(mascaras, 0, tabla, 0, mascaras.length);
        long pKer = GpuPeajes.t0();
        long[] salida;
        if (ruidosVram) {
            // [DELTA] (2026-11-01) LOS RUIDOS YA ESTAN EN VRAM: se copian al device (device->device,
            // esperando al EVENTO del lote, no a la cola) y el host no baja ni un byte. Los valores
            // son los mismos por construccion: son los mismos bytes que subiria el camino host. (o_O)
            long evento = ruidosEnVuelo.evento == null ? 0L : ruidosEnVuelo.evento.get(0);
            try {
                salida = OrganelliumCoralReglas.tablasEnConRuidos(OrganelliumGpuDevice.get(),
                        ruidosEnVuelo.big, ruidosEnVuelo.offsets, evento,
                        host.jit, esquinas, quartIds, tabla, host.frio, alturas,
                        baseX, baseZ, bx, bz, quartX, celdaBaseX, celdaBaseZ, celdasX,
                        nNodosRuido, rpc, nCols);
            } finally {
                // [DELTA] (2026-11-01) El `big` es PROPIO del lote: se libera aqui y el refcount de
                // OpenCL lo mantiene vivo hasta que el kernel que lo lee termine. (o_-)
                OrganelliumGpuDfKernels.soltarLote(ruidosEnVuelo);
            }
            if (salida == null && FALLOS_VRAM.incrementAndGet() >= 2) {
                // [DELTA] (2026-11-01) Si el camino falla dos veces NO se sigue intentando: cada
                // intento fallido acaba en el fallback de CPU (147 ms/celda, landmine 81) y eso es
                // peor que no tener el camino. Se apaga para el resto del proceso y se avisa. (x_x)
                VRAM_APAGADO = true;
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU reglas] ruidos en VRAM APAGADOS tras {} fallos: se vuelve al"
                                + " readback (o_O)", FALLOS_VRAM.get());
            }
        } else {
            salida = OrganelliumCoralReglas.tablasEn(OrganelliumGpuDevice.get(), gSup, gSupSec,
                    gNodos, host.jit, esquinas, quartIds, tabla, host.frio, alturas,
                    baseX, baseZ, bx, bz, quartX, celdaBaseX, celdaBaseZ, celdasX,
                    nNodosRuido, rpc, nCols);
        }
        GpuPeajes.hito(GpuPeajes.TABLA_KERNEL, pKer);
        // [DELTA] (2026-11-01, G0) EL KERNEL ENTERO: 14 `clCreateBuffer` + subidas + dispatch +
        // readback de las 5 salidas. Si esto es lo que manda, la cura es VRAM residente; si manda
        // `reglasPro`, la cura es la CPU. (o_-)
        G0.marcar("reglasKernel", c4);
        if (Boolean.getBoolean("organellium.gpu.profiling")
                && CENSO_TABLA.incrementAndGet() <= 24) {
            long c5 = System.nanoTime();
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU census] tabla({},{}): arbol={}us rejilla+ruidos={}us bioma={}us kernel={}us total={}us",
                    baseX, baseZ, (c1 - c0) / 1000, (c3 - c1) / 1000, (c4 - c3) / 1000,
                    (c5 - c4) / 1000, (c5 - c0) / 1000);
        }
        return salida;
    }

    /** [DELTA] (2026-10-26) Cuantas lineas de censo del cubo `tabla` se emiten por sesion. */
    private static final java.util.concurrent.atomic.AtomicInteger CENSO_TABLA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] vanilla: el nivel de superficie preliminar de una columna (con la cache del riñon). */
    static double superficie(int x, int z, Ajustes a) {
        return superficie(x, z, a, new OrganelliumCoralRinon.SuperficiesDeMemoria(a.memoria()));
    }

    /** [DELTA] (2026-10-23) La superficie de una columna sobre el TABLERO de la celda. */
    static double superficie(int x, int z, Ajustes a, OrganelliumCoralRinon.Superficies donde) {
        return OrganelliumCoralRinon.superficie(x, z, a.router(),
                new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                        a.cellHeight()), donde);
    }

    /**
     * [DELTA] vanilla: {@code Biome.coldEnoughToSnow} (la temperatura del bioma <b>ajustada por la
     * altura</b>). Se evalua en la superficie de la columna: en los biomas con el modificador
     * FROZEN la temperatura solo cambia POR ENCIMA de y=64 (medido: {@code (y-64)/30}), y la
     * condicion {@code temperature} del overworld solo se usa en el agua helada (y &lt;= 64)
     * =&gt; exacto donde importa.
     */
    private static boolean esFrio(net.minecraft.core.Holder<Biome> bioma, int x, int y, int z) {
        return bioma.value().coldEnoughToSnow(new net.minecraft.core.BlockPos(x, y, z));
    }

    private static final java.util.concurrent.atomic.AtomicBoolean SIN_BIOMA_AVISADO =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * [DELTA] Sin fuente de biomas NO se adivina: las condiciones de bioma no coinciden (y no hace
     * frio) =&gt; la superficie sale con la regla generica. Se avisa UNA vez: en produccion el
     * llamador SIEMPRE pasa el bioma (el silencio se comeria las superficies de los biomas).
     */
    private static void avisarSinBioma() {
        if (SIN_BIOMA_AVISADO.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                    "[W-GPU reglas] el cuadro se esta armando SIN fuente de biomas: las reglas de "
                            + "bioma no se aplican (solo la generica) (o_O)");
        }
    }

    /**
     * [DELTA] vanilla: la condicion {@code steep} (el heightmap del CHUNK con su recorte 0..15).
     */
    private static boolean esPendiente(int startX, int startZ, int bx, int bz, int[] alturas,
                                       int x, int z, int wx, int wz) {
        int lx = wx & 15;
        int lz = wz & 15;
        int baseX = (wx & ~15) - startX;
        int baseZ = (wz & ~15) - startZ;
        int k = Math.max(lz - 1, 0);
        int l = Math.min(lz + 1, 15);
        int h1 = tope(alturas, bx, bz, baseX + lx, baseZ + k);
        int h2 = tope(alturas, bx, bz, baseX + lx, baseZ + l);
        if (h2 >= h1 + 4) {
            return true;
        }
        int k1 = Math.max(lx - 1, 0);
        int l1 = Math.min(lx + 1, 15);
        int h3 = tope(alturas, bx, bz, baseX + k1, baseZ + lz);
        int h4 = tope(alturas, bx, bz, baseX + l1, baseZ + lz);
        return h3 >= h4 + 4;
    }

    private static int tope(int[] alturas, int bx, int bz, int x, int z) {
        if (x < 0 || z < 0 || x >= bx || z >= bz) {
            return 0;
        }
        int v = alturas[x + bx * z];
        // vanilla usa getHeight (el bloque encima del ultimo solido); la comparacion es de
        // diferencias => usar el ultimo solido es equivalente, y -1 (columna vacia) = 0.
        return v + 1;
    }
}
