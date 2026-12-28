// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// GESTOR DE MERMA: mapa tesela (tx,tz) -> {paso, mallas, visibleFrame}. Un hilo trabajador
// muestrea el campo (misma fuente que el mundo) y construye las mallas; el hilo de render sube
// las listas al arena de `CalderaBridge` y las dibuja con el pipeline external_lod_textured
// (atlas de bloques + lightmap + niebla de la casa; el mismo dibujo indirecto). No hay segundo
// mundo: cada tesela es (x,z) de mundo con su paso s; al cambiar la distancia se regenera esa
// misma tesela. (o_-)
package team.visceral.organellium.render.merma;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.vulkanmod.api.CalderaBridge;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.shader.PipelineState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MermaGestor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium");
    public static final MermaGestor INSTANCIA = new MermaGestor();

    private static final int COLA = 512;
    private static final int MAX_LISTOS = 16;
    /** Tope duro de teselas afinadas por la lupa del catalejo (memoria y CPU acotadas). (o_-) */
    private static final int ZOOM_MAX_TESELAS = 24;
    // [DELTA] MERMA (2026-12-24) LAGAZOS: la subida de mallas al arena es trabajo del hilo de
    // render; antes 3 ms y minimo 2 teselas por frame (pico al llenar la vista). Ahora 1,5 ms y
    // minimo 1. La cola del trabajador drena igual porque produce mas lento que este tope. (o_-)
    private static final int PRESUPUESTO_SUBIDA_NS = 1_500_000;
    /** Chunks de la foto del anillo por frame: 8 en vez de 64 para no dar un pico al entrar. (o_-) */
    private static final int CHUNKS_FOTO_FRAME = 8;
    private static final int EVICT_FRAMES = 180;
    /** Media diagonal de una tesela: alcanza para saber si toca la banda de mezcla. (o_-) */
    private static final double RADIO_TESELA = Math.hypot(Merma.LADO * 0.5, Merma.LADO * 0.5);
    /** Ancho de la banda de fade-out por encima del umbral (la banda empieza en el umbral). (o_-) */
    private static final double BANDA_FUERA = Merma.BANDA_FADE_VIEJO;

    private static final class Solicitud {
        final int tx;
        final int tz;
        final int paso;
        final int epoca;
        final int seq;
        final boolean fino;
        /** Estaba en el frustum al encolarse: desempata la prioridad de la cola. (o_-) */
        final boolean frustum;

        Solicitud(int tx, int tz, int paso, int epoca, int seq, boolean fino, boolean frustum) {
            this.tx = tx;
            this.tz = tz;
            this.paso = paso;
            this.epoca = epoca;
            this.seq = seq;
            this.fino = fino;
            this.frustum = frustum;
        }
    }

    private static final class Hecha {
        final int tx;
        final int tz;
        final int paso;
        final int epoca;
        final int seq;
        final MermaMalla.Resultado res;
        final long ms;
        final boolean conGuardado;
        final boolean conLuz;
        final boolean fino;

        Hecha(int tx, int tz, int paso, int epoca, int seq,
              MermaMalla.Resultado res, long ms, boolean conGuardado, boolean conLuz,
              boolean fino) {
            this.tx = tx;
            this.tz = tz;
            this.paso = paso;
            this.epoca = epoca;
            this.seq = seq;
            this.res = res;
            this.ms = ms;
            this.conGuardado = conGuardado;
            this.conLuz = conLuz;
            this.fino = fino;
        }
    }

    private static final class Tile {
        final int tx;
        final int tz;
        int pasoObjetivo;
        int pasoPedido;
        int pasoListo;
        int handleOp;
        int handleAgua;
        int quadsOp;
        int quadsAgua;
        long bytesOp;
        long bytesAg;
        // Malla de la banda anterior (mas fina) que se queda dibujando con fade-out dither
        // mientras la camara cruza el umbral; se libera cuando la camara la deja atras. (o_-)
        int handleOpViejo;
        int handleAguaViejo;
        long bytesOpViejo;
        long bytesAgViejo;
        int pasoViejo;
        float umbralViejo;
        int estadoFino; // 0 sin pedido, 1 pedido en cola, 2 listo (o_-)
        int pedidoFino;
        int seqFino;
        int seq;
        int estado; // 0 sin pedido, 1 pedido en cola, 2 listo (o_-)
        long ultimoVisto;
        boolean visible;
        boolean conGuardado;
        boolean enPrefetch;
        /** Fuera del frustum del frame (culling CPU con la misma matriz que lod_cull.csh). (o_-) */
        boolean enFrustum = true;
        /** Tesela afinada por la lupa del catalejo (historial para no re-tejer al girar). (o_-) */
        boolean enLupa;
        /** Instante de la ultima subida de malla: arranca el fade-in con dither. (o_-) */
        long subidaNs;
        /** Tesela incompleta dentro del anillo (chunks cargando): se dibuja en el lote SIN
         *  fundido para tapar el hueco sin que el shader la descarte por distancia. (o_-) */
        boolean sinFundido;
        /** Cache de `teselaCompleta` por version de la foto. (o_-) */
        int versionFoto = -1;
        boolean completaFoto;

        Tile(int tx, int tz) {
            this.tx = tx;
            this.tz = tz;
            this.pasoListo = -1;
        }
    }

    private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Tile> visibles = new ArrayList<>();
    /**
     * [DELTA] MERMA (2026-12-24) ORDEN: cola de solicitudes con PRIORIDAD (frustum y luego
     * distancia al jugador). Antes era FIFO: las teselas lejanas (baratas) se colaban detras de
     * las cercanas (caras, paso 2) y la vista se llenaba de fuera hacia dentro. (o_-)
     */
    private final Object colaMonitor = new Object();
    private final List<Solicitud> colaPend = new ArrayList<>(COLA);
    private volatile double camPrioridadX;
    private volatile double camPrioridadZ;
    private final ConcurrentLinkedQueue<Hecha> listos = new ConcurrentLinkedQueue<>();
    private final List<Candidato> candidatos = new ArrayList<>();
    private final List<Candidato> candidatosFino = new ArrayList<>();
    private final List<Tile> aSolicitar = new ArrayList<>();
    private final ArrayBlockingQueue<long[]> colaGuardado = new ArrayBlockingQueue<>(24);
    private final List<Tile> ordenGuardado = new ArrayList<>();

    private volatile MermaFuente fuente;
    private volatile MermaPaleta paleta;
    private volatile int epoca;
    private Thread[] hilos;
    private volatile boolean cerrando;
    private boolean hiloIniciado;
    private Thread hiloGuardado;
    private boolean hiloGuardadoIniciado;
    private ClientLevel nivel;
    private boolean falloFuente;
    private boolean falloDibujo;
    private long frame;
    private long ultimoLogMs;
    private long tilesHechos;
    private long tilesViejasDibujadas;
    private long tilesViejasSubidas;
    private long tilesConLuz;
    private long msGeneracionAcum;
    /** Sonda del ORDEN radial: distancia (bloques) de las teselas subidas desde el ultimo log. (o_-) */
    private long distHechaAcum;
    private long distHechaN;
    private long distUltima;
    /** Ultimo factor de zoom registrado en el log (solo se loguea el cambio). (o_-) */
    private double ultimoZoomLog = 1.0;
    /**
     * [DELTA] MERMA (2026-12-24) DESGLOSE del tejido por cubeta de paso (0: paso 2, 1: paso 4,
     * 2: paso >=8) y fase: [cub*6+0]=n, +1=alturas, +2=superficie, +3=luz, +4=malla, +5=total
     * (nanos). Se publica en el log `[merma]` cada 2 s y se reinicia ahi (ventana). (o_-)
     */
    private static final int DESG_CUBETAS = 3;
    private static final int DESG_CAMPOS = 6;
    private final AtomicLongArray desglose = new AtomicLongArray(DESG_CUBETAS * DESG_CAMPOS);
    private long arenaOpBytes;
    private long arenaAgBytes;
    private long picoOpBytes;
    private long picoAgBytes;
    private long bytesSubidos;
    private long nsSubidaAcum;
    private long tilesSubidos;
    private long ultimoAvisoFuente;
    private long ultimoAvisoSnapshot;
    private MermaCercano.Constructor constructorCercano;
    private volatile MermaCercano.Mapa mapaCercano;
    private int versionCercano;
    private int centroSnapCx;
    private int centroSnapCz;
    private int esperaSnapshot;
    private int faltanUltimo;
    private long frameUltimoCercano;
    private boolean listoParaTrabajar;
    private int ultimoConteo;
    private int conteoSnapshot;
    private int conteoAlIniciar;
    private int estableConteo;
    // Fundido radial del anillo cercano (hace desaparecer el marco del cuadrado de chunks
    // vanilla): MERMA entra con dither entre ini y fin y es opaco antes del borde cargado. (o_-)
    private float fundidoIni;
    private float fundidoFin;
    private boolean fundidoActivo;
    // [DELTA] MERMA (2026-12-23) item 5: culling CPU con la matriz del kernel compartido
    // (LodCulling) y contadores de frustum/cobertura para la sonda. (o_-)
    private final float[] mvpScratch = new float[16];
    private boolean hayFrustum;
    private int frustumVisibles;
    private long ultimoAvisoCullMs;
    private int esperaExacta;
    private boolean exactaUsada;

    private record Candidato(Tile tile, double dist) {
    }

    private static final boolean DIBUJAR = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.merma.dibujar", true);
    /** Crossfade entre bandas (malla anterior retenida con fade-out dither); OFF para control. (o_-) */
    private static final boolean FADE = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.merma.fade", true);
    /** Fundido radial del anillo cercano sobre terreno real (ON; OFF = control del marco). (o_-) */
    private static final boolean FUNDIR_CERCA =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.fundidoCerca", true);
    /** Aparicion con dither de teselas nuevas (ON; OFF = control). (o_-) */
    private static final boolean APARICION =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.aparicion", true);
    /** Hilos de tejido de MERMA (1..4; def 2). (o_-) */
    private static final int HILOS = Math.max(1, Math.min(4,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.merma.hilos", 2)));

    private MermaGestor() {
    }

    private static long clave(int tx, int tz) {
        return Merma.claveTesela(tx, tz);
    }

    /** Encola una solicitud si hay hueco en la cola de prioridad. (o_-) */
    private boolean encolar(Solicitud s) {
        synchronized (colaMonitor) {
            if (colaPend.size() >= COLA) {
                return false; // (o_-)
            }
            colaPend.add(s);
            colaMonitor.notifyAll();
            return true; // (o_-)
        }
    }

    /**
     * Saca la solicitud de menor prioridad: primero las que estaban en el frustum y luego las
     * mas cercanas a la camara (`Merma.prioridad`). Bloquea mientras la cola este vacia; null si
     * el gestor esta cerrando. (o_-)
     */
    private Solicitud siguienteSolicitud() throws InterruptedException {
        synchronized (colaMonitor) {
            while (colaPend.isEmpty()) {
                if (cerrando) {
                    return null; // (o_-)
                }
                colaMonitor.wait(); // (o_-)
            }
            double camX = camPrioridadX;
            double camZ = camPrioridadZ;
            int mejor = -1;
            long mejorPrio = Long.MAX_VALUE;
            for (int i = 0; i < colaPend.size(); i++) {
                Solicitud s = colaPend.get(i);
                double d = Math.hypot(s.tx * (double) Merma.LADO + Merma.LADO * 0.5 - camX,
                        s.tz * (double) Merma.LADO + Merma.LADO * 0.5 - camZ);
                long prio = Merma.prioridad(s.frustum, d);
                if (prio < mejorPrio) {
                    mejorPrio = prio;
                    mejor = i;
                }
            }
            return colaPend.remove(mejor); // (o_-)
        }
    }

    private int colaTam() {
        synchronized (colaMonitor) {
            return colaPend.size(); // (o_-)
        }
    }

    private int colaHueco() {
        synchronized (colaMonitor) {
            return COLA - colaPend.size(); // (o_-)
        }
    }

    private void colaVaciar() {
        synchronized (colaMonitor) {
            colaPend.clear();
            colaMonitor.notifyAll();
        }
    }

    /** Punto de entrada desde el hook de la capa de terreno (hilo de render). (o_-) */
    public void alRenderizarCapa(RenderType renderType, double camX, double camY, double camZ) {
        Minecraft mc = Minecraft.getInstance();
        if (renderType == RenderType.cutoutMipped()) {
            tick(mc, camX, camY, camZ);
            dibujar(CalderaBridge.PASS_TEX_OPAQUE, false);
        } else if (renderType == RenderType.translucent()) {
            dibujar(CalderaBridge.PASS_TEX_WATER, true);
        }
    }

    private void tick(Minecraft mc, double camX, double camY, double camZ) {
        long ahoraMs = System.currentTimeMillis();
        // [DELTA] MERMA (2026-12-23) OPCIONES: MERMA depende del generador del servidor integrado;
        // en multijugador remoto no se dibuja (manda el servidor). (o_-)
        if (!Merma.activa() || mc.level == null || mc.getSingleplayerServer() == null) {
            if (!tiles.isEmpty() || !visibles.isEmpty()) {
                reiniciar();
            }
            nivel = null;
            return;
        }
        if (nivel != mc.level) {
            reiniciar();
            nivel = mc.level;
        }
        if (fuente == null || paleta == null) {
            if (!iniciar(mc)) {
                if (falloFuente && ahoraMs - ultimoAvisoFuente > 10_000L) {
                    ultimoAvisoFuente = ahoraMs;
                    LOGGER.warn("[merma] sin fuente (servidor integrado / OpenCL): no se dibuja lejano");
                }
                return;
            }
        }
        frame++;
        // Foto del anillo cargado: se construye por pedazos (sin tiron) antes de arrancar el
        // trabajador y se refresca al moverse lejos del centro fotografiado. (o_-)
        mantenerCercano(mc, camX, camZ);
        // [DELTA] MERMA (2026-12-23) item 2: refresco periodico de la lista de emisores de LUMINA
        // para el rectangulo de la foto (hilo de render; el trabajador lee la copia publicada). (o_-)
        if ((frame & 31) == 0) {
            MermaCercano.Mapa mm = mapaCercano;
            if (mm != null) {
                MermaLuzLumina.refrescar(mm.minX(), mm.minZ(),
                        mm.maxX() - mm.minX() + 1, mm.maxZ() - mm.minZ() + 1);
            }
        }
        if (!listoParaTrabajar) {
            esperaSnapshot++;
            // [DELTA] MERMA (2026-12-24) LAGAZOS: tope de espera mas largo (la foto va a 8 chunks
            // por frame: una vista de 1024 son miles de chunks; antes 240 frames cortaban la foto).
            if (esperaSnapshot < 900) {
                return;
            }
            // [DELTA] MERMA (2026-12-23) item 1: si el campo exacto (finalDensity) esta en
            // compilacion asincrona, no tejemos con la aproximacion (espera con tope). (o_-)
            MermaFuente ff = fuente;
            if (ff != null && ff.exactaPendiente() && !ff.exactaLista() && esperaExacta++ < 400) {
                return;
            }
            listoParaTrabajar = true;
        }
        if (!hiloIniciado) {
            hiloIniciado = true;
            // [DELTA] MERMA (2026-12-24) RENDIMIENTO: varios hilos MIN_PRIORITY (def 2). El
            // tejido de una tesela de calidad (paso 2: 4096 celdas + malla) tarda 100-200 ms en
            // un solo hilo; con 2 el frente fino carga a la mitad y sigue sin competir con el
            // render. `siguienteSolicitud` ya reparte de la cola con prioridad. (o_-)
            int nh = Math.max(1, Math.min(4, HILOS));
            hilos = new Thread[nh];
            for (int k = 0; k < nh; k++) {
                Thread th = new Thread(this::bucleTrabajador, "merma-gen-" + k);
                th.setDaemon(true);
                // [DELTA] MERMA (2026-12-24) LAGAZOS: la generacion es de fondo; no debe competir
                // con el render ni con la generacion de chunks del servidor integrado. Antes iba a
                // prioridad normal y el primer llenado de la vista daba tirones. (o_-)
                th.setPriority(Thread.MIN_PRIORITY);
                hilos[k] = th;
                th.start();
            }
        }
        procesarListos();
        // [DELTA] MERMA (2026-12-23) item 1: si el campo exacto se termino de compilar despues
        // de empezar a tejer (timeout del arranque), se rehacen las teselas visibles una vez. (o_-)
        MermaFuente ffEx = fuente;
        if (ffEx != null && ffEx.exactaLista() && !exactaUsada) {
            exactaUsada = true;
            for (Tile t : tiles.values()) {
                if (t.visible && t.pasoObjetivo > 0) {
                    t.estado = 0;
                    t.pasoListo = -1;
                }
            }
        }
        // [DELTA] MERMA (2026-12-23) item 5: frustum CPU con la MISMA matriz que lod_cull.csh
        // (projection * modelView capturada para esta capa en LevelRendererMixin). (o_-)
        hayFrustum = captureFrustum();
        frustumVisibles = 0;
        int yMinMundo = fuente == null ? -64 : fuente.datos().minY();
        int yMaxMundo = fuente == null ? 320 : fuente.datos().minY() + fuente.datos().altura();

        // Lo que el servidor carga de verdad es min(cerca, vista efectiva del cliente); si el
        // jugador pidio menos que `cerca` (solo con MERMA forzado), el hueco de cerca no puede
        // pasar de ahi. (o_-)
        int cargados = Math.max(2, Math.min(Merma.cerca(),
                mc.options.getEffectiveRenderDistance()));
        int vistaChunks = Math.max(2, Math.min(Merma.VISTA_MAX,
                Math.max(cargados + 1, Math.max(mc.options.renderDistance().get(),
                        Merma.solicitada()))));
        double far = vistaChunks * 16.0;
        int ccx = (int) Math.floor(camX / 16.0);
        int ccz = (int) Math.floor(camZ / 16.0);
        // [DELTA] MERMA (2026-12-22): el terreno lejano se dibuja tambien DEBAJO de la banda de
        // borde del cuadrado cercano (3 chunks) para que el relevo de chunks vanilla a MERMA no
        // tenga un escalon: lo cercano tapa con su detalle y el fondo ya esta puesto. (o_-)
        int margen = Math.max(0, cargados - 3);
        double xMinCerca = (ccx - margen) * 16.0;
        double xMaxCerca = (ccx + margen + 1) * 16.0;
        double zMinCerca = (ccz - margen) * 16.0;
        double zMaxCerca = (ccz + margen + 1) * 16.0;
        // [DELTA] MERMA (2026-12-23): radio de fundido radial del anillo cercano. El borde del
        // cuadrado de chunks vanilla nunca esta a menos de `cargados*16` bloques de la camara;
        // fundidoFin queda 24 bloques por dentro para que MERMA sea OPACO antes de ese borde. (o_-)
        double borde = Math.max(16.0, cargados * 16.0 - 24.0);
        fundidoFin = (float) Math.max(12.0, borde);
        // [DELTA] MERMA (2026-12-24): banda de fundido radial MAS ESTRECHA (48 bloques junto al
        // borde, antes 45 % del radio = 133 bloques con cerca=20): asi los huecos de chunk al
        // entrar o al andar muestran MERMA opaco y no una franja de motas, y el desvanecido con
        // dither temporal es breve. (o_-)
        fundidoIni = Math.max(12.0f, fundidoFin - 48.0f);
        fundidoActivo = FUNDIR_CERCA && fundidoFin > 24.0f;

        int txMin = (int) Math.floor((camX - far) / Merma.LADO);
        int txMax = (int) Math.floor((camX + far) / Merma.LADO);
        int tzMin = (int) Math.floor((camZ - far) / Merma.LADO);
        int tzMax = (int) Math.floor((camZ + far) / Merma.LADO);

        // [DELTA] MERMA (2026-12-23) item 1024: con miles de teselas sin construir, recoger y
        // ordenar candidatos cada frame asigna una lista enorme para nada. Solo se pide cuando la
        // cola tiene hueco y cada 4 frames; el resto solo se actualiza visibilidad/frustum/paso. (o_-)
        boolean puedePedir = colaHueco() > 32 && (frame & 3) == 0;
        // [DELTA] MERMA (2026-12-24) ORDEN + ZOOM: la cola prioriza por frustum y distancia
        // (camara viva), y la lupa del catalejo afina las teselas del cono de vision. (o_-)
        camPrioridadX = camX;
        camPrioridadZ = camZ;
        double zoom = MermaZoom.factor();
        int lupas = 0;
        if (zoom != ultimoZoomLog) {
            ultimoZoomLog = zoom;
            LOGGER.info("[merma] lupa zoom={} (paso del cono = pasoPara(dist/factor) hasta {} bloques)",
                    zoom, (long) Merma.ZOOM_ALCANCE);
        }

        visibles.clear();
        candidatos.clear();
        candidatosFino.clear();
        for (int tz = tzMin; tz <= tzMax; tz++) {
            for (int tx = txMin; tx <= txMax; tx++) {
                double minX = tx * (double) Merma.LADO;
                double minZ = tz * (double) Merma.LADO;
                double maxX = minX + Merma.LADO;
                double maxZ = minZ + Merma.LADO;
                double dx = Math.max(0.0, Math.max(minX - camX, camX - maxX));
                double dz = Math.max(0.0, Math.max(minZ - camZ, camZ - maxZ));
                double dist = Math.hypot(dx, dz);
                if (dist > far) {
                    continue;
                }
                // Si la tesela cae ENTERA dentro del cuadrado de chunks vanilla, la cubre el
                // camino cercano (no se dibuja doble). (o_-)
                boolean dentroCerca = minX >= xMinCerca && maxX <= xMaxCerca
                        && minZ >= zMinCerca && maxZ <= zMaxCerca;
                long k = clave(tx, tz);
                Tile t = tiles.get(k);
                // [DELTA] MERMA (2026-12-24) SOLAPE: la decision de saltar una tesela dentro del
                // anillo es POR TESELA con la foto: si TODOS sus chunks estan cargados la cubre
                // vanilla y se salta (no se solapa); si faltan chunks (cargando) se dibuja en el
                // lote SIN fundido (opaca, tapa la banda) aunque caiga dentro del anillo. Las
                // completas de la banda de dither (dMax > fundidoIni) siguen con el fundido. (o_-)
                boolean sinFundido = false;
                if (dentroCerca) {
                    boolean completa = teselaCompleta(t, tx, tz);
                    if (completa) {
                        // Con fundido, una tesela completa solo se salta si TODA ella cae dentro
                        // del radio de inicio (el shader descartaria todos sus fragmentos igual). (o_-)
                        double dMax = Math.max(
                                Math.hypot(minX - camX, minZ - camZ),
                                Math.max(Math.hypot(maxX - camX, minZ - camZ),
                                        Math.max(Math.hypot(minX - camX, maxZ - camZ),
                                                Math.hypot(maxX - camX, maxZ - camZ))));
                        dentroCerca = !fundidoActivo || dMax <= (double) fundidoIni;
                    } else {
                        sinFundido = true; // hueco en el anillo: MERMA lo tapa opaca. (o_-)
                    }
                }
                if (dentroCerca) {
                    if (t != null) {
                        t.visible = false;
                    }
                    continue;
                }
                if (t == null) {
                    t = new Tile(tx, tz);
                    tiles.put(k, t);
                }
                t.sinFundido = sinFundido;
                t.ultimoVisto = frame;
                t.visible = true;
                visibles.add(t);
                if (hayFrustum) {
                    t.enFrustum = MermaCulling.visible(mvpScratch,
                            (float) (minX - camX), (float) (yMinMundo - camY),
                            (float) (minZ - camZ),
                            (float) (maxX - camX), (float) (yMaxMundo - camY),
                            (float) (maxZ - camZ));
                } else {
                    t.enFrustum = true;
                }
                if (t.enFrustum) {
                    frustumVisibles++;
                }
                double dc = Math.hypot(camX - (minX + Merma.LADO * 0.5),
                        camZ - (minZ + Merma.LADO * 0.5));
                int paso = Merma.pasoPara(dc, t.pasoObjetivo > 0 ? t.pasoObjetivo : t.pasoListo);
                // [DELTA] MERMA (2026-12-24) ZOOM: lupa del catalejo. Dentro del cono de vision
                // (frustum actual, ya con el FOV del zoom) y hasta ZOOM_ALCANCE se usa el paso que
                // toca a la distancia/factor. Una tesela ya en lupa sigue afinada aunque el
                // jugador gire (evita re-tejer al mover el catalejo) hasta el tope de teselas. (o_-)
                boolean lupa = false;
                if (zoom > 1.0) {
                    double alcance = Merma.ZOOM_ALCANCE + (t.enLupa ? Merma.LADO : 0.0);
                    if (dist <= alcance && (t.enLupa || (t.enFrustum && lupas < ZOOM_MAX_TESELAS))) {
                        int pz = Merma.pasoParaZoom(dc, zoom);
                        if (pz > 0 && pz < paso) {
                            paso = pz;
                            lupa = true;
                        }
                    }
                }
                t.enLupa = lupa;
                if (lupa) {
                    lupas++;
                }
                if (paso != t.pasoObjetivo) {
                    t.pasoObjetivo = paso;
                }
                if (puedePedir && t.pasoListo != t.pasoObjetivo
                        && (t.estado == 0 || t.pasoPedido != t.pasoObjetivo)) {
                    candidatos.add(new Candidato(t, dist));
                }
                // Transicion ESPACIAL entre bandas: toda tesela gruesa cuyos fragmentos tocan
                // la banda de mezcla necesita tambien su malla fina (paso anterior); asi la
                // frontera de mezcla es un anillo de distancia, no un borde de tesela. (o_-)
                int pf = (FADE && !lupa) ? Merma.pasoAnterior(t.pasoObjetivo) : -1;
                boolean quiereFino = pf > 0
                        && dc <= (double) (float) Merma.umbralSalida(pf) + RADIO_TESELA + BANDA_FUERA;
                if (quiereFino) {
                    if (t.handleOpViejo != 0 && t.pasoViejo != pf) {
                        soltarViejo(t);
                    }
                    if (t.pasoViejo != pf || t.handleOpViejo == 0) {
                        if (t.estadoFino == 2) {
                            t.estadoFino = 0;
                        }
                        if (t.estadoFino == 1 && t.pedidoFino != pf) {
                            t.seqFino++;
                            t.estadoFino = 0;
                        }
                        if (puedePedir && t.estadoFino == 0) {
                            candidatosFino.add(new Candidato(t, dist));
                        }
                    }
                } else if (t.umbralViejo > 0.0f && (dist > t.umbralViejo + 80.0
                        || t.pasoObjetivo <= t.pasoViejo)) {
                    soltarViejo(t);
                }
            }
        }
        mantenerGuardado(camX, camZ);
        if (puedePedir && !candidatos.isEmpty()) {
            candidatos.sort(Comparator.comparingDouble(Candidato::dist));
            for (Candidato c : candidatos) {
                Tile t = c.tile;
                if (t.estado == 1 && t.pasoPedido == t.pasoObjetivo) {
                    continue;
                }
                // [DELTA] MERMA (2026-12-24) NIVEL INTERMEDIO: una tesela SIN malla y con paso de
                // calidad (2/4) se pide primero con su paso provisional (mas grueso, ~4x mas
                // barato) para tapar la banda ya; al llegar se sustituye por el fino. (o_-)
                int pasoPedir = t.pasoObjetivo;
                if (t.pasoListo <= 0) {
                    int prov = Merma.pasoProvisional(t.pasoObjetivo);
                    if (prov > 0) {
                        pasoPedir = prov;
                    }
                }
                t.seq++;
                t.pasoPedido = t.pasoObjetivo;
                t.estado = 1;
                if (!encolar(new Solicitud(t.tx, t.tz, pasoPedir, epoca, t.seq, false,
                        t.enFrustum))) {
                    t.estado = 0;
                    break;
                }
            }
        }
        if (puedePedir && !candidatosFino.isEmpty()) {
            candidatosFino.sort(Comparator.comparingDouble(Candidato::dist));
            for (Candidato c : candidatosFino) {
                Tile t = c.tile;
                int pf = FADE ? Merma.pasoAnterior(t.pasoObjetivo) : -1;
                if (pf <= 0) {
                    continue;
                }
                t.seqFino++;
                t.pedidoFino = pf;
                t.estadoFino = 1;
                if (!encolar(new Solicitud(t.tx, t.tz, pf, epoca, t.seqFino, true,
                        t.enFrustum))) {
                    t.estadoFino = 0;
                    break;
                }
            }
        }
        // Eviccion LRU simple: lo que lleva mucho sin verse fuera del radio. (o_-)
        if ((frame & 15) == 0) {
            evictar();
        }
        if (ahoraMs - ultimoLogMs >= 2000L) {
            ultimoLogMs = ahoraMs;
            if (ahoraMs - ultimoAvisoCullMs >= 10000L) {
                avisoCull(ahoraMs);
            }
            int conMalla = 0;
            long q = 0;
            int viejas = 0;
            for (Tile t : tiles.values()) {
                if (t.handleOp != 0 || t.handleAgua != 0) {
                    conMalla++;
                    q += t.quadsOp + t.quadsAgua;
                }
                if (t.handleOpViejo != 0 || t.handleAguaViejo != 0) {
                    viejas++;
                }
            }
            MermaFuente ff = fuente;
            int gt = ff == null || ff.guardado() == null ? 0 : ff.guardado().tilesLeidos();
            int gc = ff == null || ff.guardado() == null ? 0 : ff.guardado().chunksLeidos();
            int gcol = ff == null || ff.guardado() == null ? 0 : ff.guardado().columnasLeidas();
            int gem = ff == null || ff.guardado() == null ? 0 : ff.guardado().emisoresLeidos();
            int capMb = Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 192));
            java.util.Locale loc = java.util.Locale.ROOT;
            int secV = 0;
            if (mc != null && mc.levelRenderer != null) {
                try {
                    net.vulkanmod.render.chunk.WorldRenderer wr =
                            net.vulkanmod.render.chunk.WorldRenderer.getInstance();
                    if (wr != null) {
                        secV = wr.getVisibleSectionsCount();
                    }
                } catch (Throwable t) {
                    secV = 0;
                }
            }
            double subMs = tilesSubidos == 0 ? 0.0
                    : (double) nsSubidaAcum / 1_000_000.0 / tilesSubidos;
            String ex = ff != null && ff.tilesExactos() > 0 ? " exactas=" + ff.tilesExactos() : "";
            long dMed = distHechaN == 0 ? 0L : distHechaAcum / distHechaN;
            // [DELTA] MERMA (2026-12-24) SOLAPE: teselas parciales dentro del anillo que se
            // dibujan en el lote sin fundido para tapar huecos (sonda). (o_-)
            int tapadas = 0;
            for (Tile t : visibles) {
                if (t.sinFundido) {
                    tapadas++;
                }
            }
            String desg = leerDesgloseYReiniciar(loc);
            LOGGER.info("[merma] frame={} vista={} tiles={} con_malla={} viejas={} vdib={} visibles={} secV={} en_cola={} "
                            + "listos={} quads={} hechos={} ms_gen_medio={} guardado={}t/{}c/{}col/{}e "
                            + "luz={}t arena={}MB/{}MB pico={}MB agua={}MB/24MB subida={}ms/{}MB d_med={} d_ult={} tapadas={} des={}{}",
                    frame, vistaChunks, tiles.size(), conMalla, viejas, tilesViejasDibujadas,
                    visibles.size(), secV, colaTam(),
                    listos.size(), q, tilesHechos,
                    tilesHechos == 0 ? 0.0 : (double) msGeneracionAcum / tilesHechos,
                    gt, gc, gcol, gem, tilesConLuz,
                    String.format(loc, "%.1f", arenaOpBytes / 1048576.0),
                    capMb * 3 / 2,
                    String.format(loc, "%.1f", picoOpBytes / 1048576.0),
                    String.format(loc, "%.1f", arenaAgBytes / 1048576.0),
                    String.format(loc, "%.2f", subMs),
                    String.format(loc, "%.1f", bytesSubidos / 1048576.0),
                    dMed, distUltima, tapadas, desg, ex);
            distHechaAcum = 0L;
            distHechaN = 0L;
        }
    }

    /**
     * [DELTA] MERMA (2026-12-24) DESGLOSE: medias por tesela de la ventana (2 s) de cada fase y
     * cubeta de paso, y reinicia los contadores. "p2" son las teselas de CALIDAD. (o_-)
     */
    private String leerDesgloseYReiniciar(java.util.Locale loc) {
        StringBuilder sb = new StringBuilder();
        String[] nom = {"p2", "p4", "p8+"};
        for (int c = 0; c < DESG_CUBETAS; c++) {
            int b = c * DESG_CAMPOS;
            long n = desglose.getAndSet(b, 0L);
            long alt = desglose.getAndSet(b + 1, 0L);
            long sup = desglose.getAndSet(b + 2, 0L);
            long luz = desglose.getAndSet(b + 3, 0L);
            long mal = desglose.getAndSet(b + 4, 0L);
            long tot = desglose.getAndSet(b + 5, 0L);
            if (n == 0L) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            double dn = (double) n * 1_000_000.0;
            sb.append(String.format(loc,
                    "%s[n=%d alt=%.1f sup=%.1f luz=%.1f malla=%.1f tot=%.1f]",
                    nom[c], n, alt / dn, sup / dn, luz / dn, mal / dn, tot / dn)); // (o_-)
        }
        return sb.length() == 0 ? "-" : sb.toString(); // (o_-)
    }

    private boolean iniciar(Minecraft mc) {
        if (falloFuente) {
            return false;
        }
        MermaPaleta p = MermaPaleta.construir(mc);
        if (p == null) {
            falloFuente = true;
            return false;
        }
        MermaFuente f = MermaFuente.crear(nivel);
        if (f == null) {
            falloFuente = true;
            return false;
        }
        paleta = p;
        fuente = f;
        epoca++;
        if (f.guardado() != null && !hiloGuardadoIniciado) {
            hiloGuardadoIniciado = true;
            hiloGuardado = new Thread(this::bucleGuardado, "merma-guardado");
            hiloGuardado.setDaemon(true);
            hiloGuardado.setPriority(Thread.MIN_PRIORITY);
            hiloGuardado.start();
        }
        LOGGER.info("[merma] fuente lista: minY={} altura={} mar={} tiles={}x{} guardado={}",
                f.datos().minY(), f.datos().altura(), f.datos().nivelMar(), Merma.LADO, Merma.LADO,
                f.guardado() != null);
        return true;
    }

    /**
     * F3 asincrono: un hilo de baja prioridad lee de disco las teselas visibles (chunks
     * guardados: ediciones/estructuras) al ritmo que la cola deja; el hilo de render solo pide
     * rehacer unas pocas por vez cuando el dato ya esta en cache. La generacion base no espera
     * nunca al disco. (o_-)
     */
    private void mantenerGuardado(double camX, double camZ) {
        if ((frame & 7) != 0) {
            return;
        }
        // [DELTA] MERMA (2026-12-24) LAGAZOS: no leer disco (ni rehacer teselas por guardado)
        // mientras la cola principal de generacion esta llena: evita competir con la carga del
        // mundo y duplicar trabajo en el primer llenado de la vista. (o_-)
        if (colaTam() > COLA / 2) {
            return;
        }
        MermaFuente ff = fuente;
        MermaGuardado g = ff == null ? null : ff.guardado();
        if (g == null) {
            return;
        }
        int aplicados = 0;
        for (Tile t : visibles) {
            if (!t.enPrefetch) {
                continue;
            }
            int x0 = t.tx * Merma.LADO;
            int z0 = t.tz * Merma.LADO;
            if (!g.yaLeido(x0, z0)) {
                continue;
            }
            t.enPrefetch = false;
            if (g.cache(x0, z0) != null) {
                t.conGuardado = true;
                // [DELTA] MERMA (2026-12-24) ORDEN: solo rehacer si la tesela ya tiene malla o
                // un pedido en vuelo; si aun no se ha tejido, su primer tejido leera el cache y
                // no se duplica el trabajo (en el humo se rehicieron 124 de 246 teselas). (o_-)
                if (t.pasoListo > 0 || t.estado == 1) {
                    t.seq++;
                    t.estado = 0;
                    t.pasoListo = -1;
                }
            } else {
                t.conGuardado = true;
            }
            if (++aplicados >= 4) {
                break;
            }
        }
        if (colaGuardado.remainingCapacity() <= 0) {
            return;
        }
        ordenGuardado.clear();
        for (Tile t : visibles) {
            if (!t.conGuardado && !t.enPrefetch) {
                ordenGuardado.add(t);
            }
        }
        if (ordenGuardado.isEmpty()) {
            return;
        }
        ordenGuardado.sort((a, b) -> Double.compare(distCentro(a, camX, camZ),
                distCentro(b, camX, camZ)));
        int n = Math.min(colaGuardado.remainingCapacity(), Math.min(24, ordenGuardado.size()));
        for (int i = 0; i < n; i++) {
            Tile t = ordenGuardado.get(i);
            if (colaGuardado.offer(new long[]{t.tx, t.tz})) {
                t.enPrefetch = true;
            } else {
                break;
            }
        }
    }

    private static double distCentro(Tile t, double camX, double camZ) {
        double cx = t.tx * (double) Merma.LADO + Merma.LADO * 0.5;
        double cz = t.tz * (double) Merma.LADO + Merma.LADO * 0.5;
        return Math.hypot(camX - cx, camZ - cz); // (o_-)
    }

    /** Copia la matriz externa del LOD (projection * modelView) para el culling CPU. (o_-) */
    private boolean captureFrustum() {
        try {
            java.nio.FloatBuffer fb = VRenderSystem.getExternalLodMVP().buffer.asFloatBuffer();
            fb.position(0);
            fb.get(mvpScratch, 0, 16);
            for (int i = 0; i < 16; i++) {
                if (!Float.isFinite(mvpScratch[i])) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Sonda del culling compartido: la cobertura medida por `LodCulling` (mismo kernel que
     * TableCull/TAMIZ) se publica unida a la clave de tesela; aqui se cruza con las teselas
     * vivas para comprobar que el frustum CPU y la GPU coinciden. (o_-)
     */
    private void avisoCull(long ahoraMs) {
        try {
            long[] ck = CalderaBridge.coverageKeys();
            float[] ca = CalderaBridge.coverageAreas();
            int cc = CalderaBridge.coverageCount();
            if (ck == null || ca == null || cc <= 0) {
                return;
            }
            int medidas = 0;
            int enPantalla = 0;
            double pix = 0.0;
            java.util.HashSet<Long> vistas = new java.util.HashSet<>();
            for (int i = 0; i < cc && i < ck.length; i++) {
                long k = ck[i];
                if (!tiles.containsKey(k) || !vistas.add(k)) {
                    continue;
                }
                medidas++;
                float w = ca[i * 2];
                float hh = ca[i * 2 + 1];
                if (w > 0.0f || hh > 0.0f) {
                    enPantalla++;
                    pix += (double) w * (double) hh;
                }
            }
            if (medidas == 0) {
                return;
            }
            ultimoAvisoCullMs = ahoraMs;
            LOGGER.info("[merma] culling (LodCulling): teselas={} frustum_cpu={} claves_gpu={} "
                            + "en_pantalla={} area_media={}px2 compact={}",
                    visibles.size(), frustumVisibles, medidas, enPantalla,
                    enPantalla == 0 ? 0.0 : pix / enPantalla,
                    CalderaBridge.compactLodActivo() ? "ON" : "OFF");
        } catch (Throwable t) {
            // sonda opcional: nunca tumba el dibujo. (o_-)
        }
    }

    private void bucleGuardado() {
        while (!cerrando) {
            long[] k;
            try {
                k = colaGuardado.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            MermaFuente ff = fuente;
            MermaGuardado g = ff == null ? null : ff.guardado();
            if (g == null) {
                continue;
            }
            try {
                g.tile((int) k[0] * Merma.LADO, (int) k[1] * Merma.LADO, ff.cercano());
            } catch (Throwable t) {
                // se ignora: la tesela se quedara con el generador. (o_-)
            }
        }
    }

    /**
     * Mantiene la foto del anillo cargado (`MermaCercano`): 64 chunks por frame al principio y
     * se rehace cuando el jugador se aleja >6 chunks del centro fotografiado (la anterior sigue
     * viva hasta que la nueva termina). (o_-)
     */
    private void mantenerCercano(Minecraft mc, double camX, double camZ) {
        int ccx = (int) Math.floor(camX / 16.0);
        int ccz = (int) Math.floor(camZ / 16.0);
        if (nivel != null && (frame & 15) == 0) {
            int c = 0;
            try {
                c = nivel.getChunkSource().getLoadedChunksCount();
            } catch (Throwable t) {
                c = ultimoConteo;
            }
            if (c != ultimoConteo) {
                ultimoConteo = c;
                estableConteo = 0;
            } else {
                estableConteo++;
            }
        }
        if (constructorCercano == null) {
            boolean movido = mapaCercano != null
                    && (Math.abs(ccx - centroSnapCx) > 6 || Math.abs(ccz - centroSnapCz) > 6);
            int radio = Math.max(2, Math.min(32, Merma.cerca()));
            // [DELTA] MERMA (2026-12-24) LAGAZOS: la decision vive en `Merma.tocaFoto` (probada):
            // antes `mapaCercano == null` construia la foto con los primeros chunks cargados y
            // cada vaiven del contador la rehacia (`marcarCostura` => teselas rehechas). (o_-)
            boolean falta = Merma.tocaFoto(mapaCercano != null, movido, estableConteo,
                    ultimoConteo, conteoSnapshot, frame - frameUltimoCercano);
            if (falta && nivel != null) {
                constructorCercano = new MermaCercano.Constructor(nivel, ccx, ccz, radio);
                centroSnapCx = ccx;
                centroSnapCz = ccz;
                conteoAlIniciar = ultimoConteo;
            }
        }
        if (constructorCercano != null) {
            // [DELTA] MERMA (2026-12-24) LAGAZOS: fotografia por tandas de 8 chunks por frame.
            boolean fin = constructorCercano.avanzar(CHUNKS_FOTO_FRAME);
            if (fin) {
                boolean reconstruccion = mapaCercano != null;
                MermaCercano.Mapa m = constructorCercano.mapa(++versionCercano);
                mapaCercano = m;
                MermaFuente f = fuente;
                if (f != null) {
                    f.actualizarCercano(m);
                }
                faltanUltimo = constructorCercano.faltan();
                frameUltimoCercano = frame;
                conteoSnapshot = conteoAlIniciar;
                constructorCercano = null;
                listoParaTrabajar = true;
                long ahora = System.currentTimeMillis();
                if (ahora - ultimoAvisoSnapshot > 1000L) {
                    ultimoAvisoSnapshot = ahora;
                    int cx0 = m.minX() / 16;
                    int cz0 = m.minZ() / 16;
                    int cxx = (m.maxX() - m.minX() + 1) / 16;
                    int czz = (m.maxZ() - m.minZ() + 1) / 16;
                    LOGGER.info("[merma] cercano v={} centro=({},{}) chunks={}x{} bloques={}x{} "
                                    + "sin_chunk={} emisores={} lumina={}",
                            versionCercano, centroSnapCx, centroSnapCz, cxx, czz,
                            cxx * 16, czz * 16, faltanUltimo, m.emisores().length / 4,
                            MermaLuzLumina.ultimoConteo());
                }
                if (reconstruccion) {
                    marcarCostura(m);
                }
            }
        }
    }

    /** Marca para rehacer las teselas visibles que tocan la frontera de la foto nueva. (o_-) */
    private void marcarCostura(MermaCercano.Mapa m) {
        // [DELTA] MERMA (2026-12-23): la foto influye hasta FUNDIDO_FOTO bloques fuera de su
        // borde (blend de altura), asi que se marcan las teselas que llegan a ese anillo. (o_-)
        int radio = (int) Math.ceil(MermaFuente.FUNDIDO_FOTO) + 16;
        int minX = m.minX() - radio;
        int maxX = m.maxX() + radio;
        int minZ = m.minZ() - radio;
        int maxZ = m.maxZ() + radio;
        for (Tile t : tiles.values()) {
            if (!t.visible || t.pasoObjetivo <= 0) {
                continue;
            }
            int tx0 = t.tx * Merma.LADO;
            int tz0 = t.tz * Merma.LADO;
            int tx1 = tx0 + Merma.LADO;
            int tz1 = tz0 + Merma.LADO;
            if (tx1 < minX || tx0 > maxX || tz1 < minZ || tz0 > maxZ) {
                continue;
            }
            t.estado = 0;
            t.pasoListo = -1;
        }
    }

    private void procesarListos() {
        long t0 = System.nanoTime();
        int n = 0;
        while (!listos.isEmpty() && n < MAX_LISTOS) {
            Hecha h = listos.poll();
            if (h == null) {
                break;
            }
            procesarHecha(h);
            n++;
            // [DELTA] MERMA (2026-12-24) LAGAZOS: corta al pasar el presupuesto tambien con UNA
            // sola tesela subida (antes exigia 2 y el pico minimo del frame era mayor). (o_-)
            if ((System.nanoTime() - t0) > PRESUPUESTO_SUBIDA_NS && n >= 1) {
                break;
            }
        }
    }

    private void procesarHecha(Hecha h) {
        if (h.epoca != epoca) {
            return;
        }
        Tile t = tiles.get(clave(h.tx, h.tz));
        if (t == null) {
            return;
        }
        if (h.fino) {
            procesarHechaFino(t, h);
            return;
        }
        if (t.seq != h.seq) {
            return; // pedido viejo: ya hay uno mas nuevo en vuelo. (o_-)
        }
        // [DELTA] MERMA (2026-12-24) NIVEL INTERMEDIO: se acepta tambien la malla PROVISIONAL
        // (paso mas grueso pedido para tapar una tesela sin malla); deja `estado=0` para que el
        // paso de calidad se pida a continuacion. Cualquier otro paso obsoleto se descarta. (o_-)
        boolean provisional = t.pasoObjetivo != h.paso && t.pasoListo <= 0
                && h.paso == Merma.pasoProvisional(t.pasoObjetivo);
        if (t.pasoObjetivo != h.paso && !provisional) {
            t.estado = 0;
            return;
        }
        // [DELTA] MERMA (2026-12-24) APARICION: solo la PRIMERA malla de la tesela anima.
        boolean primera = t.handleOp == 0 && t.handleAgua == 0;
        MermaMalla.Resultado r = h.res;
        int nuevoOp = 0;
        int nuevoAg = 0;
        long tSub = System.nanoTime();
        if (r.nvOpaque() > 0 && r.niOpaque() > 0) {
            ByteBuffer v = ByteBuffer.wrap(r.vOpaque()).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer i = ByteBuffer.wrap(r.iOpaque()).order(ByteOrder.LITTLE_ENDIAN);
            nuevoOp = CalderaBridge.uploadTexturedMesh(v, r.nvOpaque(), i, r.niOpaque(), true);
        }
        if (r.nvAgua() > 0 && r.niAgua() > 0) {
            ByteBuffer v = ByteBuffer.wrap(r.vAgua()).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer i = ByteBuffer.wrap(r.iAgua()).order(ByteOrder.LITTLE_ENDIAN);
            nuevoAg = CalderaBridge.uploadTexturedWaterMesh(v, r.nvAgua(), i, r.niAgua(), true);
        }
        nsSubidaAcum += System.nanoTime() - tSub;
        tilesSubidos++;
        int vs = net.vulkanmod.render.vertex.CustomVertexFormat.EXTERNAL_LOD_TEXTURED
                .getVertexSize();
        long opB = (long) r.nvOpaque() * vs + (long) r.niOpaque() * 4L;
        long agB = (long) r.nvAgua() * vs + (long) r.niAgua() * 4L;
        // Crossfade entre bandas: si el paso se hace MAS grueso, la malla opaca anterior (mas
        // fina) se conserva como "saliendo" y se dibuja con fade-out dither hasta que la camara
        // la deja atras. El agua no se retiene: dibujarla con blend sobre la nueva hacia
        // punteado; se libera como siempre. Si no aplica, se libera la malla actual. (o_-)
        float u = FADE && t.pasoListo > 0 && h.paso > t.pasoListo && t.handleOp != 0
                ? (float) Merma.umbralSalida(t.pasoListo) : -1.0f;
        if (u > 0.0f) {
            soltarViejo(t);
            t.handleOpViejo = t.handleOp;
            t.bytesOpViejo = t.bytesOp;
            t.pasoViejo = t.pasoListo;
            t.umbralViejo = u;
            t.estadoFino = 2;
            t.pedidoFino = t.pasoListo;
            t.handleOp = 0;
            t.bytesOp = 0;
            if (t.handleAgua != 0) {
                arenaAgBytes -= t.bytesAg;
                CalderaBridge.freeMesh(t.handleAgua);
                t.handleAgua = 0;
                t.bytesAg = 0;
            }
        } else {
            if (t.pasoViejo > 0 && h.paso <= t.pasoViejo) {
                soltarViejo(t);
            }
            if (t.handleOp != 0) {
                arenaOpBytes -= t.bytesOp;
                CalderaBridge.freeMesh(t.handleOp);
            }
            if (t.handleAgua != 0) {
                arenaAgBytes -= t.bytesAg;
                CalderaBridge.freeMesh(t.handleAgua);
            }
        }
        t.handleOp = nuevoOp;
        t.handleAgua = nuevoAg;
        t.bytesOp = opB;
        t.bytesAg = agB;
        arenaOpBytes += opB;
        arenaAgBytes += agB;
        bytesSubidos += opB + agB;
        if (arenaOpBytes > picoOpBytes) {
            picoOpBytes = arenaOpBytes;
        }
        if (arenaAgBytes > picoAgBytes) {
            picoAgBytes = arenaAgBytes;
        }
        t.quadsOp = r.quadsOpaque();
        t.quadsAgua = r.quadsAgua();
        t.pasoListo = h.paso;
        t.estado = provisional ? 0 : 2;
        // [DELTA] MERMA (2026-12-24) APARICION: solo la PRIMERA malla aparece con fade-in dither
        // de 400 ms (igual que un chunk vanilla donde no habia nada). Un reemplazo (paso, guardado,
        // costura) sustituye una malla ya visible: la nueva va OPACA de golpe; con fade-in se
        // veia una banda de huecos/dither durante 400 ms al avanzar. (o_-)
        t.subidaNs = primera ? System.nanoTime() : 0L;
        t.conGuardado = h.conGuardado;
        if (h.conLuz) {
            tilesConLuz++;
        }
        tilesHechos++;
        msGeneracionAcum += h.ms;
        // [DELTA] MERMA (2026-12-24) ORDEN: sonda del frente radial (d_med/d_ult del log). (o_-)
        double dCentro = Math.hypot(
                h.tx * (double) Merma.LADO + Merma.LADO * 0.5 - camPrioridadX,
                h.tz * (double) Merma.LADO + Merma.LADO * 0.5 - camPrioridadZ);
        distUltima = (long) dCentro;
        distHechaAcum += distUltima;
        distHechaN++;
    }

    /** Sube y guarda la malla FINA de transicion de una tesela (solo opaco: el agua no se
     *  retiene para no doblar su blend). (o_-) */
    private void procesarHechaFino(Tile t, Hecha h) {
        if (t.seqFino != h.seq || t.pedidoFino != h.paso) {
            return; // pedido viejo o ya no aplica. (o_-)
        }
        if (t.handleOpViejo != 0 && t.pasoViejo == h.paso) {
            t.estadoFino = 2;
            return; // ya tenemos esa malla fina. (o_-)
        }
        if (t.pasoObjetivo <= h.paso) {
            t.estadoFino = 0;
            return; // ya es fina de primaria: no hace falta la secundaria. (o_-)
        }
        MermaMalla.Resultado r = h.res;
        int nuevoOp = 0;
        long tSub = System.nanoTime();
        if (r.nvOpaque() > 0 && r.niOpaque() > 0) {
            ByteBuffer v = ByteBuffer.wrap(r.vOpaque()).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer i = ByteBuffer.wrap(r.iOpaque()).order(ByteOrder.LITTLE_ENDIAN);
            nuevoOp = CalderaBridge.uploadTexturedMesh(v, r.nvOpaque(), i, r.niOpaque(), true);
        }
        nsSubidaAcum += System.nanoTime() - tSub;
        tilesSubidos++;
        int vs = net.vulkanmod.render.vertex.CustomVertexFormat.EXTERNAL_LOD_TEXTURED
                .getVertexSize();
        long opB = (long) r.nvOpaque() * vs + (long) r.niOpaque() * 4L;
        soltarViejo(t);
        t.handleOpViejo = nuevoOp;
        t.bytesOpViejo = opB;
        t.pasoViejo = h.paso;
        t.umbralViejo = (float) Merma.umbralSalida(h.paso);
        t.estadoFino = nuevoOp != 0 ? 2 : 0;
        t.pedidoFino = h.paso;
        if (nuevoOp != 0) {
            arenaOpBytes += opB;
            bytesSubidos += opB;
            if (arenaOpBytes > picoOpBytes) {
                picoOpBytes = arenaOpBytes;
            }
        }
        tilesViejasSubidas++;
    }

    /** Libera la malla de la banda anterior de una tesela y descuenta su arena. (o_-) */
    private void soltarViejo(Tile t) {
        if (t.handleOpViejo != 0) {
            arenaOpBytes -= t.bytesOpViejo;
            CalderaBridge.freeMesh(t.handleOpViejo);
            t.handleOpViejo = 0;
        }
        if (t.handleAguaViejo != 0) {
            arenaAgBytes -= t.bytesAgViejo;
            CalderaBridge.freeMesh(t.handleAguaViejo);
            t.handleAguaViejo = 0;
        }
        t.bytesOpViejo = 0;
        t.bytesAgViejo = 0;
        t.pasoViejo = 0;
        t.umbralViejo = 0.0f;
        t.estadoFino = 0;
        t.seqFino++;
    }

    private void evictar() {
        if (tiles.isEmpty()) {
            return;
        }
        ArrayList<Long> quitar = null;
        for (Long2ObjectMap.Entry<Tile> e : tiles.long2ObjectEntrySet()) {
            Tile t = e.getValue();
            if (frame - t.ultimoVisto > EVICT_FRAMES) {
                if (quitar == null) {
                    quitar = new ArrayList<>();
                }
                quitar.add(e.getLongKey());
            }
        }
        if (quitar == null) {
            return;
        }
        for (Long k : quitar) {
            Tile t = tiles.remove((long) k);
            if (t != null) {
                if (t.handleOp != 0) {
                    arenaOpBytes -= t.bytesOp;
                    CalderaBridge.freeMesh(t.handleOp);
                }
                if (t.handleAgua != 0) {
                    arenaAgBytes -= t.bytesAg;
                    CalderaBridge.freeMesh(t.handleAgua);
                }
                soltarViejo(t);
            }
        }
    }

    private void bucleTrabajador() {
        while (!cerrando) {
            Solicitud s;
            try {
                s = siguienteSolicitud();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (s == null || cerrando) {
                return;
            }
            if (s.epoca != epoca) {
                continue;
            }
            MermaFuente f = fuente;
            MermaPaleta p = paleta;
            if (f == null || p == null) {
                continue;
            }
            long t0 = System.nanoTime();
            long tM1 = t0;
            long tM2 = t0;
            long[] med = new long[3];
            MermaMalla.Resultado res = null;
            boolean conG = false;
            boolean conLuz = false;
            try {
                int n = Merma.LADO / s.paso;
                if (f.guardado() != null) {
                    MermaGuardado g = f.guardado();
                    int x0 = s.tx * Merma.LADO;
                    int z0 = s.tz * Merma.LADO;
                    conG = g.cache(x0, z0) != null || g.yaLeido(x0, z0);
                }
                MermaFuente.Muestra m = f.muestrear(s.tx * Merma.LADO, s.tz * Merma.LADO,
                        s.paso, n, med);
                tM1 = System.nanoTime();
                if (m != null) {
                    conLuz = m.luz() != null;
                    // [DELTA] MERMA (2026-12-24) LAGAZOS: la sonda por tesela era INFO y recorria
                    // las dos rejillas por cada tesela con luz (spam al log y CPU de fondo). Solo
                    // se calcula si el debug esta encendido. (o_-)
                    if (conLuz && LOGGER.isDebugEnabled()) {
                        int maxL = 0;
                        int nL = 0;
                        int nLava = 0;
                        byte[] lz = m.luz();
                        for (int k = 0; k < lz.length; k++) {
                            int v = lz[k] & 0xFF;
                            if (v > 0) {
                                nL++;
                            }
                            if (v > maxL) {
                                maxL = v;
                            }
                        }
                        byte[] tps = m.tipo();
                        for (int k = 0; k < tps.length; k++) {
                            if ((tps[k] & 0xFF) == MermaPaleta.LAVA) {
                                nLava++;
                            }
                        }
                        LOGGER.debug("[merma] luz tesela=({},{}) paso={} sub={} maxLuz={} celdasLuz={} lava={}",
                                s.tx, s.tz, s.paso, lz.length, maxL, nL, nLava);
                    }
                    res = MermaMalla.construir(s.tx * Merma.LADO, s.tz * Merma.LADO,
                            s.paso, n, m.topes(), m.tipo(), m.tinte(), m.tinteAgua(),
                            m.agua(), m.arboles(), m.copas(), m.luz(), f.datos().nivelMar(), p);
                    tM2 = System.nanoTime();
                }
            } catch (Throwable t) {
                res = null;
            }
            long tFin = System.nanoTime();
            long ms = (tFin - t0) / 1_000_000L;
            if (res == null) {
                LOGGER.warn("[merma] tesela ({},{}) paso={} fallo el muestreo", s.tx, s.tz, s.paso);
                continue;
            }
            // [DELTA] MERMA (2026-12-24) DESGLOSE: alturas / superficie / luz / malla y total. (o_-)
            int cub = s.paso <= 2 ? 0 : (s.paso <= 4 ? 1 : 2);
            int db = cub * DESG_CAMPOS;
            desglose.incrementAndGet(db);
            if (med[0] > 0) {
                desglose.addAndGet(db + 1, med[0]);
                desglose.addAndGet(db + 2, med[1]);
                desglose.addAndGet(db + 3, med[2]);
                desglose.addAndGet(db + 4, tM2 - tM1);
            }
            desglose.addAndGet(db + 5, tFin - t0);
            listos.add(new Hecha(s.tx, s.tz, s.paso, s.epoca, s.seq, res, ms, conG, conLuz,
                    s.fino));
            while (listos.size() > MAX_LISTOS * 2) {
                try {
                    Thread.sleep(4);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void dibujar(int pass, boolean agua) {
        if (!DIBUJAR || visibles.isEmpty() || paleta == null) {
            return;
        }
        int dibujadas = 0;
        for (Tile t : visibles) {
            if (agua ? t.handleAgua != 0 : t.handleOp != 0) {
                dibujadas++;
            }
        }
        if (dibujadas == 0) {
            return;
        }
        float[] fog = RenderSystem.getShaderFogColor();
        CalderaBridge.setLodFog(RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                fog[0], fog[1], fog[2]);

        boolean cullPrev = VRenderSystem.cull;
        boolean depthTestPrev = VRenderSystem.depthTest;
        boolean depthMaskPrev = VRenderSystem.depthMask;
        int depthFunPrev = VRenderSystem.depthFun;
        PipelineState.BlendInfo bi = PipelineState.blendInfo;
        boolean blendPrev = bi.enabled;
        int srcRgbPrev = bi.srcRgbFactor;
        int dstRgbPrev = bi.dstRgbFactor;
        int srcAPrev = bi.srcAlphaFactor;
        int dstAPrev = bi.dstAlphaFactor;
        int opPrev = bi.blendOp;
        int opRgbPrev = bi.blendOpRgb;
        int opAPrev = bi.blendOpAlpha;
        try {
            VRenderSystem.cull = false;
            VRenderSystem.depthTest = true;
            VRenderSystem.depthMask = !agua;
            VRenderSystem.depthFun = 515;
            if (!agua) {
                bi.enabled = false;
            }
            boolean conFundido = FUNDIR_CERCA && fundidoActivo;
            boolean haySinFundido = false;
            if (conFundido) {
                for (Tile t : visibles) {
                    if (t.sinFundido && (agua ? t.handleAgua : t.handleOp) != 0 && t.enFrustum) {
                        haySinFundido = true;
                        break;
                    }
                }
            }
            if (conFundido) {
                // Banda directa (ini < fin): fade-IN dither por distancia del anillo cercano. (o_-)
                CalderaBridge.setClipDistance(0.01f);
                CalderaBridge.setLodFadeBand(fundidoIni, fundidoFin);
            }
            if (!CalderaBridge.beginLodDraw(pass)) {
                if (conFundido) {
                    CalderaBridge.setClipDistance(0.0f);
                    CalderaBridge.setLodFadeBand(0.0f, 0.0f);
                }
                if (!falloDibujo) {
                    falloDibujo = true;
                    LOGGER.warn("[merma] beginLodDraw({}) devolvio false: pipeline no listo", pass);
                }
                return;
            }
            try {
                long ahoraNs = System.nanoTime();
                boolean animar = APARICION && Initializer.CONFIG.chunkFadeIn;
                for (Tile t : visibles) {
                    if (conFundido && t.sinFundido) {
                        continue; // estas van en el lote SIN fundido (opacas). (o_-)
                    }
                    dibujarTesela(agua, t, ahoraNs, animar);
                }
            } finally {
                CalderaBridge.endLodDraw();
                if (conFundido) {
                    CalderaBridge.setClipDistance(0.0f);
                    CalderaBridge.setLodFadeBand(0.0f, 0.0f);
                }
            }
            // [DELTA] MERMA (2026-12-24) SOLAPE/HUECOS: las teselas parciales dentro del anillo
            // (chunks cargando) van en un lote SIN fundido: opacas, el shader no las descarta por
            // distancia y tapan la banda. Las completas se saltan en el tick (no solapan). (o_-)
            if (conFundido && haySinFundido && CalderaBridge.beginLodDraw(pass)) {
                try {
                    long ahoraNs = System.nanoTime();
                    boolean animar = APARICION && Initializer.CONFIG.chunkFadeIn;
                    for (Tile t : visibles) {
                        if (t.sinFundido) {
                            dibujarTesela(agua, t, ahoraNs, animar);
                        }
                    }
                } finally {
                    CalderaBridge.endLodDraw();
                }
            }
            // Crossfade entre bandas: las mallas de la banda anterior se dibujan en lotes
            // aparte con fade-out dither por distancia (shader: banda invertida). (o_-)
            dibujarViejas(pass, agua);
            if (falloDibujo) {
                falloDibujo = false;
            }
        } catch (Throwable e) {
            if (!falloDibujo) {
                falloDibujo = true;
                Initializer.LOGGER.error("[merma] fallo al dibujar pass={}", pass, e);
            }
        } finally {
            VRenderSystem.cull = cullPrev;
            VRenderSystem.depthTest = depthTestPrev;
            VRenderSystem.depthMask = depthMaskPrev;
            VRenderSystem.depthFun = depthFunPrev;
            bi.enabled = blendPrev;
            bi.srcRgbFactor = srcRgbPrev;
            bi.dstRgbFactor = dstRgbPrev;
            bi.srcAlphaFactor = srcAPrev;
            bi.dstAlphaFactor = dstAPrev;
            bi.blendOp = opPrev;
            bi.blendOpRgb = opRgbPrev;
            bi.blendOpAlpha = opAPrev;
        }
    }

    /** Dibuja una tesela del lote actual (alpha de aparicion por tesela). (o_-) */
    private void dibujarTesela(boolean agua, Tile t, long ahoraNs, boolean animar) {
        int h = agua ? t.handleAgua : t.handleOp;
        if (h != 0 && t.enFrustum) {
            // [DELTA] MERMA (2026-12-24) APARICION: alpha por tesela (0 = ya visible). (o_-)
            float ap = animar ? Merma.alphaAparicion(ahoraNs - t.subidaNs) : 0.0f;
            CalderaBridge.drawLodCell(h, t.tx * (double) Merma.LADO,
                    t.tz * (double) Merma.LADO, Merma.claveTesela(t.tx, t.tz), ap);
        }
    }

    /**
     * [DELTA] MERMA (2026-12-24) SOLAPE: true si la tesela (tx,tz) tiene TODOS sus chunks en la
     * foto (cargan carga vanilla). Cacheado por version de foto en el Tile. (o_-)
     */
    private boolean teselaCompleta(Tile t, int tx, int tz) {
        MermaCercano.Mapa mm = mapaCercano;
        if (mm == null) {
            return false; // (o_-)
        }
        if (t != null && t.versionFoto == versionCercano) {
            return t.completaFoto; // (o_-)
        }
        boolean c = mm.teselaCompleta(tx * Merma.LADO, tz * Merma.LADO, Merma.LADO);
        if (t != null) {
            t.versionFoto = versionCercano;
            t.completaFoto = c;
        }
        return c; // (o_-)
    }

    /**
     * Dibuja las mallas de la banda anterior (mas finas) con fade-out dither. El uniform de
     * `external_lod` es por lote (`beginLodDraw` lo sube): se agrupa por umbral (los 6 de
     * `umbralSalida`, paso 2..64) y se usa la banda invertida
     * `bandStart=umbral+BANDA_FUERA, bandEnd=umbral`, activando el dither con `clipDistance`
     * minimo. `clipDistance` vuelve a 0 al terminar (MERMA es su unico usuario). (o_-)
     */
    private void dibujarViejas(int pass, boolean agua) {
        if (!FADE || agua) {
            return;
        }
        // [DELTA] MERMA (2026-12-24): los SEIS umbrales (2..64), no solo 3. Con vista grande
        // (p.ej. 194) las bandas 16/32/64 guardaban su malla fina y nunca se dibujaban: costura
        // brusca al cruzar 1433/2560 bloques. (o_-)
        float[] umbrales = {(float) Merma.umbralSalida(2), (float) Merma.umbralSalida(4),
                (float) Merma.umbralSalida(8), (float) Merma.umbralSalida(16),
                (float) Merma.umbralSalida(32), (float) Merma.umbralSalida(64)};
        for (int b = 0; b < umbrales.length; b++) {
            float u = umbrales[b];
            boolean hay = false;
            for (Tile t : visibles) {
                if (t.handleOpViejo != 0 && Math.abs(t.umbralViejo - u) < 0.5f) {
                    hay = true;
                    break;
                }
            }
            if (!hay) {
                continue;
            }
            // [DELTA] MERMA (2026-12-23) item 6: la banda de fade-out empieza en el UMBRAL MISMO
            // (donde el gestor cambia de paso): fraccion 0 en el cambio => sin pop. Antes
            // arrancaba en u-24 y al cambiar de paso ya se descartaba ~30 % de golpe. (o_-)
            CalderaBridge.setClipDistance(0.01f);
            CalderaBridge.setLodFadeBand(u + (float) BANDA_FUERA, u);
            try {
                if (CalderaBridge.beginLodDraw(pass)) {
                    try {
                        for (Tile t : visibles) {
                            if (t.handleOpViejo != 0 && t.enFrustum
                                    && Math.abs(t.umbralViejo - u) < 0.5f) {
                                // clave 0: la malla vieja es un solape de la misma tesela y no
                                // compite por la cobertura medida de la clave primaria. (o_-)
                                CalderaBridge.drawLodCell(t.handleOpViejo,
                                        t.tx * (double) Merma.LADO,
                                        t.tz * (double) Merma.LADO, 0L);
                                tilesViejasDibujadas++;
                            }
                        }
                    } finally {
                        CalderaBridge.endLodDraw();
                    }
                }
            } finally {
                CalderaBridge.setClipDistance(0.0f);
                CalderaBridge.setLodFadeBand(0.0f, 0.0f);
            }
        }
    }

    /** Suelta todo y sube la epoca (el trabajador descarta lo que tenga en vuelo). (o_-) */
    public void reiniciar() {
        epoca++;
        for (Tile t : tiles.values()) {
            if (t.handleOp != 0) {
                CalderaBridge.freeMesh(t.handleOp);
            }
            if (t.handleAgua != 0) {
                CalderaBridge.freeMesh(t.handleAgua);
            }
            if (t.handleOpViejo != 0) {
                CalderaBridge.freeMesh(t.handleOpViejo);
            }
            if (t.handleAguaViejo != 0) {
                CalderaBridge.freeMesh(t.handleAguaViejo);
            }
        }
        arenaOpBytes = 0;
        arenaAgBytes = 0;
        picoOpBytes = 0;
        picoAgBytes = 0;
        bytesSubidos = 0;
        nsSubidaAcum = 0;
        tilesSubidos = 0;
        tiles.clear();
        visibles.clear();
        candidatos.clear();
        candidatosFino.clear();
        colaVaciar();
        listos.clear();
        colaGuardado.clear();
        ordenGuardado.clear();
        // [DELTA] MERMA (2026-12-23) item 1024: cortar el hilo del campo exacto antes de soltar la
        // fuente (si no, queda uno huerfano evaluando DFCL al salir). (o_-)
        MermaFuente fVieja = fuente;
        if (fVieja != null) {
            fVieja.detenerExacta();
        }
        fuente = null;
        paleta = null;
        falloFuente = false;
        falloDibujo = false;
        constructorCercano = null;
        mapaCercano = null;
        centroSnapCx = Integer.MIN_VALUE;
        centroSnapCz = Integer.MIN_VALUE;
        esperaSnapshot = 0;
        faltanUltimo = 0;
        frameUltimoCercano = 0;
        listoParaTrabajar = false;
        ultimoConteo = 0;
        conteoSnapshot = 0;
        conteoAlIniciar = 0;
        estableConteo = 0;
        hayFrustum = false;
        frustumVisibles = 0;
        esperaExacta = 0;
        exactaUsada = false;
    }

    /**
     * [DELTA] MERMA (2026-12-23) item 1024: CIERRE ORDENADO ANTES DE `Runtime.halt`. Medido a
     * vista 256: el harness cerraba el contexto OpenCL mientras `merma-gen` estaba dentro de la
     * DFCL (`clEnqueueReadBuffer`) => EXCEPTION_ACCESS_VIOLATION en la salida. Aqui se corta la
     * cola, se marca `cerrando` y se espera (con tope) a que los hilos salgan antes de cerrar la
     * GPU. (o_-)
     */
    public static void detenerParaSalida() {
        try {
            MermaGestor g = INSTANCIA;
            g.cerrando = true;
            g.epoca++;
            g.colaVaciar();
            g.colaGuardado.clear();
            Thread[] hh = g.hilos;
            if (hh != null) {
                for (Thread t : hh) {
                    if (t != null) {
                        t.interrupt();
                    }
                }
                for (Thread t : hh) {
                    if (t == null) {
                        continue;
                    }
                    t.join(5000L);
                    if (t.isAlive()) {
                        LOGGER.warn("[merma] merma-gen sigue vivo al salir");
                    }
                }
            }
            MermaFuente f = g.fuente;
            if (f != null) {
                f.detenerExacta();
            }
            Thread tg = g.hiloGuardado;
            if (tg != null) {
                tg.interrupt();
                tg.join(1000L);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            LOGGER.warn("[merma] detenerParaSalida fallo: {}", t.toString());
        }
    }

    static {
        try {
            // Para el cierre normal del juego (el harness llama a detenerParaSalida a mano antes
            // de cerrar OpenCL; `Runtime.halt` no ejecuta hooks). (o_-)
            Runtime.getRuntime().addShutdownHook(
                    new Thread(MermaGestor::detenerParaSalida, "merma-stop"));
        } catch (Throwable ignored) {
            // sin hooks (entorno restringido): el harness igual llama a detenerParaSalida. (o_-)
        }
    }
}
