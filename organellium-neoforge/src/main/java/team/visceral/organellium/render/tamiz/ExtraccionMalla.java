// [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): extraccion de una seccion "solo cubos" para el mesher
// de GPU. Es lo que sustituye al mesher de CPU en las secciones elegibles: copia la rejilla 18x18x18
// de estados + luz (nibbles crudos de vanilla), el tinte por bloque y la variante de modelo pesado
// (giros/espejos de textura de 1.21.1) de la seccion propia. El resto (AO, luz suave, UV, color,
// emision de quads) lo hace el compute `terrain_build.csh`. (o_-)
//
// [DELTA] TAMIZ T7 FORMAS (2026-12-26): ya no se exige "solo cubos": plantas, formas parciales
// (losas, escaleras, vallas, muros, puertas...), liquidos, waterlogged (plantilla+fluido) y
// modelos TRANSLUCENT entran por plantilla/cubo; el culling de cada cara lo decide una mascara
// exacta calculada aqui con `BlockRenderer.shouldRenderFace` (y `LiquidRenderer.mascaraCarasFluido`
// para los liquidos). Los BLOCK ENTITY no caen a CPU (solo se apunta su renderer). Solo los
// estados de halo sin descriptor valido o un catalogo no listo caen a CPU; si una seccion supera
// `MAX_QUADS` por capa se PARTE en varias partes (TAMIZ GPU-100, 2026-12-28) en vez de rechazarse. (^o^)
package team.visceral.organellium.render.tamiz;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.vulkanmod.render.chunk.build.LiquidRenderer;
import net.minecraft.world.level.block.state.BlockState;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.vertex.TerrainRenderType;

/**
 * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): extractor CPU de la seccion para el mesher de GPU. (o_-)
 */
public final class ExtraccionMalla {

    public static final int LADO = 18;
    public static final int CELDAS = LADO * LADO * LADO;
    public static final int BLOQUES = 16 * 16 * 16;
    /** [DELTA] TAMIZ GPU-100 (2026-12-28): tope de quads por job y capa (antes 2048; las
     *  secciones por encima se parten en varias partes, no se rechazan). (^o^) */
    public static final int MAX_QUADS = 8192;
    /**
     * [DELTA] TAMIZ GPU-100 (2026-12-28): tope por parte para el reparto. Default = MAX_QUADS;
     * `-Dorganellium.mesher.gpu.corte=N` (menor) lo fuerza para validar el camino de partes. (^o^)
     */
    static final int CORTE_MAX = Math.max(1, Math.min(MAX_QUADS, team.visceral.organellium.glue.config
            .OrganelliumFlags.getInt("organellium.mesher.gpu.corte", MAX_QUADS)));

    private ExtraccionMalla() {
    }

    /** Resultado de una extraccion valida (todavia sin pasar por la GPU). (o_-) */
    public static final class Datos {
        public final int[] cuadricula = new int[CELDAS];
        public int[] tinte;
        public int[] variante;
        public int tipo;
        public boolean hayTinte;
        public boolean reflectivo;
        public int quads;
        /** [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): capa B (TRANSLUCENT) del mismo job. (o_-) */
        public int quadsB;
        public int tipoB = -1;
        /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): quads de liquido de la seccion (sonda). (o_-) */
        public int quadsFluido;
        /** [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): bloques con plantilla+fluido. (o_-) */
        public int mixtos;
        /** [DELTA] TAMIZ T7 BLOCK ENTITIES (2026-12-26): la seccion tiene BLOCK ENTITIES. (o_-) */
        public boolean hayBe;
        /** [DELTA] TAMIZ GPU-100 (2026-12-28): pares [bInicio, bFin) en bIdx (x + 16y + 256z)
         *  cuando la seccion supera `MAX_QUADS` por capa y se emite en varias partes; null = una
         *  sola parte [0, BLOQUES). (^o^) */
        public int[] cortes;
        /** [DELTA] TAMIZ T7 FORMAS (2026-12-26): caras visibles por bloque, 4 bloques por uint
         *  (8 bits/bloque, bits 0..5 = Direction.ordinal visible segun `shouldRenderFace`). (o_-) */
        public int[] mascara;
        /** [DELTA] TAMIZ T7 FORMAS (2026-12-26): caras del liquido por bloque (8 bits/bloque:
         *  bits 0..5 cara visible, bit 6 = UP trasera). (o_-) */
        public int[] mascaraFluido;
        public net.minecraft.client.renderer.chunk.VisibilitySet visibilidad;
        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): modo VERIFICAR (CPU y GPU a la vez): vertices
        // que produjo el mesher de CPU para la misma seccion, para comparar bit a bit. (o_-)
        public byte[] cpuVerts;
        public int cpuQuads;
        public int cpuTipo = -1;
        /** [DELTA] TAMIZ T6-C HOJAS (2026-12-26): culling de hojas activo en esta extraccion. (o_-) */
        public boolean hojasCull;
        /** [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): capa TRANSLUCENT de CPU (VERIFICAR). (o_-) */
        public byte[] cpuVertsB;
        public int cpuQuadsB;
        public int cpuTipoB = -1;
        public long cpuVis;
    }

    /** [DELTA] TAMIZ T5 (sonda temporal 25-12): reparto de rechazos por bloque no-cubo. (o_-) */
    private static volatile java.util.concurrent.atomic.AtomicIntegerArray NO_CUBO_IDS;

    // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): posiciones reutilizadas por el conteo de liquidos.
    // (o_-)
    private static final ThreadLocal<BlockPos.MutableBlockPos> FL_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): numero de quads que emite `LiquidRenderer.tessellate`
     * a partir de la mascara exacta de caras (`LiquidRenderer.mascaraCarasFluido`): caras visibles
     * + cara UP trasera + doble quad lateral (o uno si hay overlay y el vecino no es solido).
     * (o_-)
     */
    private static int cuentaFluido(RenderRegion region, int wx, int wy, int wz, int mask, int id) {
        if (mask == 0) {
            return 0;
        }
        int q = Integer.bitCount(mask & 0x3F);
        if ((mask & 0x40) != 0) {
            q++;
        }
        boolean overlay = id >= 0 && CatalogoCubos.fluidoOverlay() != null
                && CatalogoCubos.fluidoOverlay()[id] != 0;
        if (!overlay) {
            // cada lado visible emite dos quads (front y back). (o_-)
            return q + 2 * Integer.bitCount(mask & 0x3C);
        }
        BlockPos.MutableBlockPos p = FL_POS.get();
        p.set(wx, wy, wz);
        for (int d = Direction.NORTH.ordinal(); d <= Direction.EAST.ordinal(); d++) {
            if ((mask & (1 << d)) == 0) {
                continue;
            }
            BlockState adj = region.getBlockStateRaw(wx + DX[d], wy + DY[d], wz + DZ[d]);
            q += adj.isSolidRender(region, p) ? 2 : 1;
        }
        return q;
    }

    private static void contarNoCubo(int id) {
        if (id < 0) {
            return;
        }
        java.util.concurrent.atomic.AtomicIntegerArray a = NO_CUBO_IDS;
        if (a == null || a.length() <= id) {
            synchronized (ExtraccionMalla.class) {
                a = NO_CUBO_IDS;
                if (a == null || a.length() <= id) {
                    int[] cab = CatalogoCubos.cabecera();
                    a = new java.util.concurrent.atomic.AtomicIntegerArray(
                            Math.max(id + 1, cab == null ? 0 : cab.length));
                    NO_CUBO_IDS = a;
                }
            }
        }
        a.incrementAndGet(id);
    }

    private static String topNoCubo() {
        java.util.concurrent.atomic.AtomicIntegerArray a = NO_CUBO_IDS;
        if (a == null) {
            return "";
        }
        int[] topId = new int[6];
        int[] topN = new int[6];
        for (int i = 0; i < a.length(); i++) {
            int v = a.get(i);
            if (v <= topN[5]) {
                continue;
            }
            for (int k = 0; k < 6; k++) {
                if (v > topN[k]) {
                    for (int j = 5; j > k; j--) {
                        topN[j] = topN[j - 1];
                        topId[j] = topId[j - 1];
                    }
                    topN[k] = v;
                    topId[k] = i;
                    break;
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 6 && topN[k] > 0; k++) {
            net.minecraft.world.level.block.state.BlockState st = null;
            try {
                st = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.byId(topId[k]);
            } catch (Throwable ignored) {
                // sin registro todavia. (o_-)
            }
            if (k > 0) {
                sb.append(' ');
            }
            sb.append(st == null ? ("id" + topId[k]) : st.toString()).append('=').append(topN[k]);
        }
        return sb.toString();
    }

    private static final java.util.concurrent.atomic.AtomicLong INTENTOS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong ACEPTADOS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong NANOS_OK =
            new java.util.concurrent.atomic.AtomicLong();
    /** [DELTA] TAMIZ GPU-100 (2026-12-28): secciones partidas y partes emitidas por el reparto. (^o^) */
    private static final java.util.concurrent.atomic.AtomicLong PARTIDAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong PARTES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong[] RECHAZOS =
            new java.util.concurrent.atomic.AtomicLong[8];

    static {
        for (int i = 0; i < RECHAZOS.length; i++) {
            RECHAZOS[i] = new java.util.concurrent.atomic.AtomicLong();
        }
    }

    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): sonda de reparto del coste de `intentar` (OFF por
     * defecto; `-Dorganellium.mesher.gpu.sondaExtraccion=true`). `p1` = pasada 1 (estados,
     * mascara de caras, liquidos), `p2` = cuadricula+luz, `tinte`, `vis` = VisGraph, `cara` =
     * solo el bucle de 6 caras de `caraVisible` (sus nanoTime por bloque sesgan ~0,1 ms). (o_-)
     */
    private static final boolean SONDA = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.mesher.gpu.sondaExtraccion", false);
    private static final java.util.concurrent.atomic.AtomicLong S_P1 = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_P2 = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_TINTE = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_VIS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_CARA = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_PRE = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_LIQ = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_VAR = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_LUZ = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_N1 = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong S_N2 = new java.util.concurrent.atomic.AtomicLong();

    private static String sonda() {
        long n1 = S_N1.get();
        long n2 = S_N2.get();
        if (!SONDA || n1 <= 0) {
            return "";
        }
        double ms1 = 1_000_000.0 * n1;
        double ms2 = 1_000_000.0 * Math.max(1L, n2);
        return String.format(java.util.Locale.ROOT,
                " sonda=[p1=%.2f(n=%d) p2=%.2f luz=%.2f tinte=%.2f vis=%.2f cara=%.2f pre=%.2f liq=%.2f var=%.2f ms/n]",
                S_P1.get() / ms1, n1, S_P2.get() / ms2, S_LUZ.get() / ms2, S_TINTE.get() / ms2,
                S_VIS.get() / ms2, S_CARA.get() / ms2, S_PRE.get() / ms2, S_LIQ.get() / ms2,
                S_VAR.get() / ms2);
    }

    /**
     * [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): resumen de aceptacion/rechazos para el log
     * periodico del mesher (intentos = rechazos; ok = secciones aceptadas). (o_-)
     */
    public static String resumen() {
        long n = INTENTOS.get();
        long ok = ACEPTADOS.get();
        long msOk = ok > 0 ? (NANOS_OK.get() / ok) / 1_000_000L : 0;
        return "intentos=" + n + " ok=" + ok + " msOk=" + msOk + " motivo=" + RECHAZOS[0].get()
                + " halo=" + RECHAZOS[1].get() + " noCubo=" + RECHAZOS[2].get()
                + " hoja=" + RECHAZOS[3].get() + " tipo=" + RECHAZOS[4].get()
                + " quads=" + RECHAZOS[5].get() + " rara=" + RECHAZOS[6].get()
                + " topNoCubo=[" + topNoCubo() + "] partidas=" + PARTIDAS.get()
                + " partes=" + PARTES.get() + " " + MesherGpu.resumenSinGpu() + sonda();
    }

    private static Datos rechazo(int i) {
        long n = INTENTOS.incrementAndGet();
        RECHAZOS[i].incrementAndGet();
        if ((n & 2047L) == 0L) {
            long ok = ACEPTADOS.get();
            net.vulkanmod.Initializer.LOGGER.info(
                    "[tamiz] build gpu: intentos={} ok={} extraccion_ms={} motivo={} halo={} noCubo={} hoja={} tipo={} quads={} rara={} | noCuboTop: {}",
                    n, ok, ok == 0 ? 0 : (NANOS_OK.get() / 1000000L) / ok, RECHAZOS[0].get(),
                    RECHAZOS[1].get(), RECHAZOS[2].get(), RECHAZOS[3].get(), RECHAZOS[4].get(),
                    RECHAZOS[5].get(), RECHAZOS[6].get(), topNoCubo());
        }
        return null;
    }

    /** La comprobacion de "hojas que se ocultan entre si" que aplica `BlockRenderer`. (o_-) */
    public static boolean hojasCullingActivo() {
        try {
            team.visceral.organellium.render.gui.OrganelliumOptions opts =
                    team.visceral.organellium.Organellium.options();
            boolean fast = false;
            boolean optIn = false;
            if (opts != null) {
                fast = opts.quality.leavesQuality
                        == team.visceral.organellium.render.gui.OrganelliumOptions.GraphicsQuality.FAST
                        || (opts.quality.leavesQuality
                                == team.visceral.organellium.render.gui.OrganelliumOptions.GraphicsQuality.DEFAULT
                                && Minecraft.getInstance().options.graphicsMode().get()
                                == net.minecraft.client.GraphicsStatus.FAST);
                optIn = opts.quality.leavesCulling;
            }
            return fast || optIn;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Variante pesada del bloque (giros/espejos de textura), con la MISMA cuenta que
     * `WeightedBakedModel.getQuads`: `abs((int) rnd.nextLong()) % totalWeight` y reparto por pesos.
     * Devuelve -1 si no encaja ninguna (la seccion va a CPU). (o_-)
     */
    private static int elegirVariante(BlockState state, BlockPos pos, int id, int[] pesos, int[] total,
                                      int[] base, int[] nVar) {
        // [DELTA] TAMIZ EXTRACCION (2026-12-27): replica exacta de `RandomSource.create(0)` +
        // `setSeed(state.getSeed(pos))` + `nextLong()` de vanilla (`LegacyRandomSource` /
        // `BitRandomSource`): LCG de 48 bits (mult 25214903917, inc 11), `next(32) = (int)(s >>> 16)`
        // con el estado NUEVO, y `nextLong = (long)next(32)<<32 + next(32)`. Sin el objeto ni el
        // ThreadLocal del RandomSource. (o_-)
        long s = (state.getSeed(pos) ^ 25214903917L) & 281474976710655L;
        s = (s * 25214903917L + 11L) & 281474976710655L;
        int hi = (int) (s >>> 16);
        s = (s * 25214903917L + 11L) & 281474976710655L;
        int lo = (int) (s >>> 16);
        int k = Math.abs((int) (((long) hi << 32) + (long) lo)) % total[id];
        int b = base[id];
        int nvar = nVar[id];
        for (int i = 0; i < nvar; i++) {
            k -= pesos[b + i];
            if (k < 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): cache de `caraVisible` por (id, idVecino, direccion)
     * para estados SIN forma dinamica: `BlockStateBase.Cache` precalcula `occlusionShapes[6]`, asi
     * que la regla de vanilla no depende de la posicion. Antes era un `HashMap<ParForma,Boolean>`
     * con un `ParForma` nuevo por llamada (24.570 allocaciones por seccion) y solo cacheaba el
     * `joinIsNotEmpty`. Tabla abierta long->byte, sin allocar por consulta. (o_-)
     */
    private static final class CacheCaras {
        static final int TAM = 16384;
        final long[] claves = new long[TAM];
        final byte[] vals = new byte[TAM];
        int n;

        static int slot(long k) {
            return (int) ((k * 0x9E3779B97F4A7C15L) >>> 46) & (TAM - 1);
        }

        /** 0 = no esta, 1 = visible, 2 = oculta. (o_-) */
        int buscar(long k) {
            int i = slot(k);
            while (true) {
                long c = this.claves[i];
                if (c == 0L) {
                    return 0;
                }
                if (c == k) {
                    return this.vals[i];
                }
                i = (i + 1) & (TAM - 1);
            }
        }

        void poner(long k, boolean visible) {
            if (this.n >= TAM - (TAM >> 2)) {
                java.util.Arrays.fill(this.claves, 0L);
                this.n = 0;
            }
            int i = slot(k);
            while (this.claves[i] != 0L && this.claves[i] != k) {
                i = (i + 1) & (TAM - 1);
            }
            if (this.claves[i] == 0L) {
                this.n++;
            }
            this.claves[i] = k;
            this.vals[i] = (byte) (visible ? 1 : 2);
        }
    }

    private static final Direction[] DIRS = Direction.values();
    /** [DELTA] TAMIZ EXTRACCION (2026-12-27): salto en `ids` (grid 18^3) al vecino de cada cara
     *  (mismo orden que `Direction.values()`: DOWN, UP, NORTH, SOUTH, WEST, EAST). (o_-) */
    private static final int[] DELTA_G = {-18, 18, -324, 324, -1, 1};
    private static final ThreadLocal<CacheCaras> CACHE_CARAS =
            ThreadLocal.withInitial(CacheCaras::new);
    /** [DELTA] TAMIZ EXTRACCION (2026-12-27): ids de estado de las 18^3 celdas de la seccion en
     * curso: los reutilizan la mascara de caras (id del vecino) y la pasada 2. (o_-) */
    private static final ThreadLocal<int[]> IDS = ThreadLocal.withInitial(() -> new int[CELDAS]);
    /** [DELTA] TAMIZ EXTRACCION (2026-12-27): estado y luz volcados de una vez por `RenderRegion`
     *  (antes 5832 `getBlockStateRaw` + 2 x 5832 `getBrightnessRaw`). (o_-) */
    private static final ThreadLocal<BlockState[]> ESTADOS =
            ThreadLocal.withInitial(() -> new BlockState[CELDAS]);
    private static final ThreadLocal<int[]> LUZ = ThreadLocal.withInitial(() -> new int[CELDAS]);
    // [DELTA] TAMIZ GPU-100 (2026-12-28): quads por bloque de cada capa (capa A / capa B del job)
    // para repartir en partes las secciones que superan MAX_QUADS. (^o^)
    private static final ThreadLocal<int[]> Q_A = ThreadLocal.withInitial(() -> new int[BLOQUES]);
    private static final ThreadLocal<int[]> Q_B = ThreadLocal.withInitial(() -> new int[BLOQUES]);
    private static final ThreadLocal<CacheIds> CACHE_IDS = ThreadLocal.withInitial(CacheIds::new);
    private static final ThreadLocal<BlockPos.MutableBlockPos> POS_ADJ =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): cache directa por hilo BlockState -> id. El registro
     * (`MappedRegistry.toId`, Reference2IntOpenHashMap de ~26.700 estados, ~768 KB) da un miss de
     * cache por bloque en la pasada previa; esta tabla (1024 entradas, ~12 KB) cabe en L1.
     * `refs[i] == null` = hueco vacio. (o_-)
     */
    private static final class CacheIds {
        static final int TAM = 1024;
        final BlockState[] refs = new BlockState[TAM];
        final int[] ids = new int[TAM];
        long[] ficha;
        int limite;

        /** Fija la tabla de validez vigente; si cambio el catalogo, tira la cache. (o_-) */
        void preparar(long[] ficha, int limite) {
            if (this.ficha != ficha) {
                java.util.Arrays.fill(this.refs, null);
                this.ficha = ficha;
            }
            this.limite = limite;
        }

        /** id de estado, o -1 si no esta en el catalogo o su ficha no es B_VALIDO. (o_-) */
        int id(BlockState st) {
            int i = (System.identityHashCode(st) >>> 6) & (TAM - 1);
            if (this.refs[i] == st) {
                return this.ids[i];
            }
            int id = CatalogoCubos.idEstado(st);
            if (id < 0 || id >= this.limite || (this.ficha[id] & CatalogoCubos.B_VALIDO) == 0) {
                id = -1;
            }
            this.refs[i] = st;
            this.ids[i] = id;
            return id;
        }
    }

    /**
     * [DELTA] TAMIZ T7 FORMAS (2026-12-26): port literal de `BlockRenderer.shouldRenderFace`
     * (hojas, `skipRendering`, formas de oclusion por cara y `joinIsNotEmpty(ONLY_FIRST)`), que
     * depende de la POSICION (vallas, muros, escaleras, losas...).
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): el vecino se lee con `getBlockStateRaw` y su id viene
     * de `ids`; si los dos estados tienen forma estatica se memoiza (ver `CacheCaras`). (o_-)
     */
    private static boolean caraVisible(RenderRegion region, BlockPos.MutableBlockPos pos,
            BlockState state, int id,
            int wx, int wy, int wz, int ax, int ay, int az, int idAdj, Direction d,
            boolean hojasCull, CacheCaras cache) {
        BlockState adj = region.getBlockStateRaw(ax, ay, az);
        if (hojasCull && state.getBlock() instanceof LeavesBlock
                && adj.getBlock() instanceof LeavesBlock) {
            return false;
        }
        // [DELTA] TAMIZ EXTRACCION (2026-12-27): memo SOLO si ambos ocluyen y no son dinamicos.
        // `BlockStateBase.Cache` congela `occlusionShapes[6]` en esos estados; con `canOcclude()`
        // falso `getFaceOcclusionShape` cae a `getShape(level, pos)` (glow_lichen, vides...) que
        // SI depende de la posicion: colapsarlo por id daba 16 quads DIF en la fixture T7. (x_x)
        if (!state.canOcclude() || !adj.canOcclude()
                || state.getBlock().hasDynamicShape() || adj.getBlock().hasDynamicShape()) {
            return reglaCara(region, pos, state, adj, d, wx, wy, wz);
        }
        long clave = ((long) id << 22) | ((long) idAdj << 5) | (d.ordinal() + 1);
        int v = cache.buscar(clave);
        if (v != 0) {
            return v == 1;
        }
        boolean r = reglaCara(region, pos, state, adj, d, wx, wy, wz);
        cache.poner(clave, r);
        return r;
    }

    /** Regla de vanilla para una cara, sin el atajo de hojas; `pos` se fija aqui (el bucle no lo toca). (o_-) */
    private static boolean reglaCara(RenderRegion region, BlockPos.MutableBlockPos pos,
            BlockState state, BlockState adj, Direction d, int wx, int wy, int wz) {
        if (state.skipRendering(adj, d)) {
            return false;
        }
        if (!adj.canOcclude()) {
            return true;
        }
        pos.set(wx, wy, wz);
        VoxelShape shape = state.getFaceOcclusionShape(region, pos, d);
        if (shape.isEmpty()) {
            return true;
        }
        BlockPos.MutableBlockPos pa = POS_ADJ.get();
        pa.set(wx + d.getStepX(), wy + d.getStepY(), wz + d.getStepZ());
        VoxelShape adjShape = adj.getFaceOcclusionShape(region, pa, d.getOpposite());
        if (adjShape.isEmpty()) {
            return true;
        }
        if (shape == Shapes.block() && adjShape == Shapes.block()) {
            return false;
        }
        return Shapes.joinIsNotEmpty(shape, adjShape, BooleanOp.ONLY_FIRST);
    }

    public static Datos intentar(RenderRegion region, RenderSection section) {
        if (region == null || section == null) {
            return rechazo(6);
        }
        if (CatalogoCubos.motivoGlobal() != null) {
            return rechazo(0);
        }
        if (!CatalogoCubos.asegurar()) {
            return rechazo(0);
        }
        int[] esCubo = CatalogoCubos.esCubo();
        long[] ficha = CatalogoCubos.ficha();
        int[] rostro = CatalogoCubos.rostroMask();
        boolean hayVariantes = CatalogoCubos.hayVariantes();
        int[] nVar = CatalogoCubos.nVariantes();
        int[] baseVar = CatalogoCubos.baseEstado();
        int[] pesos = CatalogoCubos.pesos();
        int[] totalPeso = CatalogoCubos.pesoTotal();
        int[] qCull = CatalogoCubos.quadsCull();
        int[] terF = CatalogoCubos.terFluido();

        long tInicio = System.nanoTime();
        int sx = section.xOffset();
        int sy = section.yOffset();
        int sz = section.zOffset();
        boolean hojasCull = hojasCullingActivo();
        int[] variante = hayVariantes ? new int[BLOQUES] : null;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        // --- Pasada 1: elegibilidad, tipo de capa, variante por bloque y conteo de quads. (o_-)
        // [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): los quads TRANSLUCENT (agua) van a la capa
        // B; los demas a la capa A (compacto opaco). Antes una seccion mixta se rechazaba por
        // tipo distinto y caia entera a CPU. (o_-)
        int tipo;
        int quadsOpaco = 0;
        int quadsTrans = 0;
        int quadsFluido = 0;
        int mixtos = 0;
        boolean hayBe = false;
        int tipoOpaco = -1;
        // [DELTA] TAMIZ T7 FORMAS (2026-12-26): mascara exacta de caras visibles (4 bloques por
        // uint). El compute culea cubos y plantillas con ella; antes se aproximaba con formas
        // llenas/vacias del catalogo y las formas parciales (losas, escaleras, vallas...) se
        // rechazaban enteras. (o_-)
        int[] mascara = MascaraFormas.crear();
        int[] mascaraFluido = MascaraFormas.crear();
        int[] qA = Q_A.get();
        int[] qB = Q_B.get();
        java.util.Arrays.fill(qA, 0);
        java.util.Arrays.fill(qB, 0);
        CacheCaras cacheForma = CACHE_CARAS.get();
        // [DELTA] TAMIZ EXTRACCION (2026-12-27): ids de las 18^3 celdas una sola vez: los usa la
        // mascara de caras (id del vecino) y la pasada 2 (antes hacia idEstado+getBlockStateRaw
        // otra vez sobre las 5832 celdas). Valida el halo igual que antes (rechazo 1). (o_-)
        long sPre = SONDA ? System.nanoTime() : 0L;
        int[] ids = IDS.get();
        BlockState[] estados = ESTADOS.get();
        region.volcarEstados(sx - 1, sy - 1, sz - 1, estados);
        CacheIds cacheIds = CACHE_IDS.get();
        cacheIds.preparar(ficha, esCubo.length);
        for (int celda = 0; celda < CELDAS; celda++) {
            int id = cacheIds.id(estados[celda]);
            if (id < 0) {
                return rechazo(1);
            }
            ids[celda] = id;
        }
        if (SONDA) {
            S_PRE.addAndGet(System.nanoTime() - sPre);
        }
        boolean hayTinte = false;
        for (int y = 0; y <= 15; y++) {
            for (int z = 0; z <= 15; z++) {
                for (int x = 0; x <= 15; x++) {
                    int g0 = gridIdx(x + 1, y + 1, z + 1);
                    int id = ids[g0];
                    long cf = ficha[id];
                    if ((cf & CatalogoCubos.B_AIRE) != 0) {
                        continue;
                    }
                    BlockState state = estados[g0];
                    int qaB = 0;
                    int qbB = 0;
                    if ((cf & CatalogoCubos.F_TINTE) != 0) {
                        hayTinte = true;
                    }
                    if ((cf & CatalogoCubos.F_BE) != 0) {
                        hayBe = true;
                    }
                    boolean esCuboB = (cf & CatalogoCubos.B_CUBO) != 0;
                    boolean esPlantB = (cf & CatalogoCubos.B_PLANTILLA) != 0;
                    boolean esFluidB = (cf & CatalogoCubos.B_FLUIDO) != 0;
                    if (!esCuboB && !esPlantB && !esFluidB) {
                        contarNoCubo(id);
                        return rechazo(2);
                    }
                    int ter = (int) ((cf >>> CatalogoCubos.SHIFT_TERTYPE) & 7);
                    boolean esTrans = ter == TerrainRenderType.TRANSLUCENT.ordinal();
                    // [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): un estado MODEL con fluido emite
                    // plantilla (capa de su terType) y liquido (capa de terFluido, agua=TRANSLUCENT).
                    // (o_-)
                    int terFluidoB = esFluidB ? terF[id] : -1;
                    boolean fluidoTrans = esFluidB
                            && terFluidoB == TerrainRenderType.TRANSLUCENT.ordinal();
                    if (!esTrans && (esCuboB || esPlantB)) {
                        if (tipoOpaco == -1) {
                            tipoOpaco = ter;
                        } else if (tipoOpaco != ter) {
                            return rechazo(4);
                        }
                    }
                    if (esFluidB && !fluidoTrans) {
                        if (terFluidoB < 0) {
                            return rechazo(4);
                        }
                        if (tipoOpaco == -1) {
                            tipoOpaco = terFluidoB;
                        } else if (tipoOpaco != terFluidoB) {
                            return rechazo(4);
                        }
                    }
                    if (variante != null && (cf & CatalogoCubos.F_VAR) != 0) {
                        long sVar = SONDA ? System.nanoTime() : 0L;
                        pos.set(sx + x, sy + y, sz + z);
                        int v = elegirVariante(state, pos, id, pesos, totalPeso, baseVar, nVar);
                        if (v < 0) {
                            return rechazo(6);
                        }
                        variante[localIdx(x, y, z)] = v;
                        if (SONDA) {
                            S_VAR.addAndGet(System.nanoTime() - sVar);
                        }
                    }
                    // [DELTA] TAMIZ T7 FORMAS (2026-12-26): mascara de caras visibles del bloque
                    // (solo cubos y plantillas; los fluidos siguen su propia regla). (o_-)
                    int m = 0;
                    if (esCuboB || esPlantB) {
                        long sCara = SONDA ? System.nanoTime() : 0L;
                        // [DELTA] TAMIZ EXTRACCION (2026-12-27): lleno contra lleno -> cara oculta
                        // sin tocar formas (es el grueso del subsuelo; vanilla tambien da oculta:
                        // skipRendering true -> oculta, si no caras llenas -> joinIsNotEmpty false).
                        // (o_-)
                        boolean llenoPropio = (cf & CatalogoCubos.F_LLENO) != 0;
                        for (int d = 0; d < 6; d++) {
                            int idAdj = ids[g0 + DELTA_G[d]];
                            if (llenoPropio && (ficha[idAdj] & CatalogoCubos.F_LLENO) != 0) {
                                continue;
                            }
                            if (caraVisible(region, pos, state, id, sx + x, sy + y, sz + z,
                                    sx + x + DX[d], sy + y + DY[d], sz + z + DZ[d], idAdj,
                                    DIRS[d], hojasCull, cacheForma)) {
                                m |= 1 << d;
                            }
                        }
                        if (SONDA) {
                            S_CARA.addAndGet(System.nanoTime() - sCara);
                        }
                        if (m != 0) {
                            MascaraFormas.poner(mascara, localIdx(x, y, z), m);
                        }
                    }
                    if (esCuboB) {
                        // el modelo de cubo tiene 1 quad por direccion: cuenta las visibles. (o_-)
                        int nq = Integer.bitCount(rostro[id] & m);
                        if (esTrans) {
                            qbB += nq;
                        } else {
                            qaB += nq;
                        }
                    }
                    if (esPlantB) {
                        // [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): cuenta los quads plantilla del
                        // estado que NO quedan culeados por el vecino de su cara. (o_-)
                        int base7 = id * 7;
                        int qb = qCull[base7 + 6];
                        for (int d = 0; d < 6; d++) {
                            if ((m & (1 << d)) != 0) {
                                qb += qCull[base7 + d];
                            }
                        }
                        if (esTrans) {
                            qbB += qb;
                        } else {
                            qaB += qb;
                        }
                    }
                    if (esPlantB && esFluidB) {
                        mixtos++;
                    }
                    if (esFluidB) {
                        long sLiq = SONDA ? System.nanoTime() : 0L;
                        // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): cuenta los quads del liquido
                        // (port de `LiquidRenderer.tessellate`). (o_-)
                        // [DELTA] TAMIZ T7 FORMAS (2026-12-26): la visibilidad de cada cara
                        // (incluida la oclusion por formas parciales) la decide la CPU. (o_-)
                        pos.set(sx + x, sy + y, sz + z);
                        int mf = LiquidRenderer.mascaraCarasFluido(region, pos, state);
                        MascaraFormas.poner(mascaraFluido, localIdx(x, y, z), mf);
                        int qf = cuentaFluido(region, sx + x, sy + y, sz + z, mf, id);
                        quadsFluido += qf;
                        if (fluidoTrans) {
                            qbB += qf;
                        } else {
                            qaB += qf;
                        }
                        if (SONDA) {
                            S_LIQ.addAndGet(System.nanoTime() - sLiq);
                        }
                    }
                    quadsOpaco += qaB;
                    quadsTrans += qbB;
                    if (qaB != 0 || qbB != 0) {
                        int lb = localIdx(x, y, z);
                        qA[lb] = qaB;
                        qB[lb] = qbB;
                    }
                }
            }
        }

        long tFinP1 = System.nanoTime();
        ACEPTADOS.incrementAndGet();
        NANOS_OK.addAndGet(tFinP1 - tInicio);
        if (SONDA) {
            S_P1.addAndGet(tFinP1 - tInicio);
            S_N1.incrementAndGet();
        }
        // [DELTA] TAMIZ GPU-100 (2026-12-28): SIN RECHAZO POR QUADS. Si la seccion supera
        // MAX_QUADS por capa se parte en varias partes (rangos contiguos de bIdx) que el compute
        // emite como jobs hermanos; la arena recibe un solo segmento con la suma. Solo en VERIFICAR
        // (que compara 1 job contra la CPU) o si ni asi cabe se rechaza. (^o^)
        int[] cortes = null;
        if (quadsOpaco > CORTE_MAX || quadsTrans > CORTE_MAX) {
            cortes = MesherGpu.VERIFICAR ? null : calcularCortes(qA, qB, quadsOpaco == 0, CORTE_MAX);
            if (cortes == null) {
                net.vulkanmod.Initializer.LOGGER.info(
                        "[tamiz] quads sin reparto: opaco={} trans={} corte={} verificando={}",
                        quadsOpaco, quadsTrans, CORTE_MAX, MesherGpu.VERIFICAR);
                return rechazo(5);
            }
            PARTIDAS.incrementAndGet();
            PARTES.addAndGet(cortes.length / 2);
        }
        // [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): reparto en capas. (o_-)
        int quads = quadsOpaco;
        int quadsB = 0;
        int tipoB = -1;
        if (quadsOpaco > 0) {
            tipo = tipoOpaco;
            if (quadsTrans > 0) {
                quadsB = quadsTrans;
                tipoB = TerrainRenderType.TRANSLUCENT.ordinal();
            }
        } else if (quadsTrans > 0) {
            tipo = TerrainRenderType.TRANSLUCENT.ordinal();
            quads = quadsTrans;
        } else {
            tipo = TerrainRenderType.CUTOUT_MIPPED.ordinal();
        }
        Datos datos = new Datos();
        datos.mascara = mascara;
        datos.mascaraFluido = mascaraFluido;
        datos.hojasCull = hojasCull;
        datos.quads = quads;
        datos.quadsB = quadsB;
        datos.tipoB = tipoB;
        datos.quadsFluido = quadsFluido;
        datos.mixtos = mixtos;
        datos.hayBe = hayBe;
        datos.cortes = cortes;
        if (quadsOpaco <= 0 && quadsTrans <= 0) {
            // seccion sin geometria: vacia (sin visibilidad). (o_-)
            VisGraph vacio = new VisGraph();
            datos.visibilidad = vacio.resolve();
            datos.tipo = TerrainRenderType.CUTOUT_MIPPED.ordinal();
            return datos;
        }
        datos.tipo = tipo;
        datos.variante = variante;

        // --- Pasada 2: UN recorrido sobre las 18^3 para luz+cuadricula y, en las propias,
        // tinte y visibilidad (antes eran tres bucles separados: luz, tinte y VisGraph). (o_-)
        long sP2 = SONDA ? System.nanoTime() : 0L;
        if (SONDA) {
            S_N2.incrementAndGet();
        }
        net.minecraft.client.color.block.BlockColors colores =
                hayTinte ? Minecraft.getInstance().getBlockColors() : null;
        int[] tinteDatos = hayTinte ? new int[BLOQUES] : null;
        VisGraph vis = new VisGraph();
        int[] luz = LUZ.get();
        long sLuz = SONDA ? System.nanoTime() : 0L;
        region.volcarLuz(sx - 1, sy - 1, sz - 1, luz);
        if (SONDA) {
            S_LUZ.addAndGet(System.nanoTime() - sLuz);
        }
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int wx = sx + x;
                    int wy = sy + y;
                    int wz = sz + z;
                    int celda = gridIdx(x + 1, y + 1, z + 1);
                    int id = ids[celda];
                    int vLuz = luz[celda];
                    int sky = vLuz & 0xF;
                    int block = (vLuz >>> 4) & 0xF;
                    datos.cuadricula[celda] = (id & 0xFFFFFF) | (sky << 24) | (block << 28);
                    if (x < 0 || x > 15 || y < 0 || y > 15 || z < 0 || z > 15) {
                        continue;
                    }
                    long cf = ficha[id];
                    if (hayTinte) {
                        int color = -1;
                        BlockState stInt = estados[celda];
                        if ((cf & CatalogoCubos.B_FLUIDO) != 0) {
                            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): tinte del fluido por posicion
                            // (agua = agua de bioma via extension de NeoForge). (o_-)
                            pos.set(wx, wy, wz);
                            BlockState stF = stInt;
                            FluidState fst = stF.getFluidState();
                            color = net.neoforged.neoforge.client.extensions.common
                                    .IClientFluidTypeExtensions.of(fst)
                                    .getTintColor(fst, region, pos) & 0xFFFFFF;
                        } else if ((cf & CatalogoCubos.F_TINTE) != 0 && colores != null) {
                            pos.set(wx, wy, wz);
                            color = colores.getColor(stInt,
                                    region, pos, 0);
                        }
                        tinteDatos[localIdx(x, y, z)] = color;
                    }
                    // visibilidad (mismo criterio que `BuildTask`: `isSolidRender` de los propios). (o_-)
                    if ((cf & CatalogoCubos.B_FO) != 0) {
                        pos.set(wx, wy, wz);
                        vis.setOpaque(pos);
                    }
                    if (((cf >>> CatalogoCubos.SHIFT_MATERIAL) & 3) != 0) {
                        datos.reflectivo = true;
                    }
                }
            }
        }
        datos.hayTinte = hayTinte;
        datos.tinte = tinteDatos;
        if (SONDA) {
            S_P2.addAndGet(System.nanoTime() - sP2);
        }
        datos.visibilidad = vis.resolve();
        return datos;
    }

    private static final java.util.concurrent.atomic.AtomicInteger CELDAS_LOGS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong CELDAS_DIFS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): diagnostico del modo VERIFICAR. Recalcula la
     * palabra de luz de cada una de las 18^3 celdas con el codigo REAL de CPU
     * (`ArrayLightDataCache` -> `LightDataAccess.compute`) y la compara con la que se deduce de la
     * extraccion + catalogo (lo que lee el shader). Solo se llama en VERIFICAR. (o_-)
     */
    public static void verificarCeldas(RenderRegion region, RenderSection section, Datos datos) {
        try {
            net.vulkanmod.render.chunk.build.light.data.ArrayLightDataCache cache =
                    new net.vulkanmod.render.chunk.build.light.data.ArrayLightDataCache();
            int sx = section.xOffset();
            int sy = section.yOffset();
            int sz = section.zOffset();
            cache.reset(region, sx, sy, sz);
            int[] cab = CatalogoCubos.cabecera();
            int[] tabla = CatalogoCubos.tablaGpu();
            int descBase = CatalogoCubos.descBaseUints();
            int mascara = ~(0xFF << 20); // fuera los bits de esquina (CO), que no usamos. (o_-)
            for (int y = -1; y <= 16; y++) {
                for (int z = -1; z <= 16; z++) {
                    for (int x = -1; x <= 16; x++) {
                        int wx = sx + x;
                        int wy = sy + y;
                        int wz = sz + z;
                        int word = cache.get(wx, wy, wz);
                        int celda = gridIdx(x + 1, y + 1, z + 1);
                        int v = datos.cuadricula[celda];
                        int id = v & 0xFFFFFF;
                        int sky = (v >>> 24) & 0xF;
                        int bl = (v >>> 28) & 0xF;
                        int h = cab[id];
                        boolean em = (h & CatalogoCubos.B_EM) != 0;
                        boolean op = (h & CatalogoCubos.B_OP) != 0;
                        boolean fo = (h & CatalogoCubos.B_FO) != 0;
                        boolean fc = (h & CatalogoCubos.B_FC) != 0;
                        int lu = (h >>> CatalogoCubos.SHIFT_LU) & 15;
                        int mapa = tabla[id];
                        int base = descBase + (mapa & 0xFFFFFF) * CatalogoCubos.UINTS_ESTADO;
                        int aoi = tabla[base + 1] & 0xFFF;
                        if (fo && lu == 0) {
                            bl = 0;
                            sky = 0;
                        }
                        if (lu > bl) {
                            bl = lu;
                        }
                        int esperado = (bl & 0xF) | ((sky & 0xF) << 4) | ((aoi & 0xFFF) << 8)
                                | (em ? 1 << 28 : 0) | (op ? 1 << 29 : 0) | (fo ? 1 << 30 : 0)
                                | (fc ? 1 << 31 : 0);
                        if ((word & mascara) != (esperado & mascara)) {
                            long d = CELDAS_DIFS.incrementAndGet();
                            if (CELDAS_LOGS.incrementAndGet() <= 12) {
                                net.vulkanmod.Initializer.LOGGER.info(
                                        "[tamiz] build verificar CELDA ({},{},{}) {} cpu={} (bl={} sl={} ao={} em={} op={} fo={} fc={} co={}) esperado={} (bl={} sl={} ao={} em={} op={} fo={} fc={})",
                                        wx, wy, wz, region.getBlockStateRaw(wx, wy, wz),
                                        Integer.toHexString(word), word & 0xF, (word >>> 4) & 0xF,
                                        (word >>> 8) & 0xFFF, (word >>> 28) & 1, (word >>> 29) & 1,
                                        (word >>> 30) & 1, (word >>> 31) & 1, (word >>> 20) & 0xFF,
                                        Integer.toHexString(esperado), bl, sky, aoi,
                                        em ? 1 : 0, op ? 1 : 0, fo ? 1 : 0, fc ? 1 : 0);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            net.vulkanmod.Initializer.LOGGER.info("[tamiz] build verificar CELDA error {}", t.toString());
        }
    }


    /**
     * [DELTA] TAMIZ GPU-100 (2026-12-28): reparte la seccion en rangos contiguos de bIdx con la
     * condicion de que cada capa del job quepa en `max` quads. Devuelve pares [inicio, fin) o null
     * si un solo bloque ya pasa de `max` o hacen falta mas partes que `MesherGpu.MAX_JOBS`.
     * La suma de cada capa en cada parte es <= `max` por construccion. (^o^)
     */
    static int[] calcularCortes(int[] qA, int[] qB, boolean transComoA, int max) {
        int[] tmp = new int[2 * MesherGpu.MAX_JOBS];
        int n = 0;
        int ini = 0;
        int accA = 0;
        int accB = 0;
        for (int b = 0; b < BLOQUES; b++) {
            int a = transComoA ? qB[b] : qA[b];
            int c = transComoA ? 0 : qB[b];
            if (a > max || c > max) {
                return null;
            }
            if (accA + a > max || accB + c > max) {
                if (b == ini || n + 2 > tmp.length) {
                    return null;
                }
                tmp[n++] = ini;
                tmp[n++] = b;
                ini = b;
                accA = 0;
                accB = 0;
            }
            accA += a;
            accB += c;
        }
        if (n + 2 > tmp.length) {
            return null;
        }
        tmp[n++] = ini;
        tmp[n++] = BLOQUES;
        return java.util.Arrays.copyOf(tmp, n);
    }

    public static int gridIdx(int gx, int gy, int gz) {
        return gx + LADO * (gy + LADO * gz);
    }

    public static int localIdx(int x, int y, int z) {
        return x + 16 * (y + 16 * z);
    }

    private static final int[] DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DY = {-1, 1, 0, 0, 0, 0};
    private static final int[] DZ = {0, 0, -1, 1, 0, 0};
}
