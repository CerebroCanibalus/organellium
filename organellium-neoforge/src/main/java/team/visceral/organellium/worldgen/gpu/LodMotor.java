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
    public static final boolean ON = Boolean.getBoolean("organellium.lod.enabled");

    /** Donde empieza a degradarse (chunks). Dentro de esto mandan los chunks reales. */
    private static final int DESDE_CHUNKS = Math.max(2, Integer.getInteger("organellium.lod.desde", 64));
    /** Donde acaba (chunks): la peor calidad. */
    private static final int HASTA_CHUNKS = Math.max(DESDE_CHUNKS, Integer.getInteger("organellium.lod.hasta", 256));
    /** 1 = centro de la celda; 2 = las 4 esquinas (da el faldon del acantilado, cuesta 4x). */
    private static final int MUESTRAS = Math.max(1, Math.min(2, Integer.getInteger("organellium.lod.muestras", 1)));

    private static final LodMotor INSTANCE = new LodMotor();

    private final ExecutorService hilo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "organellium-lod");
        t.setDaemon(true);
        return t;
    });

    private volatile LodProductor.Rejilla[] anillos = new LodProductor.Rejilla[0];
    private volatile boolean enVuelo;
    private volatile int centroChunkX = Integer.MIN_VALUE;
    private volatile int centroChunkZ = Integer.MIN_VALUE;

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

    public boolean enVuelo() {
        return this.enVuelo;
    }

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

        if (pos.x == this.centroChunkX && pos.z == this.centroChunkZ) {
            return;
        }

        this.centroChunkX = pos.x;
        this.centroChunkZ = pos.z;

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

        // bioma = null: `superficie` no lo usa. El tinte de bioma es L1.1.
        var cuadro = OrganelliumCoralCuadro.Ajustes.de(rs, ajustes, reglas,
                OrganelliumCoralEscritura.paletaDeMundo(reglas), 0.0d, 0, null);

        return new Trabajo(cuadro, ajustes.seaLevel(), chunkX, chunkZ);
    }

    private void construir(Trabajo t) {
        long t0 = System.nanoTime();
        int centroBloquesX = t.centroX() << 4;
        int centroBloquesZ = t.centroZ() << 4;

        int[][] anillosConf = {
                {16, Math.min(HASTA_CHUNKS, 128), DESDE_CHUNKS},
                {32, Math.min(HASTA_CHUNKS, 192), 128},
                {64, HASTA_CHUNKS, 192},
        };

        java.util.List<LodProductor.Rejilla> hechas = new java.util.ArrayList<>(3);
        long celdas = 0;
        long bytes = 0;

        for (int[] conf : anillosConf) {
            int paso = conf[0];
            int hasta = conf[1] * 16;   // bloques
            int hueco = conf[2] * 16;   // bloques: lo tapa el anillo de dentro

            if (hasta <= 0 || paso <= 0) {
                continue;
            }

            // Cuadrado centrado en el jugador, con el HUECO interior saltado: el interior de un
            // anillo grueso ya lo cubre el fino, y muestrearlo cuesta ~49 evaluaciones de densidad
            // por columna. Recortarlo quita ~35 % del trabajo y no cambia ni un pixel. (x_x)
            int n = Math.max(1, (hasta * 2) / paso);
            int baseX = centroBloquesX - (n / 2) * paso;
            int baseZ = centroBloquesZ - (n / 2) * paso;

            LodProductor.Rejilla r = LodProductor.producir(
                    t.ajustes(), baseX, baseZ, paso, n, n, t.nivelMar(), MUESTRAS,
                    hueco, centroBloquesX, centroBloquesZ);

            hechas.add(r);
            celdas += r.celdas().length;
            bytes += r.bytes();
        }

        this.anillos = hechas.toArray(new LodProductor.Rejilla[0]);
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
                "[lod] on=%s desde=%d hasta=%d muestras=%d | reconstrucciones=%d ultimoMs=%d"
                        + " celdas=%d bytes=%d enVuelo=%s",
                ON, DESDE_CHUNKS, HASTA_CHUNKS, MUESTRAS, this.reconstrucciones.get(),
                this.ultimoMs.get(), this.ultimoCeldas.get(), this.ultimoBytes.get(),
                this.enVuelo);
    }
}
