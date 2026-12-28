// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// FUENTE DE VERDAD DE MERMA: el MISMO generador del mundo (RandomState/NoiseRouter + biomeSource
// + las reglas de superficie del overworld) evaluado a paso s. No hay copia del mundo ni almacen
// LOD: se muestrea el campo de densidad con el DFCL de la GPU en lotes y la superficie se elige
// con la misma ley de bioma/altura/pendiente/ruido del juego (sprites reales del atlas).
//
// Secciones (2026-12-22 noche - resultado visual):
//   1. campo de altura DFCL GPU (`initialDensityWithoutJaggedness`, medido 40x mas barato)
//   2. EMPALME con la foto del anillo cercano cargado (`MermaCercano`): altura, bloque y agua
//      reales en la frontera y una celda fuera, para que no haya escalon near/far
//   3. superficie por reglas del overworld: nieve/picos/hielo, piedra en pendiente, terracota de
//      badlands, podzol de taiga vieja, mycelium, grava de orilla pedregosa, arena de playa...
//   4. copa de bosque: arboles discretos (tronco + cajas de hoja) en la banda paso 2 y prismas
//      de copa con textura de hoja real en los pasos gruesos (4..16) (o_-)
package team.visceral.organellium.render.merma;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntBinaryOperator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
// [DELTA] MERMA (2026-12-24) A-BIS: muestreo de bioma por vóxel de cuarto cacheado. (o_-)
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

public final class MermaFuente {

    static final int MIN_SENTINELA = Integer.MIN_VALUE;
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium");
    private static final int PASO_GRUESO = 16;
    /** Banda exterior de la foto (bloques) donde ademas de los arboles reales se generan los de MERMA. (o_-) */
    private static final int BORDE_ARBOL = 96;
    /** Banda (bloques) donde la altura REAL del borde de la foto se funde con la del DFCL. (o_-) */
    static final double FUNDIDO_FOTO = 160.0;
    private static final boolean FUNDIR_FOTO =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.fundidoFoto", true);
    // [DELTA] MERMA (2026-12-23) item 1: COSTURA EXACTA. El campo de altura por defecto es
    // `initialDensityWithoutJaggedness` (aproximado: 281/4225 columnas de tierra donde el mundo
    // real tiene 3237/4225). El campo exacto (`finalDensity`) cuesta ~68x por punto, asi que se
    // evalua en una malla gruesa de 16 bloques CACHEADA por region de 512x512 (una vez por
    // sesion y region) y se interpola bilinealmente a la rejilla de la tesela. (o_-)
    static final int PASO_EXACTO = 16;
    static final int REGION_EXACTA = 512;
    static final int NODOS_REGION = REGION_EXACTA / PASO_EXACTO + 1;
    private static final boolean COSTURA_EXACTA =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.costuraExacta", true);

    /** Lo minimo para muestrear el terreno (inmutable). (o_-) */
    public record Datos(DensityFunction densidad, BiomeSource biomas, Climate.Sampler sampler,
                        int minY, int altura, int nivelMar, RandomState estado, long semilla) {
    }

    /** Salida cruda del muestreo de una tesela. (o_-) */
    public record Muestra(int[] topes, byte[] tipo, int[] tinte, int[] tinteAgua,
                          byte[] agua, int[] arboles, int[] copas, byte[] luz) {
    }

    /**
     * [DELTA] MERMA (2026-12-24) A-BIS: cache por hilo del bioma por VOXEL DE CUARTO. En una
     * tesela de paso 2 las 4096 celdas caen en ~1024-1500 voxeles de cuarto distintos: `sample()`
     * del Climate.Sampler (6 funciones de densidad multi-octava) se paga ~3x menos y los derivados
     * del bioma (path/frio/tintes/densidad/especie) se calculan una vez por voxel en vez de por
     * celda. La clave es la coordenada de cuarto EXACTA que pediria vanilla => paridad bit a bit.
     * Arrays en paralelo (sin objetos por entrada) y generacion para no limpiar la tabla. (^o^)
     */
    private static final class CacheBioma {
        static final int TAM = 8192; // potencia de 2; > celdas de una tesela p2 (4096) (o_-)
        final long[] claves = new long[TAM];
        final int[] gen = new int[TAM];
        final Object[] biomas = new Object[TAM];
        final String[] paths = new String[TAM];
        final boolean[] frio = new boolean[TAM];
        final int[] tAgua = new int[TAM];
        final int[] fol = new int[TAM];
        final float[] dens = new float[TAM];
        final byte[] esp = new byte[TAM];
        int generacion;

        void nuevaGeneracion() {
            generacion++;
            if (generacion == Integer.MAX_VALUE) {
                java.util.Arrays.fill(gen, 0);
                generacion = 1;
            }
        }
    }

    /**
     * [DELTA] MERMA (2026-12-24) A-BIS: devuelve la ranura de la cache para el voxel de cuarto
     * (qx,qy,qz); en fallo muestrea el bioma EXACTAMENTE como vanilla (replica
     * `Climate.Sampler.sample` con las 6 funciones del router y `MultiNoiseBiomeSource.getNoiseBiome`)
     * y rellena la ranura. (o_-)
     */
    private int ranuraBioma(CacheBioma c, int qx, int qy, int qz) {
        if (!CACHE_BIOMA) {
            c.nuevaGeneracion(); // forzar fallo en cada consulta = camino sin cache (o_-)
        }
        long clave = (((long) (qx & 0x3FFFFFF)) << 38)
                | (((long) (qy & 0xFFF)) << 26) | (qz & 0x3FFFFFF);
        int h = (int) ((clave * 0x9E3779B97F4A7C15L) >>> 51);
        int g = c.generacion;
        int inicio = h;
        while (c.gen[h] == g) {
            if (c.claves[h] == clave) {
                return h; // (^_^)
            }
            h = (h + 1) & (CacheBioma.TAM - 1);
            if (h == inicio) {
                break;
            }
        }
        Holder<Biome> hb = biomaExacto(datos.biomas, datos.sampler, biomasMulti, qx, qy, qz);
        Biome b = hb.value();
        String path = hb.unwrapKey().map(k -> k.location().getPath()).orElse("");
        boolean fr = b.getBaseTemperature() < 0.2f
                || path.contains("snow") || path.contains("frozen")
                || path.contains("ice") || path.contains("grove")
                || path.contains("peaks") || path.contains("slopes");
        c.gen[h] = g;
        c.claves[h] = clave;
        c.biomas[h] = b;
        c.paths[h] = path;
        c.frio[h] = fr;
        c.tAgua[h] = b.getWaterColor();
        c.fol[h] = b.getFoliageColor();
        c.dens[h] = densidadArboles(path);
        c.esp[h] = (byte) especiePara(path);
        return h; // (o_-)
    }

    /**
     * [DELTA] MERMA (2026-12-24) A-BIS: la consulta de bioma por voxel de cuarto, replicada para
     * MultiNoiseBiomeSource (mismas 6 funciones del router y `Climate.target`, que cuantiza igual
     * que `Climate.Sampler.sample`). Expuesta al paquete para la puerta de paridad del test.
     * (^_^)
     */
    static Holder<Biome> biomaExacto(BiomeSource fuente, Climate.Sampler sampler, boolean multi,
                                     int qx, int qy, int qz) {
        if (multi && fuente instanceof MultiNoiseBiomeSource mns) {
            DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(
                    QuartPos.toBlock(qx), QuartPos.toBlock(qy), QuartPos.toBlock(qz));
            Climate.TargetPoint tp = Climate.target(
                    (float) sampler.temperature().compute(ctx),
                    (float) sampler.humidity().compute(ctx),
                    (float) sampler.continentalness().compute(ctx),
                    (float) sampler.erosion().compute(ctx),
                    (float) sampler.depth().compute(ctx),
                    (float) sampler.weirdness().compute(ctx));
            return mns.getNoiseBiome(tp); // (o_-)
        }
        return fuente.getNoiseBiome(qx, qy, qz, sampler);
    }

    private final Datos datos;
    private final MermaGuardado guardado;
    private final NormalNoise nSurface;
    private final NormalNoise nCalcite;
    private final NormalNoise nGravel;
    private final NormalNoise nPackedIce;
    private final NormalNoise nIce;
    private final NormalNoise nSwamp;
    // [DELTA] MERMA (2026-12-24) RENDIMIENTO: `muestrear` corre en varios hilos de tejido
    // (`organellium.merma.hilos`): el MutableBlockPos y los contadores pasan a ser por hilo /
    // atomicos (antes un solo hilo `merma-gen`). (o_-)
    private final ThreadLocal<BlockPos.MutableBlockPos> posTemp =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    private final DensityFunction densidadExacta;
    private final Map<Long, int[]> regionesExactas = new ConcurrentHashMap<>();
    private final Object regionLock = new Object();
    private volatile boolean exactaLista;
    private volatile boolean exactaFallida;
    private final AtomicLong tilesExactos = new AtomicLong();
    private final AtomicLong tilesExactosFallos = new AtomicLong();
    // [DELTA] MERMA (2026-12-24) A-BIS: cache por HILO de bioma por voxel de cuarto (una por
    // instancia de fuente: otra instancia = otro mundo/semilla no hereda resultados). (o_-)
    private final ThreadLocal<CacheBioma> cacheBioma = ThreadLocal.withInitial(CacheBioma::new);
    private final boolean biomasMulti;
    // [DELTA] MERMA (2026-12-24) A-BIS: kill-switch de la cache de bioma (A/B y tests). (o_-)
    private static volatile boolean CACHE_BIOMA =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.biomaCache", true);

    /** Solo tests: enciende/apaga la cache de bioma para el A/B en proceso. (o_-) */
    static void cacheBiomaActivo(boolean activo) {
        CACHE_BIOMA = activo; // (o_-)
    }
    private volatile boolean parar;
    private volatile Thread hiloExacta;

    private volatile MermaCercano.Mapa cercano;

    private MermaFuente(Datos datos, MermaGuardado guardado, DensityFunction exacta) {
        this.datos = datos;
        this.guardado = guardado;
        this.densidadExacta = exacta;
        this.biomasMulti = datos.biomas() instanceof MultiNoiseBiomeSource
                && datos.sampler() != null; // (o_-)
        this.exactaFallida = exacta == null;
        RandomState rs = datos.estado();
        NormalNoise s = null;
        NormalNoise c = null;
        NormalNoise g = null;
        NormalNoise p = null;
        NormalNoise i = null;
        NormalNoise sw = null;
        try {
            if (rs != null) {
                s = rs.getOrCreateNoise(Noises.SURFACE);
                c = rs.getOrCreateNoise(Noises.CALCITE);
                g = rs.getOrCreateNoise(Noises.GRAVEL);
                p = rs.getOrCreateNoise(Noises.PACKED_ICE);
                i = rs.getOrCreateNoise(Noises.ICE);
                sw = rs.getOrCreateNoise(Noises.SWAMP);
            }
        } catch (Throwable t) {
            // sin ruidos: las reglas que los usan caen a su rama base. (o_-)
        }
        this.nSurface = s;
        this.nCalcite = c;
        this.nGravel = g;
        this.nPackedIce = p;
        this.nIce = i;
        this.nSwamp = sw;
    }

    /**
     * Construye la fuente desde el servidor integrado del mundo actual. null si no hay servidor
     * (multijugador remoto) o el generador no es NoiseBased (declarado: MERMA es de un jugador /
     * servidor integrado en esta version). (o_-)
     */
    public static MermaFuente crear(ClientLevel level) {
        if (level == null) {
            return null;
        }
        try {
            MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
            if (server == null) {
                return null;
            }
            ServerLevel sl = server.getLevel(level.dimension());
            if (sl == null) {
                return null;
            }
            ChunkGenerator gen = sl.getChunkSource().getGenerator();
            if (!(gen instanceof NoiseBasedChunkGenerator nbg)) {
                return null;
            }
            NoiseGeneratorSettings ajustes = nbg.generatorSettings().value();
            RandomState rs = sl.getChunkSource().randomState();
            DensityFunction df = rs.router().initialDensityWithoutJaggedness();
            if (df == null || !OrganelliumGpuDevice.get().isAvailable()) {
                return null;
            }
            Datos d = new Datos(df, gen.getBiomeSource(), rs.sampler(),
                    ajustes.noiseSettings().minY(), ajustes.noiseSettings().height(),
                    ajustes.seaLevel(), rs, sl.getSeed());
            MermaGuardado g = MermaGuardado.crear(sl, ajustes.noiseSettings().minY(),
                    ajustes.noiseSettings().height());
            DensityFunction exacta = COSTURA_EXACTA ? rs.router().finalDensity() : null;
            MermaFuente f = new MermaFuente(d, g, exacta);
            f.calentarExacta();
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Compila el campo exacto (finalDensity) en segundo plano y lo marca listo. (o_-) */
    private void calentarExacta() {
        if (densidadExacta == null || exactaFallida) {
            return;
        }
        Thread h = new Thread(() -> {
            int[] xs = {0, 16, 0, 16};
            int[] ys = {64, 64, 0, 128};
            int[] zs = {0, 0, 16, 16};
            long tope = System.nanoTime() + 120_000_000_000L;
            while (!parar && System.nanoTime() < tope) {
                if (evaluar(densidadExacta, xs, ys, zs) != null) {
                    exactaLista = true;
                    LOGGER.info("[merma] campo exacto (finalDensity) listo para la costura");
                    return;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!parar) {
                exactaFallida = true;
            }
        }, "merma-exacta");
        hiloExacta = h;
        h.setDaemon(true);
        h.setPriority(Thread.MIN_PRIORITY);
        h.start();
    }

    /**
     * [DELTA] MERMA (2026-12-23) item 1024: corta el hilo `merma-exacta` antes de cerrar OpenCL
     * (si estuviera evaluando al salir, cerrar el contexto a media DFCL revienta). (o_-)
     */
    public void detenerExacta() {
        parar = true;
        Thread h = hiloExacta;
        if (h == null) {
            return;
        }
        h.interrupt();
        try {
            h.join(3000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean exactaLista() {
        return exactaLista;
    }

    /** true si hay campo exacto configurado y todavia no esta listo ni fallo. (o_-) */
    public boolean exactaPendiente() {
        return densidadExacta != null && !exactaLista && !exactaFallida;
    }

    public long tilesExactos() {
        return tilesExactos.get();
    }

    public Datos datos() {
        return datos;
    }

    /** Lector de chunks guardados (F3); puede ser null. (o_-) */
    public MermaGuardado guardado() {
        return guardado;
    }

    /** Foto actual del anillo cargado (la usa el prefetch de disco). (o_-) */
    public MermaCercano.Mapa cercano() {
        return cercano;
    }

    /** Foto del anillo cargado para empalmar la costura (puede ser null). (o_-) */
    public void actualizarCercano(MermaCercano.Mapa mapa) {
        this.cercano = mapa;
    }

    /**
     * Muestrea una tesela a paso s y devuelve alturas + tipo + tinte + agua + arboles/copas. (o_-)
     */
    public Muestra muestrear(int x0, int z0, int paso, int n) {
        return muestrear(x0, z0, paso, n, null); // (o_-)
    }

    /**
     * [DELTA] MERMA (2026-12-24) DESGLOSE: igual que `muestrear(x0,z0,paso,n)` y, si `med` no es
     * null, deja en ns el tiempo de cada fase: `[0]` alturas (campo exacto DFCL o densidad +
     * consumo de la foto/guardado), `[1]` superficie (bioma/tipo/tinte + arboles/copas), `[2]`
     * luz (reunion de emisores + BFS). Sirve para saber DONDE se van los 100-200 ms de una
     * tesela de calidad antes de decidir que se pasa a GPU/LUMINA. (o_-)
     */
    public Muestra muestrear(int x0, int z0, int paso, int n, long[] med) {
        long tAlt0 = System.nanoTime();
        int m = n + 1;
        // [DELTA] MERMA (2026-12-23) item 1: costura exacta con el campo REAL (finalDensity) en
        // malla gruesa cacheada; si no esta listo (compilando) o falla, la aproximacion. (o_-)
        int[] topes = null;
        if (densidadExacta != null && exactaLista && !exactaFallida) {
            topes = topesExactos(x0, z0, paso, n);
            if (topes != null) {
                tilesExactos.incrementAndGet();
            } else {
                tilesExactosFallos.incrementAndGet();
            }
        }
        if (topes == null) {
            topes = alturas(datos.densidad, datos.minY, datos.altura, x0, z0, paso, n);
        }
        if (topes == null) {
            return null;
        }
        MermaCercano.Mapa mapa = this.cercano;
        int margen = Math.max(2, paso);
        MermaGuardado.Tile guard = guardado == null ? null : guardado.cache(x0, z0);
        if (mapa != null || guard != null) {
            double[] dd = new double[1];
            int borde = (int) Math.ceil(FUNDIDO_FOTO);
            for (int j = 0; j < m; j++) {
                for (int i = 0; i < m; i++) {
                    int x = x0 + i * paso;
                    int z = z0 + j * paso;
                    int h = MIN_SENTINELA;
                    if (mapa != null && FUNDIR_FOTO) {
                        // [DELTA] MERMA (2026-12-23): fundido de altura en el BORDE de la foto:
                        // la altura real del borde (hs) pasa suavemente a la del DFCL en
                        // FUNDIDO_FOTO bloques; asi el terreno real desciende a costa en vez de
                        // cortarse en el rectangulo de la foto (el "marco" del anillo). (o_-)
                        if (x >= mapa.minX() - borde && x <= mapa.maxX() + borde
                                && z >= mapa.minZ() - borde && z <= mapa.maxZ() + borde) {
                            int hs = alturaFotoCercana(mapa, x, z, dd);
                            if (hs != MIN_SENTINELA) {
                                double d = dd[0];
                                if (d <= 0.001) {
                                    h = hs;
                                } else if (d < FUNDIDO_FOTO) {
                                    double t = d / FUNDIDO_FOTO;
                                    t = t * t * (3.0 - 2.0 * t);
                                    int base = topes[i + m * j];
                                    int hb = base == MIN_SENTINELA ? datos.minY : base;
                                    h = (int) Math.round(hs + (hb - hs) * t);
                                }
                            }
                        }
                    } else if (mapa != null) {
                        if (mapa.dentro(x, z)) {
                            h = mapa.alturaEn(x, z);
                        } else if (cercaDe(mapa, x, z, margen)) {
                            h = mapa.alturaEn(mapa.clampX(x), mapa.clampZ(z));
                        }
                    }
                    if (h == MIN_SENTINELA && guard != null) {
                        int xr = Math.max(0, Math.min(MermaGuardado.LADO - 1, x - x0));
                        int zr = Math.max(0, Math.min(MermaGuardado.LADO - 1, z - z0));
                        h = guard.alturaEn(xr, zr);
                    }
                    if (h != MIN_SENTINELA) {
                        topes[i + m * j] = h;
                    }
                }
            }
        }

        long tAlt1 = System.nanoTime();
        int[] emisores = guardado == null ? null : juntarEmisores(guardado, x0, z0);
        if (mapa != null) {
            int[] en = mapa.emisoresEn(x0, z0, Merma.LADO, 16);
            if (en != null) {
                emisores = unirEmisores(emisores, en);
            }
        }
        // [DELTA] MERMA (2026-12-23) item 2: la propagacion por volumen necesita la altura del
        // terreno en el anillo de relleno (fuera de la tesela) para saber donde hay aire; se
        // consulta la foto del anillo y los chunks guardados (el resto = desconocido = aire). (o_-)
        final MermaCercano.Mapa mapaParaLuz = mapa;
        final MermaGuardado gParaLuz = guardado;
        final int fx0 = x0;
        final int fz0 = z0;
        final int fn = n;
        final int fpaso = paso;
        final int[] topesLuz = topes;
        IntBinaryOperator externa = (x, z) -> {
            if (x >= fx0 && x < fx0 + fn * fpaso && z >= fz0 && z < fz0 + fn * fpaso) {
                return alturaEn(topesLuz, fn + 1, fpaso, x - fx0, z - fz0);
            }
            if (mapaParaLuz != null && mapaParaLuz.dentro(x, z)) {
                int hh = mapaParaLuz.alturaEn(x, z);
                if (hh != MIN_SENTINELA) {
                    return hh;
                }
            }
            if (gParaLuz != null) {
                int tx0 = Math.floorDiv(x, MermaGuardado.LADO) * MermaGuardado.LADO;
                int tz0 = Math.floorDiv(z, MermaGuardado.LADO) * MermaGuardado.LADO;
                MermaGuardado.Tile tileG = gParaLuz.cache(tx0, tz0);
                if (tileG != null) {
                    int hh = tileG.alturaEn(x - tx0, z - tz0);
                    if (hh != MIN_SENTINELA) {
                        return hh;
                    }
                }
            }
            return MIN_SENTINELA;
        };
        // [DELTA] MERMA (2026-12-23) item 2: se suman los emisores que LUMINA tiene al dia para
        // esta tesela (copia publicada por `MermaLuzLumina.refrescar` en el hilo de render). (o_-)
        int[] lum = MermaLuzLumina.paraTesela(x0, z0);
        if (lum != null) {
            emisores = unirEmisores(emisores, lum);
        }
        byte[] luz = luzDeEmisores(emisores, x0, z0, paso, n, topes, externa);
        long tLuz1 = System.nanoTime();

        int celdas = n * n;
        byte[] tipo = new byte[celdas];
        int[] tinte = new int[celdas];
        int[] tinteAgua = new int[celdas];
        byte[] agua = new byte[celdas];
        float[] densCelda = new float[celdas];
        byte[] espCelda = new byte[celdas];
        int[] folCelda = new int[celdas];
        CacheBioma cb = cacheBioma.get();
        cb.nuevaGeneracion();
        int yMax = datos.minY + datos.altura - 1;

        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int idx = i + n * j;
                int h00 = topes[i + m * j];
                int h10 = topes[(i + 1) + m * j];
                int h11 = topes[(i + 1) + m * (j + 1)];
                int h01 = topes[i + m * (j + 1)];
                int ySup = alturaMedia(h00, h10, h11, h01);
                if (ySup == MIN_SENTINELA) {
                    ySup = datos.minY + 1;
                }
                int xc = x0 + i * paso + paso / 2;
                int zc = z0 + j * paso + paso / 2;
                int yBioma = Math.max(datos.minY, Math.min(yMax, ySup));
                int rb = ranuraBioma(cb, QuartPos.fromBlock(xc), QuartPos.fromBlock(yBioma),
                        QuartPos.fromBlock(zc));
                Biome b = (Biome) cb.biomas[rb];
                String path = cb.paths[rb];
                boolean frio = cb.frio[rb];
                int tAgua = cb.tAgua[rb];
                int fol = cb.fol[rb];
                float dens = cb.dens[rb];
                byte esp = cb.esp[rb];
                densCelda[idx] = dens;
                espCelda[idx] = esp;
                folCelda[idx] = fol;

                // 1) foto del anillo cargado: bloque/agua reales. (o_-)
                byte snapTipo = -1;
                byte snapAgua = 0;
                if (mapa != null) {
                    if (mapa.dentro(xc, zc)) {
                        snapTipo = mapa.tipoEn(xc, zc);
                        snapAgua = mapa.aguaEn(xc, zc);
                    } else if (cercaDe(mapa, xc, zc, margen)) {
                        snapTipo = mapa.tipoEn(mapa.clampX(xc), mapa.clampZ(zc));
                        snapAgua = mapa.aguaEn(mapa.clampX(xc), mapa.clampZ(zc));
                    }
                }
                if (snapTipo >= 0) {
                    int tp = snapTipo & 0xFF;
                    tipo[idx] = (byte) tp;
                    if (tp == MermaPaleta.GRASS) {
                        tinte[idx] = b.getGrassColor(xc, zc);
                    } else if (tp == MermaPaleta.COPA) {
                        tinte[idx] = oscurecer(fol, 0.85f);
                    } else {
                        tinte[idx] = 0xFFFFFF;
                    }
                    if (snapAgua == 1) {
                        agua[idx] = 1;
                        tinteAgua[idx] = tAgua;
                    }
                    continue;
                }
                if (guard != null) {
                    int xr = xc - x0;
                    int zr = zc - z0;
                    int st = guard.tipoEn(xr, zr);
                    if (st >= 0) {
                        tipo[idx] = (byte) st;
                        if (st == MermaPaleta.GRASS) {
                            tinte[idx] = b.getGrassColor(xc, zc);
                        } else if (st == MermaPaleta.COPA) {
                            tinte[idx] = oscurecer(fol, 0.85f);
                        } else {
                            tinte[idx] = 0xFFFFFF;
                        }
                        if (guard.aguaEn(xr, zr) == 1) {
                            agua[idx] = 1;
                            tinteAgua[idx] = tAgua;
                        }
                        continue;
                    }
                }

                boolean steep = esPendiente(h00, h10, h11, h01, paso);
                int tp;
                if (ySup < datos.nivelMar) {
                    tp = superficieFondo(path, b, xc, zc, ySup);
                    agua[idx] = (byte) (frio ? 2 : 1);
                    tinteAgua[idx] = frio ? 0xCFE8FF : tAgua;
                    tinte[idx] = 0xFFFFFF;
                } else {
                    tp = superficieTierra(path, b, xc, zc, ySup, steep, frio, x0, z0, paso);
                    int base = tp == MermaPaleta.GRASS
                            ? b.getGrassColor(xc, zc)
                            : (tp == MermaPaleta.COPA ? oscurecer(fol, 0.92f) : 0xFFFFFF);
                    // el suelo de bosque va en sombra (hojas encima): mas oscuro que un prado. (o_-)
                    if (dens > 0.05f && (tp == MermaPaleta.GRASS || tp == MermaPaleta.PODZOL
                            || tp == MermaPaleta.COARSE_DIRT || tp == MermaPaleta.DIRT)) {
                        base = oscurecer(base, 1.0f - Math.min(0.36f, dens * 0.55f));
                    }
                    tinte[idx] = base;
                }
                tipo[idx] = (byte) tp;
            }
        }

        // 2) copas gruesas (paso >= 4) y arboles discretos (paso 2). (o_-)
        int[] arboles = new int[0];
        int[] copas = new int[0];
        if (paso <= 2) {
            arboles = generarArboles(x0, z0, paso, n, topes, tipo, densCelda, espCelda,
                    folCelda, mapa, guard);
        } else {
            copas = generarCopas(x0, z0, paso, n, topes, tipo, densCelda, espCelda,
                    folCelda, mapa, margen, guard);
        }
        if (med != null && med.length >= 3) {
            long tFin = System.nanoTime();
            med[0] = tAlt1 - tAlt0;
            med[2] = tLuz1 - tAlt1;
            med[1] = tFin - tLuz1; // (o_-)
        }
        return new Muestra(topes, tipo, tinte, tinteAgua, agua, arboles, copas, luz);
    }

    /**
     * Reune los emisores de luz de la tesela y sus 4 vecinas ya leidas de disco (cache), en
     * coordenadas absolutas de mundo. null si no hay ninguno. (o_-)
     */
    private static int[] juntarEmisores(MermaGuardado g, int x0, int z0) {
        MermaGuardado.Tile[] ts = new MermaGuardado.Tile[]{
                g.cache(x0, z0),
                g.cache(x0 - MermaGuardado.LADO, z0),
                g.cache(x0 + MermaGuardado.LADO, z0),
                g.cache(x0, z0 - MermaGuardado.LADO),
                g.cache(x0, z0 + MermaGuardado.LADO)
        };
        int total = 0;
        for (int i = 0; i < ts.length; i++) {
            if (ts[i] != null) {
                total += ts[i].emisores().length;
            }
        }
        if (total == 0) {
            return null;
        }
        int[] out = new int[total];
        int p = 0;
        for (int i = 0; i < ts.length; i++) {
            MermaGuardado.Tile t = ts[i];
            if (t == null) {
                continue;
            }
            int[] e = t.emisores();
            for (int k = 0; k + 3 < e.length; k += 4) {
                out[p++] = t.x0 + e[k];
                out[p++] = t.z0 + e[k + 1];
                out[p++] = e[k + 2];
                out[p++] = e[k + 3];
            }
        }
        return p == out.length ? out : java.util.Arrays.copyOf(out, p); // (o_-)
    }

    private static int[] unirEmisores(int[] a, int[] b) {
        if (a == null || a.length == 0) {
            return b;
        }
        if (b == null || b.length == 0) {
            return a;
        }
        int[] out = new int[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out; // (o_-)
    }

    // ---------------------------------------------------------------------------------------
    // [DELTA] MERMA (2026-12-23) item 1: campo exacto (finalDensity) en malla gruesa cacheada.
    // ---------------------------------------------------------------------------------------

    /** Rejilla de la region (512x512, nodos cada 16 bloques) del campo exacto, o null. (o_-) */
    private int[] regionExacta(long clave) {
        int[] reg = regionesExactas.get(clave);
        if (reg != null) {
            return reg;
        }
        synchronized (regionLock) {
            reg = regionesExactas.get(clave);
            if (reg != null) {
                return reg;
            }
            int rx0 = (int) (clave >> 32);
            int rz0 = (int) (clave & 0xFFFFFFFFL);
            int[] calc = alturas(densidadExacta, datos.minY, datos.altura, rx0, rz0,
                    PASO_EXACTO, REGION_EXACTA / PASO_EXACTO);
            if (calc == null) {
                return null;
            }
            regionesExactas.put(clave, calc);
            return calc;
        }
    }

    private int nodoExacto(int x, int z) {
        int rx0 = Math.floorDiv(x, REGION_EXACTA) * REGION_EXACTA;
        int rz0 = Math.floorDiv(z, REGION_EXACTA) * REGION_EXACTA;
        int[] reg = regionExacta(Merma.claveTesela(rx0, rz0));
        if (reg == null) {
            return MIN_SENTINELA;
        }
        int ix = Math.floorDiv(x - rx0, PASO_EXACTO);
        int iz = Math.floorDiv(z - rz0, PASO_EXACTO);
        if (ix < 0 || ix >= NODOS_REGION || iz < 0 || iz >= NODOS_REGION) {
            return MIN_SENTINELA;
        }
        return reg[ix + NODOS_REGION * iz]; // (o_-)
    }

    /** Altura del campo exacto (bilineal sobre la malla de 16 bloques) en (x,z). (o_-) */
    private int alturaExacta(int x, int z) {
        int nx0 = Math.floorDiv(x, PASO_EXACTO) * PASO_EXACTO;
        int nz0 = Math.floorDiv(z, PASO_EXACTO) * PASO_EXACTO;
        double fx = (x - nx0) / (double) PASO_EXACTO;
        double fz = (z - nz0) / (double) PASO_EXACTO;
        int h00 = nodoExacto(nx0, nz0);
        int h10 = nodoExacto(nx0 + PASO_EXACTO, nz0);
        int h01 = nodoExacto(nx0, nz0 + PASO_EXACTO);
        int h11 = nodoExacto(nx0 + PASO_EXACTO, nz0 + PASO_EXACTO);
        if (h00 == MIN_SENTINELA && h10 == MIN_SENTINELA
                && h01 == MIN_SENTINELA && h11 == MIN_SENTINELA) {
            return MIN_SENTINELA;
        }
        int piso = datos.minY;
        if (h00 == MIN_SENTINELA) {
            h00 = piso;
        }
        if (h10 == MIN_SENTINELA) {
            h10 = piso;
        }
        if (h01 == MIN_SENTINELA) {
            h01 = piso;
        }
        if (h11 == MIN_SENTINELA) {
            h11 = piso;
        }
        double a = h00 + (h10 - h00) * fx;
        double b = h01 + (h11 - h01) * fx;
        return (int) Math.round(a + (b - a) * fz); // (o_-)
    }

    /** Rejilla de topes (n+1)x(n+1) del campo exacto, o null si alguna region no esta. (o_-) */
    private int[] topesExactos(int x0, int z0, int paso, int n) {
        int m = n + 1;
        int[] out = new int[m * m];
        for (int j = 0; j < m; j++) {
            int z = z0 + j * paso;
            for (int i = 0; i < m; i++) {
                int x = x0 + i * paso;
                int h = alturaExacta(x, z);
                if (h == MIN_SENTINELA) {
                    return null;
                }
                out[i + m * j] = h;
            }
        }
        return out; // (o_-)
    }

    // ---------------------------------------------------------------------------------------
    // [DELTA] MERMA (2026-12-23) item 2: LUZ POR VOLUMEN.
    // ---------------------------------------------------------------------------------------

    /**
     * Luz de bloque por sub-celda (N x N, mismo N que la malla) PROPAGADA POR VOLUMEN: BFS con
     * cubetas sobre las celdas de AIRE por encima del heightfield (aire = y >= techo de la
     * columna). Cada paso horizontal (un sub-celda de `ancho` bloques) cuesta `ancho` y cada
     * paso vertical 1: es la atenuacion 1/bloque de vanilla y no atraviesa terreno (una pared
     * tapa; una loma se rodea por arriba si el presupuesto de nivel llega). Los emisores que
     * caen fuera de la tesela entran por el anillo de relleno usando `alturaExterna` (foto del
     * anillo / chunks guardados); sin dato, esas celdas son aire. null si no hay luz. (o_-)
     */
    static byte[] luzDeEmisores(int[] emisores, int x0, int z0, int paso, int n, int[] topes) {
        return luzDeEmisores(emisores, x0, z0, paso, n, topes, null);
    }

    static byte[] luzDeEmisores(int[] emisores, int x0, int z0, int paso, int n, int[] topes,
                                IntBinaryOperator alturaExterna) {
        if (emisores == null || emisores.length < 4) {
            return null;
        }
        int sub = MermaMalla.subPara(paso);
        int N = n * sub;
        int ancho = paso / sub;
        int m = n + 1;
        int lado = n * paso;
        int pad = Math.max(1, (14 + ancho - 1) / ancho);
        int W = N + 2 * pad;
        int gx0 = x0 - pad * ancho;
        int gz0 = z0 - pad * ancho;
        int[] topeCol = new int[W * W];
        int minTope = Integer.MAX_VALUE;
        int maxTope = Integer.MIN_VALUE;
        int minEy = Integer.MAX_VALUE;
        int maxEy = Integer.MIN_VALUE;
        for (int k = 0; k + 3 < emisores.length; k += 4) {
            int ey = emisores[k + 2];
            if (ey < minEy) {
                minEy = ey;
            }
            if (ey > maxEy) {
                maxEy = ey;
            }
        }
        for (int j = 0; j < W; j++) {
            int zc = gz0 + j * ancho + ancho / 2;
            boolean zDentro = zc >= z0 && zc < z0 + lado;
            for (int i = 0; i < W; i++) {
                int xc = gx0 + i * ancho + ancho / 2;
                int h;
                if (zDentro && xc >= x0 && xc < x0 + lado) {
                    h = alturaEn(topes, m, paso, xc - x0, zc - z0);
                } else if (alturaExterna != null) {
                    h = alturaExterna.applyAsInt(xc, zc);
                } else {
                    h = MIN_SENTINELA;
                }
                topeCol[i + W * j] = h;
                if (h != MIN_SENTINELA) {
                    if (h < minTope) {
                        minTope = h;
                    }
                    if (h > maxTope) {
                        maxTope = h;
                    }
                }
            }
        }
        if (minTope == Integer.MAX_VALUE) {
            minTope = minEy == Integer.MAX_VALUE ? datosMinY(topes) : minEy;
        }
        if (maxTope == Integer.MIN_VALUE) {
            maxTope = maxEy == Integer.MIN_VALUE ? minTope : maxEy;
        }
        if (minEy == Integer.MAX_VALUE) {
            minEy = minTope;
            maxEy = maxTope;
        }
        int yMin = Math.min(minTope, minEy) - 1;
        int yMax = Math.max(maxTope, maxEy) + 16;
        int span = yMax - yMin + 1;
        byte[] vol = new byte[W * W * span];
        int[][] cubos = new int[16][];
        int[] nCubos = new int[16];
        boolean hayFuente = false;
        for (int k = 0; k + 3 < emisores.length; k += 4) {
            int nivel = Math.min(15, emisores[k + 3]);
            if (nivel <= 0) {
                continue;
            }
            int ex = emisores[k];
            int ez = emisores[k + 1];
            int ey = emisores[k + 2];
            int ci = Math.floorDiv(ex - gx0, ancho);
            int cj = Math.floorDiv(ez - gz0, ancho);
            if (ci < 0 || ci >= W || cj < 0 || cj >= W) {
                continue;
            }
            int col = ci + W * cj;
            int h = topeCol[col];
            int ySe = ey;
            int nivelEfe = nivel;
            if (h != MIN_SENTINELA) {
                if (ey < h) {
                    // emisor bajo el techo de su columna: la altura interpolada puede pasarle
                    // por encima en una pared; se le cobra la diferencia de nivel (como el
                    // |dy| de antes) y por debajo de su propio nivel ya no alumbra fuera. (o_-)
                    int falta = h - ey;
                    if (falta >= nivel) {
                        continue;
                    }
                    nivelEfe = nivel - falta;
                    ySe = h;
                } else {
                    ySe = Math.max(ey, h);
                }
            }
            if (ySe < yMin || ySe > yMax) {
                continue;
            }
            int idx = col * span + (ySe - yMin);
            if (nivelEfe > (vol[idx] & 0xFF)) {
                vol[idx] = (byte) nivelEfe;
                guardarEnCubo(cubos, nCubos, nivelEfe, idx);
                hayFuente = true;
            }
        }
        if (!hayFuente) {
            return null;
        }
        for (int nivel = 15; nivel >= 2; nivel--) {
            int[] cubo = cubos[nivel];
            if (cubo == null) {
                continue;
            }
            int nC = nCubos[nivel];
            for (int q = 0; q < nC; q++) {
                int idx = cubo[q];
                if ((vol[idx] & 0xFF) != nivel) {
                    continue;
                }
                int col = idx / span;
                int y = yMin + (idx - col * span);
                int i = col % W;
                int j = col / W;
                int horiz = nivel - ancho;
                if (horiz > 0) {
                    if (i > 0) {
                        empujarVecino(vol, topeCol, W, span, yMin, col - 1, y, horiz,
                                cubos, nCubos);
                    }
                    if (i < W - 1) {
                        empujarVecino(vol, topeCol, W, span, yMin, col + 1, y, horiz,
                                cubos, nCubos);
                    }
                    if (j > 0) {
                        empujarVecino(vol, topeCol, W, span, yMin, col - W, y, horiz,
                                cubos, nCubos);
                    }
                    if (j < W - 1) {
                        empujarVecino(vol, topeCol, W, span, yMin, col + W, y, horiz,
                                cubos, nCubos);
                    }
                }
                int vert = nivel - 1;
                if (vert > 0) {
                    if (y + 1 <= yMax) {
                        empujarVecino(vol, topeCol, W, span, yMin, col, y + 1, vert,
                                cubos, nCubos);
                    }
                    if (y - 1 >= yMin) {
                        empujarVecino(vol, topeCol, W, span, yMin, col, y - 1, vert,
                                cubos, nCubos);
                    }
                }
            }
        }
        byte[] luz = new byte[N * N];
        boolean algo = false;
        for (int j = 0; j < N; j++) {
            for (int i = 0; i < N; i++) {
                int lx = i * ancho + ancho / 2;
                int lz = j * ancho + ancho / 2;
                int ySup = alturaEn(topes, m, paso, lx, lz);
                if (ySup == MIN_SENTINELA) {
                    continue;
                }
                int col = (i + pad) + W * (j + pad);
                int hcol = topeCol[col];
                int yc = ySup;
                if (hcol != MIN_SENTINELA && yc < hcol) {
                    yc = hcol;
                }
                if (yc < yMin) {
                    yc = yMin;
                }
                if (yc > yMax) {
                    yc = yMax;
                }
                int v = vol[col * span + (yc - yMin)] & 0xFF;
                luz[i + N * j] = (byte) v;
                if (v > 0) {
                    algo = true;
                }
            }
        }
        return algo ? luz : null; // (o_-)
    }

    private static int datosMinY(int[] topes) {
        int mn = Integer.MAX_VALUE;
        for (int h : topes) {
            if (h != MIN_SENTINELA && h < mn) {
                mn = h;
            }
        }
        return mn == Integer.MAX_VALUE ? 0 : mn; // (o_-)
    }

    private static void guardarEnCubo(int[][] cubos, int[] nCubos, int nivel, int idx) {
        int n = nCubos[nivel];
        int[] arr = cubos[nivel];
        if (arr == null) {
            arr = new int[128];
        } else if (n >= arr.length) {
            arr = java.util.Arrays.copyOf(arr, arr.length * 2);
        }
        arr[n] = idx;
        cubos[nivel] = arr;
        nCubos[nivel] = n + 1; // (o_-)
    }

    private static void empujarVecino(byte[] vol, int[] topeCol, int W, int span, int yMin,
                                      int ncol, int y, int nivel, int[][] cubos, int[] nCubos) {
        if (nivel <= 0) {
            return;
        }
        int h = topeCol[ncol];
        if (h != MIN_SENTINELA && y < h) {
            return; // celda solida (bajo el techo de la columna). (o_-)
        }
        int idx = ncol * span + (y - yMin);
        if (nivel <= (vol[idx] & 0xFF)) {
            return;
        }
        vol[idx] = (byte) nivel;
        guardarEnCubo(cubos, nCubos, nivel, idx); // (o_-)
    }

    /**
     * Altura real mas cercana de la foto (o MIN si no hay nada en la ventana); out[0] = distancia
     * en bloques del punto (x,z) al dato usado. (o_-)
     */
    private static int alturaFotoCercana(MermaCercano.Mapa mapa, int x, int z, double[] out) {
        int cx = mapa.clampX(x);
        int cz = mapa.clampZ(z);
        int h = mapa.alturaEn(cx, cz);
        if (h != MIN_SENTINELA) {
            out[0] = Math.hypot(x - cx, z - cz);
            return h;
        }
        // hueco dentro de la foto (chunk ausente): dato valido mas cercano en +-64 bloques. (o_-)
        int mejorH = MIN_SENTINELA;
        double mejorD = Double.MAX_VALUE;
        for (int dz = -64; dz <= 64; dz += 8) {
            for (int dx = -64; dx <= 64; dx += 8) {
                int qx = mapa.clampX(cx + dx);
                int qz = mapa.clampZ(cz + dz);
                int hh = mapa.alturaEn(qx, qz);
                if (hh == MIN_SENTINELA) {
                    continue;
                }
                double d = Math.hypot(x - qx, z - qz);
                if (d < mejorD) {
                    mejorD = d;
                    mejorH = hh;
                }
            }
        }
        if (mejorH != MIN_SENTINELA) {
            out[0] = mejorD;
        }
        return mejorH;
    }

    /** Arboles discretos en rejilla global de 5x5 bloques (mismo punto = mismo arbol). (o_-) */
    private int[] generarArboles(int x0, int z0, int paso, int n, int[] topes, byte[] tipo,
                                 float[] densCelda, byte[] espCelda, int[] folCelda,
                                 MermaCercano.Mapa mapa, MermaGuardado.Tile guard) {
        int m = n + 1;
        int[] out = new int[0];
        int cuantos = 0;
        final int CELDA = 5;
        int gx0 = Math.floorDiv(x0 - CELDA, CELDA);
        int gx1 = Math.floorDiv(x0 + Merma.LADO + CELDA, CELDA);
        int gz0 = Math.floorDiv(z0 - CELDA, CELDA);
        int gz1 = Math.floorDiv(z0 + Merma.LADO + CELDA, CELDA);
        for (int gz = gz0; gz <= gz1; gz++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                long h = hash2(gx, gz, datos.semilla);
                int jx = (int) (h & 3L);
                int jz = (int) ((h >>> 2) & 3L);
                int wx = gx * CELDA + jx;
                int wz = gz * CELDA + jz;
                int xr = wx - x0;
                int zr = wz - z0;
                if (xr < 2 || xr > Merma.LADO - 3 || zr < 2 || zr > Merma.LADO - 3) {
                    continue;
                }
                // [DELTA] MERMA (2026-12-23): dentro de la foto solo se saltan los arboles del
                // INTERIOR; en la banda exterior (BORDE_ARBOL) se generan tambien para que el
                // estilo MERMA entre con el fundido radial y no haya marco al borde cargado. (o_-)
                if (mapa != null && mapa.dentro(wx, wz)) {
                    int bordeMapa = Math.min(Math.min(wx - mapa.minX(), mapa.maxX() - wx),
                            Math.min(wz - mapa.minZ(), mapa.maxZ() - wz));
                    if (bordeMapa > BORDE_ARBOL) {
                        continue;
                    }
                }
                if (guard != null && guard.tiene(xr, zr)) {
                    continue;
                }
                int yBase = alturaEn(topes, m, paso, xr, zr);
                if (yBase == MIN_SENTINELA || yBase < datos.nivelMar + 1) {
                    continue;
                }
                int ci = Math.min(n - 1, xr / paso);
                int cj = Math.min(n - 1, zr / paso);
                int idx = ci + n * cj;
                float dens = densCelda[idx];
                if (dens <= 0.0f) {
                    continue;
                }
                int tp = tipo[idx] & 0xFF;
                if (tp != MermaPaleta.GRASS && tp != MermaPaleta.PODZOL
                        && tp != MermaPaleta.COARSE_DIRT && tp != MermaPaleta.SNOW
                        && tp != MermaPaleta.DIRT) {
                    continue;
                }
                long h2 = hash2(gx, gz, datos.semilla ^ 0x9E3779B97F4A7C15L);
                if (((h2 & 0xFFFFL) / 65535.0f) >= dens) {
                    continue;
                }
                int hR = alturaEn(topes, m, paso, Math.min(Merma.LADO, xr + 2),
                        Math.min(Merma.LADO, zr));
                int hL = alturaEn(topes, m, paso, Math.max(0, xr - 2), zr);
                int hD = alturaEn(topes, m, paso, xr, Math.max(0, zr - 2));
                int hU = alturaEn(topes, m, paso, xr, Math.min(Merma.LADO, zr + 2));
                if (hR == MIN_SENTINELA || hL == MIN_SENTINELA || hD == MIN_SENTINELA
                        || hU == MIN_SENTINELA) {
                    continue;
                }
                int rango = Math.max(Math.max(hR, hL), Math.max(hD, hU))
                        - Math.min(Math.min(hR, hL), Math.min(hD, hU));
                if (rango > 6) {
                    continue;
                }
                int esp = espCelda[idx] & 0xFF;
                int altura = alturaTronco(esp, h2);
                int codigo = esp | (altura << 8);
                if (cuantos + 5 > out.length) {
                    out = java.util.Arrays.copyOf(out, Math.max(20, out.length * 2 + 5));
                }
                out[cuantos++] = xr;
                out[cuantos++] = zr;
                out[cuantos++] = yBase;
                out[cuantos++] = codigo;
                out[cuantos++] = folCelda[idx];
            }
        }
        return cuantos == out.length ? out : java.util.Arrays.copyOf(out, cuantos);
    }

    /** Copas gruesas por celda (paso >= 4): prismas de hoja con altura y tinte variados. (o_-) */
    private int[] generarCopas(int x0, int z0, int paso, int n, int[] topes, byte[] tipo,
                               float[] densCelda, byte[] espCelda, int[] folCelda,
                               MermaCercano.Mapa mapa, int margen, MermaGuardado.Tile guard) {
        int[] out = new int[64];
        int cuantos = 0;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int idx = i + n * j;
                float dens = densCelda[idx];
                if (dens <= 0.0f) {
                    continue;
                }
                int tp = tipo[idx] & 0xFF;
                if (tp != MermaPaleta.GRASS && tp != MermaPaleta.PODZOL
                        && tp != MermaPaleta.COARSE_DIRT && tp != MermaPaleta.SNOW
                        && tp != MermaPaleta.DIRT) {
                    continue;
                }
                int xc = x0 + i * paso + paso / 2;
                int zc = z0 + j * paso + paso / 2;
                if (mapa != null && (mapa.dentro(xc, zc) || cercaDe(mapa, xc, zc, margen))) {
                    continue;
                }
                if (guard != null && guard.tiene(xc - x0, zc - z0)) {
                    continue;
                }
                int ceilX = Math.floorDiv(x0 + i * paso, paso);
                int ceilZ = Math.floorDiv(z0 + j * paso, paso);
                long h = hash2(ceilX, ceilZ, datos.semilla ^ 0x51ED270B7A1F3C55L);
                float prob = Math.min(0.92f, dens * 1.05f);
                if (((h & 0xFFFFL) / 65535.0f) >= prob) {
                    continue;
                }
                int altura = 3 + (int) ((h >>> 17) & 3L);
                int esp = espCelda[idx] & 0xFF;
                int codigo = esp | ((altura & 0xFF) << 8);
                int fol = folCelda[idx];
                int variacion = (int) ((h >>> 24) & 15L);
                int tf = oscurecer(fol, 0.73f + (variacion - 7) * 0.009f);
                if (cuantos + 4 > out.length) {
                    out = java.util.Arrays.copyOf(out, out.length * 2);
                }
                out[cuantos++] = i;
                out[cuantos++] = j;
                out[cuantos++] = codigo;
                out[cuantos++] = tf;
            }
        }
        return cuantos == out.length ? out : java.util.Arrays.copyOf(out, cuantos);
    }

    /** Reglas de superficie de tierra firme (espejo reducido de SurfaceRuleData.overworld). (o_-) */
    private int superficieTierra(String path, Biome b, int x, int z, int ySup, boolean steep,
                                 boolean frio, int x0, int z0, int paso) {
        int blockY = ySup - 1;
        if (path.contains("mushroom")) {
            return MermaPaleta.MYCELIUM;
        }
        if (path.contains("mangrove")) {
            return MermaPaleta.MUD;
        }
        if (path.contains("badlands") || path.contains("mesa")) {
            if (path.contains("wooded") && ySup > 97 && !steep) {
                double ns = muestra(nSurface, x, z);
                if (enRango(ns, -0.909, -0.5454) || enRango(ns, -0.1818, 0.1818)
                        || enRango(ns, 0.5454, 0.909)) {
                    return MermaPaleta.COARSE_DIRT;
                }
                return MermaPaleta.GRASS;
            }
            if (ySup > 256) {
                return MermaPaleta.ORANGE_TERRACOTTA;
            }
            if (steep || ySup > 74) {
                return bandaTerracota(x, z, ySup);
            }
            if (ySup >= datos.nivelMar) {
                return MermaPaleta.RED_SAND;
            }
            return MermaPaleta.ORANGE_TERRACOTTA;
        }
        if (path.contains("frozen_peaks") || path.contains("frozen_ocean")) {
            if (steep) {
                return MermaPaleta.PACKED_ICE;
            }
            double np = muestra(nPackedIce, x, z);
            if (enRango(np, -0.5, 0.2)) {
                return MermaPaleta.PACKED_ICE;
            }
            double ni = muestra(nIce, x, z);
            if (enRango(ni, -0.0625, 0.025)) {
                return MermaPaleta.ICE;
            }
            return MermaPaleta.SNOW;
        }
        if (path.contains("snowy_slopes") || path.contains("snowy_peaks")
                || path.contains("jagged_peaks")) {
            if (steep) {
                return MermaPaleta.STONE;
            }
            return MermaPaleta.SNOW;
        }
        if (path.contains("grove")) {
            return steep ? MermaPaleta.STONE : MermaPaleta.SNOW;
        }
        if (path.contains("stony_peaks")) {
            double nc = muestra(nCalcite, x, z);
            if (enRango(nc, -0.0125, 0.0125)) {
                return MermaPaleta.CALCITE;
            }
            return MermaPaleta.STONE;
        }
        if (path.contains("stony_shore")) {
            double ng = muestra(nGravel, x, z);
            if (enRango(ng, -0.05, 0.05)) {
                return MermaPaleta.GRAVEL;
            }
            return MermaPaleta.STONE;
        }
        if (path.contains("windswept_hills") || path.contains("windswept_forest")) {
            if (muestra(nSurface, x, z) > 1.0 / 8.25) {
                return MermaPaleta.STONE;
            }
        }
        if (path.contains("beach") || path.contains("desert") || path.contains("dune")
                || path.contains("warm_ocean") || path.contains("lukewarm_ocean")) {
            return MermaPaleta.SAND;
        }
        if (path.contains("windswept_savanna")) {
            double ns = muestra(nSurface, x, z);
            if (ns > 1.75 / 8.25) {
                return MermaPaleta.STONE;
            }
            if (ns > -0.5 / 8.25) {
                return MermaPaleta.COARSE_DIRT;
            }
        }
        if (path.contains("windswept_gravelly_hills")) {
            double ns = muestra(nSurface, x, z);
            if (ns > 2.0 / 8.25) {
                return MermaPaleta.GRAVEL;
            }
            if (ns > 1.0 / 8.25) {
                return MermaPaleta.STONE;
            }
            if (ns > -1.0 / 8.25) {
                return MermaPaleta.DIRT;
            }
            return MermaPaleta.GRAVEL;
        }
        if (path.contains("old_growth_pine_taiga") || path.contains("old_growth_spruce_taiga")) {
            double ns = muestra(nSurface, x, z);
            if (ns > 1.75 / 8.25) {
                return MermaPaleta.COARSE_DIRT;
            }
            if (ns > -0.95 / 8.25) {
                return MermaPaleta.PODZOL;
            }
        }
        if (path.contains("ice_spikes")) {
            return MermaPaleta.SNOW;
        }
        if (path.contains("swamp") && nSwamp != null) {
            double sw = muestra(nSwamp, x, z);
            if (sw > 0.0 && ySup <= 62) {
                return MermaPaleta.DIRT;
            }
        }
        if (steep && (path.contains("peaks") || path.contains("slopes")
                || path.contains("hills") || ySup > 110)) {
            return MermaPaleta.STONE;
        }
        boolean frioReal = frio;
        try {
            frioReal = b.coldEnoughToSnow(posTemp.get().set(x, blockY, z));
        } catch (Throwable t) {
            // se queda la estimacion por nombre/bioma. (o_-)
        }
        if (frioReal) {
            return MermaPaleta.SNOW;
        }
        return ySup >= datos.nivelMar + 1 ? MermaPaleta.GRASS : MermaPaleta.DIRT;
    }

    /** Fondo bajo el nivel del mar (reglas de oceano/rio/playa). (o_-) */
    private int superficieFondo(String path, Biome b, int x, int z, int ySup) {
        if (path.contains("mushroom")) {
            return MermaPaleta.MYCELIUM;
        }
        if (path.contains("swamp") || path.contains("mangrove")) {
            return MermaPaleta.DIRT;
        }
        if (path.contains("badlands") || path.contains("mesa")) {
            return MermaPaleta.RED_SAND;
        }
        if (path.contains("warm_ocean") || path.contains("lukewarm")
                || path.contains("beach") || path.contains("river")) {
            return MermaPaleta.SAND;
        }
        if (path.contains("frozen") || path.contains("cold")) {
            return MermaPaleta.GRAVEL;
        }
        if (path.contains("ocean")) {
            return MermaPaleta.GRAVEL;
        }
        return MermaPaleta.SAND;
    }

    private int bandaTerracota(int x, int z, int ySup) {
        double off = muestra(nSurface, (int) (x * 0.25), (int) (z * 0.25));
        int idx = Math.floorMod(ySup / 2 + (int) Math.floor(off * 4.0), 7);
        switch (idx) {
            case 0 -> {
                return MermaPaleta.RED_TERRACOTTA;
            }
            case 1 -> {
                return MermaPaleta.ORANGE_TERRACOTTA;
            }
            case 2 -> {
                return MermaPaleta.WHITE_TERRACOTTA;
            }
            case 3 -> {
                return MermaPaleta.YELLOW_TERRACOTTA;
            }
            case 4 -> {
                return MermaPaleta.BROWN_TERRACOTTA;
            }
            default -> {
                return MermaPaleta.TERRACOTTA;
            }
        }
    }

    private static double muestra(NormalNoise n, int x, int z) {
        if (n == null) {
            return 0.0;
        }
        return n.getValue(x, 0.0, z);
    }

    private static boolean enRango(double v, double min, double max) {
        return v >= min && v <= max; // (o_-)
    }

    private static boolean esPendiente(int h00, int h10, int h11, int h01, int paso) {
        int hi = Math.max(Math.max(h00, h10), Math.max(h11, h01));
        int lo = Math.min(Math.min(h00, h10), Math.min(h11, h01));
        if (hi == MIN_SENTINELA || lo == MIN_SENTINELA) {
            return false;
        }
        return (hi - lo) >= Math.max(4, paso);
    }

    private static int alturaMedia(int h00, int h10, int h11, int h01) {
        int n = 0;
        int s = 0;
        if (h00 != MIN_SENTINELA) {
            s += h00;
            n++;
        }
        if (h10 != MIN_SENTINELA) {
            s += h10;
            n++;
        }
        if (h11 != MIN_SENTINELA) {
            s += h11;
            n++;
        }
        if (h01 != MIN_SENTINELA) {
            s += h01;
            n++;
        }
        return n == 0 ? MIN_SENTINELA : s / n;
    }

    /** Altura interpolada bilineal de la rejilla de la tesela en (xr,zr) locales. (o_-) */
    private static int alturaEn(int[] topes, int m, int paso, int xr, int zr) {
        double fx = Math.max(0.0, Math.min((double) (m - 1), xr / (double) paso));
        double fz = Math.max(0.0, Math.min((double) (m - 1), zr / (double) paso));
        int i0 = (int) Math.floor(fx);
        int j0 = (int) Math.floor(fz);
        int i1 = Math.min(m - 1, i0 + 1);
        int j1 = Math.min(m - 1, j0 + 1);
        double tx = fx - i0;
        double tz = fz - j0;
        int h00 = topes[i0 + m * j0];
        int h10 = topes[i1 + m * j0];
        int h01 = topes[i0 + m * j1];
        int h11 = topes[i1 + m * j1];
        if (h00 == MIN_SENTINELA || h10 == MIN_SENTINELA || h01 == MIN_SENTINELA
                || h11 == MIN_SENTINELA) {
            return MIN_SENTINELA;
        }
        double v = (h00 * (1 - tx) + h10 * tx) * (1 - tz)
                + (h01 * (1 - tx) + h11 * tx) * tz;
        return (int) Math.round(v);
    }

    private static boolean cercaDe(MermaCercano.Mapa mapa, int x, int z, int margen) {
        return x >= mapa.minX() - margen && x <= mapa.maxX() + margen
                && z >= mapa.minZ() - margen && z <= mapa.maxZ() + margen;
    }

    private static int oscurecer(int rgb, float factor) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        r = Math.min(255, Math.max(0, (int) (r * factor)));
        g = Math.min(255, Math.max(0, (int) (g * factor)));
        b = Math.min(255, Math.max(0, (int) (b * factor)));
        return (r << 16) | (g << 8) | b;
    }

    private static long hash2(long a, long b, long semilla) {
        long h = a * 374761393L + b * 668265263L + semilla * 1442695040888963407L;
        h = (h ^ (h >>> 13)) * 1274126177L;
        h ^= (h >>> 16);
        return h;
    }

    /** Densidad de arboles por bioma (candidatos 5x5: 0.5 = 1 arbol cada 50 bloques2). (o_-) */
    private static float densidadArboles(String path) {
        if (path.contains("beach") || path.contains("desert") || path.contains("badlands")
                || path.contains("mesa") || path.contains("ocean") || path.contains("river")
                || path.contains("ice_spikes") || path.contains("snowy_plains")
                || path.contains("mushroom") || path.contains("stony")) {
            return 0.0f;
        }
        if (path.contains("dark_forest")) {
            return 0.68f;
        }
        if (path.contains("jungle")) {
            return 0.66f;
        }
        if (path.contains("taiga") || path.contains("grove")
                || path.contains("old_growth")) {
            return path.contains("snowy") ? 0.30f : 0.56f;
        }
        if (path.contains("mangrove") || path.contains("swamp")) {
            return 0.42f;
        }
        if (path.contains("birch")) {
            return 0.46f;
        }
        if (path.contains("forest")) {
            return 0.52f;
        }
        if (path.contains("savanna")) {
            return 0.10f;
        }
        if (path.contains("plains") || path.contains("meadow")
                || path.contains("cherry")) {
            return 0.05f;
        }
        return 0.0f;
    }

    private static int especiePara(String path) {
        if (path.contains("spruce") || path.contains("taiga") || path.contains("grove")
                || path.contains("snowy")) {
            return MermaPaleta.ARBOL_ABETO;
        }
        if (path.contains("birch")) {
            return MermaPaleta.ARBOL_BIRCH;
        }
        if (path.contains("jungle")) {
            return MermaPaleta.ARBOL_JUNGLA;
        }
        if (path.contains("savanna")) {
            return MermaPaleta.ARBOL_ACACIA;
        }
        if (path.contains("dark_forest")) {
            return MermaPaleta.ARBOL_OSCURO;
        }
        if (path.contains("mangrove")) {
            return MermaPaleta.ARBOL_MANGLE;
        }
        return MermaPaleta.ARBOL_ROBLE;
    }

    private static int alturaTronco(int especie, long h) {
        int r = (int) ((h >>> 33) & 3L);
        switch (especie) {
            case MermaPaleta.ARBOL_ABETO -> {
                return 6 + r;
            }
            case MermaPaleta.ARBOL_BIRCH -> {
                return 5 + (r & 1);
            }
            case MermaPaleta.ARBOL_JUNGLA -> {
                return 8 + r;
            }
            case MermaPaleta.ARBOL_ACACIA -> {
                return 5 + (r & 1);
            }
            case MermaPaleta.ARBOL_OSCURO -> {
                return 5 + r;
            }
            case MermaPaleta.ARBOL_MANGLE -> {
                return 5 + (r & 1);
            }
            default -> {
                return 4 + r;
            }
        }
    }

    /**
     * Alturas de superficie en una rejilla (n+1)x(n+1) de paso `paso`. Devuelve el PLANO de la
     * cara de arriba (y del bloque solido mas alto + 1), o MIN si la columna no cruza el umbral.
     * El campo se evalua en lotes GPU: grueso cada 16 bloques y refino de 1 en bloque en el hueco
     * que cruza. (o_-)
     */
    public static int[] alturas(DensityFunction df, int minY, int altura,
                                int x0, int z0, int paso, int n) {
        if (df == null) {
            return null;
        }
        int m = n + 1;
        int cols = m * m;
        int yTop = minY + altura - 1;
        int nNiveles = 0;
        for (int y = yTop; y >= minY; y -= PASO_GRUESO) {
            nNiveles++;
        }
        int[] nivelesY = new int[nNiveles + 1];
        int k = 0;
        for (int y = yTop; y >= minY; y -= PASO_GRUESO) {
            nivelesY[k++] = y;
        }
        if (k == 0 || nivelesY[k - 1] != minY) {
            nivelesY[k++] = minY;
        }
        int nL = k;
        int total = cols * nL;
        int[] xs = new int[total];
        int[] ys = new int[total];
        int[] zs = new int[total];
        for (int c = 0; c < cols; c++) {
            int i = c % m;
            int j = c / m;
            int x = x0 + i * paso;
            int z = z0 + j * paso;
            int base = c * nL;
            for (int l = 0; l < nL; l++) {
                xs[base + l] = x;
                ys[base + l] = nivelesY[l];
                zs[base + l] = z;
            }
        }
        double[] v = evaluar(df, xs, ys, zs);
        if (v == null) {
            return null;
        }
        int[] topSolido = new int[cols];
        java.util.Arrays.fill(topSolido, MIN_SENTINELA);
        int maxRef = cols * Math.max(1, PASO_GRUESO - 1);
        int[] rx = new int[maxRef];
        int[] ry = new int[maxRef];
        int[] rz = new int[maxRef];
        int[] iniRef = new int[cols];
        int[] cntRef = new int[cols];
        java.util.Arrays.fill(iniRef, -1);
        int nRef = 0;
        for (int c = 0; c < cols; c++) {
            int base = c * nL;
            int lHit = -1;
            for (int l = 0; l < nL; l++) {
                if (v[base + l] > 0.0) {
                    lHit = l;
                    break;
                }
            }
            if (lHit < 0) {
                continue;
            }
            int ySolid = nivelesY[lHit];
            if (lHit == 0) {
                topSolido[c] = ySolid;
                continue;
            }
            int yPrev = nivelesY[lHit - 1];
            int x = x0 + (c % m) * paso;
            int z = z0 + (c / m) * paso;
            iniRef[c] = nRef;
            for (int yy = yPrev - 1; yy > ySolid; yy--) {
                rx[nRef] = x;
                ry[nRef] = yy;
                rz[nRef] = z;
                nRef++;
                cntRef[c]++;
            }
            topSolido[c] = ySolid;
        }
        if (nRef > 0) {
            double[] vr = evaluar(df,
                    java.util.Arrays.copyOf(rx, nRef),
                    java.util.Arrays.copyOf(ry, nRef),
                    java.util.Arrays.copyOf(rz, nRef));
            if (vr == null) {
                return null;
            }
            for (int c = 0; c < cols; c++) {
                if (iniRef[c] < 0) {
                    continue;
                }
                int ini = iniRef[c];
                int cnt = cntRef[c];
                for (int t = 0; t < cnt; t++) {
                    if (vr[ini + t] > 0.0) {
                        topSolido[c] = ry[ini + t];
                        break;
                    }
                }
            }
        }
        int[] topes = new int[cols];
        for (int c = 0; c < cols; c++) {
            topes[c] = topSolido[c] == MIN_SENTINELA ? MIN_SENTINELA : topSolido[c] + 1;
        }
        return topes;
    }

    /** Lote DFCL con reintento mientras el programa compila (primera vez). (o_-) */
    private static double[] evaluar(DensityFunction df, int[] xs, int[] ys, int[] zs) {
        if (!OrganelliumCoralRuidosGpu.disponible()) {
            return null;
        }
        for (int i = 0; i < 240; i++) {
            double[] v = OrganelliumCoralRuidosGpu.densidadDirecta(df, xs, ys, zs);
            if (v != null) {
                return v;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }
}
