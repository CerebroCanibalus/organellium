// [DELTA] S4-decies-septies (2026-11-22) - Module: neoforge
package team.visceral.organellium.render.lighting;

import team.visceral.organellium.common.util.Backend;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineManager;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.pipeline.PipelineRegistry;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VK11;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.*;

/**
 * [DELTA] S4-decies-septies (2026-11-22) <b>EL BLOOM DE LUMINA: pase ADITIVO propio.</b>
 *
 * <p><b>POR QUE UN PASE PROPIO Y NO EL DEL VENDOR.</b> El efecto que pide el General es "bloom muy
 * suave EN LAS LUCES", y la diferencia no es cosmetica: un blur de la IMAGEN difumina tambien las
 * TEXTURAS y necesita un umbral para separar "fuente" de "superficie muy iluminada" (el aviso de
 * {@code docs/plans/light-quality.md} 2.5). La luz de LUMINA ya sabe donde esta la fuente y de que
 * color es. Ademas esa cadena, medida el 21-11, NO DIBUJA: sus pases intermedios leen una textura
 * constante (landmine 202).</p>
 *
 * <p><b>POR QUE AQUI, EN AFTER_LEVEL.</b> Los tres caminos para escribir la imagen final estan
 * cerrados por motivos distintos: {@code imageStore} exige STORAGE en el color attachment (el
 * vendor no lo pone), copiar la escena exige TRANSFER_SRC (tampoco), y tocar
 * {@code Framebuffer}/{@code SwapChain}/{@code RenderPass} hoy es editar ficheros con trabajo sin
 * commitear de otro agente. Lo que SI queda es lo que hace la niebla: un {@code PipelineDefinition}
 * propio dibujado dentro del pase que ya esta abierto. MEDIDO el 22-11 con la sonda (un gradiente
 * aditivo): el draw llega y la uv cubre la pantalla en el sentido correcto. (^o^)</p>
 *
 * <p><b>LA CADENA</b>: (1) {@code bloom_list.csh} compacta los emisores del anillo que ya esta en
 * GPU; (2) {@code bloom_splat.csh} los proyecta y suma un halo por emisor en un buffer a cuarto de
 * resolucion; (3) el pase aditivo lo suma sobre la escena. El bloom NO lee la imagen: la fuente
 * son los emisores, o sea que de dia no se enciende el cielo ni la nieve. (o_-)</p>
 *
 * <p><b>LO QUE ESTA VERSION NO HACE, y hay que decirlo</b>: no prueba la OCLUSION (un emisor
 * detras de un muro deja su halo), y la lista se corta a {@link #TOPE} emisores (un incendio
 * grande pierde los que no caben). Las dos cosas se ven en la foto y se declaran en el commit.</p>
 */
@EventBusSubscriber(modid = Organellium.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class OrganelliumBloom {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** Kill-switch. Sin flag NO se compila SPIR-V ni se dibuja nada: el frame queda identico. */
    public static final String FLAG = "organellium.bloom";
    /** Ganancia del halo (un solo sitio: aqui; el splat escribe energia cruda). */
    public static final String FLAG_GANANCIA = "organellium.bloom.ganancia";
    /**
     * Radio del NUCLEO (R) en <b>BLOQUES del mundo</b>, no en texeles.
     *
     * <p>[DELTA] S4-undecies (2026-11-22) MEDIDO con la foto de una piscina de lava: en texeles el
     * radio valia medio bloque y cada bloque de lava pintaba su propio orbe. El radio de un
     * resplandor es del mundo; el splat lo proyecta con la profundidad. (x_x)</p>
     */
    public static final String FLAG_RADIO = "organellium.bloom.radioBloques";
    /** Texeles de R por nivel de luz: el nucleo de un nivel 15 es mas ancho que el de uno de 7. */
    /** Bloques de radio que anade cada nivel de luz (un nivel 15 brilla mas ancho que uno de 7). */
    public static final String FLAG_RADIO_NIVEL = "organellium.bloom.radioNivelBloques";
    /** Alcance desde la camara, en bloques: mas lejos no aporta halo. */
    public static final String FLAG_ALCANCE = "organellium.bloom.alcance";
    /** 0 normal, 1 SONDA (gradiente), 2 ATLAS (el bloom en crudo). Instrumentos del PASE. */
    public static final String FLAG_MODO = "organellium.bloom.modo";
    /** 0 gaussiana, 1 disco duro (prueba de proyeccion), 2 nucleo+falda, 3 = LENTE
     *  (Lorentziana^2 con cola larga: el DEFAULT y el que se ve en las fotos). */
    public static final String FLAG_FORMA = "organellium.bloom.forma";
    /** 1 = invertir la Y de la proyeccion (la convencion de clip de este motor se MIDE). */
    public static final String FLAG_VOLTEAR = "organellium.bloom.voltear";

    /** Backend efectivo (mismo lector que el resto de la casa: el `-D` manda, luego el archivo). */
    private static final boolean VULKAN =
            Backend.esVulkan();

    // LOS VALORES EFECTIVOS, LEIDOS UNA VEZ: EngineAutoConfig lee el fichero ENTERO por llamada y
    // esto se consulta por frame (un readAllLines por frame no se negocia). (o_-)
    /**
     * [DELTA] S5-V3 (2026-11-23) <b>ON POR DEFECTO, CON OCLUSION POR PROFUNDIDAD.</b>
     *
     * <p>MEDIDO EN LA FOTO DEL GENERAL (23-11): con <b>3.153 emisores</b> (lava/incendio) el pase
     * aditivo pintaba halos de fuentes SUBTERRANEAS sobre el pasto, porque no sabia que hay delante
     * del pixel. Ahora el {@code bloom_splat} muestrea la profundidad del mundo por texel y descarta
     * el halo cuando la geometria esta DELANTE del emisor (ver {@code prepararProfundidad}).</p>
     *
     * <p>El DEFAULT sale del archivo del jugador (`config/organellium-light.properties`), que es lo
     * que escribe el interruptor <b>"Bloom 3D"</b> de Opciones -&gt; LUMINA. El flag de desarrollo
     * `organellium.bloom` (archivo del motor o `-D`) SIGUE MANDANDO: el arnes escribe ahi y un A/B no
     * puede depender del archivo del jugador (landmines 143 y 160). (o_-)</p>
     */
    public static final boolean ON = VULKAN && OrganelliumFlags.getBoolean(FLAG, onPorDefecto());

    private static boolean onPorDefecto() {
        try {
            return team.visceral.organellium.glue.config.LuminaConfig.bloom3dEnabled();
        } catch (Throwable t) {
            return true;               // sin archivo legible, el efecto esta medido: ON. (o_-)
        }
    }
    // GANANCIA. MEDIDO en `halos` (22-11, bloom-v2): con 0,55 el alma sumaba +0,31 de luma en el
    // centro sobre un suelo de 0,125 (2,5x el suelo) y el halo se leia como una BOLA de color, no
    // como un resplandor. 0,35 deja el pico en +0,20 y sigue viendose con la escena a oscuras.
    private static final float GANANCIA = OrganelliumFlags.getFloat(FLAG_GANANCIA, 0.35f);
    // R del NUCLEO. MEDIDO el 22-11 en `bloom-suave-gauss`: con R=9 la gaussiana cortaba en seco
    // y el halo era una BOLA de 72 px. Con la forma de lente (Lorentziana^2, corte a 3,5R) R=4,5
    // deja el nucleo en ~36 px y la cola llega a ~157 px apagandose sin borde.
    private static final float RADIO = OrganelliumFlags.getFloat(FLAG_RADIO, 1.5f);
    private static final float RADIO_NIVEL = OrganelliumFlags.getFloat(FLAG_RADIO_NIVEL, 0.07f);
    // [DELTA] S5-V3i (2026-11-23): 64 -> 192. El bloom tiene que llegar a la distancia de diseno
    // (128 bloques): con 64 el halo de una luz a 128 quedaba EXCLUIDO por construccion, que es justo
    // lo que el General pide ver. La caja mide 320, asi que 192 cubre lo que importa. (o_-)
    private static final float ALCANCE = OrganelliumFlags.getFloat(FLAG_ALCANCE, 192.0f);
    private static final int MODO = OrganelliumFlags.getInt(FLAG_MODO, 0);
    private static final int FORMA = OrganelliumFlags.getInt(FLAG_FORMA, 3);
    private static final int VOLTEAR = OrganelliumFlags.getInt(FLAG_VOLTEAR, 0);
    /**
     * LA OCLUSION ESTRICTA, el MISMO flag que usa el campo (`OrganelliumField.STRICT_OCCLUSION`).
     *
     * <p>Se lee por separado a proposito: si el bloom usara otra regla, un emisor tapado para la
     * luz podria dejar halo (o al reves) y el sistema tendria DOS verdades de oclusion. Mismo
     * flag, mismo default. (x_x)</p>
     */
    private static final boolean ESTRICTA =
            OrganelliumFlags.getBoolean("organellium.light.field.strictOcclusion", true);

    private static final String NOMBRE_ADD = "organellium_bloom_add";

    /**
     * [DELTA] S5-V3g (2026-11-23) LA OCLUSION POR PROFUNDIDAD DEL BLOOM, con kill-switch.
     *
     * <p>Sin el no se puede separar "la oclusion culea de mas" de "no hay bloom": las dos se ven
     * IGUAL (nada). Medido el 23-11: con el bloom encendido y apagado la foto salia identica pixel a
     * pixel, y el pase aditivo si dibujaba (instrumento `forma=4`). (x_x)</p>
     */
    private static final boolean OCLUSION_PROFUNDIDAD =
            OrganelliumFlags.getBoolean("organellium.bloom.oclusionProfundidad", true);
    /** Emisores que caben en la lista compacta (8 uints cada uno: rel xyz, color, nivel). */
    private static final int TOPE = 128;
    private static final int ENTRADA_UINTS = 8;
    private static final int LISTA_UINTS = 1 + TOPE * ENTRADA_UINTS;
    private static final int LISTA_BYTES = LISTA_UINTS * Integer.BYTES;
    /**
     * [DELTA] S5-V3i (2026-11-23) **LA LISTA SE CONSTRUYE EN LA CPU.**
     *
     * <p>El shader de la lista (`bloom_list.csh`) decodificaba la seccion de cada slot del anillo y
     * filtraba por camara y oclusion. MEDIDO: la CPU veia 30 emisores dentro del alcance y la GPU
     * dejaba pasar 5, con la camara y el registro correctos (biseccto: `pc.camY=252`, 32 emisores,
     * 8000 slots validos). La decodificacion del slot en GLSL no coincidia con su espejo de Java.</p>
     *
     * <p>La CPU ya tiene el dato bueno y la MISMA ley de oclusion en Java (`VoxelOcclusion`, que es
     * el espejo de la reja). Se arma aqui y la GPU solo hace el splat: un problema de indices menos,
     * y la lista es determinista. Coste: un recorrido de 8000 slots por frame (~50 us). (o_-)</p>
     */
    private static final int[] LISTA_CPU = new int[LISTA_UINTS];    private static final java.nio.ByteBuffer LISTA_STAGING =
            java.nio.ByteBuffer.allocateDirect(LISTA_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    /**
     * [DELTA] S5-V4 (2026-11-23) **LA OPACIDAD CON AUTORIDAD.**
     *
     * <p>{@link VoxelOccupancyBuffer#opacidadRel} devuelve NADA ("aire") cuando la seccion no tiene
     * dato. Para el BLOOM eso es letal: al reabrir un mundo casi toda la caja esta sin barrer, todos
     * los rayos pasan y los halos de las cuevas se pintan ENCIMA del suelo (medido en la partida del
     * General: 2.939 emisores, `enAlcance=2078`). La politica del proyecto para los shaders es la
     * contraria -"un no lo se NO deja pasar luz"- y aqui se aplica la misma: sin dato, la seccion
     * TAPA. El fallo seguro es "no hay halo", no "el halo atraviesa el muro". (x_x)</p>
     *
     * <p>El memo por seccion es lo que lo hace gratis: el DDA cruza ~25 secciones por rayo, no 150.
     * (o_-)</p>
     */
    private static final class OpacidadConAutoridad implements VoxelOcclusion.Opacidad {
        private int sx = Integer.MIN_VALUE;
        private int sy;
        private int sz;
        private boolean tapa;

        @Override
        public int opacidad(int bx, int by, int bz) {
            int cx = bx >> 4;
            int cy = by >> 4;
            int cz = bz >> 4;
            if (cx != sx || cy != sy || cz != sz) {
                sx = cx;
                sy = cy;
                sz = cz;
                int slot = VoxelOccupancyBuffer.ringSlot(cx, cy, cz);
                // [DELTA] F0 (2026-11-24): la puerta unica. Antes eran dos predicados sueltos aqui
                // y otros dos en `ValidezSlots`, que es como dos consumidores acaban discrepando. (o_-)
                tapa = !EstadoSeccion.tieneOcupacion(slot, cx, cy, cz);
            }
            return tapa ? VoxelOccupancy.OPACO : VoxelOccupancyBuffer.opacidadRel(bx, by, bz);
        }
    }

    private static final OpacidadConAutoridad GRID = new OpacidadConAutoridad();

    // [DELTA] S5-V4 (2026-11-23): el monticulo de los TOPE mas cercanos y los contadores que el
    // log publica (`lista`/`marcha`/`sinDato`): son lo que separa "no hay emisores" de "el march
    // los tira" y de "la caja no tiene dato". (o_-)
    private static final long[] CAND = new long[TOPE];
    private static int candN;
    // [DELTA] LUMINA PERF (2026-12-20): CACHE DE LA LISTA DEL BLOOM. Medido con JFR en el A/B vs
    // Sodium: `construirLista` (8.000 slots + monticulo + 128 marches) era ~0,5-0,8 ms/frame del
    // Render thread. Ahora la SELECCION y la oclusion se rehacen solo si la camara se movio >0,25 b,
    // giro >1 grado, cambio la caja o cambio un emisor/la grilla; cada frame solo se reescriben las
    // posiciones relativas de los elegidos (<= 128). (o_O)
    private static final int[] CACHE_X = new int[TOPE];
    private static final int[] CACHE_Y = new int[TOPE];
    private static final int[] CACHE_Z = new int[TOPE];
    private static final int[] CACHE_COLOR = new int[TOPE];
    private static final int[] CACHE_LEVEL = new int[TOPE];
    private static final int[] CACHE_TR = new int[TOPE];
    private static int cacheN;
    private static double cacheCamX, cacheCamY, cacheCamZ;
    private static float cacheYaw, cachePitch;
    private static long cacheEmisores = -1L;
    private static long cacheGrilla = -1L;
    private static boolean cacheValida;
    private static int ultEnAlcance;
    private static int ultMarcha;
    private static int ultSinDato;
    // [DELTA] S5-P0 (2026-11-22): DERIVADO. Era el literal 1024 ("16 x 4 x 16"): si la caja crece, el
    // bloom recorre solo las 1.024 primeras secciones y las demas no tienen halo, sin avisar. Es la
    // landmine 163 (el mismo 1024 cableado) por otra puerta. (x_x)
    private static final int SLOTS = VoxelOccupancyBuffer.SLOTS;

    private static final int PUSH_LISTA_BYTES = 36;     // 3 ints + 3 floats + float + 2 uints
    // mat4 (64) + vec2 (8) + 2 floats (8) + 3 uints (12) + float projY (4) + vec4 prof (16) = 112.
    private static final int PUSH_SPLAT_BYTES = 112;

    private static final ByteBuffer PUSH_LISTA =
            ByteBuffer.allocateDirect(PUSH_LISTA_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final ByteBuffer PUSH_SPLAT =
            ByteBuffer.allocateDirect(PUSH_SPLAT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    // [DELTA] (2026-12-17): la visibilidad por emisor pre-pase. mat4 (64) + vec4 prof (16) + uint
    // voltearY (4); std430 lo redondea al alineamiento mayor (16) => 96.
    private static final int PUSH_VIS_BYTES = 96;
    private static final ByteBuffer PUSH_VIS =
            ByteBuffer.allocateDirect(PUSH_VIS_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final float[] MVP = new float[16];
    /** P[1][1] de la proyeccion del frame (escala vertical): bloques -> texeles en el splat. (o_-) */
    private static float PROJ_Y = 1.0f;
    /** [DELTA] S5-V3: P[2][2] y P[3][2]: `dist = P32/(d + P22)` pasa el depth a BLOQUES de vista. */
    private static float PROJ_22 = -1.0f;
    private static float PROJ_32 = -1.0f;
    /** [DELTA] S5-V3d: 1 si el depth muestreado ya esta en la convencion del clip (Vulkan). */
    private static float PROJ_ZCERO = 0.0f;

    private static StorageBuffer lista;
    private static VulkanImage bloom;
    private static ComputePipeline pSplat;
    /** [DELTA] (2026-12-17): el pre-pase que mide la visibilidad del CENTRO de cada emisor. (o_-) */
    private static ComputePipeline pVis;
    private static GraphicsPipeline pAdd;
    private static int ancho;
    private static int alto;

    // ================== [DELTA] S5-V3 (2026-11-23): LA OCLUSION POR PROFUNDIDAD (⌒‿⌒) ==================
    //
    // EL DEFECTO QUE CIERRA (medido en la foto del General): el splat escribia el halo en 2D y el
    // fragmento aditivo lo SUMABA aunque entre la camara y la fuente hubiera 20 bloques de piedra.
    // Con 3.153 emisores (lava/incendio) la pantalla se llenaba de manchas y el color del terreno se
    // perdia. Ahora cada texel compara la distancia de la ESCENA (la profundidad del mundo) con la
    // del emisor: si hay geometria DELANTE, ese texel no recibe nada.
    //
    // [DELTA] S5-V3c (2026-11-23) **LA COPIA ERA INVALIDA Y NO SE NOTABA.** La primera version
    // copiaba la profundidad a una imagen propia con `vkCmdCopyImage`. Pero `SistemaProfundidad.
    // crearPublicada` la crea con `DEPTH_STENCIL_ATTACHMENT | SAMPLED`, **sin `TRANSFER_SRC`**: la
    // copia era una operacion INVALIDA y lo que leia el shader era BASURA (el test de oclusion no
    // culeaba nada, o culeaba al azar, y el halo seguia apareciendo). La profundidad SI tiene
    // `SAMPLED`, asi que ahora se MUESTREA DIRECTAMENTE: sin copia, sin 28 MB por frame y sin usage
    // inventado. El pase se cierra para poder leerla (es un ATTACHMENT) y se reabre con
    // `rebindMainTarget` (loadOp=LOAD: no borra el frame).
    private static boolean avisadoProfundidad;
    /** Se dice UNA vez que la oclusion esta viva (landmine 131: sin el valor en el log es humo). */
    private static boolean avisadoOclusion;
    /** Se dice UNA vez la matriz con la que se pasa el depth a bloques. */
    private static boolean avisadoMatriz;
    /** [DELTA] S5-V3g (2026-11-23): contador de frames para publicar la camara en regimen. */
    private static long camaraN;
    private static boolean fallo;
    private static boolean avisadoBind;
    private static boolean avisadoDraw;
    private static boolean avisadoExcepcion;

    private OrganelliumBloom() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!ON || event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.gameRenderer == null) {
            return;                       // menu o carga: no hay escena que tenido. (o_o)
        }
        long tBloom = team.visceral.organellium.render.sonda.Perfil.t();
        try {
            dibujar(event, mc);
        } catch (Throwable t) {
            if (!avisadoExcepcion) {
                avisadoExcepcion = true;
                LOGGER.error("[bloom] excepcion en la cadena del bloom: {}", t.toString());
            }
        } finally {
            team.visceral.organellium.render.sonda.Perfil.suma(
                    team.visceral.organellium.render.sonda.Perfil.BLOOM, tBloom);
        }
    }

    /**
     * Estado del device: imagenes y pipelines. Lazy (sin el flag encendido no se compila nada) y
     * REHACE el atlas si cambia el tamano (redimension de ventana).
     */
    private static boolean asegurar(int w, int h) {
        if (fallo) {
            return false;
        }
        int aw = Math.max(4, w / 4);
        int ah = Math.max(4, h / 4);
        try {
            if (bloom == null || aw != ancho || ah != alto) {
                // rgba16f: la suma de emisores puede pasar de 1 y recortar aqui seria el error del
                // `clampColor` del lightmap (landmine 130). Linear para el upsample del aditivo.
                bloom = VulkanImage.builder(aw, ah)
                        .setFormat(VK_FORMAT_R16G16B16A16_SFLOAT)
                        .setUsage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                        .setLinearFiltering(true)
                        .setClamp(true)
                        .createVulkanImage();
                ancho = aw;
                alto = ah;
                LOGGER.info("[bloom] atlas del bloom {}x{} (cuarto de resolucion de {}x{})",
                        aw, ah, w, h);
            }
            if (lista == null) {
                // GPU_MEM: el fill del contador y los atomicAdd de la lista se hacen en device.
                lista = new StorageBuffer(LISTA_BYTES, MemoryTypes.GPU_MEM);
            }
            if (pSplat == null) {
                pSplat = new ComputePipeline("basic/bloom_splat/bloom_splat",
                        new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                                // [DELTA] S5-V3 (2026-11-23): la PROFUNDIDAD de la escena (binding 2):
                                // sin ella el halo se pinta encima de lo que hay delante. (⌒‿⌒)
                                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER},
                        PUSH_SPLAT_BYTES);
            }
            if (pVis == null) {
                // [DELTA] (2026-12-17): la lista (binding 0) y la profundidad (binding 1). Un hilo
                // por emisor: mide si el CENTRO del emisor se ve y lo deja en la lista.
                pVis = new ComputePipeline("basic/bloom_vis/bloom_vis",
                        new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER},
                        PUSH_VIS_BYTES);
            }
            if (pAdd == null) {
                OrganelliumBloomUniforms.registrar();
                PipelineRegistry.register(BloomAddPipeline.class);
                pAdd = PipelineRegistry.get(BloomAddPipeline.class);
                PipelineManager manager = Renderer.getInstance().getPipelineManager();
                manager.registerPipeline(NOMBRE_ADD, pAdd);
                LOGGER.info("[bloom] cadena lista: ganancia={} radio={}b radioNivel={}b/nivel alcance={}"
                                + " modo={} forma={} voltear={} tope={} oclusionEstricta={} projY={}"
                                + " oclusionDepth=muestreo-directo",
                        GANANCIA, RADIO, RADIO_NIVEL, ALCANCE, MODO, FORMA, VOLTEAR, TOPE, ESTRICTA,
                        PROJ_Y);
            }
            return pAdd != null && pSplat != null && pVis != null && bloom != null && lista != null;
        } catch (Throwable t) {
            fallo = true;
            LOGGER.error("[bloom] no se pudo construir la cadena del bloom: {}", t.toString());
            return false;
        }
    }

    /**
     * [DELTA] S5-V3c (2026-11-23) <b>LA PROFUNDIDAD DEL MUNDO, MUESTREADA DIRECTA.</b>
     *
     * <p>La imagen publicada tiene `DEPTH_STENCIL_ATTACHMENT | SAMPLED` pero NO `TRANSFER_SRC`,
     * asi que COPIARLA es una operacion invalida (era el fallo de la v1: el shader leia basura y
     * el test de oclusion no culeaba nada). Se muestrea directamente: se cierra el pase (es un
     * ATTACHMENT, no se puede leer con el pase abierto), se pasa a DEPTH_STENCIL_READ_ONLY y se
     * devuelve a su layout en `dibujar`, antes de reabrir con `rebindMainTarget` (loadOp=LOAD).</p>
     *
     * @return la imagen a muestrear, o null si este frame no hay profundidad utilizable.
     */
    private static VulkanImage prepararProfundidad(int w, int h) {
        // [DELTA] CULLING 2.0 F6 (2026-12-20): fuente PROPIA declarada. El bloom ocluye halos
        // con la profundidad de la escena del MISMO frame a resolucion completa (swapchain);
        // la piramide de FrameDepth es reducida y del frame anterior: no sirve para el halo. (o_-)
        net.vulkanmod.render.culling.FrameDepth.usar("bloom",
                net.vulkanmod.render.culling.FrameDepth.Fuente.ESCENA_ACTUAL,
                "muestrea el depth attachment de la swapchain del frame actual; necesita "
                        + "resolucion completa y la escena viva, no la piramide reducida del frame anterior");
        SwapChain cadena = Vulkan.getSwapChain();
        VulkanImage src = cadena == null ? null : cadena.getDepthAttachment();
        if (src == null || src.width != w || src.height != h) {
            if (!avisadoProfundidad) {
                avisadoProfundidad = true;
                LOGGER.warn("[bloom] sin profundidad para ocluir (depth {}x{} contra ventana {}x{}):"
                                + " el bloom NO se pinta (un halo que miente es peor que ninguno)",
                        src == null ? 0 : src.width, src == null ? 0 : src.height, w, h);
            }
            return null;
        }
        VkCommandBuffer cb = Renderer.getCommandBuffer();
        Renderer.getInstance().endRenderPass(cb);          // idempotente: sin pase no hace nada. (o_-)
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // [DELTA] S5-V3e (2026-11-23) **LAS ETAPAS DE LA BARRERA, QUE ERAN LAS EQUIVOCADAS.**
            // El helper `transitionImageLayout` deduce la etapa DESTINO de la conveniencia y para
            // `DEPTH_STENCIL_READ_ONLY_OPTIMAL` pone FRAGMENT_SHADER. Pero aqui se lee en un
            // **COMPUTE** (`bloom_splat.csh`): sin COMPUTE_SHADER en el dstStage la lectura NO esta
            // sincronizada y el driver puede devolver 0 => `dEscena = 0.05` => se culea TODO menos lo
            // que tengas pegado a la cara. Se usan las etapas EXPLICITAS. (x_x)
            VulkanImage.transitionLayout(stack, cb, src, src.getCurrentLayout(),
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        }
        if (!avisadoOclusion) {
            avisadoOclusion = true;
            LOGGER.info("[bloom] OCLUSION ACTIVA: profundidad {}x{} muestreada directa del mundo", w, h);
        }
        return src;
    }

    /**
     * [DELTA] S5-V3h (2026-11-23) **EL FILTRO DE LA LISTA, REPLICADO EN LA CPU.**
     *
     * <p>La lista del bloom sale VACIA y desde fuera hay dos mundos posibles que se ven igual: (a) el
     * REGISTRO no tiene emisores que pasen (nivel > 0 y dentro de `alcance`), o (b) el shader los
     * rechaza (validez del slot u oclusion). Esta cuenta dice cual: si aqui sale {@code enAlcance > 0}
     * y la GPU sigue dando {@code lista[0] = 0}, el fallo esta en las puertas del shader. (x_x)</p>
     */
    private static String filtroLista(Vec3 cam) {
        try {
            int ox = VoxelOccupancyBuffer.originSx();
            if (ox == Integer.MIN_VALUE) {
                return "filtro: sin caja";
            }
            int oy = VoxelOccupancyBuffer.originSy();
            int oz = VoxelOccupancyBuffer.originSz();
            int bx = VoxelOccupancyBuffer.BOX_X;
            int by = VoxelOccupancyBuffer.BOX_Y;
            int bz = VoxelOccupancyBuffer.BOX_Z;
            double a2 = (double) ALCANCE * ALCANCE;
            int slots = 0;
            int conNivel = 0;
            int enAlcance = 0;
            for (int slot = 0; slot < VoxelOccupancyBuffer.SLOTS; slot++) {
                int c = SectionEmitters.count(slot);
                if (c <= 0) {
                    continue;
                }
                slots++;
                if (c > 64) {
                    c = 64;
                }
                // La seccion de mundo del slot (el inverso del anillo, modulo positivo).
                int rx = Math.floorMod(slot, bx);
                int rest = slot / bx;
                int rz = Math.floorMod(rest, bz);
                int ry = Math.floorMod(rest / bz, by);
                int wx = ox + Math.floorMod(rx - ox, bx);
                int wy = oy + Math.floorMod(ry - oy, by);
                int wz = oz + Math.floorMod(rz - oz, bz);
                for (int e = 0; e < c; e++) {
                    int u0 = SectionEmitters.packed(slot, 1 + e * 2);
                    if (((u0 >>> 12) & 15) == 0) {
                        continue;
                    }
                    conNivel++;
                    double px = wx * 16 + (u0 & 15) + 0.5;
                    double py = wy * 16 + ((u0 >>> 4) & 15) + 0.5;
                    double pz = wz * 16 + ((u0 >>> 8) & 15) + 0.5;
                    double dx = px - cam.x;
                    double dy = py - cam.y;
                    double dz = pz - cam.z;
                    if (dx * dx + dy * dy + dz * dz <= a2) {
                        enAlcance++;
                    }
                }
            }
            return "filtro: slots=" + slots + " conNivel=" + conNivel + " enAlcance=" + enAlcance;
        } catch (Throwable t) {
            return "filtro: fallo " + t;
        }
    }

    /**
     * [DELTA] S5-V3i (2026-11-23): la lista de emisores del bloom, armada en la CPU.
     *
     * <p>Filtro EXACTO el de la ley de la luz: nivel > 0, dentro de `alcance` de la camara y con
     * linea de vista (`VoxelOcclusion.transmitencia`, el espejo Java de la rejilla). Se guarda
     * `rel` (posicion RELATIVA A LA CAMARA, que es el espacio del MVP), el color, el nivel y la
     * visibilidad. El formato es el que lee `bloom_splat.csh`: 8 uints por emisor.</p>
     *
     * <p>[DELTA] S5-V4 (2026-11-23) <b>DOS DEFECTOS MEDIDOS EN LA PARTIDA DEL GENERAL</b> (2.939
     * emisores, `enAlcance=2078`):</p>
     *
     * <ol>
     *   <li>El march leia "sin dato = AIRE" y al reabrir el mundo casi toda la caja esta sin
     *       barrer, asi que TODOS los rayos pasaban y los halos de las cuevas se pintaban encima
     *       del suelo. Ahora la opacidad es {@link OpacidadConAutoridad}: sin dato, tapa.</li>
     *   <li>El tope de 128 se llenaba en ORDEN DE ANILLO, no de distancia: los 128 halos eran los
     *       que primero caian en el barrido, no los que se ven. Ahora se eligen los 128 MAS
     *       CERCANOS (monticulo acotado) y el march se paga solo por esos. (o_-)</li>
     * </ol>
     */
    private static void construirLista(Vec3 cam) {
        Minecraft mc = Minecraft.getInstance();
        float yaw = 0.0f;
        float pitch = 0.0f;
        if (mc != null && mc.gameRenderer != null) {
            var camara = mc.gameRenderer.getMainCamera();
            yaw = camara.getYRot();
            pitch = camara.getXRot();
        }
        long verEmisores = SectionEmitters.versionEmisores();
        long verGrilla = VoxelOccupancyBuffer.versionGrilla();
        boolean recomputar = !cacheValida || verEmisores != cacheEmisores || verGrilla != cacheGrilla;
        double mdx = cam.x - cacheCamX;
        double mdy = cam.y - cacheCamY;
        double mdz = cam.z - cacheCamZ;
        if (mdx * mdx + mdy * mdy + mdz * mdz > 0.25 * 0.25) {
            recomputar = true;
        }
        if (Math.abs(net.minecraft.util.Mth.wrapDegrees(yaw - cacheYaw)) > 1.0f
                || Math.abs(pitch - cachePitch) > 1.0f) {
            recomputar = true;
        }
        if (recomputar) {
            recomputarLista(cam, yaw, pitch, verEmisores, verGrilla);
        }
        // Cada frame: SOLO las posiciones relativas a la camara actual (los elegidos ya pasaron
        // frustum/oclusion y su color/nivel/transmitancia no cambiaron). (o_-)
        java.util.Arrays.fill(LISTA_CPU, 0);
        int n = Math.min(cacheN, TOPE);
        for (int i = 0; i < n; i++) {
            int b = 1 + i * ENTRADA_UINTS;
            LISTA_CPU[b] = Float.floatToIntBits((float) (CACHE_X[i] + 0.5 - cam.x));
            LISTA_CPU[b + 1] = Float.floatToIntBits((float) (CACHE_Y[i] + 0.5 - cam.y));
            LISTA_CPU[b + 2] = Float.floatToIntBits((float) (CACHE_Z[i] + 0.5 - cam.z));
            LISTA_CPU[b + 3] = CACHE_COLOR[i];
            LISTA_CPU[b + 4] = CACHE_LEVEL[i];
            LISTA_CPU[b + 5] = Float.floatToIntBits(CACHE_TR[i] / 255.0f);
            // [DELTA] (2026-12-17): el ultimo uint es la visibilidad del CENTRO, que mide el
            // pre-pase en GPU. 1,0 aqui para que la lista siga siendo correcta si ese pase no
            // corre (su ausencia no puede apagar el bloom).
            LISTA_CPU[b + 6] = Float.floatToIntBits(1.0f);
        }
        LISTA_CPU[0] = n;
        // La CENTINELA del instrumento (`forma = 4/5`): el ultimo uint del buffer no lo usa nadie.
        LISTA_CPU[LISTA_UINTS - 1] = 0xBEEF;
        LISTA_STAGING.clear();
        for (int i = 0; i < LISTA_UINTS; i++) {
            LISTA_STAGING.putInt(LISTA_CPU[i]);
        }
        LISTA_STAGING.flip();
    }

    private static void recomputarLista(Vec3 cam, float yaw, float pitch, long verEmisores, long verGrilla) {
        int enAlcance = 0;
        int marcha = 0;
        int sinDato = 0;
        int n = 0;
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox != Integer.MIN_VALUE) {
            int oy = VoxelOccupancyBuffer.originSy();
            int oz = VoxelOccupancyBuffer.originSz();
            int bx = VoxelOccupancyBuffer.BOX_X;
            int by = VoxelOccupancyBuffer.BOX_Y;
            int bz = VoxelOccupancyBuffer.BOX_Z;
            int camX = (int) Math.floor(cam.x);
            int camY = (int) Math.floor(cam.y);
            int camZ = (int) Math.floor(cam.z);
            double a2 = (double) ALCANCE * ALCANCE;
            // [DELTA] LUMINA PERF (2026-12-20): UNA consulta de entidades por frame y no 128
            // (`getEntities` por candidato + Vec3/AABB por candidato era el coste oculto del bloom,
            // medido con JFR en el A/B vs Sodium). (o_-)
            java.util.List<net.minecraft.world.entity.Entity> entidades =
                    entidadesCercanas(cam, ALCANCE + 2.0);

            // (1) LOS MAS CERCANOS: monticulo MAXIMO acotado, clave = dist2 << 32 | slot << 6 | e.
            candN = 0;
            for (int slot = 0; slot < VoxelOccupancyBuffer.SLOTS; slot++) {
                int c = SectionEmitters.count(slot);
                if (c <= 0) {
                    continue;
                }
                if (c > 64) {
                    c = 64;
                }
                int rx = Math.floorMod(slot, bx);
                int rest = slot / bx;
                int rz = Math.floorMod(rest, bz);
                int ry = Math.floorMod(rest / bz, by);
                int wx = ox + Math.floorMod(rx - ox, bx);
                int wy = oy + Math.floorMod(ry - oy, by);
                int wz = oz + Math.floorMod(rz - oz, bz);
                for (int e = 0; e < c; e++) {
                    int u0 = SectionEmitters.packed(slot, 1 + e * 2);
                    if (((u0 >>> 12) & 15) == 0) {
                        continue;
                    }
                    int ex = wx * 16 + (u0 & 15);
                    int ey = wy * 16 + ((u0 >>> 4) & 15);
                    int ez = wz * 16 + ((u0 >>> 8) & 15);
                    double dx = ex + 0.5 - cam.x;
                    double dy = ey + 0.5 - cam.y;
                    double dz = ez + 0.5 - cam.z;
                    double d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 > a2) {
                        continue;
                    }
                    // [DELTA] LUMINA PERF (2026-12-20): fuera del frustum no se ofrece (el halo mide
                    // ~2.5 bloques; margen 4). Medido con JFR: 1499 emisores ofrecidos/frame y 128
                    // marches, la mayoria DETRAS de la camara. (o_-)
                    if (!net.vulkanmod.render.culling.VisibilityState.boxVisibleWorld(
                            ex - 4.0, ey - 4.0, ez - 4.0, ex + 5.0, ey + 5.0, ez + 5.0)) {
                        continue;
                    }
                    enAlcance++;
                    ofrecerCandidato((((long) (int) d2) << 32) | ((long) slot << 6) | (long) e);
                }
            }

            // (2) EL MARCH, SOLO POR LOS ELEGIDOS (los 128 mas cercanos).
            for (int i = 0; i < candN; i++) {
                long clave = CAND[i];
                int slot = (int) ((clave & 0xFFFFFFFFL) >>> 6);
                int e = (int) (clave & 63L);
                int c = SectionEmitters.count(slot);
                if (e >= c) {
                    continue;
                }
                int u0 = SectionEmitters.packed(slot, 1 + e * 2);
                int level = (u0 >>> 12) & 15;
                if (level <= 0) {
                    continue;
                }
                int rx = Math.floorMod(slot, bx);
                int rest = slot / bx;
                int rz = Math.floorMod(rest, bz);
                int ry = Math.floorMod(rest / bz, by);
                int wx = ox + Math.floorMod(rx - ox, bx);
                int wy = oy + Math.floorMod(ry - oy, by);
                int wz = oz + Math.floorMod(rz - oz, bz);
                int ex = wx * 16 + (u0 & 15);
                int ey = wy * 16 + ((u0 >>> 4) & 15);
                int ez = wz * 16 + ((u0 >>> 8) & 15);
                if (!VoxelOccupancyBuffer.slotConDato(slot)) {
                    sinDato++;
                }
                int tr = VoxelOcclusion.transmitencia(GRID, camX, camY, camZ, ex, ey, ez, ESTRICTA);
                // [DELTA] (2026-12-18) LAS ENTIDADES TAMBIEN TAPAN, SUAVE.
                //
                // POR QUE: la rejilla de ocupacion es de BLOQUES; un mob, un cofre andante o una
                // entidad grande no existe para ella, asi que el halo se pintaba ENCIMA de ellos.
                // Es una comprobacion de segmento contra AABB en la CPU (barata: pocas entidades)
                // y atenua, no corta: una entidad delante deja el halo a un 40 % por cada una.
                float visEnt = visEntidades(cam, ex + 0.5, ey + 0.5, ez + 0.5, entidades);
                if (visEnt < 1.0f) {
                    tr = Math.round(tr * visEnt);
                }
                if (tr == 0) {
                    continue;
                }
                marcha++;
                if (n < TOPE) {
                    CACHE_X[n] = ex;
                    CACHE_Y[n] = ey;
                    CACHE_Z[n] = ez;
                    CACHE_COLOR[n] = SectionEmitters.packed(slot, 2 + e * 2);
                    CACHE_LEVEL[n] = level;
                    CACHE_TR[n] = tr;
                    n++;
                }
            }
        }
        cacheN = n;
        cacheCamX = cam.x;
        cacheCamY = cam.y;
        cacheCamZ = cam.z;
        cacheYaw = yaw;
        cachePitch = pitch;
        cacheEmisores = verEmisores;
        cacheGrilla = verGrilla;
        cacheValida = true;
        ultEnAlcance = enAlcance;
        ultMarcha = marcha;
        ultSinDato = sinDato;
    }

    /**
     * [DELTA] (2026-12-18) LA VISIBILIDAD DEL EMISOR A TRAVES DE ENTIDADES (1 = nada delante).
     *
     * <p>La rejilla de ocupacion es de BLOQUES: un mob no existe para ella y el halo se pintaba
     * ENCIMA. Se prueba el SEGMENTO ojo-&gt;emisor contra la caja de cada entidad de la envolvente.
     * Atenua por entidad (x0,4) en vez de cortar: es un resplandor, no una sombra dura. El jugador
     * (la camara) y las entidades sin caja util se dejan fuera. (o_-)</p>
     */
    private static java.util.List<net.minecraft.world.entity.Entity> entidadesCercanas(Vec3 ojo, double radio) {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        net.minecraft.world.level.Level nivel = mc == null ? null : mc.level;
        if (nivel == null) {
            return java.util.Collections.emptyList();
        }
        net.minecraft.world.phys.AABB caja = new net.minecraft.world.phys.AABB(
                ojo.x - radio, ojo.y - radio, ojo.z - radio,
                ojo.x + radio, ojo.y + radio, ojo.z + radio);
        java.util.List<net.minecraft.world.entity.Entity> todas =
                nivel.getEntities((net.minecraft.world.entity.Entity) null, caja);
        java.util.List<net.minecraft.world.entity.Entity> utiles = null;
        for (net.minecraft.world.entity.Entity e : todas) {
            if (e == mc.player || e.isSpectator() || e.isRemoved()) {
                continue;
            }
            if (utiles == null) {
                utiles = new java.util.ArrayList<>(todas.size());
            }
            utiles.add(e);
        }
        return utiles == null ? java.util.Collections.emptyList() : utiles;
    }

    private static float visEntidades(Vec3 ojo, double ex, double ey, double ez,
                                      java.util.List<net.minecraft.world.entity.Entity> entidades) {
        if (entidades.isEmpty()) {
            return 1.0f;
        }
        Vec3 destino = new Vec3(ex, ey, ez);
        float f = 1.0f;
        for (net.minecraft.world.entity.Entity e : entidades) {
            if (e.getBoundingBox().clip(ojo, destino).isPresent()) {
                f *= 0.4f;
                if (f < 0.1f) {
                    return 0.1f;   // suelo: no se apaga del todo, pero casi (o_-)
                }
            }
        }
        return f;
    }

    /**
     * [DELTA] S5-V4: el monticulo MAXIMO de {@link #TOPE} claves (las mas cercanas ganan). Con
     * 2.078 candidatos esto son ~14k comparaciones, contra las 128 lineas de vista que se pagaban
     * antes por los emisores que cayeran primero. (o_-)
     */
    private static void ofrecerCandidato(long clave) {
        if (candN < TOPE) {
            int i = candN++;
            CAND[i] = clave;
            while (i > 0) {
                int p = (i - 1) >> 1;
                if (CAND[p] >= CAND[i]) {
                    break;
                }
                long t = CAND[p];
                CAND[p] = CAND[i];
                CAND[i] = t;
                i = p;
            }
            return;
        }
        if (clave >= CAND[0]) {
            return;                       // mas lejos que el peor de los elegidos (o_-)
        }
        CAND[0] = clave;
        int i = 0;
        while (true) {
            int l = 2 * i + 1;
            int r = l + 1;
            int m = i;
            if (l < TOPE && CAND[l] > CAND[m]) {
                m = l;
            }
            if (r < TOPE && CAND[r] > CAND[m]) {
                m = r;
            }
            if (m == i) {
                break;
            }
            long t = CAND[m];
            CAND[m] = CAND[i];
            CAND[i] = t;
            i = m;
        }
    }

    private static void dibujar(RenderLevelStageEvent event, Minecraft mc) {        int w = mc.getWindow().getWidth();
        int h = mc.getWindow().getHeight();
        if (!asegurar(w, h)) {
            return;
        }
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return;                       // el anillo no tiene caja todavia: no hay emisores. (o_o)
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();

        var cam = mc.gameRenderer.getMainCamera().getPosition();
        // [DELTA] S5-V3g (2026-11-23) **LA CAMARA DEL BLOOM, MEDIDA EN EL FRAME DE LA FOTO.**
        //
        // La lista del bloom salia VACIA y el unico termino que puede vaciarla sin que la LUZ se
        // entere es la camara: `rel = emisor - cam` se compara con `alcance` en BLOQUES DE MUNDO,
        // mientras que el campo no sufre porque su `cam` se CANCELA (`worldPos - cam` contra
        // `originBlock - cam`). O sea: una camara rancia es invisible en la luz y letal aqui.
        //
        // OJO: el model-view NO sirve para deducirla (este motor renderiza relativo a la camara: su
        // inversa traslada al ORIGEN, medido). Se publica `getPosition()` Y el ojo del jugador cada
        // 60 frames para poder comparar con la foto. (x_x)
        camaraN++;
        if (camaraN % 60 == 1) {
            var ojo = mc.player == null ? null : mc.player.getEyePosition();
            LOGGER.info("[bloom] camara: main=({}, {}, {}) ojo=({}, {}, {}) alcance={}b enCaja={}"
                            + " | lista={} marcha={} sinDato={} | {}",
                    cam.x, cam.y, cam.z,
                    ojo == null ? 0.0 : ojo.x, ojo == null ? 0.0 : ojo.y, ojo == null ? 0.0 : ojo.z,
                    ALCANCE, SectionEmitters.totalInBox(), LISTA_CPU[0], ultMarcha, ultSinDato,
                    filtroLista(cam));
        }
        VkCommandBuffer cb = Renderer.getCommandBuffer();

        // [DELTA] S5-V3c: LA PROFUNDIDAD, ANTES DE LOS DISPATCHES (cierra el pase; `dibujar` lo reabre
        // con loadOp=LOAD antes del draw). Sin dato NO se pinta: un halo que miente es peor que nada. (⌒‿⌒)
        VulkanImage prof = prepararProfundidad(w, h);
        if (prof == null) {
            return;
        }

        // LA MISMA matriz que ve el terreno: proyeccion x model-view. Las posiciones de la lista ya son
        // RELATIVAS A LA CAMARA, que es el espacio de este motor.
        // [DELTA] S5-V3g (2026-11-23) **LA PROYECCION ES LA DEL MOTOR, NO LA DEL EVENTO.**
        //
        // MEDIDO: con `event.getProjectionMatrix()` el bloom sacaba `projY = 22.19` (= un FOV vertical
        // de 5 grados, imposible) y su `zCeroAUno` decia "GL" cuando el buffer de profundidad lo
        // escribe el motor con SU proyeccion (la que convierte z a Vulkan, lineas 403-406 de
        // `VRenderSystem`). Con eso, el halo de la antorcha se proyectaba fuera de la pantalla y el
        // bucle del splat lo descartaba por distancia: el atlas salia VACIO con `lista[0] = 1`.
        // La fuente buena es `VRenderSystem.projectionMatrix`, que es EXACTAMENTE la que usa el
        // terreno y la que genero el depth. (x_x)
        {
            java.nio.FloatBuffer pf = VRenderSystem.projectionMatrix.buffer.asFloatBuffer();
            pf.position(0);
            Matrix4f proj = new Matrix4f();
            proj.set(pf);
            // [DELTA] S5-V3h (2026-11-23) **LOS ESCALARES SE LEEN ANTES DE MULTIPLICAR.**
            //
            // `proj.mul(modelView)` MUTA `proj`. La version anterior leia `m11/m22/m32` DESPUES, o
            // sea de la MVP: `projY` salia **NaN** y `P22` salia cos(80) = la rotacion del
            // model-view. Con `projY = NaN` el radio del halo es NaN, la energia es NaN y
            // `NaN > mejor` es SIEMPRE falso => `acc = 0` y el atlas VACIO, sin un solo error. Es la
            // landmine 206. (x_x)
            PROJ_Y = proj.m11();
            PROJ_22 = proj.m22();
            PROJ_32 = proj.m32();
            PROJ_ZCERO = (float) ProfundidadVista.zCeroAUno(PROJ_22, PROJ_32);
            // El MVP va sobre una COPIA: la proyeccion tiene que quedar intacta.
            new Matrix4f(proj).mul(event.getModelViewMatrix()).get(MVP);
            if (!avisadoMatriz) {
                avisadoMatriz = true;
                LOGGER.info("[bloom] matriz de la oclusion (motor): P22={} P32={} projY={}"
                                + " zCeroAUno={} (dist = P32/(d+P22), d ya en el clip)",
                        PROJ_22, PROJ_32, PROJ_Y, PROJ_ZCERO);
            }
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 1) LA LISTA, EN LA CPU (ver `construirLista`): se copia y se sincroniza TRANSFER ->
            //    COMPUTE. Ya no hay dispatch de `bloom_list` ni contadores atomicos. (o_-)
            construirLista(cam);
            lista.reset();
            lista.recordCopyCmd(LISTA_STAGING);
            VkBufferMemoryBarrier.Buffer b1 = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(b1.get(0), lista.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, b1, null);

            // [DELTA] (2026-12-17) EL PRE-PASE DE VISIBILIDAD, entre la subida de la lista y el splat:
            // un hilo por emisor mira la profundidad en su CENTRO y deja el factor en la lista. Es lo
            // que apaga el disco de un emisor TAPADO (la oclusion por texel solo recorta la silueta).
            if (pVis != null) {
                PUSH_VIS.clear();
                for (int i = 0; i < 16; i++) {
                    PUSH_VIS.putFloat(MVP[i]);
                }
                PUSH_VIS.putFloat(PROJ_22);
                PUSH_VIS.putFloat(PROJ_32);
                PUSH_VIS.putFloat(OCLUSION_PROFUNDIDAD ? 1.0f : 0.0f);
                PUSH_VIS.putFloat(PROJ_ZCERO);
                PUSH_VIS.putInt(VOLTEAR);
                PUSH_VIS.flip();
                pVis.bind(cb);
                pVis.pushConstants(cb, PUSH_VIS);
                pVis.bindResources(cb,
                        new ComputePipeline.BufferResource(lista.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.SamplerResource(prof.getImageView(), prof.getSampler(),
                                VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL));
                pVis.dispatch(cb, (TOPE + 63) / 64, 1, 1);
                // La lista la ESCRIBE este pase y la LEE el splat: barrera COMPUTE -> COMPUTE.
                VkBufferMemoryBarrier.Buffer b2 = VkBufferMemoryBarrier.calloc(1, stack);
                fillBarrier(b2.get(0), lista.getId(), 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, b2, null);
            }

            // 2) EL SPLAT: lee la lista que acaba de subir la transferencia.

            //    EL CICLO DE LAYOUT (landmine 133): una imagen que se escribe con `imageStore` tiene
            //    que estar en GENERAL o las escrituras se DESCARTAN en silencio. Y se hace con
            //    `VulkanImage.transitionLayout` (el helper con etapas EXPLICITAS), NO con el
            //    `image.transitionImageLayout` del vendor: ese switch NO tiene el caso GENERAL y
            //    lanza `Unexpected value:1` (medido el 22-11: la cadena se moria ahi y la foto
            //    salia sin bloom). Es exactamente el ciclo de `BrickAtlasGpu.abrirEscritura`. (x_x)
            VulkanImage.transitionLayout(stack, cb, bloom, 0,
                    bloom.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

            PUSH_SPLAT.clear();
            for (int i = 0; i < 16; i++) {
                PUSH_SPLAT.putFloat(MVP[i]);
            }
            PUSH_SPLAT.putFloat((float) ancho);
            PUSH_SPLAT.putFloat((float) alto);
            PUSH_SPLAT.putFloat(RADIO);
            PUSH_SPLAT.putFloat(RADIO_NIVEL);   // texeles de R por nivel de luz (flag)
            PUSH_SPLAT.putInt(TOPE);
            PUSH_SPLAT.putInt(FORMA);
            PUSH_SPLAT.putInt(VOLTEAR);
            // [DELTA] S4-undecies (2026-11-22): la escala de la proyeccion (ver PROJ_Y). Sin este
            // numero el shader no puede convertir el radio del mundo a texeles. (o_-)
            PUSH_SPLAT.putFloat(PROJ_Y);
            // [DELTA] S5-V3 (2026-11-23): LA OCLUSION. x/y = P22/P32 (depth -> bloques de vista),
            // z = 1 (siempre: sin profundidad no se pinta), w = zCeroAUno (la convencion del clip,
            // DEDUCIDA del matrix: con esto mal la distancia sale al doble y no culea nada). (x_x)
            // [DELTA] S5-V3g (2026-11-23): el `z` pasa a ser el KILL-SWITCH
            // (`organellium.bloom.oclusionProfundidad`, default ON). Sin el no se puede A/B la
            // oclusion contra "sin bloom": las dos cosas se ven igual (nada).
            PUSH_SPLAT.putFloat(PROJ_22);
            PUSH_SPLAT.putFloat(PROJ_32);
            PUSH_SPLAT.putFloat(OCLUSION_PROFUNDIDAD ? 1.0f : 0.0f);
            PUSH_SPLAT.putFloat(PROJ_ZCERO);
            PUSH_SPLAT.flip();
            pSplat.bind(cb);
            pSplat.pushConstants(cb, PUSH_SPLAT);
            pSplat.bindResources(cb,
                    new ComputePipeline.BufferResource(lista.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.StorageImageResource(bloom.getImageView()),
                    // [DELTA] S5-V3c: la profundidad del mundo, MUESTREADA DIRECTA (tiene SAMPLED y su
                    // layout es el de lectura: copiarla era invalido, no tiene TRANSFER_SRC). (x_x)
                    new ComputePipeline.SamplerResource(prof.getImageView(), prof.getSampler(),
                            VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL));
            pSplat.dispatch(cb, (ancho + 7) / 8, (alto + 7) / 8, 1);

            // 4) LISTO PARA EL FRAGMENT: de GENERAL a SHADER_READ_ONLY, con el MISMO helper y las
            //    etapas explicitas (compute escribe -> vertex/fragment leen). Dejar la imagen en
            //    GENERAL es CRASH al bindearla como sampler: el vendor no conoce ese layout. (o_O)
            VulkanImage.transitionLayout(stack, cb, bloom, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
            // [DELTA] S5-V3c: LA PROFUNDIDAD VUELVE A SU LAYOUT DE ATTACHMENT. Si no, el proximo
            // `beginRenderPass` la pide con otro layout y la validacion (o el driver) revienta. (x_x)
            // [DELTA] S5-V3e: con las etapas EXPLICITAS (el ultimo lector es el COMPUTE). (o_-)
            VulkanImage.transitionLayout(stack, cb, prof,
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        }

        // [DELTA] S5-V3c: REABRIR EL PASE DEL MUNDO. Lo cerro `prepararProfundidad`, y los
        // dispatches corrieron fuera (donde la spec los quiere). `rebindMainTarget` es de la
        // INTERFAZ `MainPass` y reabre con loadOp=LOAD: NO borra el frame. (⌒‿⌒)
        MainPass principal = Renderer.getInstance().getMainPass();
        if (principal != null) {
            principal.rebindMainTarget();
        }

        OrganelliumBloomUniforms.actualizar(GANANCIA, MODO);
        VTextureSelector.bindTexture(0, bloom);
        blitAditivo();
    }

    /**
     * El draw. Es el MISMO cuerpo que {@code net.vulkanmod.vulkan.util.DrawUtil.blit} (privado y
     * del vendor), con UNA diferencia: el blend es <b>ONE/ONE en rgb</b> (suma) en vez de
     * SRC_ALPHA/ONE_MINUS_SRC_ALPHA (mezcla). La mezcla apaga el destino, y una luz que se suma no
     * lo apaga: se suma. El alfa del destino NO se toca (ZERO/ONE), igual que la niebla, porque el
     * alfa del mundo lo usa el historial del TAA. (^_^)
     *
     * <p>Se copia en vez de anadir un metodo al {@code DrawUtil} del vendor por la landmine 47: ese
     * fichero es del track RENDER y puede estar en edicion. (o_-)</p>
     */
    private static void blitAditivo() {
        boolean savedDepthTest = VRenderSystem.depthTest;
        boolean savedDepthMask = VRenderSystem.depthMask;
        boolean savedBlend = PipelineState.blendInfo.enabled;
        PipelineState.BlendInfo savedBlendInfo = PipelineState.blendInfo;
        int savedColorMask = VRenderSystem.colorMask;

        try {
            RenderSystem.disableCull();
            VRenderSystem.setPrimitiveTopologyGL(GL11.GL_TRIANGLES);
            VRenderSystem.depthTest = false;
            VRenderSystem.depthMask = false;
            PipelineState.blendInfo = new PipelineState.BlendInfo(true,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE,
                    VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE,
                    VK_BLEND_OP_ADD);
            VRenderSystem.colorMask = PipelineState.ColorMask.getColorMask(true, true, true, true);

            Renderer renderer = Renderer.getInstance();
            if (!renderer.bindGraphicsPipeline(pAdd)) {
                if (!avisadoBind) {
                    avisadoBind = true;
                    LOGGER.error("[bloom] bindGraphicsPipeline=false: el pase del mundo NO esta"
                            + " abierto en AFTER_LEVEL (o la variante no se construyo)");
                }
                return;
            }

            // La cobertura entera: el ultimo draw del terreno pudo dejar viewport/scissor de una
            // seccion, y con eso el triangulo se recortaria (y pareceria "no dibuja"). (o_O)
            Renderer.clearViewportScale();
            Renderer.resetViewport();
            Renderer.resetScissor();

            renderer.uploadAndBindUBOs(pAdd);
            VK11.vkCmdDraw(Renderer.getCommandBuffer(), 3, 1, 0, 0);

            if (!avisadoDraw) {
                avisadoDraw = true;
                LOGGER.info("[bloom] pase aditivo emitido (modo={} forma={} emisoresEnCaja={}):"
                                + " el halo se SUMA a la escena",
                        MODO, FORMA, SectionEmitters.totalInBox());
            }
        } finally {
            VRenderSystem.depthTest = savedDepthTest;
            VRenderSystem.depthMask = savedDepthMask;
            PipelineState.blendInfo = savedBlendInfo;
            PipelineState.blendInfo.enabled = savedBlend;
            VRenderSystem.colorMask = savedColorMask;
            RenderSystem.enableCull();
        }
    }

    /** Espejo de {@code OrganelliumField.fillBarrier}. */
    private static void fillBarrier(VkBufferMemoryBarrier barrier, long buffer, long offset, long size,
                                    int srcAccess, int dstAccess) {
        barrier.sType$Default();
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.buffer(buffer);
        barrier.offset(offset);
        barrier.size(size);
        barrier.srcAccessMask(srcAccess);
        barrier.dstAccessMask(dstAccess);
    }
}