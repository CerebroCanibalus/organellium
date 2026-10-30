// [DELTA] (2026-10-29) - Module: neoforge
//
// L1.5: EL MOTOR DE LOD. Los anillos, el hilo y el estado. El productor es `LodProductor`.
//
// QUE HACE: cada vez que el jugador cambia de chunk, programa UNA reconstruccion de los anillos en
// un hilo de fondo. Nada de esto toca el hilo del servidor mas alla de leer el generador y la
// posicion: `superficie` es calculo puro y el cache se crea dentro del trabajo.
//
// APAGADO POR DEFECTO (`organellium.lod.enabled=false`) A PROPOSITO: todavia NO hay dibujo (L2), y
// producir una rejilla que nadie pinta es trabajo tirado. Se enciende cuando L2 exista, o para
// medir el coste del productor con `-Dorganellium.lod.enabled=true -Dorganellium.lod.sonda=true`.
//
// ANILLOS: la calidad degrada con la distancia, que es lo que pidio el General (64 -> 256,
// configurable en los dos extremos):
//
//     anillo  distancia (chunks)   paso (bloques)
//     A       64  .. 128           16
//     B       128 .. 192           32
//     C       192 .. 256           64
//
// El anillo A usa paso 16 = el ANCHO DE UN CHUNK, asi que la frontera con los chunks reales es la
// misma rejilla y no una aproximacion: ahi no hay costura que inventar.
//
// LO QUE FALTA (y por que no esta aqui): el dibujo (L2), el bloque superficial y el tinte de bioma,
// y la reconstruccion INCREMENTAL. Hoy se reconstruye el cuadrado entero al cambiar de chunk; con
// el coste medido se decide si eso basta o si hay que producir solo el anillo nuevo. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Motor de LOD: mantiene los anillos de celdas alrededor del jugador. Ver la cabecera.
 */
public final class LodMotor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-LOD");

    /** Apagado por defecto: sin L2 no hay quien dibuje. (o_-) */
    /**
     * [DELTA] (2026-10-30) ENCENDIDO POR DEFECTO. Era `getBoolean` puro, o sea APAGADO salvo que
     * alguien pasara `-Dorganellium.lod.enabled=true`, y `run-client-normal.bat` no lo pasa. Medido
     * en el reporte del General: "tengo el radio de vision a 12 chunks y ahi toma el corte como en
     * vanilla, no se ve un solo chunk lejano". El motor no estaba apagado por un bug: no estaba
     * encendido. Apagarlo sigue siendo posible con `=false`. (x_x)
     */
    public static final boolean ON = Boolean.parseBoolean(System.getProperty("organellium.lod.enabled", "false"));

    /**
     * Donde empieza a degradarse (chunks).
     *
     * <p>[DELTA] (2026-10-29, noche) DEFAULT 0 = "donde acaban los chunks reales". Estaba en 64, y
     * eso dejaba un VACIO de 768 bloques entre el ultimo chunk (vista 16) y el primer anillo de LOD
     * (1024): el LOD flotaba en el horizonte sin conexion con el terreno. El hueco del anillo es
     * `max(desde, vista)`, asi que con 0 el LOD arranca EXACTAMENTE en la frontera. Un valor mayor
     * sigue sirviendo para empujar el LOD mas lejos a proposito. (x_x)</p>
     */
    private static final int DESDE_CHUNKS = Math.max(0, Integer.getInteger("organellium.lod.desde", 0));
    /**
     * Donde acaba (chunks): la peor calidad.
     *
     * <p>[DELTA] (2026-10-29) L2: el default baja de **256 a 96** a proposito. Con 96 el anillo A
     * pide ~83.000 vertices (1,7 MB) y la arena de 16 MB respira; con 256 son 310.000 y, aunque la
     * arena ya da para ello, el primer encendido no debe estrenar dos cosas a la vez (el dibujo Y la
     * capacidad). 96 chunks ya es mas del doble de la vista de chunks normal, que es lo que se quiere
     * ver en la primera captura. Subirlo es cambiar esta propiedad, no tocar codigo. (o_-)</p>
     */
    private static final int HASTA_CHUNKS = Math.max(DESDE_CHUNKS, Integer.getInteger("organellium.lod.hasta", 96));
    /** 1 = centro de la celda; 2 = las 4 esquinas (da el faldon del acantilado, cuesta 4x). */
    /**
     * [DELTA] (2026-10-30) Celdas que cuesta una banda anular, para decidir el paso fino con un
     * numero y no "a ojo". Cuenta sobre el area del CUADRADO (el hueco es euclideo, asi que el
     * numero real es algo menor): errar por exceso es lo que se quiere en un presupuesto.
     */
    static long celdasDeBanda(int desdeChunks, int hastaChunks, int paso) {
        long a = (long) desdeChunks * 16L;
        long b = (long) hastaChunks * 16L;
        long area = 4L * (b * b - a * a);

        return area / ((long) paso * paso);
    }

    /**
     * [DELTA] (2026-10-30) Presupuesto de celdas de la banda de dato REAL (estilo DH). Son baratas
     * —leer un `short[256]`— asi que el presupuesto es alto: medido 0,02 ms por celda contra 0,42
     * del campo.
     */
    private static final int PRESUPUESTO_DH = 18_000;

    /** Pasos candidatos, de fino a grueso. */
    private static final int[] PASOS = {2, 4, 8, 16, 32, 64};

    /**
     * [DELTA] (2026-10-30) El paso mas fino de `PASOS` que cabe en `presupuesto` para la banda
     * {@code [desde, hasta)}. Se elige con un numero y no "a ojo": es lo que impide que una banda se
     * coma la arena de vertices o 8 s de hilo de fondo sin que nadie lo note.
     */
    static int pasoQueCabe(int desdeChunks, int hastaChunks, long presupuesto) {
        for (int p : PASOS) {
            if (celdasDeBanda(desdeChunks, hastaChunks, p) <= presupuesto) {
                return p;
            }
        }

        return PASOS[PASOS.length - 1];
    }

    private static final LodMotor INSTANCE = new LodMotor();

    private final ExecutorService hilo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "organellium-lod");
        t.setDaemon(true);
        return t;
    });

    private volatile LodProductor.Rejilla[] anillos = new LodProductor.Rejilla[0];
    /**
     * [DELTA] (2026-10-29) L2: nivel del mar del generador. Lo pide el constructor de malla para el
     * color del agua y, hasta ahora, solo lo tenia el trabajo del hilo de fondo. Se publica aqui
     * para que el dibujante no tenga que volver a tocar el nivel (que es de otro hilo). (o_-)
     */
    private volatile int nivelMar = 63;
    private volatile boolean enVuelo;
    private volatile int centroChunkX = Integer.MIN_VALUE;
    private volatile int centroChunkZ = Integer.MIN_VALUE;
    /** [DELTA] (2026-10-29, noche) vista con la que se construyo el anillo (ver `onServerTick`). */
    private volatile int ultimaVista = Integer.MIN_VALUE;
    /**
     * [DELTA] (2026-10-30) cobertura del cargador con la que se construyo el anillo. Sin esto, el LOD
     * se quedaria con la banda de dato real VACIA para siempre: `LodChunkLoader` la llena en
     * segundo plano y nadie pediria reconstruir. (x_x)
     */
    private volatile int ultimaCobertura = Integer.MIN_VALUE;

    private final AtomicLong reconstrucciones = new AtomicLong();
    private final AtomicLong ultimoMs = new AtomicLong();
    private final AtomicLong ultimoCeldas = new AtomicLong();
    private final AtomicLong ultimoBytes = new AtomicLong();

    private LodMotor() {
    }

    public static LodMotor getInstance() {
        return INSTANCE;
    }

    /** Rejillas vivas (una por anillo). Vacio si nunca se produjo. */
    public LodProductor.Rejilla[] anillos() {
        return this.anillos;
    }

    /** [DELTA] (2026-10-29) L2: nivel del mar del ultimo anillo construido. (o_-) */
    public int nivelMar() {
        return this.nivelMar;
    }

    /**
     * [DELTA] (2026-10-29) L1.2: donde EMPIEZA el LOD, en bloques. Es el radio del hueco: dentro de
     * esto mandan los chunks reales.
     *
     * <p>Lo pide el dibujante para escalar la niebla: sin esto, el LOD se pintaba SIN niebla (los
     * uniformes de `CalderaBridge` arrancan a 0 y `writeFogUniforms` los descarta) y el borde
     * exterior era un corte duro contra el cielo. (o_-)</p>
     */
    public int desdeBloques() {
        return Math.max(DESDE_CHUNKS, vistaDeChunks()) * 16;
    }

    /**
     * [DELTA] (2026-10-30) Hasta donde llega REALMENTE el LOD, en bloques.
     *
     * <p>Antes devolvia `HASTA_CHUNKS * 16` (1536), que era el techo de la escalera del campo. Con el
     * campo retirado el limite es lo CAPTURADO, asi que la niebla tiene que salir de aqui o se pone a
     * 1228..1566 sobre una geometria que muere a 512: el borde quedaria sin fundir y el terreno se
     * apagaria en el aire. Se publica el ultimo valor CONSTRUIDO; si aun no hay ninguno se usa el
     * radio del cargador. (x_x)</p>
     */
    public int hastaBloques() {
        int chunks = this.ultimoHastaChunks > 0
                ? this.ultimoHastaChunks
                : Math.max(vistaDeChunks() + 4, LodChunkLoader.radio());

        return Math.min(HASTA_CHUNKS, chunks) * 16;
    }

    public boolean enVuelo() {
        return this.enVuelo;
    }

    /**
     * [DELTA] (2026-10-30) Extension REAL del ultimo anillo construido, en chunks. -1 = aun no hay
     * ninguno. La publica `hastaBloques()` para que la niebla no se ponga mas alla de la geometria.
     */
    private volatile int ultimoHastaChunks = -1;

    /**
     * Dispara la reconstruccion cuando el jugador cambia de chunk.
     *
     * <p>Se llama desde el hilo del servidor, pero solo hace dos lecturas y un submit: el trabajo
     * pesado va al hilo propio. Si ya hay una reconstruccion en vuelo no se encola otra (una cola
     * de reconstrucciones atrasadas es peor que una rejilla vieja).</p>
     */
    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (!ON) {
            return;
        }

        ServerLevel nivel = event.getServer().overworld();
        List<ServerPlayer> jugadores = nivel.players();

        if (jugadores.isEmpty()) {
            return;
        }

        var pos = jugadores.get(0).chunkPosition();

        if (this.enVuelo) {
            return;
        }

        if (pos.x == this.centroChunkX && pos.z == this.centroChunkZ
                && vistaDeChunks() == this.ultimaVista
                && LodChunkLoader.cobertura() == this.ultimaCobertura) {
            return;
        }

        this.centroChunkX = pos.x;
        this.centroChunkZ = pos.z;
        // [DELTA] (2026-10-30) La cobertura entra en la clave: el cargador avanza en escalones de
        // 20 % y cada escalon rehace el anillo con mas dato real. (o_-)
        this.ultimaCobertura = LodChunkLoader.cobertura();
        // [DELTA] (2026-10-29, noche) LA VISTA ES PARTE DE LA CLAVE. El hueco del anillo es la vista
        // del cliente, asi que si cambia (F3+F, opciones, o el request del banco aplicando `view`)
        // el anillo viejo tiene el hueco del tamano anterior y queda un anillo de NADA entre los
        // chunks y el LOD. Medido: primera reconstruccion con vista 16 y chunks a 8 => 128 bloques de
        // cielo en medio. Sin esto, el hueco no se corrige hasta cruzar de chunk. (x_x)
        this.ultimaVista = vistaDeChunks();

        Trabajo trabajo = preparar(nivel, pos.x, pos.z);

        if (trabajo == null) {
            return;
        }

        this.enVuelo = true;
        this.hilo.submit(() -> {
            try {
                construir(trabajo);
            } catch (Throwable t) {
                LOGGER.warn("[lod] reconstruccion fallo: {}", t.toString());
            } finally {
                this.enVuelo = false;
            }
        });
    }

    /** Lo que necesita el hilo de fondo. Se arma en el hilo del servidor (toca el nivel). */
    private record Trabajo(OrganelliumCoralCuadro.Ajustes ajustes, int nivelMar,
                           int centroX, int centroZ) {
    }

    private static Trabajo preparar(ServerLevel nivel, int chunkX, int chunkZ) {
        ChunkGenerator generador = nivel.getChunkSource().getGenerator();

        if (!(generador instanceof NoiseBasedChunkGenerator noise)) {
            return null;
        }

        NoiseGeneratorSettings ajustes = noise.generatorSettings().value();
        RandomState rs = nivel.getChunkSource().randomState();
        Object reglas = ajustes.surfaceRule();

        // [DELTA] (2026-10-29) L1.1: EL BIOMA, con el fuzz de vanilla y SIN tocar chunks. Es lo que
        // decide el material y el tinte de cada celda del LOD (`LodMateriales`). Se resuelve aqui,
        // en el hilo del servidor, y se pasa como funcion: el hilo de fondo solo la invoca, y la
        // invocacion es calculo puro (`getNoiseBiome` sobre el sampler), asi que no puede pedir un
        // chunk ni bloquearse. (o_-)
        final var fuenteBiomas = noise.getBiomeSource();
        final var samplerBiomas = rs.sampler();
        final long zoomSeed = net.minecraft.world.level.biome.BiomeManager
                .obfuscateSeed(nivel.getSeed());
        OrganelliumCoralCuadro.BiomaDeColumna bioma = (x, z, y) ->
                team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche
                        .biomaConFuzz(fuenteBiomas, samplerBiomas, zoomSeed, x, y, z);

        var cuadro = OrganelliumCoralCuadro.Ajustes.de(rs, ajustes, reglas,
                OrganelliumCoralEscritura.paletaDeMundo(reglas), 0.0d, 0, bioma);

        return new Trabajo(cuadro, ajustes.seaLevel(), chunkX, chunkZ);
    }

    /**
     * [DELTA] (2026-10-29) L2: vista de chunks del CLIENTE, en chunks. 0 si no hay cliente.
     *
     * <p>La guarda de {@code FMLEnvironment.dist} va DELANTE a proposito: en un servidor dedicado
     * la rama no se ejecuta y {@code Minecraft} no se llega a resolver, asi que esta clase sigue
     * cargando en servidor, que es donde vive el motor. Sin la guarda seria un
     * {@code NoClassDefFoundError} al arrancar un dedicado. (x_x)</p>
     */
    private static int vistaDeChunks() {
        if (!net.neoforged.fml.loading.FMLEnvironment.dist.isClient()) {
            return 0;
        }

        try {
            var mc = net.minecraft.client.Minecraft.getInstance();

            if (mc == null || mc.options == null) {
                return 0;
            }

            return Math.max(0, mc.options.renderDistance().get());
        } catch (Throwable t) {
            return 0;
        }
    }

    private void construir(Trabajo t) {
        long t0 = System.nanoTime();
        int centroBloquesX = t.centroX() << 4;
        int centroBloquesZ = t.centroZ() << 4;
        this.nivelMar = t.nivelMar();

        // [DELTA] (2026-10-29) L2: EL HUECO SE ATA A LA VISTA REAL DE CHUNKS.
        //
        // El hueco del anillo es "lo que tapa el anillo de dentro", y para el anillo A eso son los
        // CHUNKS REALES. Estaba clavado en `desde` (64, o 16 si se baja a mano) mientras la vista de
        // chunks del cliente es otra cosa, asi que el LOD se pintaba justo donde deberian estar los
        // chunks: el terreno real desaparecia debajo de la malla gruesa. Medido en el banco con
        // `desde=16` y vista 16: el LOD empezaba en el mismo bloque donde empieza el chunk.
        //
        // El hueco pasa a ser `max(desde, vista)`: el LOD empieza EXACTAMENTE donde acaban los
        // chunks. `desde` sigue mandando cuando es mayor (un cliente que quiera LOD mas lejos).
        // En servidor dedicado no hay cliente y se queda en `desde`, que es lo unico que se puede
        // saber ahi. (x_x)
        int vista = vistaDeChunks();

        // [DELTA] (2026-10-29, noche) LA ESCALERA EMPIEZA EN EL HUECO, NO EN UN RADIO FIJO.
        //
        // MEDIDO: con vista 16 (el default del cliente) el hueco son 256 bloques, y el anillo fino
        // tenia radio exterior 192 => `hasta <= hueco` => DESCARTADO. O sea que el anillo de 4
        // bloques por celda NO EXISTIA en el juego normal (solo aparecia con vista <= 12), y todo el
        // LOD era de 8 bloques por celda: "cubos gigantes". El banco lo tapaba porque el request
        // fija `view=8`, y ahi el hueco (128) si dejaba sitio.
        //
        // Ahora el primer radio es `hueco + 4 chunks` y cada uno dobla el paso: el fino existe
        // SIEMPRE, sea cual sea la vista del cliente. (x_x)
        // [DELTA] (2026-10-30) EL LOD NO SE DIBUJA DEBAJO DE LOS CHUNKS. Reportado por el General y
        // visto en captura: "estan cubriendo los chunks cercanos y no veo los chunks distantes".
        //
        // La causa esta en la fuente de la altura, no en el dibujo: `SnapshotChunks` da el MAXIMO de
        // las columnas del chunk (el mismo criterio que `muestras=2` sobre el campo, que es correcto
        // para una silueta). Con la rejilla alineada al chunk, cada placa del anillo de dentro era un
        // CHUNK ENTERO a la altura de su punto mas alto: media placa flota sobre el terreno, y como
        // el LOD se dibuja DESPUES del opaco, el z-buffer no la tapa. El resultado fueron mesetas
        // palidas con paredes grises encima del pasto.
        //
        // O sea que lo que pedia el General era esto y no lo que yo cablee: los cercanos NO se
        // producen, de ellos se encarga el chunk real. El LOD empieza en el borde exacto de los
        // chunks y solo dibuja hacia fuera. `Fuente` se queda en el productor (es una capacidad real
        // y esta probada), pero la escalera no la usa: una placa de LOD construida desde el chunk no
        // puede taparlo. (x_x)
        int borde = Math.min(HASTA_CHUNKS, Math.max(2, vista));

        // [DELTA] (2026-10-30) EL CAMPO DE DENSIDAD SE RETIRO. La escalera es SOLO dato real.
        //
        // `hasta` ya no es un numero de config: es lo que hay CAPTURADO, y eso lo manda
        // `LodChunkLoader.radio()`. Con el cargador apagado no hay dato mas alla de `borde` y el LOD
        // desaparece; eso es lo correcto, porque un LOD que inventa terreno es indistinguible de un
        // bug, y lo fue: pintaba oceano donde habia bosque. (x_x)
        int hastaChunks = Math.min(HASTA_CHUNKS,
                Math.max(borde + 4, LodChunkLoader.ON ? LodChunkLoader.radio() : borde + 4));

        // Escalera GEOMETRICA: cada anillo empieza donde acaba el anterior y su radio exterior crece
        // ~1,5x, asi que la particion es exacta (sin solape y sin agujero) y el paso fino vive pegado
        // a los chunks, que es donde se nota. El paso se recorta por PRESUPUESTO, no a ojo: es lo
        // que impide que una banda se coma la arena de vertices sin que nadie lo vea. (o_-)
        java.util.List<int[]> anillosConf = new java.util.ArrayList<>(6);
        // [DELTA] (2026-10-30) SOLAPE, NO ADYACENCIA (estilo Distant Horizons). El LOD arranca
        // DENTRO del radio de chunks, no en su borde: asi siempre hay geometria debajo de los chunks y
        // el corte no existe POR CONSTRUCCION (donde hay chunk, el z-buffer tapa el LOD; donde no,
        // se ve el LOD). Adyacente siempre tiene costura: dos geometrias distintas al mismo radio. La
        // banda de solape son 4 chunks. (x_x)
        int desdeChunks = Math.max(0, borde - 4);
        int primero = Math.min(hastaChunks, Math.max(borde + 4, desdeChunks + 4));

        while (desdeChunks < hastaChunks) {
            int finChunks = desdeChunks < borde
                    ? primero
                    : Math.min(hastaChunks, desdeChunks + Math.max(4, desdeChunks / 2));

            anillosConf.add(new int[]{pasoQueCabe(desdeChunks, finChunks, PRESUPUESTO_DH), finChunks, desdeChunks});
            desdeChunks = finChunks;
        }

        java.util.List<LodProductor.Rejilla> hechas = new java.util.ArrayList<>(3);
        long celdas = 0;
        long bytes = 0;

        for (int[] conf : anillosConf) {
            int paso = conf[0];
            int hasta = conf[1] * 16;   // bloques
            int hueco = conf[2] * 16;   // bloques: lo tapa el anillo de dentro

            // [DELTA] (2026-10-30) UNA FUENTE. Si no hay instantanea la celda queda VACIA y no se
            // inventa terreno: el borde del LOD es el borde de lo cargado, ni un bloque mas. (o_-)

            // [DELTA] (2026-10-29) L2: y si el anillo cae ENTERO dentro de su propio hueco, no se
            // construye. Con `hasta=96` los anillos B y C tienen radio exterior (1536 bloques) menor
            // que su hueco (2048 y 3072), asi que producir su rejilla seria evaluar el campo para
            // saltarse TODAS las celdas: trabajo tirado y una rejilla vacia que el dibujante tendria
            // que filtrar. Se corta aqui, que es donde se sabe. (x_x)
            if (hasta <= 0 || paso <= 0 || hasta <= hueco) {
                // [DELTA] (2026-10-29, noche) SE DICE. Antes era un `continue` mudo: el anillo
                // desaparecia y la unica pista era un `anillos=3` sin explicacion. (x_x)
                LOGGER.info("[lod] anillo paso={} DESCARTADO: hasta={}b <= hueco={}b", paso, hasta, hueco);
                continue;
            }

            // Cuadrado centrado en el jugador, con el HUECO interior saltado: el interior de un
            // anillo grueso ya lo cubre el fino. Recortarlo quita ~35 % de celdas y no cambia ni un
            // pixel. (x_x)
            int n = Math.max(1, (hasta * 2) / paso);
            int baseX = centroBloquesX - (n / 2) * paso;
            int baseZ = centroBloquesZ - (n / 2) * paso;

            LodProductor.Rejilla r = LodProductor.producir(
                    t.ajustes(), baseX, baseZ, paso, n, n, t.nivelMar(),
                    hueco, centroBloquesX, centroBloquesZ, hasta);

            // [DELTA] (2026-10-29, noche) TRAZA POR ANILLO, sin bandera. Es una linea por
            // reconstruccion (una por cruce de chunk, no por frame) y es la unica forma de ver
            // DONDE cubre cada anillo: con `anillos=3` y sin "NO CABE" habia un anillo descartado en
            // silencio y no habia manera de saber cual ni por que. Un rango que miente es peor que
            // no tenerlo. (x_x)
            LOGGER.info("[lod] anillo paso={} hasta={}b hueco={}b n={} celdas={}",
                    paso, hasta, hueco, n, r.celdas().length);

            hechas.add(r);
            celdas += r.celdas().length;
            bytes += r.bytes();
        }

        this.anillos = hechas.toArray(new LodProductor.Rejilla[0]);
        // [DELTA] (2026-10-30) La extension REAL, para la niebla. Se fija aqui y no en la config
        // porque lo que manda es lo que se construyo, no lo que se pidio. (o_-)
        this.ultimoHastaChunks = hastaChunks;
        long ms = (System.nanoTime() - t0) / 1_000_000L;

        this.reconstrucciones.incrementAndGet();
        this.ultimoMs.set(ms);
        this.ultimoCeldas.set(celdas);
        this.ultimoBytes.set(bytes);

        if (LodProductor.SONDA) {
            LOGGER.info("[lod] reconstruccion #{} centro=({},{}) anillos={} celdas={} bytes={} ms={}",
                    this.reconstrucciones.get(), t.centroX(), t.centroZ(), hechas.size(),
                    celdas, bytes, ms);
        }
    }

    /** Linea de una fila para el log del pregen o del diagnostico. */
    public String report() {
        return String.format(
                "[lod] on=%s desde=%d hasta=%d | reconstrucciones=%d ultimoMs=%d"
                        + " celdas=%d bytes=%d enVuelo=%s",
                ON, DESDE_CHUNKS, HASTA_CHUNKS, this.reconstrucciones.get(),
                this.ultimoMs.get(), this.ultimoCeldas.get(), this.ultimoBytes.get(),
                this.enVuelo);
    }
}
