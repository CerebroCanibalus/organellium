// [DELTA] (2026-11-15) - Module: neoforge
//
// EL ATLAS DE BRICKS EN LA GPU (C2): su imagen, el compute que lo llena y su enlace en el slot 11.
//
// QUE HACE: mantiene UNA textura `4096 x 576 R8G8B8A8_UINT` (9 MB) con 4096 bricks de 8^3 y, debajo, la
// franja de 4096 etiquetas (una por slot). El vertice del terreno calcula el slot con el hash, lee el tag
// y, si casa, lee el brick; si no, cae al compósito (`Sampler6`).
//
// ================== POR QUE EL SLOT 11 (y por que no hay tabla) ==================
//
// Aqui vivia la TABLA de paginas de 2 MB. **SE ELIMINO** (2026-11-15): el dibujo del terreno tiene 12
// slots de textura y los 12 estan ocupados -9 los declara su pipeline, y 1, 3 y 4 los bindea el vendor
// justo antes (`DefaultMainPass`: overlay, tinte y la cascada 0 del sol)-. Con la tabla y el atlas hacia
// falta DOS samplers y solo quedaba uno. Ahora el slot se CALCULA (`hash(clave) & 4095`) y el atlas es
// autodescriptivo: `Sampler11` = el atlas, y la tabla, su imagen, su `R32_UINT` y su subida de 4 bytes
// por cambio dejan de existir.
//
// QUE SUBE Y QUE NO (la pregunta del General): los BRICKS los escribe el horneado con `imageStore` y
// NUNCA viajan por PCIe. Lo que viaja es el push constant del reparto: 18 uints = 72 bytes, una vez por
// seccion HORNEADA (~28/s). No hay lista de sucias, no hay volcado de 2 MB, no hay copia multi-region.
//
// INTERRUPTOR: `organellium.light.brick.enabled`, APAGADO por defecto. Con el apagado, el slot 11 no se
// enlaza y el vendor sirve su BLANCO: el tag que lee el vertice es `0xFFFFF`, el valor RESERVADO, que no
// casa nunca => se usa el compósito y la escena queda EXACTAMENTE como hoy.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT;

/**
 * [DELTA] (2026-11-15) El atlas de bricks y el reparto que lo llena desde el tile horneado.
 *
 * <p>Sin dependencias de Minecraft: solo Vulkan. Que brick va a que sitio es {@link BrickPool}; como se
 * direcciona el atlas es {@link BrickAtlas}; esto es la imagen y el compute.</p>
 */
public final class BrickAtlasGpu {

    /** El slot del selector = el binding del `@Sampler` en `TerrainPipelineBase`. */
    public static final int SLOT = 11;

    /** El interruptor. APAGADO por defecto. */
    public static final String FLAG = "organellium.light.brick.enabled";

    /**
     * [DELTA] DISECCION (2026-12-20): LA BANDERA SE LEE UNA VEZ, NO POR FRAME.
     *
     * <p>MEDIDO con el reparto nuevo (`[campo] media: accesorios=0.24-0.28 ms`): `activo()` se
     * llamaba DOS veces por frame (la condicion de `repartirBricks` y `tick()`) y `OrganelliumFlags`
     * relee `config/organellium-engine.properties` DEL DISCO en cada llamada (`Files.readAllLines`).
     * O sea, 0,24 ms/frame de CPU para leer dos veces un fichero que no cambia. Es un flag de
     * reinicio (como todos los de la pagina): `static final` y metodo que devuelve el campo. (x_x)</p>
     */
    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(FLAG, false);

    private static VulkanImage atlas;
    private static boolean roto;

    private static ComputePipeline packPipeline;

    /**
     * 18 uints = 72 bytes: `tileX`, `tileY`, los 8 slots y las 8 etiquetas. CONTRATO con
     * `brick_pack.csh` y con `BrickAtlasTest` (landmine 98: un uint de mas o de menos y el pipeline no se
     * crea o el kernel lee basura).
     */
    public static final int PACK_UINTS = 18;
    private static final int PACK_PUSH_SIZE = PACK_UINTS * Integer.BYTES;
    private static final ByteBuffer PACK_PUSH =
            ByteBuffer.allocateDirect(PACK_PUSH_SIZE).order(ByteOrder.nativeOrder());

    /** Reuso del array: slots en la primera mitad del bucle, nada mas. */
    private static final int[] SLOTS = new int[8];
    private static final int[] TAGS = new int[8];

    private static long paquetes;
    private static long lastLogNs;

    private BrickAtlasGpu() {
    }

    /**
     * El interruptor, con el lector canonico (L72: `Boolean.getBoolean` no acepta "1").
     *
     * <p>[DELTA] LUMINA 2.0 P2 (2026-11-18): <b>ENCENDIDO POR DEFECTO, Y MEDIDO.</b> Estuvo apagado desde
     * el 15-11 sin una sola corrida (landmine 102) y por eso acumulo TRES defectos que nadie vio: la
     * clave se calculaba con la posicion relativa a la camara, el atlas no tenia ciclo de layout (sus
     * escrituras se descartaban) y el reparto usaba el tile de la CAJA en vez del ANILLO. Ahora:</p>
     * <ul>
     *   <li>cobertura medible: <b>62,5 %</b> de la plataforma lee el brick (instrumento `w = 6`);</li>
     *   <li>fidelidad: contra el camino del atlas, <b>0,06 %</b> de pixeles con diferencia &gt;0,01 y la
     *       luma global identica (el brick es una copia del compósito, que es el invariante);</li>
     *   <li>fps: 133 contra 129 del atlas (dentro del ruido).</li>
     * </ul>
     *
     * <p>Lo que NO cambia todavia es lo que se ve: mientras el atlas de secciones siga existiendo, los
     * bricks son un espejo. Lo que habilitan es P2b/P4 (pagar solo por el espacio iluminado y `.listo`
     * por brick). Pero un camino apagado no se valida nunca: encendido, cualquier regresion se ve.</p>
     */
    public static boolean activo() {
        // [DELTA] S2 (2026-11-20) **EL DEFAULT VUELVE A SER `false`, Y AHORA ESTA MEDIDO.**
        //
        // El camino de bricks lleva escrito desde el 15-11 y su javadoc decia "APAGADO por defecto"
        // mientras el codigo decia `true`: la documentacion se quedo atras cuando se encendio para
        // validarlo (P2). Y lo que se ve con el encendido es esto:
        //
        // MEDIDO el 20-11 en la escena `charco-cenital` (lago 9x9 sobre una plataforma lisa, camara
        // cenital: un circulo de pixeles ES un circulo de bloques). La redondez del charco por anillos:
        //
        //   | radio | bricks ON | bricks OFF |
        //   |  10 b |  3,03     |  1,45      |
        //   |  12 b |  1,92     |  1,36      |
        //   |  14 b |  1,74     |  1,19      |
        //   |  16 b |  1,52     |  1,21      |
        //
        // Y las MINIMAS de cada anillo suben de 0,111 a 0,220 (r=10) y de 0,148 a 0,209 (r=12): los
        // "cuadros de oscuridad" del reporte del General ERAN el brick. La causa no es que el brick sea
        // grueso (8 bloques): es que el reparto solo corre `if (!dormir || escaleraEscribio)`, y el tag
        // dice "estas muestras son de esta clave", no "estan frescas" => con el campo dormido el vertice
        // lee una copia VIEJA del compuesto. Es el mismo defecto que ya costo una corrida ("las antorchas
        // no iluminan junto a la lava"), y sigue vivo por otra puerta.
        //
        // Ademas el brick no aporta NADA visible mientras el atlas de secciones exista (es un espejo) y
        // cuesta 256 dispatches por frame en `repartirBricks`. Se deja escrito, apagado y declarado:
        // vuelve a encenderse cuando el reparto sea fresco por construccion (P2b: `.listo` por brick),
        // no por una condicion que se puede saltar. (x_x)
        return ACTIVO;
    }

    /**
     * UN FRAME: enlazar el atlas al slot 11 y llevar la telemetria.
     *
     * <p>Se llama desde `OrganelliumField` donde ya se enlazan el campo (6) y la sombra (10): el rebind
     * del vendor corre ANTES de cada dibujo del terreno, asi que el slot hay que reponerlo cada frame.</p>
     *
     * <p>OJO (landmine 127): este `try` protege de una excepcion de Java, NO de una violacion de acceso en
     * codigo nativo. Por eso el transporte no comparte estado con el vendor.</p>
     */
    public static void tick() {
        if (roto) {
            return;
        }
        // [DELTA] (2026-11-15) CON LA FEATURE APAGADA SE ENLAZA BLANCO, A PROPOSITO.
        //
        // El vertice comprueba el tag SIEMPRE (no hay flag en el UBO: `Uniforms.java` es compartido). Si el
        // slot 11 se quedara con lo que bindeara el vendor, el tag leido seria basura y una de cada 2^20
        // comparaciones casaria por casualidad (con ~1 M de vertices por frame, eso es un vertice por
        // frame leyendo un texel sin escribir). Con BLANCO el tag es `0xFFFFF` = el valor RESERVADO, que
        // ninguna clave produce => nunca casa. Determinista y sin depender de nadie.
        if (!activo()) {
            try {
                VTextureSelector.bindOwnedTexture(SLOT, VTextureSelector.getWhiteTexture());
            } catch (Throwable t) {
                roto = true;
            }
            return;
        }
        try {
            if (atlas == null) {
                crear();
                // [DELTA] P10b-2: `crear` ya deja la franja entera a TAG_INVALIDO.
                etiquetasSucias = false;
            } else if (etiquetasSucias) {
                // [DELTA] P10b-2 (2026-11-18): las etiquetas del mundo anterior NO pueden sobrevivir
                // al cambio (el tag coincide por clave, no por mundo). Se limpian antes de enlazar.
                etiquetasSucias = false;
                limpiarEtiquetas();
            }
            VTextureSelector.bindOwnedTexture(SLOT, atlas);
            long ahora = System.nanoTime();
            if (ahora - lastLogNs > 3_000_000_000L) {
                lastLogNs = ahora;
                Initializer.LOGGER.info("[bricks] {} ocupados={}/{} colisiones={}",
                        stats(), BrickPool.ocupados(), BrickPool.capacidad(), BrickPool.colisiones());
            }
        } catch (Throwable t) {
            roto = true;
            Initializer.LOGGER.error("[bricks] el atlas de bricks se apaga: {}", t.toString(), t);
        }
    }

    /**
     * [DELTA] (2026-11-15) CREA la imagen y el compute.
     *
     * <p>La franja de etiquetas se limpia a `TAG_INVALIDO` en la creacion: si el atlas naciera con basura,
     * un tag basura podria casar con la etiqueta de una clave (2^-20 por vertice, y con 1 M de vertices
     * por frame eso es una vez por frame) y ese vertice leeria luz de un texel sin escribir.</p>
     */
    private static void crear() {
        BrickPool.asegurar();
        atlas = VulkanImage.builder(BrickAtlas.ANCHO, BrickAtlas.ALTO)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();

        // La franja de tags, a TAG_INVALIDO. Son 4096 texeles (16 KB) en una imagen de 9 MB: se sube entera
        // UNA vez con un buffer propio (landmine 127: el staging del vendor NO se toca desde aqui).
        // La franja de tags, a TAG_INVALIDO. Solo la REGION util: 64 columnas x 64 filas (16 KB), no el
        // ancho entero del atlas (el tag del slot s vive en (s%64, TAG_FILA0 + s/64)).
        ByteBuffer lleno = franjaInvalida();
        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            atlas.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        subirFranjaDeTags(cb, lleno);
        atlas.readOnlyLayout();

        packPipeline = new ComputePipeline("basic/brick_pack/brick_pack",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                PACK_PUSH_SIZE);
        Initializer.LOGGER.info("[bricks] atlas {}x{} ({} MB, {} bricks de {}^3 + franja de tags); "
                        + "tabla ELIMINADA (el slot es el hash), slot {}",
                BrickAtlas.ANCHO, BrickAtlas.ALTO, BrickAtlas.BYTES / (1024 * 1024),
                BrickPool.MAX_SLOTS, BrickAtlas.LADO, SLOT);
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): ¿HAY QUE LIMPIAR LA FRANJA DE ETIQUETAS? Lo enciende el
     * cambio de mundo y lo consume {@link #tick} (que es quien tiene la imagen creada).
     */
    private static boolean etiquetasSucias;

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): **EL CAMBIO DE MUNDO TIRA LOS BRICKS DEL ANTERIOR.**
     *
     * <p><b>EL BUG QUE CIERRA</b>: la clave de un brick son las coordenadas de BLOQUE, y la etiqueta
     * del atlas se deriva de ella. Al cambiar de mundo, un brick escrito en el Overworld sigue en su
     * texel con la MISMA etiqueta que la clave del Nether => el vertice comprueba el tag, coincide y
     * lee <b>la luz del otro mundo</b>. Es la misma familia que el sello de seccion
     * ({@link SectionEmitters#SELLO_INVALIDO}) pero en el atlas.</p>
     *
     * <p><b>LA CURA</b>: el pool se vacia ({@link BrickPool#reiniciar}) y la franja se pone a
     * {@code TAG_INVALIDO} -el valor RESERVADO que ninguna clave produce-, asi que mientras un brick
     * no se reescriba el vertice cae al composito. No se hace aqui (necesita la imagen y un command
     * buffer): se marca y lo paga {@link #tick} en el primer frame que pueda.</p>
     *
     * <p>Y NO se tira la imagen ni el pipeline: 9 MB y un compute que funciona no son el problema de un
     * cambio de mundo; el problema es su CONTENIDO. (o_-)</p>
     */
    public static void reiniciarMundo() {
        BrickPool.reiniciar(BrickPool.MAX_SLOTS);
        etiquetasSucias = true;
        paquetes = 0;
    }

    /** La franja de etiquetas llena de {@code TAG_INVALIDO} (la region util: 64x64). (o_-) */
    private static ByteBuffer franjaInvalida() {
        ByteBuffer lleno = ByteBuffer.allocateDirect(BrickAtlas.BRICKS_POR_FILA * BrickAtlas.TAG_FILAS * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        int tag = BrickPool.TAG_INVALIDO;
        int r = tag & 0xFF;
        int g = (tag >> 8) & 0xFF;
        int b = (tag >> 16) & 0x0F;
        for (int i = 0; i < BrickAtlas.BRICKS_POR_FILA * BrickAtlas.TAG_FILAS; i++) {
            lleno.put((byte) r).put((byte) g).put((byte) b).put((byte) 0);
        }
        return lleno;
    }

    /**
     * [DELTA] P10b-2: sube la franja a {@code TAG_INVALIDO} con la MISMA secuencia que usa
     * {@link #crear} (transicion a TRANSFER_DST, copia, y de vuelta a SHADER_READ_ONLY). Copiar el
     * patron de un camino MEDIDO es lo unico honesto aqui: el atlas cruza compute y vertice, y las
     * transiciones de layout son justo donde este proyecto ya se comio tres defectos silenciosos
     * (landmine 133). (x_x)
     */
    private static void limpiarEtiquetas() {
        ByteBuffer lleno = franjaInvalida();
        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            atlas.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        subirFranjaDeTags(cb, lleno);
        atlas.readOnlyLayout();
        Initializer.LOGGER.info("[bricks] cambio de mundo: {} etiquetas a TAG_INVALIDO y pool a 0/{} "
                        + "(hasta que un brick se reescriba, el vertice cae al composito)",
                BrickAtlas.BRICKS_POR_FILA * BrickAtlas.TAG_FILAS, BrickPool.capacidad());
    }

    /**
     * [DELTA] (2026-11-15) SUBE LA FRANJA DE TAGS con un buffer PROPIO (landmine 127).
     *
     * <p>No se usa `Vulkan.getStagingBuffer()`: es un buffer de 30 MB POR FRAME compartido con las subidas
     * de chunks, con su `reset` y su `resize`, y usarlo desde un evento de render reviento el cliente en el
     * primer intento (ver landmine 127). Aqui el buffer es de 16 KB, se crea, se escribe y la GPU lo lee.
     * Es memoria del proceso hasta que el juego cierra: 16 KB.</p>
     */
    private static void subirFranjaDeTags(CommandPool.CommandBuffer cb, ByteBuffer datos) {
        // CAPACITY, NO `remaining()`: el buffer llega LLENO (todas las put ya hechas) asi que
        // `remaining()` es 0, y `createBuffer(0)` responde VK_ERROR_INITIALIZATION_FAILED (medido
        // 2026-11-15: el atlas se apagaba solo en el primer frame por esto).
        int bytes = datos.capacity();
        long bufferId;
        long bufferMemoria;
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            java.nio.LongBuffer pBuffer = stack.mallocLong(1);
            org.lwjgl.PointerBuffer pMemoria = stack.pointers(0L);
            MemoryManager.getInstance().createBuffer(bytes,
                    VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                    pBuffer, pMemoria);
            bufferId = pBuffer.get(0);
            bufferMemoria = pMemoria.get(0);
        }
        org.lwjgl.PointerBuffer mapa = MemoryManager.getInstance().Map(bufferMemoria);
        ByteBuffer destino = MemoryUtil.memByteBuffer(mapa.get(0), bytes).order(ByteOrder.LITTLE_ENDIAN);
        datos.clear();
        destino.put(datos);

        // La REGION util de la franja: 64 columnas x 64 filas, debajo de los bricks.
        ImageUtil.copyBufferToImageCmd(cb.getHandle(), bufferId, atlas.getId(), 0,
                BrickAtlas.BRICKS_POR_FILA, BrickAtlas.TAG_FILAS, 0, BrickAtlas.TAG_FILA0, 0,
                BrickAtlas.BRICKS_POR_FILA, BrickAtlas.TAG_FILAS);
    }

    /**
     * [DELTA] (2026-11-15) REPARTE EL TILE HORNEADO DE UNA SECCION EN SUS 8 BRICKS, CON SU ETIQUETA.
     *
     * <p>Se llama desde `OrganelliumField.bake()` justo despues del dispatch del horneado, con la misma
     * `cb`: el kernel lee `campoA` (que el horneado acaba de escribir) y escribe bricks y tags. Sin barrera
     * entre los dos, igual que el splat lee `fieldA` sin barrera: `ComputePipeline.dispatch` es un
     * `vkCmdDispatch` y nada mas, asi que este camino ya asume que los dispatches de un mismo command
     * buffer se ven entre si.</p>
     */
    public static void empaquetar(VkCommandBuffer cb, VulkanImage campoA,
                                  int tileX, int tileY, int sx, int sy, int sz) {
        if (packPipeline == null || atlas == null || roto) {
            return;
        }
        int hay = 0;
        for (int b = 0; b < 8; b++) {
            int bx = sx * 2 + (b & 1);
            int by = sy * 2 + ((b >> 1) & 1);
            int bz = sz * 2 + ((b >> 2) & 1);
            int clave = BrickPool.claveDe(bx, by, bz);
            if (clave < 0) {
                SLOTS[b] = BrickPool.NO_HAY;
                TAGS[b] = BrickPool.TAG_INVALIDO;
                continue;
            }
            SLOTS[b] = BrickPool.slotDe(clave);
            TAGS[b] = BrickPool.etiquetaDe(clave);
            hay++;
        }
        if (hay == 0) {
            return;                            // fuera de la ventana: no hay brick que escribir
        }
        PACK_PUSH.clear();
        PACK_PUSH.putInt(tileX);
        PACK_PUSH.putInt(tileY);
        for (int b = 0; b < 8; b++) {
            PACK_PUSH.putInt(SLOTS[b] < 0 ? -1 : SLOTS[b]);
        }
        for (int b = 0; b < 8; b++) {
            PACK_PUSH.putInt(TAGS[b]);
        }
        PACK_PUSH.flip();
        packPipeline.bind(cb);
        packPipeline.pushConstants(cb, PACK_PUSH);
        packPipeline.bindResources(cb,
                new ComputePipeline.StorageImageResource(campoA.getImageView()),
                new ComputePipeline.StorageImageResource(atlas.getImageView()));
        // 8 bricks x 512 muestras = 4096 / 64 hilos = 64 grupos.
        packPipeline.dispatch(cb, 64, 1, 1);
        paquetes++;
    }

    /**
     * [DELTA] LUMINA 2.0 P2-fix (2026-11-18): EL CICLO DE LAYOUT DEL ATLAS DE BRICKS.
     *
     * <p><b>EL BUG QUE ESTO CIERRA (medido con `u_OrgField.w = 6`)</b>: la cobertura de bricks era
     * <b>0 %</b> con la feature encendida y `paquetes=885.248`, o sea que los dispatches se hacian. La
     * causa es la landmine de siempre: el vendor transiciona a `SHADER_READ_ONLY_OPTIMAL` la imagen que
     * BINDEA como sampler (el atlas de bricks), y un `imageStore` sobre una imagen en ese layout se
     * DESCARTA EN SILENCIO. El atlas de bricks no tenia transiciones: la primera vez que se enlazo, sus
     * escrituras dejaron de llegar. El tag se quedaba a 0, ninguna clave casaba y todo caia al atlas -
     * con la imagen IDENTICA a no tener la feature.</p>
     *
     * <p>El ciclo correcto es el mismo que el del compósito: GENERAL (el compute escribe) &lt;-&gt;
     * SHADER_READ_ONLY (el vértice lee). Se hace UNA vez por reparto, no por sección.</p>
     */
    public static void abrirEscritura(org.lwjgl.system.MemoryStack stack, VkCommandBuffer cb) {
        if (atlas == null) {
            return;
        }
        VulkanImage.transitionLayout(stack, cb, atlas, 0,
                atlas.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    }

    /** Cierra el ciclo: deja el atlas como lo espera el VERTICE del terreno. */
    public static void cerrarLectura(org.lwjgl.system.MemoryStack stack, VkCommandBuffer cb) {
        if (atlas == null) {
            return;
        }
        VulkanImage.transitionLayout(stack, cb, atlas, 0,
                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK_ACCESS_SHADER_READ_BIT);
    }

    /** La imagen del atlas (para la sonda y para el enlace). `null` si no se ha creado. (o_-) */
    public static VulkanImage imagen() {
        return atlas;
    }

    /** Telemetria del reparto. (o_-) */
    public static String stats() {
        return "paquetes=" + paquetes + (roto ? " ROTO" : "");
    }

    /**
     * [DELTA] LUMINA 2.0 P2 (2026-11-18): EL ESTADO EN UNA PALABRA, para la linea de telemetria.
     *
     * <p>{@code off} = la feature esta apagada y el vertice lee el atlas de secciones (el camino de
     * siempre). {@code on paquetes=N} = los bricks se estan repartiendo y el vertice los prefiere;
     * {@code ROTO} = el camino opt-in se apago solo (landmine 119: no puede tumbar el frame).
     * Sin esta palabra, "los bricks no se ven" no distingue apagado de roto.</p>
     */
    public static String resumen() {
        if (roto) {
            return "ROTO";
        }
        if (!activo()) {
            return "off";
        }
        return "on " + stats();
    }
}
