// [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): catalogo de estados "cubo" para el mesher de GPU.
//
// POR QUE: la malla del terreno se producia en CPU (`BuildTask.compile` -> modelos, AO, luz, UV,
// color). El mesher de GPU (`terrain_build.csh`) necesita, por estado de bloque, el contrato de sus
// 6 caras (UV ya en el atlas, tinte, shade, color, banderas de luz/oclusion). Eso NO se puede
// deducir por bloque en el shader: se construye UNA vez aqui desde los `BakedModel` y se sube como
// tabla de descriptores. Solo entran estados de cubo completo con modelo estandar; cualquier otro
// (planta, escalera, liquido, BE, CTM, Polytone, offset...) deja `esCubo=0` y la seccion que lo
// contenga sigue por el mesher de CPU. (o_-)
//
// VARIANTES PESADAS: en 1.21.1 vanilla muchos cubos (stone, dirt, ...) son `WeightedBakedModel`
// con 2-4 variantes de textura (giros/espejos) que se eligen con `RandomSource(seed = getSeed(pos))`.
// El catalogo guarda un descriptor por variante y el extractor elige la variante de cada bloque
// (misma cuenta `WeightedRandom.getWeightedItem`, con el `RandomSource` real) para que la GPU pinte
// exactamente el mismo giro que pintaria la CPU. (o_-)
//
// Formato GPU (`tablaGpu`):
//   uints [0 .. nEstados-1]      mapa[estado] = baseDesc (0..23) | nVariantes<<24 (24..31)
//   uints [descBase .. +nDesc*64) descriptores de 64 uints cada uno (base = indice*64):
//     u[0] cabecera:
//          0 cubo | 1 useAO | 2 occludesFull | 3 em | 4 op | 5 fo | 6 fc | 7 aire
//          8..11 lu | 12..15 wave | 16..17 material | 18..20 terType | 21..26 tintedMask | 27..31 0
//     u[1] aoi (0..11) | bloqueId (12..31)
//     u[2] rostroMask (0..5) | valido (27) | usaAO del fluido (20)
//     (T7: el culling exacto por bloque viaja en la mascara de caras, no en el catalogo)
//     u[3] reservado
//     u[4 + d*10] cara d (d = ordinal de Direction: DOWN, UP, NORTH, SOUTH, WEST, EAST):
//          f0: esquinas 4x3 bits (0..11) | presente (12) | shade (13) | tinted (14)
//          f1..f4: qu|qv<<12 por vertice 0..3 (12 bits cada uno, cuantizacion de Vertice16)
//          f5: quadColor ARGB | f6: midUq (10) | midVq<<10
// El mismo contrato esta escrito en `terrain_build.csh`. (^o^)
package team.visceral.organellium.render.tamiz;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.FlowingFluid;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.WeightedBakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.common.util.TriState;
import net.minecraft.world.phys.shapes.Shapes;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.build.light.LightMode;
import net.vulkanmod.render.material.MaterialRegistry;
import net.vulkanmod.render.model.quad.QuadView;
import net.vulkanmod.render.vertex.TerrainRenderType;

import java.lang.reflect.Field;
import java.util.List;

/**
 * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): descriptor por estado/variante para el mesher de GPU.
 * Lo leen el extractor (CPU) y el compute `terrain_build.csh` (GPU). (o_-)
 */
public final class CatalogoCubos {

    public static final int UINTS_ESTADO = 88;
    public static final int BYTES_ESTADO = UINTS_ESTADO * 4;
    public static final int CARA_UNTS = 10;
    public static final int CARA_BASE = 4;

    /** Bits de la cabecera u[0]. */
    public static final int B_CUBO = 1;
    public static final int B_USEAO = 1 << 1;
    public static final int B_EM = 1 << 3;
    public static final int B_OP = 1 << 4;
    public static final int B_FO = 1 << 5;
    public static final int B_FC = 1 << 6;
    public static final int B_AIRE = 1 << 7;
    public static final int SHIFT_LU = 8;
    public static final int SHIFT_WAVE = 12;
    public static final int SHIFT_MATERIAL = 16;
    public static final int SHIFT_TERTYPE = 18;
    public static final int SHIFT_TINTED = 21;

    /** Bits de u[2]. */
    public static final int B_HOJAS = 1 << 18;

    /**
     * [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): modelos NO-cubo (plantas, capas, cubos con overlay,
     * multi-cara...). Cada descriptor apunta a una lista de plantillas de quads (T_UNTS uints por
     * quad) en el pool global; los quads los instancia `terrain_build.csh` con la misma luz/AO que
     * `SmoothLightPipeline.applyNonParallelFace` / `FlatLightPipeline`. (o_-)
     */
    public static final int T_UNTS = 19;
    public static final int T_CULL_NONE = 7;
    public static final int T_TINTED = 1 << 6;
    public static final int T_SHADE = 1 << 7;
    /** Header u[0]: el estado tiene plantillas. (o_-) */
    public static final int B_PLANTILLA = 1 << 28;
    /** Header u[0]: DoublePlantBlock HALF=UPPER (altura de ola). (o_-) */
    public static final int B_UPPER = 1 << 29;
    /** u[2]: mascara de caras con forma de oclusion == bloque completo (sin exigir canOcclude). (o_-) */
    /** [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): bit de u[2] = usaAO del FLUIDO (para
     *  plantilla+fluido el AO del modelo va en la cabecera bit1 y el del liquido aqui). (o_-) */
    public static final int SHIFT_FLAO = 20;
    public static final int SHIFT_FULLS = 20;
    /** u[2]: mascara de caras con forma de oclusion vacia. (o_-) */
    public static final int SHIFT_VACIA = 26;
    /** Header u[0] bits 30..31: modo de offset por posicion (1 = XZ, 2 = XYZ). (o_-) */
    public static final int SHIFT_OFFSET = 30;
    public static final int OFF_NINGUNO = 0;
    public static final int OFF_XZ = 1;
    public static final int OFF_XYZ = 2;
    /**
     * Valido: va en el bit 27 de u[0] (libre). OJO: estuvo en el 19 y pisaba `terType` (18..20)
     * => el tipo compactado salia 3 (TRANSLUCENT) en vez de 1 (CUTOUT_MIPPED). (x_x)
     */
    public static final int B_VALIDO = 1 << 27;

    /**
     * [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): liquido puro (`RenderShape.INVISIBLE` + fluido) en
     * el bit 2 de u[0] (libre). Campos del descriptor (u[6..23]); u[6] y u[7] van en TODOS los
     * estados porque los fluidos leen los de sus vecinos. (o_-)
     */
    public static final int B_FLUIDO = 1 << 2;
    public static final int U_FL_GRUPO = 64;   // grupo de fluido (Fluid.isSame), 0 = no fluido
    public static final int U_FL_VEC = 65;     // 0 blocksMotion | 1 isSolid | 2 canOcclude | 3 ice
                                              // | 4..9 isFaceSturdy[dir]
    public static final int U_FL_ESTADO = 66;  // bit0 = FALLING
    public static final int U_FL_ALTURA = 67;  // float bits de FluidState.getOwnHeight()
    public static final int U_FL_STILL = 68;  // u0,u1,v0,v1 (float bits)
    public static final int U_FL_FLOW = 72;   // u0,u1,v0,v1
    public static final int U_FL_OVERLAY = 76;// u0,u1,v0,v1
    public static final int U_FL_SHRINK = 80; // float bits de uvShrinkRatio() del sprite still
    public static final int U_FL_FLAGS = 81;  // bit0 = tiene overlay
    /** Flag de desarrollo de fluidos en GPU (kill-switch false). (o_-) */
    public static final boolean FLUIDOS = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.mesher.gpu.fluidos", true);

    /** Bits de f0. */
    public static final int F_PRESENTE = 1 << 12;
    public static final int F_SHADE = 1 << 13;
    public static final int F_TINTED = 1 << 14;

    /** Esquinas (x | y<<1 | z<<2) de cada direccion en el orden de `FaceInfo`/`AoNeighborInfo`. */
    private static final int[][] ESQUINAS = {
            {4, 0, 1, 5},   // DOWN
            {2, 6, 7, 3},   // UP
            {3, 1, 0, 2},   // NORTH
            {6, 4, 5, 7},   // SOUTH
            {2, 0, 4, 6},   // WEST
            {7, 5, 1, 3},   // EAST
    };

    /** [DELTA] TAMIZ T5 PLANTILLAS (sonda temporal): motivos de rechazo del camino plantillas. (o_-) */
    /** [DELTA] TAMIZ T7 diag (2026-12-26): motivo fino del ultimo fallo de quadsDeModelo. (o_-) */
    private static final ThreadLocal<String> MOTIVO_Q = new ThreadLocal<>();
    private static final java.util.Map<String, String> MUESTRAS_PLANT =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Integer> MOTIVOS_PLANT =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): motivos de rechazo de fluidos. (o_-) */
    private static final java.util.Map<String, Integer> MOTIVOS_FLUIDO =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final Object CANDADO = new Object();
    private static volatile boolean construido;
    private static volatile boolean invalido;
    private static int nEstados;
    private static int[] tablaGpu;
    private static int descBaseUints;
    private static int nDescriptores;
    private static int[] baseEstado;
    private static int[] nVariantes;
    private static int[] pesos;
    private static int[] pesoTotal;
    private static boolean hayVariantes;
    private static int[] esCubo;
    private static int[] rostroMask;

    private static int[] tieneTinte;
    private static int[] material;
    private static int[] cabecera;
    private static int[] quadsCull;
    private static int[] quadsTotal;
    /** [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): TerrainRenderType ordinal del fluido por
     *  estado (-1 = sin fluido). (o_-) */
    private static int[] terFluido;

    /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): 1 si el estado liquido tiene sprite overlay. (o_-) */
    private static int[] fluidoOverlay;
    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): flags por estado para el bucle de extraccion:
     * bit 0 = cubo lleno de oclusion (`canOcclude`, forma de oclusion `Shapes.block()`, sin forma
     * dinamica): contra otro asi la cara siempre queda oculta y la CPU no llama a `caraVisible`;
     * bit 1 = el estado tiene BLOCK ENTITY. (o_-)
     */
    private static byte[] extra;
    /**
     * [DELTA] TAMIZ EXTRACCION (2026-12-27): ficha por estado = `cab` (bits bajos) + bits extra en
     * 32..35 (lleno, BE, tinte/fluido, variante>1). Un solo array para el bucle de extraccion (antes
     * leia `cab`, `tieneTinte`, `extra` y `nVar` por bloque: 4 misses de cache). Va en long[] porque
     * los bits 21..26 de `cab` son la mascara de tinte (SHIFT_TINTED=21) y no se pueden pisar. (x_x)
     */
    public static final long F_LLENO = 1L << 32;
    public static final long F_BE = 1L << 33;
    public static final long F_TINTE = 1L << 34;
    public static final long F_VAR = 1L << 35;
    private static long[] ficha;
    /** Base en uints de la tabla SIN de `Mth.sin/cos` dentro de `tablaGpu`. (o_-) */
    private static int senoBase;

    private CatalogoCubos() {
    }

    /** Flag de desarrollo del mesher de GPU. (o_-) */
    public static boolean activo() {
        return team.visceral.organellium.glue.config.OrganelliumFlags
                .getBoolean("organellium.mesher.gpu", true);
    }

    /** Se llama al recargar recursos (F3+T): el proximo extractor rehace el catalogo. (o_-) */
    public static void invalidar() {
        synchronized (CANDADO) {
            invalido = true;
            construido = false;
        }
    }

    public static boolean listo() {
        return construido && !invalido;
    }

    public static int nEstados() {
        return nEstados;
    }

    public static int[] tablaGpu() {
        return tablaGpu;
    }

    public static int descBaseUints() {
        return descBaseUints;
    }

    public static int nDescriptores() {
        return nDescriptores;
    }

    public static int[] baseEstado() {
        return baseEstado;
    }

    public static int[] nVariantes() {
        return nVariantes;
    }

    public static int[] pesos() {
        return pesos;
    }

    public static int[] pesoTotal() {
        return pesoTotal;
    }

    public static boolean hayVariantes() {
        return hayVariantes;
    }

    public static int[] esCubo() {
        return esCubo;
    }

    public static int[] rostroMask() {
        return rostroMask;
    }





    public static int[] tieneTinte() {
        return tieneTinte;
    }

    public static int[] material() {
        return material;
    }

    public static int[] cabecera() {
        return cabecera;
    }

    /** Quads plantilla por estado y directorio de culling (7 = sin cara). [id*7 + c]. (o_-) */
    public static int[] quadsCull() {
        return quadsCull;
    }

    /** Quads plantilla totales del estado (variante 0). (o_-) */
    public static int[] quadsTotal() {
        return quadsTotal;
    }

    /** Mascara de caras cuya forma de oclusion es bloque completo. (o_-) */

    /** Mascara de caras cuya forma de oclusion es vacia. (o_-) */

    /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): overlay por estado liquido. (o_-) */
    public static int[] terFluido() {
        return terFluido;
    }

    public static int[] fluidoOverlay() {
        return fluidoOverlay;
    }

    /** [DELTA] TAMIZ EXTRACCION (2026-12-27): flags extra por estado (bit0 lleno, bit1 BE). (o_-) */
    public static byte[] extra() {
        return extra;
    }

    /** [DELTA] TAMIZ EXTRACCION (2026-12-27): ficha por estado (cab + F_LLENO/F_BE/F_TINTE/F_VAR). (o_-) */
    public static long[] ficha() {
        return ficha;
    }

    /** [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): base de la tabla SIN en el SSBO de descriptores. (o_-) */
    public static int senoBaseUints() {
        return senoBase;
    }

    /** indice de estado de un BlockState en el registro (0..nEstados-1). (o_-) */
    public static int idEstado(BlockState state) {
        return Block.BLOCK_STATE_REGISTRY.getId(state);
    }

    /** Motivo por el que el mesher de GPU no aplica globalmente (null = aplica). (o_-) */
    public static String motivoGlobal() {
        if (!activo()) {
            return "flag_off";
        }
        if (net.vulkanmod.render.ctm.Ctm.isActive()) {
            return "ctm";
        }
        if (net.vulkanmod.compat.PolytoneCompat.activo()) {
            return "polytone";
        }
        if (Initializer.CONFIG.ambientOcclusion != LightMode.SMOOTH) {
            return "luz_no_smooth";
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return "sin_cliente";
        }
        if (!mc.options.ambientOcclusion().get()) {
            return "ao_off";
        }
        return null;
    }

    /**
     * Construye el catalogo si hace falta. Seguro desde varios hilos del mesher: el primero
     * construye y los demas esperan. Devuelve false si no se puede. (o_-)
     */
    public static boolean asegurar() {
        if (listo()) {
            return true;
        }
        synchronized (CANDADO) {
            if (listo()) {
                return true;
            }
            try {
                construir();
                construido = true;
                invalido = false;
                return true;
            } catch (Throwable t) {
                Initializer.LOGGER.error("[tamiz] build: no se pudo construir el catalogo de cubos", t);
                construido = false;
                return false;
            }
        }
    }

    private static int[] crecer(int[] arr, int necesario) {
        if (necesario <= arr.length) {
            return arr;
        }
        int n = Math.max(necesario, arr.length + (arr.length >> 1) + UINTS_ESTADO);
        int[] nuevo = new int[n];
        System.arraycopy(arr, 0, nuevo, 0, arr.length);
        return nuevo;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> variantesDe(BakedModel model) throws Exception {
        if (!(model instanceof WeightedBakedModel)) {
            return null;
        }
        Field campo = WeightedBakedModel.class.getDeclaredField("list");
        campo.setAccessible(true);
        return (List<Object>) campo.get(model);
    }


    private static void construir() {
        long t0 = System.nanoTime();
        MOTIVOS_PLANT.clear();
        MUESTRAS_PLANT.clear();
        Minecraft mc = Minecraft.getInstance();
        int n = Block.BLOCK_STATE_REGISTRY.size();

        int[] desc = new int[n * UINTS_ESTADO];
        int next = 0;
        int[] mapa = new int[n];
        int[] base = new int[n];
        int[] nVar = new int[n];
        int[] rostrom = new int[n];
        int[] tinte = new int[n];
        int[] mat = new int[n];
        int[] cab = new int[n];
        int[] cubo = new int[n];
        int[] pesosArr = new int[n * 4];
        int[] pesoTotalArr = new int[n];
        boolean variantes = false;
        int[] qCull = new int[n * 7];
        int[] qTotal = new int[n];
        int[] flOverlay = new int[n];
        int[] terFArr = new int[n];
        byte[] extraArr = new byte[n];
        java.util.Arrays.fill(terFArr, -1);
        int fluidos = 0;
        java.util.List<Fluid> gruposFluido = new java.util.ArrayList<>();
        int[] plantPool = new int[4096];
        int nPlant = 0;
        int[] plantDesc = new int[256];
        int[] plantRel = new int[256];
        int[] plantCnt = new int[256];
        int nPlantDesc = 0;
        int plantillas = 0;

        boolean subBloque = Initializer.CONFIG.ambientOcclusion == LightMode.SUB_BLOCK;
        boolean unicoOpaco = Initializer.CONFIG.uniqueOpaqueLayer;
        BlockGetterNulo nulo = new BlockGetterNulo();
        BlockPos cero = BlockPos.ZERO;
        int cubos = 0;
        int vistos = 0;

        // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): grupo de fluido por `Fluid.isSame` (water y
        // flowing_water comparten `getSource()`). 1..N; 0 = sin fluido. (o_-)
        java.util.function.Function<Fluid, Integer> grupoDe = f -> {
            for (int i = 0; i < gruposFluido.size(); i++) {
                if (f.isSame(gruposFluido.get(i))) {
                    return i + 1;
                }
            }
            gruposFluido.add(f);
            return gruposFluido.size();
        };

        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int id = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (id < 0 || id >= n) {
                continue;
            }
            boolean valido = true;
            boolean aire = state.isAir();
            boolean em = false;
            boolean op = false;
            boolean fo = false;
            boolean fc = false;
            int lu = 0;
            float ao = 1.0f;
            int bIdVal = BuiltInRegistries.BLOCK.getId(state.getBlock());
            bIdVal = bIdVal < 0 ? 0 : (bIdVal & 0xFFFFF);
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): vecFlags que los fluidos leen de sus
            // vecinos (blocksMotion, isSolid, canOcclude, IceBlock, isFaceSturdy[6]). (o_-)
            int vecFlags = 0;
            int grupoFluido = 0;
            boolean esFluido = false;
            boolean fluidoOk = false;
            boolean usaAOF = false;
            int terFluidoVal = -1;
            int flBits = 0;
            float flAltura = 0.0f;
            float[] flStill = null;
            float[] flFlow = null;
            float[] flOver = null;
            float flShrink = 0.0f;
            boolean flTieneOverlay = false;

            try {
                em = state.emissiveRendering(nulo, cero);
                op = subBloque ? state.canOcclude()
                        : (state.isViewBlocking(nulo, cero) && state.getLightBlock(nulo, cero) != 0);
                fo = state.isSolidRender(nulo, cero);
                fc = state.isCollisionShapeFullBlock(nulo, cero);
                lu = state.getLightEmission();
                if (lu < 0) {
                    lu = 0;
                }
                if (lu > 15) {
                    lu = 15;
                }
                ao = lu == 0 ? state.getShadeBrightness(nulo, cero) : 1.0f;
                if (state.blocksMotion()) {
                    vecFlags |= 1;
                }
                if (state.isSolid()) {
                    vecFlags |= 2;
                }
                if (state.canOcclude()) {
                    vecFlags |= 4;
                }
                if (state.hasBlockEntity()) {
                    extraArr[id] |= 2;
                }
                if (state.getBlock() instanceof IceBlock) {
                    vecFlags |= 8;
                }
                boolean occlLlena = state.getOcclusionShape(nulo, cero) == Shapes.block();
                if (occlLlena) {
                    vecFlags |= 1 << 10;
                    if (state.canOcclude() && !state.getBlock().hasDynamicShape()) {
                        extraArr[id] |= 1;
                    }
                }
                for (Direction d : Direction.values()) {
                    if (state.isFaceSturdy(nulo, cero, d)) {
                        vecFlags |= 1 << (4 + d.ordinal());
                    }
                }
            } catch (Throwable th) {
                valido = false;
            }

            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): clasifica el liquido puro (forma de render
            // INVISIBLE + FlowingFluid) y cachea alturas, sprites y overlay. (o_-)
            try {
                FluidState fst = state.getFluidState();
                if (fst != null && !fst.isEmpty()) {
                    grupoFluido = grupoDe.apply(fst.getType());
                    // [DELTA] TAMIZ T6-C HOJAS (2026-12-26): la altura del fluido se rellena para
                    // TODO estado con fluido (no solo liquido puro): `LiquidRenderer.getHeight`
                    // la pide para vecinos waterlogged (seagrass, kelp, ...). Sin esto el GPU los
                    // promediaba como 0.0 (cara de agua hundida en una esquina). (o_-)
                    flAltura = fst.getOwnHeight();
                    // [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): tambien se cachea el liquido de
                    // estados MODEL waterlogged (seagrass, glow_lichen, losas...): su descriptor
                    // de plantilla lleva ADEMAS los campos de fluido u[64..81]. (o_-)
                    if (FLUIDOS && !aire && valido
                            && (state.getRenderShape() == RenderShape.INVISIBLE
                                    || state.getRenderShape() == RenderShape.MODEL
                                    || state.getRenderShape()
                                            == RenderShape.ENTITYBLOCK_ANIMATED)
                            && fst.getType() instanceof FlowingFluid) {
                        float esperado = (float) fst.getAmount() / 9.0F;
                        if (Float.floatToRawIntBits(flAltura)
                                != Float.floatToRawIntBits(esperado)) {
                            throw new IllegalStateException("altura de fluido rara");
                        }
                        if (fst.hasProperty(FlowingFluid.FALLING)
                                && fst.getValue(FlowingFluid.FALLING)) {
                            flBits |= 1;
                        }
                        IClientFluidTypeExtensions ext = IClientFluidTypeExtensions.of(fst);
                        net.minecraft.resources.ResourceLocation tA =
                                ext.getStillTexture(fst, nulo, cero);
                        net.minecraft.resources.ResourceLocation fA =
                                ext.getFlowingTexture(fst, nulo, cero);
                        net.minecraft.resources.ResourceLocation oA =
                                ext.getOverlayTexture(fst, nulo, cero);
                        BlockPos otro = new BlockPos(137, 70, -89);
                        if (!java.util.Objects.equals(tA, ext.getStillTexture(fst, nulo, otro))
                                || !java.util.Objects.equals(fA, ext.getFlowingTexture(fst, nulo, otro))
                                || !java.util.Objects.equals(oA, ext.getOverlayTexture(fst, nulo, otro))) {
                            throw new IllegalStateException("textura por posicion");
                        }
                        if (tA == null || fA == null) {
                            throw new IllegalStateException("sin textura");
                        }
                        java.util.function.Function<net.minecraft.resources.ResourceLocation,
                                TextureAtlasSprite> atlas = Minecraft.getInstance()
                                .getTextureAtlas(InventoryMenu.BLOCK_ATLAS);
                        TextureAtlasSprite sStill = atlas.apply(tA);
                        TextureAtlasSprite sFlow = atlas.apply(fA);
                        TextureAtlasSprite sOver = oA == null ? null : atlas.apply(oA);
                        flStill = new float[]{sStill.getU0(), sStill.getU1(),
                                sStill.getV0(), sStill.getV1()};
                        flFlow = new float[]{sFlow.getU0(), sFlow.getU1(),
                                sFlow.getV0(), sFlow.getV1()};
                        if (sOver != null) {
                            flOver = new float[]{sOver.getU0(), sOver.getU1(),
                                    sOver.getV0(), sOver.getV1()};
                            flTieneOverlay = true;
                        }
                        flShrink = sStill.uvShrinkRatio();
                        TerrainRenderType ttFD = compactar(
                                TerrainRenderType.get(ItemBlockRenderTypes.getRenderLayer(fst)),
                                unicoOpaco);
                        if (ttFD == null || ttFD == TerrainRenderType.TRIPWIRE) {
                            throw new IllegalStateException("tipo de fluido");
                        }
                        terFluidoVal = ttFD.ordinal();
                        usaAOF = lu == 0 && Minecraft.useAmbientOcclusion();
                        esFluido = state.getRenderShape() == RenderShape.INVISIBLE;
                        fluidoOk = true;
                    }
                }
            } catch (Throwable th) {
                MOTIVOS_FLUIDO.merge(String.valueOf(th.getMessage()), 1, Integer::sum);
                esFluido = false;
                fluidoOk = false;
                terFluidoVal = -1;
            }

            int aoi = (int) (ao * 2048.0f);
            if (aoi < 0) {
                aoi = 0;
            }
            if (aoi > 2048) {
                aoi = 2048;
            }

            int materialId = MaterialRegistry.materialId(state) & 3;
            int wave = waveCode(state) & 0xF;
            int flags = (valido ? B_VALIDO : 0) | (aire ? B_AIRE : 0)
                    | (em ? B_EM : 0) | (op ? B_OP : 0) | (fo ? B_FO : 0) | (fc ? B_FC : 0)
                    | (lu << SHIFT_LU) | (wave << SHIFT_WAVE) | (materialId << SHIFT_MATERIAL);

            if (fluidoOk) {
                terFArr[id] = terFluidoVal;
            }
            mat[id] = materialId;
            rostrom[id] = 0;
            tinte[id] = 0;
            cab[id] = flags;
            vistos++;

            int u1 = aoi | (bIdVal << 12);
            // [DELTA] TAMIZ T7 FORMAS (2026-12-26): u[2] solo guarda rostro (0..5), valido (27) y
            // el AO del fluido (bit 20); occl/skip/hojas/full/vacia ya no los lee el compute. (o_-)
            int u2Base = valido ? B_VALIDO : 0;

            // --- Solo modelos de cubo completo, sin rasgos que el mesher de GPU no replica. (o_-)
            // [DELTA] TAMIZ T7 BLOCK ENTITIES (2026-12-26): los estados con BLOCK ENTITY entran
            // por cubo/plantilla con su modelo estatico (cueva, cofre, spawner, colmena...); el
            // renderer del BE lo recoge `BuildTask` igual que en el camino CPU. (o_-)
            boolean baseCandidato = !aire && valido
                    && state.getRenderShape() == RenderShape.MODEL
                    && (state.getFluidState().isEmpty() || fluidoOk);
            // [DELTA] TAMIZ T5 OFFSET (2026-12-26): el offset por posicion (OffsetType.XZ) ya se
            // reproduce en el compute; el camino cubo sigue exigiendolo nulo. (o_-)
            boolean candidato = baseCandidato && !state.hasOffsetFunction();
            BakedModel model = null;
            // [DELTA] TAMIZ T5 OFFSET (2026-12-26): el modelo se carga para TODO `baseCandidato`
            // (tambien los estados con offset, que van a plantillas y no al camino cubo); si no
            // hay modelo o es custom renderer no entra por ninguno de los dos. (o_-)
            if (baseCandidato) {
                model = mc.getBlockRenderer().getBlockModel(state);
                if (model == null || model.isCustomRenderer()) {
                    baseCandidato = false;
                    candidato = false;
                }
            }

            int terOrdinal = -1;
            int tintedMask = 0;
            int rostroBits = 0;
            int[] descriptoresVar = null;
            int nv = 0;
            int[] pesosVar = null;
            int totalPeso = 0;
            int useAO = 0;

            if (candidato) {
                try {
                    List<Object> lista = variantesDe(model);
                    List<BakedModel> hijos = new java.util.ArrayList<>(2);
                    List<Integer> pesosLista = new java.util.ArrayList<>(2);
                    if (lista == null) {
                        hijos.add(model);
                        pesosLista.add(1);
                    } else {
                        for (Object entry : lista) {
                            Object dato = entry.getClass().getMethod("data").invoke(entry);
                            Object peso = entry.getClass().getMethod("getWeight").invoke(entry);
                            int w = (Integer) peso.getClass().getMethod("asInt").invoke(peso);
                            if (!(dato instanceof BakedModel) || w <= 0) {
                                throw new IllegalStateException("variante rara");
                            }
                            hijos.add((BakedModel) dato);
                            pesosLista.add(w);
                        }
                    }
                    nv = hijos.size();
                    if (nv <= 0 || nv > 255) {
                        throw new IllegalStateException("n variantes " + nv);
                    }
                    RandomSource randTipos = RandomSource.create(0L);
                    ChunkRenderTypeSet rts = model.getRenderTypes(state, randTipos, ModelData.EMPTY);
                    TerrainRenderType tt = null;
                    int cuenta = 0;
                    for (RenderType rt : rts) {
                        cuenta++;
                        TerrainRenderType uno = compactar(TerrainRenderType.get(rt), unicoOpaco);
                        // [DELTA] TAMIZ T7 TRANSLUCIDO (2026-12-26): el terType TRANSLUCENT ya va
                        // a la capa B (hielo, glass...); solo TRIPWIRE sigue fuera. (o_-)
                        if (uno == TerrainRenderType.TRIPWIRE) {
                            throw new IllegalStateException("tipo no opaco");
                        }
                        if (tt == null) {
                            tt = uno;
                        } else if (tt != uno) {
                            throw new IllegalStateException("tipos mezclados");
                        }
                    }
                    if (cuenta != 1 || tt == null) {
                        throw new IllegalStateException("rts=" + cuenta);
                    }
                    terOrdinal = tt.ordinal();
                    if (model.useAmbientOcclusion(state, ModelData.EMPTY, rtUnico(rts)).isFalse()) {
                        throw new IllegalStateException("modelo sin AO");
                    }
                    ModelData md = model.getModelData(nulo, cero, state, ModelData.EMPTY);
                    if (md != null && !md.equals(ModelData.EMPTY)) {
                        throw new IllegalStateException("modeldata");
                    }
                    useAO = Minecraft.useAmbientOcclusion() && lu == 0 ? B_USEAO : 0;
                    int flagsFinal = flags | B_CUBO | useAO
                            | (terOrdinal << SHIFT_TERTYPE) | 0;
                    // cada variante se valida y se escribe en su bloque temporal de 64 uints. (o_-)
                    descriptoresVar = new int[nv * UINTS_ESTADO];
                    pesosVar = new int[nv];
                    for (int v = 0; v < nv; v++) {
                        BakedModel hijo = hijos.get(v);
                        int peso = pesosLista.get(v);
                        pesosVar[v] = peso;
                        totalPeso += peso;
                        if (hijo == null || (lista != null && hijo == model)
                                || hijo instanceof WeightedBakedModel || hijo.isCustomRenderer()) {
                            throw new IllegalStateException("hijo raro");
                        }
                        RandomSource rand = RandomSource.create(0L);
                        ChunkRenderTypeSet rtsHijo = hijo.getRenderTypes(state, rand, ModelData.EMPTY);
                        RenderType rtHijo = rtUnico(rtsHijo);
                        if (rtHijo == null) {
                            throw new IllegalStateException("hijo sin rt");
                        }
                        // el tipo del hijo tiene que compactar al mismo terType
                        if (compactar(TerrainRenderType.get(rtHijo), unicoOpaco) != tt) {
                            throw new IllegalStateException("hijo otro tipo");
                        }
                        int dst = v * UINTS_ESTADO;
                        int[] con0 = carasDeModelo(hijo, state, rtHijo, 0L, descriptoresVar, dst);
                        int[] con1 = carasDeModelo(hijo, state, rtHijo, 0x9E3779B97F4A7C15L,
                                descriptoresVar, dst);
                        if (con0 == null || con1 == null || con0.length != con1.length) {
                            throw new IllegalStateException("caras");
                        }
                        for (int i = 0; i < con0.length; i++) {
                            if (con0[i] != con1[i]) {
                                throw new IllegalStateException("modelo aleatorio");
                            }
                        }
                        int rostroV = rostroDeTabla(descriptoresVar, dst);
                        int tinteV = 0;
                        for (int d = 0; d < 6; d++) {
                            if ((descriptoresVar[dst + CARA_BASE + d * CARA_UNTS] & F_TINTED) != 0) {
                                tinteV |= 1 << d;
                            }
                        }
                        if (v == 0) {
                            rostroBits = rostroV;
                            tintedMask = tinteV;
                        } else if (rostroV != rostroBits || tinteV != tintedMask) {
                            throw new IllegalStateException("variantes con caras distintas");
                        }
                        int f0 = flagsFinal | (tintedMask << SHIFT_TINTED);
                        descriptoresVar[dst] = f0;
                        descriptoresVar[dst + 1] = u1;
                        descriptoresVar[dst + 2] = rostroV | u2Base;
                        descriptoresVar[dst + 3] = 0;
                    }
                } catch (Throwable th) {
                    candidato = false;
                }
            }

            // --- [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): modelos no-cubo (plantas, capas, cubos
            // con overlay, multi-cara...). Solo se exige forma de oclusion vacia o completa en las
            // direcciones que el modelo CULLEA (las de la lista direccional); los quads sin cullface
            // (lista null: plantas, cruces) no se culean nunca. (o_-)
            if (!candidato && baseCandidato) {
                try {
                    List<Object> listaT = variantesDe(model);
                    List<BakedModel> hijosT = new java.util.ArrayList<>(2);
                    List<Integer> pesosT = new java.util.ArrayList<>(2);
                    if (listaT == null) {
                        hijosT.add(model);
                        pesosT.add(1);
                    } else {
                        for (Object entry : listaT) {
                            Object dato = entry.getClass().getMethod("data").invoke(entry);
                            Object peso = entry.getClass().getMethod("getWeight").invoke(entry);
                            int w = (Integer) peso.getClass().getMethod("asInt").invoke(peso);
                            if (!(dato instanceof BakedModel) || w <= 0) {
                                throw new IllegalStateException("variante rara");
                            }
                            hijosT.add((BakedModel) dato);
                            pesosT.add(w);
                        }
                    }
                    int nvT = hijosT.size();
                    if (nvT <= 0 || nvT > 255) {
                        throw new IllegalStateException("n variantes");
                    }
                    RandomSource randTiposT = RandomSource.create(0L);
                    ChunkRenderTypeSet rtsT = model.getRenderTypes(state, randTiposT, ModelData.EMPTY);
                    TerrainRenderType ttT = null;
                    int cuentaRtsT = 0;
                    for (RenderType rtL : rtsT) {
                        cuentaRtsT++;
                        TerrainRenderType uno = compactar(TerrainRenderType.get(rtL), unicoOpaco);
                        // [DELTA] TAMIZ T7 TRANSLUCIDO (2026-12-26): capa B para TRANSLUCENT. (o_-)
                        if (uno == TerrainRenderType.TRIPWIRE) {
                            throw new IllegalStateException("tipo no opaco");
                        }
                        if (ttT == null) {
                            ttT = uno;
                        } else if (ttT != uno) {
                            throw new IllegalStateException("tipos mezclados");
                        }
                    }
                    if (cuentaRtsT != 1 || ttT == null) {
                        throw new IllegalStateException("rts");
                    }
                    ModelData mdT = model.getModelData(nulo, cero, state, ModelData.EMPTY);
                    if (mdT != null && !mdT.equals(ModelData.EMPTY)) {
                        throw new IllegalStateException("modeldata");
                    }
                    TriState aoT = model.useAmbientOcclusion(state, ModelData.EMPTY, rtUnico(rtsT));
                    boolean modeloAO = aoT.isDefault() ? model.useAmbientOcclusion() : aoT.isTrue();
                    boolean usaAOT = Minecraft.useAmbientOcclusion() && lu == 0 && modeloAO;
                    boolean upperT = state.hasProperty(DoublePlantBlock.HALF)
                            && state.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.UPPER;
                    int offsetModeT = OFF_NINGUNO;
                    float maxHT = 0.0f;
                    float maxVT = 0.0f;
                    boolean offsetOkT = true;
                    if (state.hasOffsetFunction()) {
                        float[] off = clasificarOffset(state, nulo);
                        if (off == null || (off[0] != OFF_XZ && off[0] != OFF_XYZ)) {
                            offsetOkT = false;
                        } else {
                            offsetModeT = (int) off[0];
                            maxHT = off[1];
                            maxVT = off[2];
                        }
                    }
                    if (!offsetOkT) {
                        throw new IllegalStateException("offset no soportado");
                    }
                    int flagsT = flags | B_PLANTILLA | (usaAOT ? B_USEAO : 0)
                            | (ttT.ordinal() << SHIFT_TERTYPE) | (upperT ? B_UPPER : 0)
                            | (offsetModeT << SHIFT_OFFSET)
                            | (fluidoOk ? B_FLUIDO : 0);

                    int[] poolT = new int[0];
                    int[] relT = new int[nvT];
                    int[] cntT = new int[nvT];
                    int[] pesosTV = new int[nvT];
                    int totalPesoT = 0;
                    int[] cuenta0 = null;
                    List<Integer> firma0 = null;
                    int tintedMaskT = 0;
                    int rostroT = 0;
                    for (int v = 0; v < nvT; v++) {
                        BakedModel hijo = hijosT.get(v);
                        pesosTV[v] = pesosT.get(v);
                        totalPesoT += pesosTV[v];
                        if (hijo == null || (listaT != null && hijo == model)
                                || hijo instanceof WeightedBakedModel || hijo.isCustomRenderer()) {
                            throw new IllegalStateException("hijo raro");
                        }
                        RandomSource randH = RandomSource.create(0L);
                        ChunkRenderTypeSet rtsH = hijo.getRenderTypes(state, randH, ModelData.EMPTY);
                        RenderType rtH = rtUnico(rtsH);
                        if (rtH == null || compactar(TerrainRenderType.get(rtH), unicoOpaco) != ttT) {
                            throw new IllegalStateException("hijo rt");
                        }
                        int[] cuentaV = new int[7];
                        List<Integer> firmaV = new java.util.ArrayList<>();
                        int[] plantV = quadsDeModelo(hijo, state, rtH, 0L, cuentaV, firmaV);
                        if (plantV == null) {
                            throw new IllegalStateException("plantilla");
                        }
                        int[] cuentaV2 = new int[7];
                        List<Integer> firmaV2 = new java.util.ArrayList<>();
                        int[] plantV2 = quadsDeModelo(hijo, state, rtH, 0x9E3779B97F4A7C15L,
                                cuentaV2, firmaV2);
                        if (plantV2 == null || !java.util.Arrays.equals(plantV, plantV2)) {
                            throw new IllegalStateException("plantilla aleatoria");
                        }
                        if (v == 0) {
                            int culled = 0;
                            for (int d = 0; d < 6; d++) {
                                if (cuentaV[d] > 0) {
                                    culled |= 1 << d;
                                }
                            }
                            // [DELTA] TAMIZ T7 FORMAS (2026-12-26): ya no se exige forma de cara
                            // llena o vacia en las direcciones culeadas: el culling exacto lo da
                            // la mascara de caras visibles por bloque que calcula la CPU
                            // (`shouldRenderFace` con `joinIsNotEmpty`). (o_-)
                            cuenta0 = cuentaV;
                            firma0 = firmaV;
                            for (int q = 0; q < firmaV.size(); q++) {
                                int f0 = firmaV.get(q);
                                int dq = f0 & 7;
                                if ((f0 & T_TINTED) != 0 && dq < 6) {
                                    tintedMaskT |= 1 << dq;
                                }
                                int cd = (f0 >> 3) & 7;
                                if (cd < 6) {
                                    rostroT |= 1 << cd;
                                }
                            }
                        } else if (!firma0.equals(firmaV) || !java.util.Arrays.equals(cuenta0, cuentaV)) {
                            throw new IllegalStateException("variantes distintas");
                        }
                        relT[v] = poolT.length;
                        cntT[v] = plantV.length / T_UNTS;
                        poolT = java.util.Arrays.copyOf(poolT, poolT.length + plantV.length);
                        System.arraycopy(plantV, 0, poolT, poolT.length - plantV.length, plantV.length);
                    }
                    // [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): el tinte por bloque es UNA
                    // ranura; si el modelo esta tintado y ademas hay agua no se puede dar a ambos
                    // (no ocurre en vanilla). (o_-)
                    if (fluidoOk && tintedMaskT != 0) {
                        throw new IllegalStateException("tinte+fluido");
                    }
                    desc = crecer(desc, (next + nvT) * UINTS_ESTADO);
                    int primerT = next;
                    int relBase = nPlant;
                    for (int v = 0; v < nvT; v++) {
                        int b = next * UINTS_ESTADO;
                        desc[b] = flagsT | (tintedMaskT << SHIFT_TINTED);
                        desc[b + 1] = u1;
                        desc[b + 2] = rostroT | u2Base
                                | ((fluidoOk && usaAOF) ? (1 << SHIFT_FLAO) : 0);
                        desc[b + 3] = 0; // se completa al ensamblar la tabla
                        desc[b + 4] = Float.floatToRawIntBits(maxHT);
                        desc[b + 5] = Float.floatToRawIntBits(maxVT);
                        for (int k = CABEZA_CERO + 2; k < UINTS_ESTADO; k++) {
                            desc[b + k] = 0;
                        }
                        desc[b + U_FL_GRUPO] = grupoFluido;
                        desc[b + U_FL_VEC] = vecFlags;
                        desc[b + U_FL_ALTURA] = Float.floatToRawIntBits(flAltura);
                        if (fluidoOk) {
                            desc[b + U_FL_ESTADO] = flBits;
                            for (int k = 0; k < 4; k++) {
                                desc[b + U_FL_STILL + k] = Float.floatToRawIntBits(flStill[k]);
                                desc[b + U_FL_FLOW + k] = Float.floatToRawIntBits(flFlow[k]);
                                if (flOver != null) {
                                    desc[b + U_FL_OVERLAY + k] =
                                            Float.floatToRawIntBits(flOver[k]);
                                }
                            }
                            desc[b + U_FL_SHRINK] = Float.floatToRawIntBits(flShrink);
                            desc[b + U_FL_FLAGS] = flTieneOverlay ? 1 : 0;
                        }
                        next++;
                        if (nPlantDesc >= plantDesc.length) {
                            plantDesc = java.util.Arrays.copyOf(plantDesc, plantDesc.length * 2);
                            plantRel = java.util.Arrays.copyOf(plantRel, plantRel.length * 2);
                            plantCnt = java.util.Arrays.copyOf(plantCnt, plantCnt.length * 2);
                        }
                        plantDesc[nPlantDesc] = primerT + v;
                        plantRel[nPlantDesc] = relBase + relT[v];
                        plantCnt[nPlantDesc] = cntT[v];
                        nPlantDesc++;
                    }
                    if (nPlant + poolT.length > plantPool.length) {
                        plantPool = java.util.Arrays.copyOf(plantPool,
                                Math.max(nPlant + poolT.length, plantPool.length * 2));
                    }
                    System.arraycopy(poolT, 0, plantPool, nPlant, poolT.length);
                    nPlant += poolT.length;
                    mapa[id] = primerT | (nvT << 24);
                    base[id] = primerT;
                    nVar[id] = nvT;
                    rostrom[id] = rostroT;
                    tinte[id] = tintedMaskT != 0 ? 1 : 0;
                    flOverlay[id] = flTieneOverlay ? 1 : 0;
                    cab[id] = flagsT | (tintedMaskT << SHIFT_TINTED);
                    qTotal[id] = cntT[0];
                    for (int c = 0; c < 7; c++) {
                        qCull[id * 7 + c] = cuenta0[c];
                    }
                    pesosArr = crecer(pesosArr, (primerT + nvT) * 4);
                    for (int v = 0; v < nvT; v++) {
                        pesosArr[primerT + v] = pesosTV[v];
                    }
                    if (pesosArr.length < next * 4) {
                        pesosArr = java.util.Arrays.copyOf(pesosArr, next * 4);
                    }
                    pesoTotalArr[id] = totalPesoT;
                    if (nvT > 1) {
                        variantes = true;
                    }
                    plantillas++;
                    continue;
                } catch (Throwable th) {
                    // no cabe en plantillas: sigue con el descriptor de banderas. (o_-)
                    String msg = String.valueOf(th.getMessage());
                    if ("plantilla".equals(msg) && MOTIVO_Q.get() != null) {
                        msg = "P:" + MOTIVO_Q.get();
                    }
                    MOTIVOS_PLANT.merge(msg, 1, Integer::sum);
                    if (msg.startsWith("P:") || "parcial".equals(msg) || msg.startsWith("tipo")
                            || msg.startsWith("rts") || msg.startsWith("plantilla")) {
                        MUESTRAS_PLANT.putIfAbsent(msg, state.toString());
                    }
                }
            }

            // [DELTA] TAMIZ T7 BLOCK ENTITIES (2026-12-26): estados sin modelo estatico
            // (RenderShape ENTITYBLOCK_ANIMATED o INVISIBLE con BLOCK ENTITY: cofre, cartel,
            // estandarte, calavera, vasija, cama...) -> plantilla VACIA (0 quads) con sus banderas
            // de luz/oclusion (+ liquido si waterlogged). El BE lo dibuja su renderer y `BuildTask`
            // lo recoge igual que en el camino CPU. (o_-)
            boolean sinModelo = !aire && valido
                    && (state.getRenderShape() == RenderShape.ENTITYBLOCK_ANIMATED
                            || (state.getRenderShape() == RenderShape.INVISIBLE
                                    && state.hasBlockEntity()));
            if (!candidato && sinModelo) {
                int terV = compactar(TerrainRenderType.SOLID, unicoOpaco).ordinal();
                int flagsV = flags | B_PLANTILLA | (terV << SHIFT_TERTYPE)
                        | (fluidoOk ? B_FLUIDO : 0);
                desc = crecer(desc, (next + 1) * UINTS_ESTADO);
                int b = next * UINTS_ESTADO;
                desc[b] = flagsV;
                desc[b + 1] = u1;
                desc[b + 2] = u2Base | ((fluidoOk && usaAOF) ? (1 << SHIFT_FLAO) : 0);
                desc[b + 3] = 0;
                for (int k = CABEZA_CERO; k < UINTS_ESTADO; k++) {
                    desc[b + k] = 0;
                }
                desc[b + U_FL_GRUPO] = grupoFluido;
                desc[b + U_FL_VEC] = vecFlags;
                desc[b + U_FL_ALTURA] = Float.floatToRawIntBits(flAltura);
                if (fluidoOk) {
                    desc[b + U_FL_ESTADO] = flBits;
                    for (int k = 0; k < 4; k++) {
                        desc[b + U_FL_STILL + k] = Float.floatToRawIntBits(flStill[k]);
                        desc[b + U_FL_FLOW + k] = Float.floatToRawIntBits(flFlow[k]);
                        if (flOver != null) {
                            desc[b + U_FL_OVERLAY + k] = Float.floatToRawIntBits(flOver[k]);
                        }
                    }
                    desc[b + U_FL_SHRINK] = Float.floatToRawIntBits(flShrink);
                    desc[b + U_FL_FLAGS] = flTieneOverlay ? 1 : 0;
                }
                mapa[id] = next | (1 << 24);
                base[id] = next;
                nVar[id] = 1;
                rostrom[id] = 0;
                tinte[id] = 0;
                flOverlay[id] = flTieneOverlay ? 1 : 0;
                cab[id] = flagsV;
                mat[id] = materialId;
                qTotal[id] = 0;
                plantillas++;
                next++;
                continue;
            }

            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): descriptor de liquido puro (u[6..23]). (o_-)
            if (esFluido) {
                try {
                    if (terFluidoVal < 0) {
                        throw new IllegalStateException("sin ter de fluido");
                    }
                    int flagsF = flags | B_FLUIDO | (usaAOF ? B_USEAO : 0)
                            | (terFluidoVal << SHIFT_TERTYPE);
                    desc = crecer(desc, (next + 1) * UINTS_ESTADO);
                    int b = next * UINTS_ESTADO;
                    desc[b] = flagsF;
                    desc[b + 1] = u1;
                    desc[b + 2] = u2Base | (usaAOF ? (1 << SHIFT_FLAO) : 0);
                    desc[b + 3] = 0;
                    for (int k = CABEZA_CERO; k < UINTS_ESTADO; k++) {
                        desc[b + k] = 0;
                    }
                    desc[b + U_FL_GRUPO] = grupoFluido;
                    desc[b + U_FL_VEC] = vecFlags;
                    desc[b + U_FL_ESTADO] = flBits;
                    desc[b + U_FL_ALTURA] = Float.floatToRawIntBits(flAltura);
                    for (int k = 0; k < 4; k++) {
                        desc[b + U_FL_STILL + k] = Float.floatToRawIntBits(flStill[k]);
                        desc[b + U_FL_FLOW + k] = Float.floatToRawIntBits(flFlow[k]);
                        if (flOver != null) {
                            desc[b + U_FL_OVERLAY + k] = Float.floatToRawIntBits(flOver[k]);
                        }
                    }
                    desc[b + U_FL_SHRINK] = Float.floatToRawIntBits(flShrink);
                    desc[b + U_FL_FLAGS] = flTieneOverlay ? 1 : 0;
                    mapa[id] = next | (1 << 24);
                    base[id] = next;
                    nVar[id] = 1;
                    cab[id] = flagsF;
                    mat[id] = materialId;
                    flOverlay[id] = flTieneOverlay ? 1 : 0;
                    fluidos++;
                    next++;
                    continue;
                } catch (Throwable th) {
                    MOTIVOS_FLUIDO.merge(String.valueOf(th.getMessage()), 1, Integer::sum);
                }
            }

            if (!candidato) {
                // descriptor unico: solo banderas (sirve de halo/luz para los vecinos). (o_-)
                desc = crecer(desc, (next + 1) * UINTS_ESTADO);
                int b = next * UINTS_ESTADO;
                desc[b] = flags;
                desc[b + 1] = u1;
                desc[b + 2] = u2Base;
                desc[b + 3] = 0;
                for (int k = CABEZA_CERO; k < UINTS_ESTADO; k++) {
                    desc[b + k] = 0;
                }
                desc[b + U_FL_GRUPO] = grupoFluido;
                desc[b + U_FL_VEC] = vecFlags;
                desc[b + U_FL_ALTURA] = Float.floatToRawIntBits(flAltura);
                mapa[id] = next | (1 << 24);
                base[id] = next;
                nVar[id] = 1;
                next++;
                continue;
            }

            desc = crecer(desc, (next + nv) * UINTS_ESTADO);
            int primerDesc = next;
            for (int v = 0; v < nv; v++) {
                int b = next * UINTS_ESTADO;
                System.arraycopy(descriptoresVar, v * UINTS_ESTADO, desc, b, UINTS_ESTADO);
                desc[b + U_FL_GRUPO] = grupoFluido;
                desc[b + U_FL_VEC] = vecFlags;
                desc[b + U_FL_ALTURA] = Float.floatToRawIntBits(flAltura);
                next++;
            }
            mapa[id] = primerDesc | (nv << 24);
            base[id] = primerDesc;
            nVar[id] = nv;
            rostrom[id] = rostroBits;
            tinte[id] = tintedMask != 0 ? 1 : 0;
            cab[id] = flags | B_CUBO | useAO | (terOrdinal << SHIFT_TERTYPE)
                    | (tintedMask << SHIFT_TINTED);
            cubo[id] = 1;
            cubos++;
            pesosArr = crecer(pesosArr, (primerDesc + nv) * 4);
            for (int v = 0; v < nv; v++) {
                pesosArr[primerDesc + v] = pesosVar[v];
            }
            int maxBase = Math.max(pesosArr.length, next + 1) * 4;
            if (pesosArr.length < next * 4) {
                pesosArr = java.util.Arrays.copyOf(pesosArr, next * 4);
            }
            pesoTotalArr[id] = totalPeso;
            if (nv > 1) {
                variantes = true;
            }
        }

        // tabla GPU: mapa[0..n-1] + descriptores[descBase..] + pool de plantillas
        int descBase = (n + 3) & ~3;
        int poolAbs = descBase + next * UINTS_ESTADO;
        // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): tabla SIN de `Mth.sin/cos` (65536 floats) al
        // final del SSBO de descriptores: el compute debe replicar la LUT, no Math.sin. (o_-)
        int senoAbs = poolAbs + nPlant;
        // + tablas ASIN/COS de Mth.atan2 (257 doubles cada una, little-endian: lo, hi). (o_-)
        int asinAbs = senoAbs + 65536;
        int[] gpu = new int[asinAbs + 1028];
        System.arraycopy(mapa, 0, gpu, 0, n);
        System.arraycopy(desc, 0, gpu, descBase, next * UINTS_ESTADO);
        if (nPlant > 0) {
            System.arraycopy(plantPool, 0, gpu, poolAbs, nPlant);
        }
        for (int i = 0; i < nPlantDesc; i++) {
            gpu[descBase + plantDesc[i] * UINTS_ESTADO + 3] =
                    (poolAbs + plantRel[i]) | (plantCnt[i] << 24);
        }
        for (int i = 0; i < 65536; i++) {
            gpu[senoAbs + i] = Float.floatToRawIntBits(
                    (float) Math.sin((double) i * Math.PI * 2.0 / 65536.0));
        }
        for (int i = 0; i < 257; i++) {
            double a = Math.asin((double) i / 256.0);
            double c = Math.cos(a);
            long ab = Double.doubleToRawLongBits(a);
            long cb = Double.doubleToRawLongBits(c);
            gpu[asinAbs + i * 2] = (int) ab;
            gpu[asinAbs + i * 2 + 1] = (int) (ab >>> 32);
            gpu[asinAbs + 514 + i * 2] = (int) cb;
            gpu[asinAbs + 514 + i * 2 + 1] = (int) (cb >>> 32);
        }

        nEstados = n;
        tablaGpu = gpu;
        descBaseUints = descBase;
        nDescriptores = next;
        baseEstado = base;
        nVariantes = nVar;
        pesos = pesosArr;
        pesoTotal = pesoTotalArr;
        hayVariantes = variantes;
        esCubo = cubo;
        rostroMask = rostrom;
        tieneTinte = tinte;
        material = mat;
        cabecera = cab;
        quadsCull = qCull;
        quadsTotal = qTotal;
        fluidoOverlay = flOverlay;
        terFluido = terFArr;
        extra = extraArr;
        long[] fichaArr = new long[n];
        for (int i = 0; i < n; i++) {
            // OJO: `cab` puede ser NEGATIVO (SHIFT_OFFSET ocupa el bit 31): extenderlo a long sin
            // mascara ponia a 1 los bits 32+ (F_LLENO/F_BE/F_TINTE/F_VAR) -> caras ocultas de mas
            // (120 secciones DIF en VERIFICAR). (x_x)
            long f = cab[i] & 0xFFFFFFFFL;
            int e = extraArr[i] & 0xFF;
            if ((e & 1) != 0) {
                f |= F_LLENO;
            }
            if ((e & 2) != 0) {
                f |= F_BE;
            }
            if (tinte[i] != 0 || (cab[i] & B_FLUIDO) != 0) {
                f |= F_TINTE;
            }
            if (nVar[i] > 1) {
                f |= F_VAR;
            }
            fichaArr[i] = f;
        }
        ficha = fichaArr;
        senoBase = senoAbs;
        Initializer.LOGGER.info(
                "[tamiz] build catalogo: estados={} cubos={} plantillas={} plantillas_quads={} fluidos={} descriptores={} variantes={} senoBase={} ms={} gpu_mb={} llenos={} be={}",
                n, cubos, plantillas, nPlant / T_UNTS, fluidos, next, variantes, senoAbs,
                (System.nanoTime() - t0) / 1_000_000L, (long) gpu.length * 4L / 1048576L,
                cuentaBits(extraArr, 1), cuentaBits(extraArr, 2));
        Initializer.LOGGER.info("[tamiz] build catalogo plantillas: motivos={} muestras={}",
                MOTIVOS_PLANT, MUESTRAS_PLANT);
        // [DELTA] TAMIZ GPU-100 (2026-12-28): peor caso de quads de un solo bloque (plantilla con
        // todas las caras + fluido). Sirve de cota para el reparto por partes y para MAX_QUADS. (^o^)
        int peorBloque = 0;
        for (int i = 0; i < n; i++) {
            int q = 0;
            if ((cab[i] & B_PLANTILLA) != 0) {
                int b7 = i * 7;
                for (int d = 0; d < 7; d++) {
                    q += qCull[b7 + d];
                }
            } else if ((cab[i] & B_CUBO) != 0) {
                q = 6;
            }
            if ((cab[i] & B_FLUIDO) != 0) {
                q += 10;
            }
            if (q > peorBloque) {
                peorBloque = q;
            }
        }
        Initializer.LOGGER.info("[tamiz] build catalogo: peor_quads_bloque={} MAX_QUADS={}",
                peorBloque, ExtraccionMalla.MAX_QUADS);
        if (FLUIDOS) {
            Initializer.LOGGER.info("[tamiz] build catalogo fluidos: motivos={}", MOTIVOS_FLUIDO);
        }

    }

    private static int cuentaBits(byte[] a, int bit) {
        int c = 0;
        for (byte b : a) {
            if ((b & bit) != 0) {
                c++;
            }
        }
        return c;
    }

    private static final int CABEZA_CERO = 4;

    private static RenderType rtUnico(ChunkRenderTypeSet rts) {
        for (RenderType rt : rts) {
            return rt;
        }
        return null;
    }

    private static TerrainRenderType compactar(TerrainRenderType t, boolean unico) {
        if (unico) {
            return switch (t) {
                case SOLID, CUTOUT, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
                case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
            };
        }
        return switch (t) {
            case SOLID, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
            case CUTOUT -> TerrainRenderType.CUTOUT;
            case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
        };
    }

    private static int waveCode(BlockState state) {
        Block block = state.getBlock();
        if (block instanceof LeavesBlock) {
            return 2;
        }
        if (block instanceof net.minecraft.world.level.block.FlowerBlock
                || block instanceof net.minecraft.world.level.block.TallGrassBlock
                || block instanceof net.minecraft.world.level.block.DoublePlantBlock
                || block instanceof net.minecraft.world.level.block.CropBlock
                || block instanceof net.minecraft.world.level.block.StemBlock
                || block instanceof net.minecraft.world.level.block.SugarCaneBlock
                || block instanceof net.minecraft.world.level.block.SweetBerryBushBlock
                || block instanceof net.minecraft.world.level.block.SaplingBlock
                || block instanceof net.minecraft.world.level.block.NetherWartBlock) {
            return 1;
        }
        if (block instanceof net.minecraft.world.level.block.BushBlock
                && !(block instanceof net.minecraft.world.level.block.MushroomBlock)) {
            return 1;
        }
        return 0;
    }

    private static boolean esCeroUno(float v) {
        return (v > -0.0001f && v < 0.0001f) || (v > 0.9999f && v < 1.0001f);
    }

    private static int cuantiza(float v, float mul, int max) {
        int q = Math.round(v * mul);
        return q < 0 ? 0 : (q > max ? max : q);
    }

    /**
     * Lee las 6 caras del modelo y escribe los descriptores en `t` (desde `base`, 64 uints). Devuelve
     * una huella de las caras escritas (para comparar semillas) o null si el modelo no es un cubo
     * completo estandar. (o_-)
     */
    private static int[] carasDeModelo(BakedModel model, BlockState state, RenderType rt, long seed,
                                       int[] t, int base) {
        RandomSource rand = RandomSource.create(0L);
        int[] huella = new int[6 * CARA_UNTS];
        for (Direction d : Direction.values()) {
            int f = base + CARA_BASE + d.ordinal() * CARA_UNTS;
            for (int k = 0; k < CARA_UNTS; k++) {
                t[f + k] = 0;
            }
            rand.setSeed(seed);
            List<BakedQuad> quads = model.getQuads(state, d, rand, ModelData.EMPTY, rt);
            if (quads.isEmpty()) {
                continue;
            }
            if (quads.size() != 1) {
                return null;
            }
            BakedQuad q = quads.get(0);
            if (q.getDirection() != d) {
                return null;
            }
            QuadView qv = (QuadView) q;
            // OJO: `QuadView.getFlags()` vale 0 en estos quads (el mixin de `BakedQuadM` no cubre el
            // constructor de 6 args que usa `FaceBakery` en 1.21.1), asi que la CPU los ilumina por
            // la rama no-paralela: con vertices en las esquinas exactas del cubo esa rama pesa 1 en
            // UNA esquina y 0 en las demas => MISMO resultado que la cara alineada. Por eso aqui no
            // se mira `IS_ALIGNED`: la comprobacion fuerte es geometrica. (x_x)
            int[] esquinas = new int[4];
            long crudo = 0;
            for (int k = 0; k < 4; k++) {
                float x = qv.getX(k);
                float y = qv.getY(k);
                float z = qv.getZ(k);
                if (!esCeroUno(x) || !esCeroUno(y) || !esCeroUno(z)) {
                    return null;
                }
                int c = (x > 0.5f ? 1 : 0) | (y > 0.5f ? 2 : 0) | (z > 0.5f ? 4 : 0);
                if ((crudo & (1L << c)) != 0) {
                    return null;
                }
                crudo |= 1L << c;
                esquinas[k] = c;
            }
            if (!mismasEsquinas(esquinas, ESQUINAS[d.ordinal()])) {
                return null;
            }
            int tintIdx = q.getTintIndex();
            if (tintIdx != -1 && tintIdx != 0) {
                return null;
            }
            int color = qv.getColor(0);
            for (int k = 1; k < 4; k++) {
                if (qv.getColor(k) != color) {
                    return null;
                }
            }
            int f0 = esquinas[0] | (esquinas[1] << 3) | (esquinas[2] << 6) | (esquinas[3] << 9)
                    | F_PRESENTE | (q.isShade() ? F_SHADE : 0) | (tintIdx == 0 ? F_TINTED : 0);
            float minU = qv.getU(0), maxU = minU, minV = qv.getV(0), maxV = minV;
            int[] uvs = new int[4];
            for (int k = 0; k < 4; k++) {
                float u = qv.getU(k);
                float v = qv.getV(k);
                minU = Math.min(minU, u);
                maxU = Math.max(maxU, u);
                minV = Math.min(minV, v);
                maxV = Math.max(maxV, v);
                int qu = cuantiza(u, 4095.0f, 4095);
                int qvq = cuantiza(v, 4095.0f, 4095);
                uvs[k] = qu | (qvq << 12);
            }
            int qmu = cuantiza((minU + maxU) * 0.5f, 1023.0f, 1023);
            int qmv = cuantiza((minV + maxV) * 0.5f, 1023.0f, 1023);

            t[f] = f0;
            t[f + 1] = uvs[0];
            t[f + 2] = uvs[1];
            t[f + 3] = uvs[2];
            t[f + 4] = uvs[3];
            t[f + 5] = color;
            t[f + 6] = qmu | (qmv << 10);
            for (int k = 0; k < CARA_UNTS; k++) {
                huella[d.ordinal() * CARA_UNTS + k] = t[f + k];
            }
        }
        // quads sin cara (cullface null): un cubo no los tiene. (o_-)
        rand.setSeed(seed);
        if (!model.getQuads(state, null, rand, ModelData.EMPTY, rt).isEmpty()) {
            return null;
        }
        return huella;
    }

    /**
     * [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): empaqueta TODOS los quads del modelo (listas por
     * direccion = quads con cullface, y la lista null = sin culling) en plantillas de T_UNTS uints.
     * Devuelve null si el modelo no cabe en el mesher de GPU (flags de quad no nulos, tintIndex
     * distinto de -1/0, color por vertice no uniforme, coords fuera de [0,1], >64 quads). (o_-)
     */
    private static int[] quadsDeModelo(BakedModel model, BlockState state, RenderType rt, long seed,
                                       int[] cuentaCull, List<Integer> firma) {
        RandomSource rand = RandomSource.create(0L);
        int[] out = new int[64 * T_UNTS];
        int nq = 0;
        Direction[] dirs = Direction.values();
        for (int lista = 0; lista <= 6; lista++) {
            Direction d = lista < 6 ? dirs[lista] : null;
            rand.setSeed(seed);
            List<BakedQuad> quads = model.getQuads(state, d, rand, ModelData.EMPTY, rt);
            for (BakedQuad q : quads) {
                if (!(q instanceof QuadView)) {
                    MOTIVO_Q.set("noQV");
                    return null;
                }
                QuadView qv = (QuadView) q;
                if (qv.getFlags() != 0) {
                    MOTIVO_Q.set("flags=" + qv.getFlags());
                    return null;
                }
                Direction lf = q.getDirection();
                if (lf == null) {
                    MOTIVO_Q.set("lfnull");
                    return null;
                }
                int tintIdx = q.getTintIndex();
                if (tintIdx != -1 && tintIdx != 0) {
                    MOTIVO_Q.set("tint=" + tintIdx);
                    return null;
                }
                int color = qv.getColor(0);
                for (int k = 1; k < 4; k++) {
                    if (qv.getColor(k) != color) {
                        MOTIVO_Q.set("color");
                        return null;
                    }
                }
                float[] px = new float[4];
                float[] py = new float[4];
                float[] pz = new float[4];
                int[] uv = new int[4];
                float minU = qv.getU(0);
                float maxU = minU;
                float minV = qv.getV(0);
                float maxV = minV;
                for (int k = 0; k < 4; k++) {
                    float fx = qv.getX(k);
                    float fy = qv.getY(k);
                    float fz = qv.getZ(k);
                    // [DELTA] TAMIZ T7 COORD (2026-12-26): los modelos con rotacion de blockstate
                    // (rieles ascendentes, torch de pared, coral wall fan...) salen de [0,1] en
                    // una fraccion de bloque. La CPU y la GPU recortan igual al empaquetar la
                    // posicion (0..31.99) y la luz usa clamp a [0,1], asi que se admite [-1,2].
                    // (o_-)
                    if (fx < -1.0f || fx > 2.0f || fy < -1.0f || fy > 2.0f
                            || fz < -1.0f || fz > 2.0f) {
                        MOTIVO_Q.set("coord");
                        return null;
                    }
                    px[k] = fx;
                    py[k] = fy;
                    pz[k] = fz;
                    float u = qv.getU(k);
                    float v = qv.getV(k);
                    minU = Math.min(minU, u);
                    maxU = Math.max(maxU, u);
                    minV = Math.min(minV, v);
                    maxV = Math.max(maxV, v);
                    int qu = cuantiza(u, 4095.0f, 4095);
                    int qvq = cuantiza(v, 4095.0f, 4095);
                    uv[k] = qu | (qvq << 12);
                }
                if (nq >= 64) {
                    MOTIVO_Q.set("quads");
                    return null;
                }
                int qmu = cuantiza((minU + maxU) * 0.5f, 1023.0f, 1023);
                int qmv = cuantiza((minV + maxV) * 0.5f, 1023.0f, 1023);
                int cullDir = lista < 6 ? lista : T_CULL_NONE;
                int t0 = lf.ordinal() | (cullDir << 3) | (tintIdx == 0 ? T_TINTED : 0)
                        | (q.isShade() ? T_SHADE : 0);
                int b = nq * T_UNTS;
                out[b] = t0;
                out[b + 1] = color;
                out[b + 2] = qmu | (qmv << 10);
                for (int k = 0; k < 4; k++) {
                    int pb = b + 3 + k * 3;
                    out[pb] = Float.floatToRawIntBits(px[k]);
                    out[pb + 1] = Float.floatToRawIntBits(py[k]);
                    out[pb + 2] = Float.floatToRawIntBits(pz[k]);
                }
                out[b + 15] = uv[0];
                out[b + 16] = uv[1];
                out[b + 17] = uv[2];
                out[b + 18] = uv[3];
                firma.add(t0);
                cuentaCull[cullDir == T_CULL_NONE ? 6 : cullDir]++;
                nq++;
            }
        }
        return java.util.Arrays.copyOf(out, nq * T_UNTS);
    }

    /**
     * [DELTA] TAMIZ T5 OFFSET (2026-12-26): clasifica la funcion de offset por posicion de un
     * estado probando `state.getOffset` en posiciones sinteticas contra la formula de
     * `BlockBehaviour.Properties.offsetType` (XZ/XYZ). Devuelve {modo, maxH, maxV} o null si no
     * se reconoce (mod 0 = sin offset). Cualquier otra funcion de offset se rechaza. (o_-)
     */
    private static float[] clasificarOffset(BlockState state, BlockGetterNulo nulo) {
        if (!state.hasOffsetFunction()) {
            return new float[]{OFF_NINGUNO, 0.0f, 0.0f};
        }
        // [DELTA] TAMIZ T5 OFFSET (2026-12-26): `getMaxHorizontalOffset`/`getMaxVerticalOffset`
        // son protected en `BlockBehaviour`, asi que las alturas maximas efectivas se DEDUCEN del
        // propio offset: se sondean 256 posiciones, se cubren los 16 nibbles de x, z (y el de y
        // para XYZ), el mayor |offset| horizontal es min(maxH, 0.25) y `maxV` sale de la primera
        // muestra con nibble de y != 15 (la formula Y es `(n/15 - 1) * maxV`). Luego se valida la
        // formula exacta (XZ o XYZ) en TODAS las muestras. (o_-)
        final float TOPE = 0.25f;
        double[] offX = new double[256];
        double[] offZ = new double[256];
        double[] offY = new double[256];
        int[] nx = new int[256];
        int[] ny = new int[256];
        int[] nz = new int[256];
        int vistosX = 0;
        int vistosY = 0;
        int vistosZ = 0;
        double maxObs = 0.0;
        boolean yCero = true;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 16; i++) {
            for (int j = 0; j < 16; j++) {
                int k = i * 16 + j;
                pos.set(i * 37 - 300, 0, j * 53 - 400);
                Vec3 off;
                try {
                    off = state.getOffset(nulo, pos);
                } catch (Throwable th) {
                    return null;
                }
                long seed = Mth.getSeed(pos.getX(), 0, pos.getZ());
                nx[k] = (int) (seed & 15L);
                ny[k] = (int) (seed >> 4 & 15L);
                nz[k] = (int) (seed >> 8 & 15L);
                vistosX |= 1 << nx[k];
                vistosY |= 1 << ny[k];
                vistosZ |= 1 << nz[k];
                offX[k] = off.x;
                offZ[k] = off.z;
                offY[k] = off.y;
                if (off.y != 0.0) {
                    yCero = false;
                }
                maxObs = Math.max(maxObs, Math.max(Math.abs(off.x), Math.abs(off.z)));
            }
        }
        if (vistosX != 0xFFFF || vistosZ != 0xFFFF) {
            return null;
        }
        double maxH = Math.min((double) TOPE, maxObs);
        for (int k = 0; k < 256; k++) {
            double ex = Mth.clamp(lutOffset(nx[k]), -maxH, maxH);
            double ez = Mth.clamp(lutOffset(nz[k]), -maxH, maxH);
            if (Double.compare(offX[k], ex) != 0 || Double.compare(offZ[k], ez) != 0) {
                return null;
            }
        }
        if (yCero) {
            return new float[]{OFF_XZ, (float) maxH, 0.0f};
        }
        if (vistosY != 0xFFFF) {
            return null;
        }
        float maxV = -1.0f;
        for (int k = 0; k < 256; k++) {
            if (ny[k] != 15) {
                maxV = (float) (offY[k] / lutOffsetY(ny[k]));
                break;
            }
        }
        if (maxV < 0.0f || maxV > 1.0f) {
            return null;
        }
        for (int k = 0; k < 256; k++) {
            double ey = lutOffsetY(ny[k]) * (double) maxV;
            if (Double.compare(offY[k], ey) != 0) {
                return null;
            }
        }
        return new float[]{OFF_XYZ, (float) maxH, maxV};
    }

    /** Formula base del jitter XZ de `BlockBehaviour.Properties.offsetType`. (o_-) */
    private static double lutOffset(int n) {
        return ((double) ((float) n / 15.0F) - 0.5) * 0.5;
    }

    /** Formula base del jitter vertical de `OffsetType.XYZ` (`(n/15 - 1)`). (o_-) */
    private static double lutOffsetY(int n) {
        return (double) ((float) n / 15.0F) - 1.0;
    }

    private static boolean mismasEsquinas(int[] a, int[] b) {
        boolean[] vistos = new boolean[8];
        for (int i = 0; i < 4; i++) {
            boolean ok = false;
            for (int j = 0; j < 4; j++) {
                if (a[i] == b[j] && !vistos[b[j]]) {
                    vistos[b[j]] = true;
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static int rostroDeTabla(int[] t, int base) {
        int m = 0;
        for (int d = 0; d < 6; d++) {
            if ((t[base + CARA_BASE + d * CARA_UNTS] & F_PRESENTE) != 0) {
                m |= 1 << d;
            }
        }
        return m;
    }

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): `BlockGetter` nulo para evaluar banderas de estado
     * sin mundo. Si un estado necesita mundo lanza y el catalogo lo marca `valido=0` -> las
     * secciones que lo toquen (aunque sea de halo) van por CPU. (o_-)
     */
    private static final class BlockGetterNulo implements net.minecraft.world.level.BlockAndTintGetter {
        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            throw new UnsupportedOperationException("catalogo sin mundo");
        }

        @Override
        public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) {
            throw new UnsupportedOperationException("catalogo sin mundo");
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinBuildHeight() {
            return -64;
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            if (!shade) {
                return 1.0f;
            }
            return switch (direction) {
                case DOWN -> 0.5f;
                case UP -> 1.0f;
                case NORTH, SOUTH -> 0.8f;
                case WEST, EAST -> 0.6f;
            };
        }

        @Override
        public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
            throw new UnsupportedOperationException("catalogo sin mundo");
        }

        @Override
        public int getBlockTint(BlockPos pos, net.minecraft.world.level.ColorResolver resolver) {
            throw new UnsupportedOperationException("catalogo sin mundo");
        }
    }
}
