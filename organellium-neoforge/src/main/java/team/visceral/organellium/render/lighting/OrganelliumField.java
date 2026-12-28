// [DELTA] C1 (2026-10-19): EL CAMPO DE IRRADIANCIA en la GPU -- horneado + referencia de CPU.
// [DELTA] C3 (2026-10-19): AMORTIZADO POR SECCION + FALLOFF LARGO.
// [DELTA] F0 (2026-10-19): EL ATLAS COMO ANILLO -- el slot lo decide la SECCION DE MUNDO.
// [DELTA] 2026-10-19: LA ESQUINA DE LA OCLUSION + EL CAMBIO DE BLOQUE AL INSTANTE (latencia).
// Ver docs/plans/luz-vigente.md (C1, C3, F0).
//
// QUE ES: el reemplazo del lightmap. En vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE
// llevar color (la tabla es 2D: aplica el mismo color a todas las posiciones con ese nivel), un
// volumen espacial con RGB. El color sale del propio bloque, la oclusion sale de la grilla de L1 y los
// rebotes salen de iterar con el albedo.
//
// POR QUE MEDIA RESOLUCION (1 muestra cada 2 bloques) Y NO ES UN COMPROMISO: es la resolucion EFECTIVA
// del smooth lighting de vanilla, que promedia 4 voxeles por vertice. El atlas OBLIGA a `texelFetch`
// (con filtrado del hardware un texel del borde interpola con el tile VECINO, que es otra zona del
// mundo => costura); la SUAVIDAD la da la interpolacion MANUAL en el fragment (ver terrain.fsh).
//
// ARITMETICA ENTERA: la verificacion compara la textura contra esta referencia. Con enteros la
// comparacion es EXACTA. Con floats seria una tolerancia, y una tolerancia esconde justo el bug que
// hay que encontrar (leccion #3 de L1).
//
// [DELTA] C3: POR QUE AMORTIZADO. El horneado original recorria el atlas ENTERO (131.072 muestras)
// TODOS los frames para reescribir el mismo resultado: la luz cambia poco (premisa de todo el plan) y
// volver a hornear lo que no cambio es trabajo tirado. Con el falloff largo (que multiplica el costo
// por muestra) deja de ser despreciable => la CPU mantiene la lista de SECCIONES SUCIAS y se manda UN
// dispatch por seccion (con el slot en un push constant). El costo por frame pasa a ser proporcional a
// lo que cambio, que casi siempre es nada.
package team.visceral.organellium.render.lighting;

import net.minecraft.client.Minecraft;
import net.minecraft.world.level.LevelReader;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8_UINT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;
import static org.lwjgl.vulkan.VK10.vkCmdClearColorImage;

/**
 * El campo de irradiancia: la textura que va a reemplazar al lightmap.
 *
 * <p>Layout del atlas (4096 x 256, {@code R8G8B8A8_UINT}): 256 tiles de 256x16. Un tile = los 16 cortes
 * de 8x8 de una seccion, puestos en fila. La seccion de un slot sale de la MISMA formula que
 * {@link VoxelOccupancyBuffer} y que {@code orgSolid} del {@code terrain.fsh}: si divergen, la luz cae
 * en la seccion equivocada.
 *
 * <p>[DELTA] F0 (2026-10-19): el slot de un tile es el ANILLO de la seccion de MUNDO
 * ({@link VoxelOccupancyBuffer#ringSlot}), no la posicion de la seccion dentro de la caja. El anillo
 * tiene periodo BOX =&gt; cada seccion del mundo cae SIEMPRE en el mismo slot =&gt; al mover la caja
 * (que sigue al jugador) NO hay que re-hornear las 256 secciones: solo lo que cambio de verdad.
 */
public final class OrganelliumField {

    /**
     * [DELTA] P7 (2026-10-20): LA OCLUSION ESTRICTA (el A/B de la fuga de luz).
     *
     * <p>EL BUG (el reporte del General del 2026-10-20: "la luz atraviesa el muro que construi yo" y
     * "la altura hace variar la luminancia"): con la regla de vanilla de la esquina ("hacen falta DOS
     * vecinos opacos para tapar la diagonal"), un muro de UN bloque cruzado en DIAGONAL deja pasar la
     * luz (la rozada en X es el muro, la rozada en Y es aire => la luz se cuela). A la misma altura el
     * muro SI tapa => el signo de la fuga depende de la ALTURA (justo lo que reporto).
     *
     * <p>En VANILLA la luz no se propaga en diagonal (solo por caras) => un muro de un bloque tapa
     * SIEMPRE. La regla estricta se acerca: en un paso de dos ejes, la luz NO pasa si CUALQUIER
     * rozada esta solida.
     *
     * <p>POR QUE ES UN FLAG Y NO UN CAMBIO FIJO: con la regla estricta, un cuerpo sobre el suelo
     * bloquea la luz diagonal del suelo => la escena se ve mas oscura (el riesgo que el General vio
     * hace dias). El A/B lo decide con los ojos, no con una teoria.
     *
     * <p>COMO VIAJA AL GPU: por el push constant (el relleno del horneado y del splat) => los shaders
     * leen el flag y el include tiene las DOS reglas (`organellium_occlusion.glsl`).
     */
    /**
     * [DELTA] (2026-11-17, noche 6) **LA ESQUINA ESTRICTA ES EL DEFECTO POR DEFECTO, AHORA ON.**
     *
     * <p>Reporte del General sobre la captura: <i>"detras del bloque que da sombra se ve una linea de
     * luz muy rara"</i>. Es exactamente esto: con la regla NO estricta hacen falta DOS celdas rozadas
     * solidas para cortar un paso diagonal, asi que un bloque SOLO (una columna, la esquina de un muro)
     * deja pasar la luz por su arista => un filo iluminado pegado a la silueta del que da sombra.</p>
     *
     * <p>En vanilla un bloque es solido y tapa: con `strict` una sola celda rozada de cubo lleno corta el
     * paso, que es como se comporta el motor de luz de Minecraft. Y NO oscurece el suelo llano: las
     * celdas rozadas del rayo sobre un suelo estan a la altura del rayo (aire original) -lo fija el test
     * `laLuzSiTravelsEnDiagonalSobreElSuelo`-. (o_-)</p>
     */
    public static final boolean STRICT_OCCLUSION =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.field.strictOcclusion", true);

    /**
     * [DELTA] F15 (2026-11-17, noche 9): EL INTERRUPTOR DEL REBOTE FINO (la luz indirecta con color).
     *
     * <p>Vive en el archivo del jugador ({@code organellium-light.properties}, clave
     * {@code organellium.lumina.bounce}, default ON) y NO en un {@code -D}: la lista blanca del kts es
     * territorio de otro track y la config del jugador es la via correcta para una FEATURE (ademas ya
     * la escriben las demas claves de LUMINA). Para el A/B se escribe el archivo antes de cada brazo,
     * como se hace con {@code organellium.lumina.enabled}. (o_-)</p>
     */
    // [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **YA NO ES `final`: SE ENCIENDE EN CALIENTE.**
    //
    // POR QUE (landmine 138): con el flag leido UNA vez al cargar la clase, el A/B del rebote solo se
    // podia hacer entre dos SESIONES, y entre dos sesiones el estado del HORNEADO (que tile se horneo,
    // que seccion llego del cache) pesa lo mismo que el efecto. Medido el 18-11: +26 % de luma y una
    // pared de OLIVA a GRIS (+71 %) que no era GI. Con el flag mutable, el mismo cliente enciende y
    // apaga en la misma sesion y las dos fotos comparten el estado del mundo: ahi SI se atribuye.
    public static boolean BOUNCE_FINE_ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.bounceEnabled();

    /**
     * [DELTA] LUMINA 2.0 P6-bis (2026-11-18): **LA GI QUE VIAJA** (`field_gi.csh`).
     *
     * <p><b>EL DEFECTO QUE CIERRA</b>: el rebote fino de F15 leia `fieldA` (la luz DIRECTA), asi que
     * no podia viajar mas de UN bloque. La GI aparecia como un borde de 1 bloque pegado a la
     * superficie iluminada, no como un pasillo iluminado. Ahora una difusion de Jacobi lee el
     * <b>COMPUESTO del frame anterior</b> (que ya lleva la GI de antes) y la luz indirecta avanza un
     * bloque por frame.</p>
     *
     * <p><b>POR QUE CONVERGE</b>: es una MEDIA sobre los 6 vecinos con `K = 0,25/6` y reflectancia
     * <= 1, asi que el radio espectral del operador es <= K <b>&lt; 1</b>: la serie geometrica esta
     * acotada por `directa * (1 + K/(1-K))` = <b>+33 % como maximo</b> en una sala cerrada. Las
     * puertas son G5 (monotonia) y G6 (energia) en `ReboteFinoTest`.</p>
     *
     * <p><b>LA PERILLA ES LA MISMA</b> (`organellium.lumina.bounce`): el rebote de un bloque y su
     * propagacion son la MISMA ley -uno es la primera iteracion del otro-, asi que no hay dos flags
     * que se puedan contradecir. Con la GI encendida, `reboteFinoK` del splat va a 0 (si no, la
     * primera iteracion contaria dos veces).</p>
     */
    public static boolean GI_ENABLED = BOUNCE_FINE_ENABLED;

    /**
     * [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL SALTO DE 4 BLOQUES** (el alcance de la GI).
     *
     * <p><b>EL DEFECTO QUE CIERRA</b>: la difusion de un bloque por frame es fisicamente correcta y
     * <b>no llega</b>. Medido con `GiTest`: con la media sobre 6 y `K = 1,00`, el rebote de un pasillo
     * vale 7,7 % por salto y el alcance util son <b>1-2 bloques</b> (gi(14)=1,52/255, gi(15)=0,12,
     * gi(16)=0,009). El pasillo sigue negro a 6 bloques de la antorcha.</p>
     *
     * <p><b>LO QUE HACE</b>: ademas del paso de 1 bloque (el detalle), el kernel lee el compuesto a
     * <b>4 bloques</b> en los 6 ejes y exige que los <b>3 bloques intermedios esten LIBRES</b> (si hay
     * una pared, la luz no pasa: sin eso el termino salta muros y el sintoma es "hay luz al otro lado
     * de la pared", que se diagnostica como fuga del horneado). Un salto de 4 bloques es un salto de
     * una celda del CUERPO: la difusion avanza 4 bloques por frame en vez de 1 => el alcance util pasa
     * de 1-2 a <b>8-12 bloques</b>, que es lo que se ve como "el pasillo tiene suelo".</p>
     *
     * <p><b>Y TIENE TOPE</b> (`SALTO_MAX`): el termino es un ACENTO, no un foco. Sin tope, la difusion
     * de 4 bloques en una caja abierta llena el volumen de un velo uniforme (el defecto del 17). Con el
     * tope, el salto no puede pintar mas de 26/255 de nivel: se ve el resplandor lejano y no una niebla.</p>
     *
     * <p>Se puede apagar en caliente (`/organellium lumina salto off`) para medirlo solo.</p>
     */
    public static boolean SALTO_ENABLED = true;



    /**
     * [DELTA] LUMINA 2.0 (2026-11-18): **LA MAGNITUD DE LA GI, EN PORCENTAJE Y EN CALIENTE.**
     *
     * <p>Es el ambiente que se permite (0 = apagada, 60 = el valor por defecto, 100 = el equilibrio
     * fisico de una sala cerrada). En una sala de piedra el multiplicador sobre la luz directa es
     * <b>1 + 0,79 x (pct/100)</b>: 40 = 1,32x, 60 = 1,47x, 75 = 1,59x, 100 = 1,79x. Se cambia con
     * {@code /organellium lumina escala N} en la MISMA sesion, que es la unica forma de elegirlo con el
     * ojo en vez de con un commit (ver `docs/plans/lumina-2.0.md` 34.2).</p>
     */
    public static int GI_ESCALA_PCT = PaseLuz.GI_ESCALA_PCT;

    /** Frames que la GI sigue corriendo despues de un cambio (24 = 96 bloques con el salto). (o_-) */
    private static final int GI_FRAMES = 24;
    private static int giFramesRestantes;
    private static VulkanImage giImage;

    /**
     * [DELTA] LUMINA PERF (2026-12-02): la imagen de la GI ya se dejo en GENERAL al menos una vez.
     *
     * <p>Con la GI apagada la imagen es de 1x1 y no la escribe nadie, pero el splat la BINDEA igual
     * (el descriptor set tiene un binding fijo): una imagen en UNDEFINED en un storage image es un
     * error de validacion y en algunos drivers un fallo real. Una barrera, una sola vez.</p>
     */
    private static boolean giLayoutListo;
    private static ComputePipeline giPipeline;
    // [DELTA] LUMINA 2.0 (2026-11-18): 6 OTRA VEZ. El septimo era `saltoMax255` (el tope del salto) y
    // se fue con la inyeccion: el salto es ahora un termino mas de la misma media, con pesos que suman 1.
    private static final int GI_PUSH_UINTS = 6;
    private static final int GI_PUSH_SIZE = GI_PUSH_UINTS * Integer.BYTES;
    private static final ByteBuffer GI_PUSH =
            ByteBuffer.allocateDirect(GI_PUSH_SIZE).order(ByteOrder.nativeOrder());
    /** Contador acumulado de difusiones (telemetria: si no corre, no se ve y no se mide). (o_-) */
    private static long gis;
    /**
     * [DELTA] P6-quater (2026-11-18): **DESPERTAR EL CAMPO SIN DEPENDER DE LA GI.**
     *
     * <p>`giVivo` exige `GI_ENABLED`, asi que APAGAR la GI no despertaba nada: el composito dormido
     * (`SLEEP_ENABLED`) se quedaba con la GI de antes escrita dentro hasta que el jugador moviera la
     * camara. Medido en el diseno del A/B: el brazo "gi off" habria salido con GI. Este contador es el
     * que despierta el splat para CUALQUIER cambio en caliente, y se consume uno por frame.</p>
     */
    private static int despiertoFrames;
    /**
     * Hay que dejar `giImage` a cero (se apago la GI en caliente): un dispatch con K = 0 lo vacia.
     *
     * <p><b>NACE EN `true` Y ES OBLIGATORIO</b>: una imagen de Vulkan nace con BASURA (no se puede
     * asumir que el driver la de cero), y el splat SUMA `giField` en TODOS los frames. Con la GI
     * apagada por defecto (`bounce=false`) y este flag en false, el primer splat sumaria basura al
     * campo: luz de la nada. El primer dispatch del kernel (con K = 0) la deja a cero de verdad.</p>
     */
    private static boolean giLimpiar = true;

    /**
     * [DELTA] (2026-11-14) EL DIFUMINADO DEL COMPOSITO (la sombra suave que se puede permitir). ON.
     *
     * <p><b>POR QUE ASI Y NO CON UNA PENUMBRA ANALITICA</b> (landmine 113): hacer SEMITRANSPARENTE al
     * oclusor filtra la luz por los muros, y desplazar rayos 1 bloque no llega a desviarse. Un filtro
     * de caja, en cambio, no puede subir la intensidad del interior de la sombra (conserva el 0) y
     * reparte solo el borde: 1 muestra de radio = 1 bloque de penumbra, y de paso ablanda el borde del
     * CHARCO de luz, que era el otro "entrecortado" del reporte. (o_O)</p>
     *
     * <p><b>KILL-SWITCH</b>: {@code -Dorganellium.light.field.blur=false} lo apaga (el brazo de A/B).
     * (o_-)</p>
     */
    public static final boolean BLUR_ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.blur", "true"));

    /**
     * [DELTA] LUMINA 2.0 P3 (2026-11-18): **LA PENUMBRA (el cono de 5 rayos). ON por defecto.**
     *
     * <p><b>QUE CAMBIA</b>: la oclusion de cada emisor deja de ser UNA linea y pasa a ser el promedio
     * de cinco rayos que salen de puntos a un bloque de la FUENTE (el central y cuatro en el plano
     * perpendicular). El borde de la sombra pasa de un escalon de un bloque a cinco escalones, y como
     * el cono DIVERGE, la penumbra es ancha donde el oclusor esta cerca de la fuente y estrecha donde
     * esta pegado a la superficie. El difuminado del composito tiene radio fijo; esto no.</p>
     *
     * <p><b>EL A/B</b>: {@code -Dorganellium.light.field.penumbra=false} deja el camino de antes (una
     * linea). El espejo de CPU ({@link #referenceChecksum}) lee EL MISMO flag: si no, la sonda
     * `[FieldProbe]` compara un camino contra el otro y da DESAJUSTES en todas las siluetas.</p>
     *
     * <p>Se lee con {@link #flagString(String)} y no con {@code System.getProperty} para que valga
     * tambien la clave del archivo del jugador (el {@code -D} explicito sigue mandando). (o_-)</p>
     */
    public static final int PENUMBRA_MODO = penumbraModo();

    /**
     * [DELTA] LUMINA 2.0 P3 (2026-11-18): EL MODO DE LA PENUMBRA.
     *
     * <ul>
     *   <li>{@code off} = 0: una linea por emisor (el camino de antes; el brazo de A/B);</li>
     *   <li>{@code medio} = 1 (<b>default</b>): cono SOLO en las fuentes EXTENDIDAS (lava, fuego);</li>
     *   <li>{@code todas} = 2: cono en todos los emisores (el experimento, para poder medirlo).</li>
     * </ul>
     *
     * <p><b>POR QUE EL DEFAULT ES "SOLO EXTENDIDAS"</b>: un cono de un bloque es la penumbra de una
     * fuente que MIDE un bloque, y la lava/fuego son un medio continuo (8 octantes de 8^3). La llama
     * de una antorcha mide ~0,15 bloques, asi que su penumbra verdadera es SUB-BLOQUE y este campo
     * tiene una muestra por bloque: dibujarla seria inventar mas suavidad de la que la fisica permite
     * y se veria lechosa, no mejor. El modo 2 existe para MEDIRLO en vez de discutirlo. (o_-)</p>
     */
    private static int penumbraModo() {
        String v = flagString("organellium.light.field.penumbra");
        if ("off".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v) || "0".equals(v)) {
            return 0;
        }
        if ("todas".equalsIgnoreCase(v) || "all".equalsIgnoreCase(v) || "2".equals(v)) {
            return 2;
        }
        return 1;
    }

    /**
     * [DELTA] (2026-11-14) EL COMPOSITO DUERME CUANDO NADA CAMBIA (el corte mas grande del sistema).
     *
     * <p><b>QUE APAGA</b>: el SPLAT y el BLUR, que son dos dispatches sobre la caja ENTERA (256
     * secciones x 4096 muestras = 1,05 M muestras cada uno, mas el blur que son dos pasadas). Con el
     * far tier encendido (lo normal) el early-out del splat NUNCA disparaba: el campo pagaba ese
     * trabajo TODOS los frames para escribir lo mismo. MEDIDO: a 310 fps son ~325 M muestras/s de
     * splat y ~650 M del blur frente a los ~0,1 M/s del horneado (28 secciones/s), o sea que el 99,9 %
     * del trabajo de luz era esto.</p>
     *
     * <p><b>CUANDO DUERME</b>: solo si NO se movio la caja, NO se horneo nada (ni se subio nada del
     * cache), NO cambiaron las fuentes dinamicas (misma lista: cuenta + firma) y el rebote del far
     * tier esta ASENTADO (`OrganelliumFarField.estable()`). Cualquier duda => se hace el splat: el
     * sesgo es no quedarse con un composito viejo.</p>
     *
     * <p>KILL-SWITCH: {@code -Dorganellium.light.field.sleep=false} (el brazo de A/B). (o_O)</p>
     */
    public static final boolean SLEEP_ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.sleep", "true"));

    /** Frames en que el composito se quedo dormido (telemetria: es el ahorro). */
    private static long splatsSaltados;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): lo que las sombras de entidad decian en el ultimo frame que
     * se recompuso. Si cambia (proyectores o cajas), la mascara se llena: el splat lee su atlas. (o_-)
     */
    private static int lastSombraCount = -1;
    private static int lastSombraSlots = -1;


    /**
     * [DELTA] LUMINA PERF (2026-12-01): frames en que el splat NO se despacho porque la mascara
     * estaba vacia. Es ahorro puro: esos frames costaban 3-7 ms de tarjeta para escribir cero
     * muestras (ver `splat`). (o_-)
     */
    private static long splatsVacios;

    /**
     * [DELTA] LUMINA PERF (2026-12-01): frames en que el splat NO se pudo componer porque faltaba una
     * imagen. No deberia pasar NUNCA (`prepararImagenes` corre antes), pero el dia que pase quiero el
     * numero en el log en vez de un `DEVICE_LOST` sin causa. (x_x)
     */
    private static long splatsSinImagen;

    /**
     * [DELTA] LUMINA PERF (2026-12-01): estado del atlas de sombra de entidades, para no borrarlo
     * cuando ya esta vacio (ver `shadowEntities`). `sombrasVacias` cuenta los frames ahorrados. (o_-)
     */
    private static int sombraProyectores;
    private static int sombraOrigenX = Integer.MIN_VALUE;
    private static int sombraOrigenY = Integer.MIN_VALUE;
    private static int sombraOrigenZ = Integer.MIN_VALUE;
    private static long sombrasVacias;

    /**
     * [DELTA] S4 (2026-11-20) **LA MASCARA ES DE `SLOTS` BITS, NO DE 256.**
     *
     * <p>Habia TRES arrays de 8 ints (256 bits) y un limite de 256 escrito a mano. Con la caja a
     * (1.024 secciones) eso significaba: las secciones 256..1023 NUNCA se marcaban para recomponer (el
     * splat dejaba en pantalla la luz de antes, sin un error) y la mascara de tiles validos se subia
     * truncada. Se deriva de `SLOTS`. (x_x)</p>
     */

    private static final int MASK_INTS = (VoxelOccupancyBuffer.SLOTS + 31) / 32;

    // ---- [DELTA] (2026-11-15) LA MASCARA DEL SPLAT: QUE SECCIONES HAY QUE RECOMPONER ----
    //
    // POR QUE: el splat compone `fieldB` = horneado(A) + far tier + rebote para las 256 secciones de la
    // caja, y lo hacia ENTERA en cuanto algo cambiaba. En regimen cambian 1-2 secciones por frame => se
    // reescribian 131.072 muestras (x2 imagenes) para dejar 254 tiles iguales que ya estaban.
    //
    // COMO: 256 bits, uno por TILE (el `slot` del anillo coincide con el indice del bit). La llena el
    // horneado (una seccion horneada = su tile hay que recomponerlo). Si algo mas cambio -el far tier,
    // el rebote sin asentar, las fuentes dinamicas, las secciones que llegan del cache o el movimiento
    // de caja- se manda TODO a 1: una seccion de menos es luz vieja en pantalla, y eso no se negocia.
    private static final int[] SPLAT_MASK = new int[MASK_INTS];

    // [DELTA] (2026-12-16) EL TRABAJO ACUMULADO DEL SPLAT: secciones recompuestas sumadas en CADA
    // corrida. La instantanea de la mascara no sirve para A/B (muestrea cuando cae el log); esto
    // acumula lo que de verdad se hizo. (o_-)
    private static long splatTrabajo;
    /** Bits puestos en la ultima composicion (telemetria: 256 = se recompuso todo). */
    private static int splatBits;

    /** Marca el tile de una seccion para recomponerlo. (o_-) */
    private static void marcarMascara(int slot) {
        if (slot >= 0 && slot < SLOTS) {
            SPLAT_MASK[slot >>> 5] |= 1 << (slot & 31);
        }
    }

    // [DELTA] (2026-12-16) LAS FUENTES DINAMICAS DE LA ULTIMA COMPOSICION (x,y,z,nivel por fuente):
    // al MOVERSE una fuente se marcan solo las secciones a su alcance (y las de su posicion vieja),
    // no las ocho mil. `fuentesMarcadas` es la telemetria de cuantas se marcan asi.
    private static int[] fuentesUltimas = new int[0];
    private static long fuentesMarcadas;

    /** Las fuentes de este frame, aplanadas (x,y,z,nivel por fuente). (o_-) */
    private static int[] fuentesActuales() {
        int n = Math.min(team.visceral.organellium.render.chunk.DynLightSource.splatCount(),
                DynLightSplatSources.MAX);
        int[] out = new int[n * 4];
        int[] uno = new int[4];
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (!DynLightSplatSources.fuente(i, n, uno)) {
                continue;
            }
            out[m * 4] = uno[0];
            out[m * 4 + 1] = uno[1];
            out[m * 4 + 2] = uno[2];
            out[m * 4 + 3] = uno[3];
            m++;
        }
        if (m == n) {
            return out;
        }
        int[] recorte = new int[m * 4];
        System.arraycopy(out, 0, recorte, 0, m * 4);
        return recorte;
    }

    /**
     * Marca las secciones al alcance de cada fuente de `lista` (x,y,z,nivel por fuente).
     *
     * <p>El alcance de la ley es `nivel` bloques ({@code i255 = (nivel-d)*255/nivel}) mas una
     * seccion de interpolacion (el vertice lee 8 corners a +-1 bloque). Con nivel &lt;= 15 eso es
     * siempre r = 1: un cubo de 27 secciones por fuente, frente a las 8.000 de la mascara completa.
     * (o_-)</p>
     */
    private static void marcarAlcanceFuentes(int[] lista) {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        for (int i = 0; i + 3 < lista.length; i += 4) {
            int sx = lista[i] >> 4;
            int sy = lista[i + 1] >> 4;
            int sz = lista[i + 2] >> 4;
            int r = (lista[i + 3] + 16) / 16;
            int x0 = Math.max(ox, sx - r);
            int x1 = Math.min(ox + BOX_X - 1, sx + r);
            int y0 = Math.max(oy, sy - r);
            int y1 = Math.min(oy + BOX_Y - 1, sy + r);
            int z0 = Math.max(oz, sz - r);
            int z1 = Math.min(oz + BOX_Z - 1, sz + r);
            for (int bx = x0; bx <= x1; bx++) {
                for (int by = y0; by <= y1; by++) {
                    for (int bz = z0; bz <= z1; bz++) {
                        marcarMascara(VoxelOccupancyBuffer.ringSlot(bx, by, bz));
                        fuentesMarcadas++;
                    }
                }
            }
        }
    }

    /** Todas las secciones: cuando cambia algo de la caja entera. (o_-) */
    private static void mascaraCompleta() {
        java.util.Arrays.fill(SPLAT_MASK, -1);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-01) **POR QUE SE LLENA LA MASCARA ENTERA, CONTADO POR MOTIVO.**
     *
     * <p>MEDIDO con el reloj de tarjeta: el `splat` es el 90 % del coste del campo (3-10 ms) y su
     * telemetria dice `splatSecciones=8000/8000` SIEMPRE, o sea que recorre las ocho mil secciones
     * en vez de las que cambiaron. La mascara tiene siete puertas y sin un contador por puerta se
     * arregla la que no es (ya paso una vez: se quito `dynSources &gt; 0` y el contador siguio en
     * 8000 porque la llenaba otra). Es el mismo patron que funciono con `EstadoSeccion`: contar
     * antes de tocar. (x_x)</p>
     */
    private static final long[] MOTIVO_MASCARA = new long[10];
    private static final String[] MOTIVO_NOMBRE = {
            "fuentesDistintas", "cajaMovida", "primerFrame", "mundoCambio",
            "cacheNuevas", "giVivo", "enCaliente", "reboteSinAsentar",
            "fuentesMovidas", "sombrasMovidas"};

    private static void mascaraCompleta(int motivo) {
        if (motivo >= 0 && motivo < MOTIVO_MASCARA.length) {
            MOTIVO_MASCARA[motivo]++;
        }
        java.util.Arrays.fill(SPLAT_MASK, -1);
    }

    /** Los motivos de la mascara completa, para la telemetria. Cadena vacia si no hubo. (o_-) */
    public static String motivosMascara() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < MOTIVO_MASCARA.length; i++) {
            if (MOTIVO_MASCARA[i] > 0) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(MOTIVO_NOMBRE[i]).append('=').append(MOTIVO_MASCARA[i]);
            }
        }
        return sb.length() == 0 ? "ninguno" : sb.toString();
    }

    /** Cierra la ventana de los motivos (la llama la telemetria al publicar). (o_-) */
    public static void reiniciarMotivosMascara() {
        java.util.Arrays.fill(MOTIVO_MASCARA, 0L);
    }    /** La firma de las fuentes dinamicas del ultimo splat. */
    private static int lastSplatFirma;

    /**
     * Kill-switch con el patron `?` del proyecto: default TRUE, `-D...=false` lo apaga.
     *
     * <p>[DELTA] LUMINA (2026-10-21): el motor de iluminacion LUMINA entero lo apaga. Si esta OFF,
     * el juego usa la luz de VANILLA (el campo no se hornea ni se muestrea, y las sombras de
     * entidades, la del sol y la luz dinamica tambien estan OFF).</p>
     */
    public static final boolean ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.engineEnabled()
                    && !"false".equalsIgnoreCase(System.getProperty("organellium.light.field", "true"));

    /**
     * Kill-switch del MUESTREO (no del horneado): {@code -Dorganellium.light.field.sample=false} deja el
     * horneado corriendo pero el fragment vuelve a leer el lightmap de vanilla.
     *
     * <p>Existe para poder A/B el efecto VISUAL sin apagar el compute. Y esta ACOPLADO con el VERTEX del
     * terreno: con el muestreo apagado, el vertex vuelve a leer el eje de BLOQUE de la tabla (uniform
     * {@code u_FieldSky}), o el mundo quedaria sin luz de bloque (el terreno no la lee cuando el campo
     * es dueno de ella).
     */
    public static final boolean SAMPLE =
            team.visceral.organellium.glue.config.LuminaConfig.engineEnabled()
                    && !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.sample", "true"));

    /**
     * [DELTA] LUMINA PERF (2026-12-21) **LA PUERTA DE ENTRADA AL MUNDO: NO SE ENSENA UN CAMPO A
     * MEDIAS.**
     *
     * <p>QUE ARREGLA (reporte del General, 21-12): al entrar al mundo hay 3-4 s en los que la luz de
     * vanilla se va reemplazando seccion a seccion (el campo se publica por cobertura y el barrido va
     * del centro hacia fuera) y el parcheado se ve mal. Ahora, durante el arranque de un mundo, el
     * muestreo se queda en VANILLA (el horneado, la grilla y los emisores siguen corriendo) hasta que
     * el 90 % de las secciones visibles esta LISTO (`EstadoSeccion.LISTO`: grilla + emisores +
     * tile), y entonces se enciende de una vez. Si la escena no tiene secciones visibles en la caja
     * (mirando al cielo) o pasan {@code ARRANQUE_MAX_MS}, se enciende igual: la puerta no puede
     * dejar el campo apagado. Se REINICIA solo al cambiar de mundo (`ReseteoNivel` con cuenta), no
     * al mover la caja ni al refrescar el tinte. (^o^)</p>
     */
    private static volatile boolean arranquePendiente = true;
    private static long arranqueInicioMs;
    private static final long ARRANQUE_MAX_MS =
            Long.getLong("organellium.light.field.arranqueMaxMs", 2000L);

    /** Marca el inicio de un mundo nuevo: el muestreo espera a que lo visible este horneado. (o_-) */
    public static void marcarArranque() {
        arranquePendiente = true;
        arranqueInicioMs = 0L;
    }

    /**
     * El muestreo EFECTIVO de este frame: el kill-switch {@link #SAMPLE} y la puerta de entrada.
     * Lo Usa {@code VulkanDynLightFeed.setOrigin} (y sustituye al `SAMPLE` directo). (o_-)
     */
    private static boolean visiblesCargadasListas(int[] out) {
        out[0] = 0;
        out[1] = 0;
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE || !FrustumCampo.activo()) {
            return false;
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        int listas = 0;
        int total = 0;
        // [DELTA] LUMINA PERF (2026-12-21): paso 31 (~258 muestras) y no 97 (~83): con 2 muestras
        // visibles 1/2 no llega al 90 % y el conteo no decia nada. (o_-)
        for (int s = 0; s < SLOTS; s += 31) {
            int bx = s % BOX_X;
            int rest = s / BOX_X;
            int bz = rest % BOX_Z;
            int by = rest / BOX_Z;
            int wx = ox + bx;
            int wy = oy + by;
            int wz = oz + bz;
            if (!FrustumCampo.visible(wx, wy, wz)) {
                continue;
            }
            // [DELTA] LUMINA PERF (2026-12-21): una columna sin chunk no se dibuja: no puede ser
            // "lo que se ve sin iluminar" (es el mar de chunks por llegar al entrar al mundo). Se
            // espera solo por lo que existe, asi la luz entra en cuanto lo cargado esta listo. (o_-)
            if (!VoxelOccupancyBuffer.columnaConMundoCaja(bx, bz)) {
                continue;
            }
            total++;
            if (EstadoSeccion.estado(VoxelOccupancyBuffer.ringSlot(wx, wy, wz), wx, wy, wz)
                    == EstadoSeccion.LISTO) {
                listas++;
            }
        }
        out[0] = listas;
        out[1] = total;
        return total > 0 && listas * 10 >= total * 9;
    }

    public static boolean muestreoActivo() {
        if (!SAMPLE) {
            return false;
        }
        if (!arranquePendiente) {
            return true;
        }
        long ahora = System.currentTimeMillis();
        if (arranqueInicioMs == 0L) {
            arranqueInicioMs = ahora;
        }
        int[] vis = new int[2];
        boolean listo = visiblesCargadasListas(vis);
        long ms = ahora - arranqueInicioMs;
        if (listo || ms >= ARRANQUE_MAX_MS) {
            arranquePendiente = false;
            Initializer.LOGGER.info("[OrganelliumField] entrada: campo {} a los {} ms "
                            + "(visibles cargadas listas {}/{}, horneadosDesdeMundo={})",
                    listo ? "activo" : "activo por tiempo", ms, vis[0], vis[1], bakesDesdeMundo);
            return true;
        }
        return false;
    }

    /**
     * MODO DEBUG (instrumento, default OFF): el fragment pinta la luz del campo CRUDA, sin composicion
     * ni lightmap. Existe para separar dos fallos que se ven IDENTICO (pantalla negra):
     * <b>"el campo no llega al shader"</b> y <b>"llega y la composicion lo tapa"</b>.
     *
     * <p>SeÃ±aliza por {@code u_OrgField.w} = 2 (el mismo uniform del origen): no agrega ni un uniform
     * nuevo, que en este backend son TRES lugares coordinados (campo Java + entrada en Uniforms +
     * miembro GLSL) y un cuarto lugar es una cuarta forma de romperlo.
     */
    // [DELTA] 2026-10-19 (noche): MUTABLE y con interruptor EN VIVO (lo enciende el comando
    // `/organellium light debug on`). Antes era `final` y solo se activaba con
    // `-Dorganellium.light.field.debug=true` al arrancar => para verlo habia que relanzar el juego
    // entero cada vez (y el General prueba en juego normal: pedirle un reinicio por cada prueba es
    // justo lo que hace que el instrumento no se use).
    // [DELTA] LUMINA 2.0 (2026-11-18): se lee con `flagString` (como la sombra y los terminos), asi que
    // TAMBIEN vale la clave en `config/organellium-engine.properties`: el arnes lo enciende con
    // `-ExtraCfg` sin tocar la lista blanca del `.kts` (landmine 143). El `-D` sigue mandando.
    private static volatile boolean debug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.debug"));

    /**
     * [DELTA] P8-bis (2026-10-21): EL MODO DEBUG DE LA SOMBRA (pinta la mascara de sombra).
     * Instrumento (default OFF). Se enciende con {@code -Dorganellium.light.shadow.debug=true}.
     *
     * <p>[DELTA] P8-ter (2026-10-21): se lee con {@link #flagString(String)} => tambien vale la clave
     * en {@code config/organellium-engine.properties} (el camino que no depende del cache de Gradle:
     * medido el 2026-10-21, el -D del modo debug se perdia en algunas corridas).</p>
     */
    private static volatile boolean shadowDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.shadow.debug"));

    /**
     * [DELTA] LUMINA 2.0 (2026-11-18): EL INSTRUMENTO DE LOS CRUDOS (`u_OrgField.w = 4`).
     *
     * <p>POR QUE EXISTE: P1 fallo TRES veces con el mismo sintoma (el terreno plano a 0,125) y las tres
     * veces se diagnostico LEYENDO CODIGO. Los tres candidatos -el alfa del composito, el rgb del campo y
     * el nivel de `Position.a`- se pintan ahora en los tres canales del vertex y el modo debug del
     * fragment los muestra CRUDOS (sin textura ni tinte), asi que una captura dice cual de los tres
     * miente. Default OFF; se enciende con {@code -Dorganellium.light.field.niveldebug=true}.</p>
     */
    /**
     * [DELTA] LUMINA 2.0 (2026-11-18): LOS TRES TERMINOS DE LA COMPOSICION (`u_OrgField.w = 5`):
     * autoridad (R), cola (G) y brillo propio (B). Con la escena de 49 antorchas dice de donde salen
     * las manchas de 16 bloques sin deducir nada. Default OFF
     * ({@code -Dorganellium.light.field.terminos=true}).
     */
    /**
     * [DELTA] LUMINA 2.0 P2 (2026-11-18): EL INSTRUMENTO DE LA COBERTURA DE BRICKS (`u_OrgField.w = 6`).
     * VERDE = el vertice leyo el brick; ROJO = cayo al atlas de secciones. Default OFF
     * ({@code organellium.light.field.bricks=true}).
     *
     * <p>POR QUE HACE FALTA: el camino de bricks lleva desde el 15-11 escrito y APAGADO por defecto, sin
     * ninguna corrida (landmine 102). Encenderlo y ver "no cambia nada" no distingue "los lee todos" de
     * "cae al atlas en el 90 % de los vertices", y el segundo caso se ve igual que el primero.</p>
     */
    private static volatile boolean bricksDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.bricks"));

    private static volatile boolean terminosDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.terminos"));

    /**
     * [DELTA] (2026-12-16) <b>EL INSTRUMENTO DE LA PARIDAD DE SECCION (`w = 10`).</b>
     *
     * <p>Pinta en R/G/B la paridad de la seccion de mundo que el vertice leyo. Es el unico numero que
     * separa "el atlas no tiene el dato" de "el vertice busca en otra seccion": un tablero de 16
     * bloques desplazado respecto a la plataforma de la foto acusa al mapeo seccion->slot. Default
     * OFF ({@code organellium.light.field.paridad=true}). (o_-)</p>
     */
    private static volatile boolean paridadDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.paridad"));

    /**
     * [DELTA] (2026-12-16) <b>EL INSTRUMENTO DE LA IDENTIDAD (`w = 11`).</b>
     *
     * <p>R = alfa del camino del vertice; G = alfa de un `texelFetch` directo al bloque exacto; B =
     * luma del directo. Es lo que separa "el camino seccion->slot->ls esta corrido" de "el vertex no
     * ve el atlas": si G se enciende con R apagado, el camino miente; si se apagan los dos, el
     * sampler del vertice no es el atlas. Default OFF ({@code organellium.light.field.identidad=true}). (o_-)</p>
     */
    private static volatile boolean identidadDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.identidad"));

    /**
     * [DELTA] (2026-11-19) **EL INSTRUMENTO DEL COLOR (`u_OrgField.w = 7`).**
     *
     * <p>El tinte del cristal ya esta en el horneado (medido: el color del campo cambia con el flag)
     * pero la imagen compuesta no se mueve. Los candidatos son TRES y hasta hoy no habia forma de
     * separarlos sin leer codigo:</p>
     * <ul>
     *   <li>que `fld.a` (la autoridad) no llegue al vertice,</li>
     *   <li>que el tono salga BLANCO porque `orgTonoLuz` toma el color de la cola,</li>
     *   <li>que el aporte propio (`propio`) sea nulo.</li>
     * </ul>
     *
     * <p>Pinta los tres: R = autoridad, G = dominancia de azul del TONO (0,5 = neutro, &gt;0,5 = azul),
     * B = luma de `propio`. Default OFF (`organellium.light.field.color=true`).</p>
     *
     * <p>Y calcula las tres por su cuenta, no leyendo las variables de la composicion: si dependiera de
     * una variable que el propio modo desvia, la lectura mentiria (landmine 134: tres mediciones falsas
     * seguidas con la cobertura de bricks). (o_-)</p>
     */
    private static volatile boolean colorDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.color"));

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19, T9) **EL INSTRUMENTO DE LA COLA (`u_OrgField.w = 8`).**
     *
     * <p>POR QUE EXISTE: la escalera ya corre y el arbol tiene luz (`maxI=102`), pero la ganancia de 4x
     * y la rejilla de 8 bloques dejaron la escena `borde` **identica** (diferencia media 0,00001). Los
     * tres candidatos -la suma del kernel, la fila de direcciones, el cableado del varying- se ven
     * iguales desde la foto y se arreglan en ficheros distintos. El vertex pinta:</p>
     * <ul>
     *   <li>R = el MUESTREO devuelve magnitud (mas de 1/255 de aporte),</li>
     *   <li>G = la autoridad de la caja ya no manda aqui,</li>
     *   <li>B = la celda tiene direccion escrita.</li>
     * </ul>
     *
     * <p>AZUL o CIAN en la zona lejana acusa a la SUMA del kernel; VERDE acusa a la REJILLA (el kernel
     * no escribe donde el muestreo lee); BLANCO manda al FRAGMENT. Default OFF
     * ({@code organellium.light.field.cola=true}).</p>
     */
    private static volatile boolean colaDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.cola"));

    private static volatile boolean nivelDebug =
            "true".equalsIgnoreCase(flagString("organellium.light.field.niveldebug"));

    /**
     * [DELTA] R0 (2026-11-24) **EL INSTRUMENTO DEL REEMPLAZO (`u_OrgField.w = 9`): LA LUZ DE BLOQUE
     * DE VANILLA SE APAGA EN EL PIXEL.**
     *
     * <p>No es un modo de color: la composicion sigue siendo la de siempre, pero `blockTerm` vale
     * cero, asi que donde el campo no llega queda SOLO el cielo. La foto dice **que cubre el campo**
     * —y por tanto cuanto falta para que la luz de bloque tenga un dueno unico (plan
     * `docs/plans/luz-estado-unico.md` 8)—. Se mide a MEDIANOCHE: de dia el cielo tapa el hueco y la
     * medida miente. Default OFF ({@code organellium.light.sinVanilla=true}). (o_-)</p>
     */
    private static volatile boolean sinVanilla =
            "true".equalsIgnoreCase(flagString("organellium.light.sinVanilla"));

    /**
     * [DELTA] R0 (2026-11-24) **EL INSTRUMENTO DE LOS TRES TERMINOS DE LA COMPOSICION**, que es
     * donde se decide el pixel: `R` = cielo, `G` = nuestro brillo, `B` = el total que se entrega.
     *
     * <p>POR QUE HIZO FALTA: por separado, cada instrumento decia una cosa distinta. La sonda lee el
     * ATLAS (Java) y el pixel lee la composicion; los crudos (`w=4`) leen `orgFieldMaskTerreno` y el
     * `w=2` pinta otra rama. Sin ver los TRES sumandos del pixel, "el suelo esta a 0,71 con y sin
     * antorcha" no dice cual de los tres vale 0,71 ni cual vale 0. (x_x)</p>
     */
    private static volatile boolean terminosComp =
            "true".equalsIgnoreCase(flagString("organellium.light.terminosComp"));

    /** Enciende/apaga el modo debug DEL CAMPO en vivo (instrumento de juego). */
    public static void setDebug(boolean on) {
        debug = on;
        Initializer.LOGGER.info("[OrganelliumField] modo debug del campo: {}", on ? "ON" : "OFF");
    }

    /** Â¿El modo debug del campo esta encendido? */
    public static boolean debug() {
        return debug;
    }

    /**
     * TOPE del alcance de la luz directa, en bloques. Override de instrumento.
     *
     * <p>[DELTA] P1 (2026-10-20): antes este valor era el RADIO que el jugador configura para la luz
     * dinamica ({@code DynLightRadius}, 16..512) y el campo usaba un falloff largo con ese radio. Con
     * la decision D1 (fisico, radio de VANILLA) el alcance de un emisor es su NIVEL (14-15 bloques) y
     * este valor pasa a ser solo el TOPE (por defecto 15 = el nivel maximo de vanilla).
     *
     * <p>POR QUE 15 Y NO 16: el nivel maximo de vanilla es 15 (la lava) y el de una antorcha 14; con
     * el tope en 15 el alcance de cada emisor es exactamente el suyo y el halo de un cambio de bloque
     * cae de 125 secciones a **27** (~4 frames de latencia en vez de ~16).
     */
    private static final int RANGE_OVERRIDE = Integer.getInteger("organellium.light.field.range", -1);

    /** Tope del alcance: mas alla, la caja (128x64x128) no alcanza a contener la luz. */
    public static final int RANGE_MAX = 48;

    /**
     * [DELTA] P1 (2026-10-20): el nivel maximo de luz de bloque de vanilla (15). Es el tope por
     * defecto del alcance de la luz directa: el alcance real de un emisor es SU nivel.
     */
    public static final int LIGHT_LEVEL_MAX = 15;

    /**
     * Cuantas secciones sucias se hornean por frame. El trabajo total de un cambio (el halo, ver
     * {@link #markDirtyAroundWorld}) es de decenas de secciones => se termina en decimas de segundo.
     */
    private static final int BAKES_PER_FRAME =
            Integer.getInteger("organellium.light.field.bakesPerFrame", 8);

    // ================== [DELTA] LUMINA 2.0 L2-P9 (2026-11-18) EL PRESUPUESTO ES EN MILISEGUNDOS ==================
    //
    // QUE ARREGLA (G9: "lava que fluye 128 bloques, 0 frames por encima del presupuesto"). El presupuesto era
    // un NUMERO DE BAKES (8, con escaladas ciegas a 16/32/128 segun la cola). Un bake cuesta lo que cuesta
    // -depende del marcado de ocupacion y de la penumbra, y no es constante-, asi que un numero fijo de
    // dispatches NO es un presupuesto: con la cola llena (una colada de lava, o la caja moviendose) el
    // mismo 128 puede costar 1 ms o 6. Y la escalada era ciega: bastaba tener >32 pendientes para pedir 128
    // dispatches, todos los frames, mientras durase el evento.
    //
    // AHORA: se hornea mientras queden secciones Y el tiempo gastado no pase de `bakeBudgetMs`, con
    // BAKES_PER_FRAME como MINIMO (para no quedarse en 0 si el primer bake ya pasa del presupuesto: el
    // progreso tiene que ser monotono o la cola no se vacia nunca) y un tope duro (la rafaga del movimiento
    // de caja sigue existiendo, pero acotada por tiempo).
    //
    // EL CRITERIO NO ES "MENOS TRABAJO", ES "EL MISMO TRABAJO REPARTIDO": el trabajo total no cambia, solo
    // cambia cuantos frames lo pagan. Lo que se compra es que NINGUN frame se pase del techo (el tiron que
    // el General ve como "lag" cuando fluye la lava).
    private static final double BAKE_BUDGET_MS =
            Double.parseDouble(System.getProperty("organellium.light.field.bakeMs", "2.0"));
    /** Techo duro de dispatches por frame (la rafaga de la caja moviendose). */
    private static final int BAKE_MAX =
            Integer.getInteger("organellium.light.field.bakeMax", 128);

    /**
     * [DELTA] S5-C1 (2026-11-23): **EL TECHO ESTABLE, PARA LA COLA QUE NO ES DE LA CAJA.**
     *
     * <p>La rafaga de 128 existe por UNA causa concreta: cuando la caja se mueve, la capa que ENTRA
     * tiene el tile de otra seccion y su mascara se apaga; si no se hornea en el mismo frame, el
     * jugador ve un parche negro alrededor (P7-fix, medido). Pero la condicion era
     * {@code pending() > 32}, que NO distingue esa causa de una colada de lava o de un incendio: los
     * dos pedian 128 dispatches por frame, que es el tiron que se siente.</p>
     *
     * <p>Ahora la rafaga la pide la CAPA QUE ENTRO ({@link #rafagaRestante}, que se llena con las
     * secciones que marca {@code markDirtyOnBoxMove}), y una cola de mundo (lava/fuego) se drena a
     * este techo estable. El trabajo total es el mismo: cambia quien lo paga por frame.</p>
     */
    private static final int BAKE_MAX_ESTABLE =
            Integer.getInteger("organellium.light.field.bakeMaxEstable", 16);

    /**
     * Bakes que le quedan a la rafaga de la capa que ENTRO. Se llena al mover la caja y baja uno por
     * bake. Una cola de lava NO lo toca: por eso no puede pedir la rafaga. (⌒‿⌒)
     */
    private static int rafagaRestante;

    // ================== [DELTA] S5-C3 (2026-11-23): EL PRESUPUESTO CRECE CON LA COLA (⌒‿⌒) ==================
    //
    // MEDIDO en la partida del General (23-11): con 3.153 emisores (lava/incendio) el bake NO vacia
    // la cola: `pendientes=866 apagados=562 tilesValidos=7438` y la luz desaparece en las secciones
    // que no llegan a hornearse. El presupuesto de 2 ms es correcto en regimen, pero con MUCHAS luces
    // es el que impide vaciar. Ahora sube SOLO cuando la cola lleva N frames por encima del umbral y
    // vuelve SOLO cuando lleva M por debajo: sin oscilacion y sin pagar el techo en regimen normal.
    private static final double BAKE_BUDGET_MAX_MS =
            Double.parseDouble(System.getProperty("organellium.light.field.bakeMsMax", "8.0"));
    /** Por encima de esta cola el presupuesto empieza a subir. */
    private static final int COLA_ALTA = 256;
    /** Por debajo de esta cola vuelve al presupuesto base. */
    private static final int COLA_BAJA = 48;
    private static double bakeMsActual = BAKE_BUDGET_MS;
    private static int framesColaAlta;
    private static int framesColaBaja;

    /** [DELTA] S5-C3: la histeresis es estado estatico; los tests la reinician. (o_-) */
    static void reiniciarHisteresis() {
        framesColaAlta = 0;
        framesColaBaja = 0;
    }

    /**
     * [DELTA] S5-C3: la histeresis del presupuesto. Una funcion aparte para poder probarla sin GPU.
     *
     * @return el presupuesto (ms) que debe usar este frame.
     */
    static double ajustarPresupuesto(double actual, int pendientes, double base, double max) {        if (pendientes > COLA_ALTA) {
            framesColaBaja = 0;
            if (++framesColaAlta >= 8) {
                return Math.min(max, actual * 1.5);
            }
        } else if (pendientes < COLA_BAJA) {
            framesColaAlta = 0;
            if (++framesColaBaja >= 30) {
                return Math.max(base, actual / 1.5);
            }
        } else {
            framesColaAlta = 0;
            framesColaBaja = 0;
        }
        return actual;
    }

    /**
     * [DELTA] S5-C4 (2026-11-23): **EL TECHO DE LA COLA LARGA.**
     *
     * <p>MEDIDO en la partida del General (23-11, 15:06): con 2.887 emisores el horneado se quedaba
     * en {@code pendientes=2138 apagados=2002 tilesValidos=5998} y la luz y el color DESAPARECIAN en
     * 2.002 secciones. La causa no era el reloj (C3 ya lo subia a 8 ms) sino el TOPE DE DISPATCHES:
     * con la cola larga se seguian haciendo 16 por frame ({@code BAKE_MAX_ESTABLE}), y a 9 us por
     * dispatch eso son 0,14 ms de los 8 disponibles. El reloj nunca llegaba a cortar.</p>
     *
     * <p>Ahora, cuando la cola pasa de {@link #COLA_ALTA}, el tope es ESTE y quien corta es el
     * RELOJ (el bucle ya para al pasar de {@code bakeMsActual}). 1024 dispatches son ~9 ms de
     * encolado en el peor caso: el techo existe para que un frame no se vaya de madre, no para
     * racionar el trabajo. (⌒‿⌒)</p>
     */
    private static final int BAKE_MAX_COLA =
            Integer.getInteger("organellium.light.field.bakeMaxCola", 1024);

    /**
     * [DELTA] LUMINA PERF (2026-12-02): **EL TOPE DEL HORNEADO, MEDIDO EN LA TARJETA Y NO EN LA CPU.**
     *
     * <p>MEDIDO (`build/perfil/fuego-ab.log`, 01:21:45-01:21:59, 441 bloques de fuego densos, tope
     * en 8 secciones/frame): el tramo de TARJETA del horneado valio 3,62 -&gt; 9,96 -&gt; 28,18 -&gt;
     * 64,98 ms y el frame entero 75,83 ms (13 fps). El reloj que racionaba era
     * {@code System.nanoTime()} del ENCOLADO: esas 8 secciones cuestan 0,07 ms de CPU y 65 ms de
     * GPU (unos 8 ms POR SECCION con 64 emisores dentro). O sea: el presupuesto medía lo unico que
     * no era el coste. (x_x)</p>
     *
     * <p>Ahora el tope mira tambien el TRAMO REAL del frame anterior
     * ({@link net.vulkanmod.vulkan.FrameTimer#tramosCampo()}, de la marca de entrada a la del
     * horneado, que es el primer pase del frame) y recorta las secciones por frame para caber en
     * {@link #BAKE_GPU_MS}. Nunca baja de 1: la cola avanza siempre, aunque sea despacio.</p>
     */
    private static final double BAKE_GPU_MS =
            Double.parseDouble(System.getProperty("organellium.light.field.bakeGpuMs", "1.5"));

    /**
     * [DELTA] LUMINA PERF (2026-12-02): **CUANTOS GRUPOS DE TRABAJO HORNEA CADA SECCION.**
     *
     * <p>El dispatch del horneado era {@code (1,1,1)} = UN grupo de 64 hilos para 4.096 muestras: la
     * seccion entera en serie sobre 1 de las 10 unidades de la tarjeta. Con 8 grupos son 512 hilos y
     * 8 unidades; el reparto es exhaustivo (cada muestra la escribe un solo hilo), asi que la luz
     * sale IDENTICA. Se puede bajar a 1 para el A/B ({@code organellium.light.field.bakeWg=1}).</p>
     */
    private static final int BAKE_WG = flagIntAcotado("organellium.light.field.bakeWg", 8, 1, 64);

    /** Lee un flag entero del archivo o del -D, acotado y sin reventar el arranque si es basura. (o_-) */
    private static int flagIntAcotado(String clave, int porDefecto, int min, int max) {
        String v = flagString(clave);
        if (v == null || v.isBlank()) {
            return porDefecto;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            return porDefecto;
        }
    }

    /** Coste medido por seccion en la tarjeta (media movil). -1 = sin medida todavia. (o_-) */
    private static double msSeccionGpu = -1;
    /** Secciones que se hornearon en el frame anterior (denominador del tramo). (o_-) */
    private static int seccionesUltimoFrame;

    /**
     * [DELTA] S5-C1: LA POLITICA DEL PRESUPUESTO, en una funcion PURA (se prueba sin GPU).
     *
     * <p>Se hornea hasta {@code maxRafaga} mientras quede capa que entro; si no, hasta
     * {@code maxEstable} cuando la cola es mas grande que el minimo por frame, y hasta
     * {@code maxCola} cuando la cola esta DESBORDADA (ahi manda el reloj).</p>
     */
    static int presupuestoDeFrame(int pendientes, int rafaga, int bakesPorFrame, int maxRafaga,
                                  int maxEstable, int maxCola) {
        if (pendientes <= 0) {
            return 0;
        }
        if (rafaga > 0) {
            // La rafaga NO hornea mas que la capa que quedo (mas el minimo estable): si solo queda
            // 1 seccion de capa y la cola tiene 500 de lava, se hornean 1 + el ritmo estable, no 128.
            return Math.min(pendientes, Math.max(maxEstable, Math.min(rafaga, maxRafaga)));
        }
        if (pendientes > COLA_ALTA) {
            // [DELTA] S5-C4: la cola esta DESBORDADA (se apagan secciones => se pierde la luz). Aqui
            // el que corta es el RELOJ del frame, no un tope de 16. (x_x)
            return Math.min(pendientes, maxCola);
        }
        if (pendientes > bakesPorFrame) {
            return Math.min(pendientes, maxEstable);
        }
        return Math.min(pendientes, bakesPorFrame);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): CUANTAS SECCIONES CABEN EN LA TARJETA. Funcion PURA: la
     * puerta se prueba sin GPU (`CabeEnLaTarjetaTest`).
     *
     * <p>El tramo del frame anterior dice lo que costo hornear {@code secciones}. Con el objetivo en
     * ms, el tope es el cociente, y NUNCA por debajo de 1: dejar la cola a cero seria peor (las
     * secciones se quedan con luz vieja para siempre). (o_-)</p>
     */
    public static int cabeEnLaTarjeta(int actual, double msTramo, int secciones, double objetivoMs) {
        if (actual < 1 || secciones <= 0 || msTramo <= 0 || objetivoMs <= 0) {
            return actual;
        }
        double porSeccion = msTramo / secciones;
        if (porSeccion <= 0) {
            return actual;
        }
        int cabe = (int) Math.floor(objetivoMs / porSeccion);
        if (cabe < 1) {
            cabe = 1;
        }
        return Math.min(actual, cabe);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): lee el tramo del horneado del frame anterior y recorta el
     * tope si la tarjeta no da. Sin tramo (campo dormido, marcas incompletas) no toca nada. (o_-)
     */
    private static int ajustarPorTarjeta(int budget) {
        double[] tramos = net.vulkanmod.vulkan.FrameTimer.tramosCampo();
        if (tramos == null || tramos.length < 1 || seccionesUltimoFrame <= 0) {
            return budget;
        }
        double ms = tramos[0];                    // entrada del frame -> marca del horneado
        if (ms <= 0) {
            return budget;
        }
        double porSeccion = ms / seccionesUltimoFrame;
        msSeccionGpu = (msSeccionGpu < 0) ? porSeccion : (msSeccionGpu * 0.5 + porSeccion * 0.5);
        return cabeEnLaTarjeta(budget, msSeccionGpu * seccionesUltimoFrame, seccionesUltimoFrame,
                BAKE_GPU_MS);
    }

    /**
     * [DELTA] LUMINA 2.0 L2-P9: **EL ORDEN DE LA COLA ES POR CERCANIA AL JUGADOR** (default ON;
     * {@code -Dorganellium.light.field.prioridad=false} deja el LIFO de antes, que es el brazo de A/B).
     *
     * <p>Por que: la cola se consumia del FONDO (LIFO). Eso da prioridad a lo ultimo marcado, que casi
     * siempre esta bien... salvo en el caso que importa: una COLADA DE LAVA marca cientos de secciones a la
     * vez y el LIFO hornea en orden arbitrario, asi que el frente de luz puede quedar detras del frente del
     * fluido justo al lado de la camara (lo que G9 mide). Lo mas cercano al jugador es lo que mas area de
     * pantalla ocupa, y para un FOV fijo eso es una aproximacion suficiente (no hace falta proyectar).</p>
     */
    private static final boolean PRIORIDAD_CERCANIA =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.prioridad", "true"));

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **QUE SECCION SE HORNEA AHORA.** Funcion PURA (se prueba en
     * `UrgenciaTest`, sin GPU): devuelve el INDICE de la cola, y el llamante lo intercambia con el
     * fondo (donde el pop lo saca).
     *
     * <p>ORDEN DE MANDO: (1) una seccion URGENTE (un cambio de bloque del jugador) gana SIEMPRE;
     * (2) si no hay urgentes, la mas cercana al centro de la caja (el jugador), que es lo que mas
     * area de pantalla ocupa; (3) el fondo de la cola (LIFO) si la cercania esta apagada.</p>
     *
     * <p>POR QUE EL URGENTE VA PRIMERO (MEDIDO, sesion de las 13:46): el primer cambio de bloque
     * tardo **314 frames** porque su seccion ya estaba en la cola del arranque y la cercania no
     * distingue "esta seccion acaba de cambiar" de "esta seccion esta cerca". (x_x)</p>
     */
    static int elegirBake(int[] cola, int count, boolean[] urgente, int urgentes,
                          int cx, int cy, int cz, boolean cercania) {
        int elegido = count - 1;
        if (count <= 0) {
            return elegido;
        }
        if (urgentes > 0) {
            // Desde el fondo: lo ultimo marcado es lo mas reciente, y ademas asi se reusa el pop.
            for (int q = count - 1; q >= 0; q--) {
                if (urgente[VoxelOccupancyBuffer.ringSlot(cola[q * 3], cola[q * 3 + 1],
                        cola[q * 3 + 2])]) {
                    return q;
                }
            }
            return elegido;               // el contador iba desfasado: se cae al camino normal
        }
        if (cercania && count > 1) {
            long mejor = Long.MAX_VALUE;
            for (int q = 0; q < count; q++) {
                long dx = cola[q * 3] - cx;
                long dy = cola[q * 3 + 1] - cy;
                long dz = cola[q * 3 + 2] - cz;
                long d2 = dx * dx + dy * dy + dz * dz;
                if (d2 < mejor) {
                    mejor = d2;
                    elegido = q;
                }
            }
        }
        return elegido;
    }

    // ---- el instrumento del presupuesto (lo que G9 necesita medir) ----
    /** El bake mas caro de la ULTIMA ventana de telemetria (frames) y su coste en ms. */
    private static int bakesVentanaMax;
    private static double bakeMsVentanaMax;
    private static int bakesVentana;
    private static long bakeVentanaInicioNs;

    public static final int BOX_X = VoxelOccupancyBuffer.BOX_X;
    public static final int BOX_Y = VoxelOccupancyBuffer.BOX_Y;
    public static final int BOX_Z = VoxelOccupancyBuffer.BOX_Z;
    public static final int SLOTS = VoxelOccupancyBuffer.SLOTS;

    /**
     * [DELTA] (2026-11-14) LA RESOLUCION DEL CAMPO: <b>1 muestra por bloque</b> (16 por eje de
     * seccion). Antes eran 8 (1 cada 2 bloques).
     *
     * <p>ESPEJO OBLIGATORIO de `organellium_atlas.glsl` (`LATTICE`/`SAMPLE_STEP`) y de
     * `organellium_field.glsl` (`FIELD_LATTICE`): el horneado, el splat, la subida del cache, la
     * lectura del vertex y esta referencia de CPU tienen que decir lo mismo o la sonda
     * `[FieldProbe]` da DESAJUSTES. El coste: 4x muestras por seccion y el atlas de 512 KB a 4 MB
     * (hay dos, A y B). (o_O)</p>
     */
    public static final int LATTICE = 16;
    public static final int LATTICE_MASK = LATTICE - 1;
    public static final int LATTICE_LOG = 4;
    /** Bloques por muestra: 16 / LATTICE (1 hoy). */
    public static final int SAMPLE_STEP = 16 / LATTICE;
    public static final int SAMPLES_PER_SECTION = LATTICE * LATTICE * LATTICE;
    public static final int TOTAL_SAMPLES = SLOTS * SAMPLES_PER_SECTION;

    /** El atlas: 16 tiles por fila, cada tile de 256x16 (lattice 16). */
    public static final int TILES_PER_ROW = 16;
    public static final int TILE_W = LATTICE * LATTICE;
    public static final int TILE_H = LATTICE;
    /**
     * [DELTA] S1-bis del atlas disperso (2026-12-15): filas de TILE que caben en una fila de
     * PAGINA (la pagina medida del driver es 128x128 => 128 / TILE_H = 8). Es el AGRUPADO del
     * layout: los 8 slots consecutivos del anillo comparten pagina. Con otra granularidad el
     * agrupado sigue siendo CORRECTO (cualquier mapeo consistente lo es), solo deja de ser
     * optimo. Espejo exacto: `ORG_TILES_POR_PAGINA` en `organellium_layout.glsl`. (o_-)
     */
    public static final int ORG_TILES_POR_PAGINA = 8;
    public static final int ATLAS_W = TILES_PER_ROW * TILE_W;
    // [DELTA] S4 (2026-11-20): la altura es la que piden los SLOTS, no la de una fila de 16 tiles.
    // Con 256 secciones daba 256 (igual que antes); con 1.024 da 1.024. El shader NO usa este numero
    // (calcula el texel con el layout), pero la imagen si. (o_-)
    // [DELTA] S1-bis (2026-12-15): redondeada a filas de PAGINA enteras (500 filas de tile => 63 de
    // pagina => 8064 texeles). Los 64 de relleno son VIRTUALES (la residencia dispersa no los ata):
    // lo que se compra es que el ultimo grupo tenga sus 8 filas dentro del atlas. (o_-)
    public static final int ATLAS_H = ((SLOTS + TILES_PER_ROW - 1) / TILES_PER_ROW
            + ORG_TILES_POR_PAGINA - 1) / ORG_TILES_POR_PAGINA * ORG_TILES_POR_PAGINA * TILE_H;
    public static final int TEXELS = ATLAS_W * ATLAS_H;

    // ------------------------------------------------------------------------------------------
    // [DELTA] P1 LUMINA-P (2026-11-17, noche 12): LA PIRAMIDE DE LUZ (niveles gruesos)
    // ------------------------------------------------------------------------------------------
    //
    // QUE ES: el mismo atlas, en mips. L0 es el campo (1 muestra/bloque, 16^3 por seccion). L1 es su
    // reduccion a 8^3, y asi hasta 1 muestra por seccion. El diseno completo esta en
    // `docs/plans/luz-piramide.md`.
    //
    // POR QUE CADA NIVEL ES UN ATLAS PROPIO Y NO UNOS MIPS DE LA MISMA IMAGEN: la forma del tile
    // cambia (LATTICE^2 x LATTICE), y un `vkCmdBlitImage` o una imagen con mips obligaria a
    // `setLevelViews` y a que todos los niveles compartieran tamano de fila. Con un atlas por nivel,
    // la lectura de un nivel es la MISMA formula que la del campo (tile en (tx*W, ty*dim)), y el
    // kernel de reduccion puede escribir cualquier nivel sin casos especiales.
    //
    // P1 SOLO CONSTRUYE: nadie lee estas imagenes todavia. El objetivo de la fase es medir el coste
    // de la reduccion con y sin ella (clave `organellium.lumina.piramide`, OFF por defecto).
    /** Muestras por eje de L1 (L0 tiene {@link #LATTICE} = 16). */
    public static final int PIRAMIDE_L1_DIM = LATTICE / 2;
    /** Ancho del tile de L1: `dim^2`, la misma forma que el campo. (o_-) */
    public static final int PIRAMIDE_L1_TILE_W = PIRAMIDE_L1_DIM * PIRAMIDE_L1_DIM;
    public static final int PIRAMIDE_L1_W = TILES_PER_ROW * PIRAMIDE_L1_TILE_W;
    public static final int PIRAMIDE_L1_H = TILES_PER_ROW * PIRAMIDE_L1_DIM;

    /** L2: 4^3 por seccion (64 muestras). 256 x 64 RGBA8 = 64 KB. (o_-) */
    public static final int PIRAMIDE_L2_DIM = PIRAMIDE_L1_DIM / 2;
    public static final int PIRAMIDE_L2_TILE_W = PIRAMIDE_L2_DIM * PIRAMIDE_L2_DIM;
    public static final int PIRAMIDE_L2_W = TILES_PER_ROW * PIRAMIDE_L2_TILE_W;
    public static final int PIRAMIDE_L2_H = TILES_PER_ROW * PIRAMIDE_L2_DIM;

    /** L3: 2^3 por seccion (8 muestras). 64 x 32 RGBA8 = 8 KB. Es el nivel que sustituye al far tier. */
    public static final int PIRAMIDE_L3_DIM = PIRAMIDE_L2_DIM / 2;
    public static final int PIRAMIDE_L3_TILE_W = PIRAMIDE_L3_DIM * PIRAMIDE_L3_DIM;
    public static final int PIRAMIDE_L3_W = TILES_PER_ROW * PIRAMIDE_L3_TILE_W;
    public static final int PIRAMIDE_L3_H = TILES_PER_ROW * PIRAMIDE_L3_DIM;

    /** 1.048.576 muestras x 4 B = 4 MB por imagen (A y B). */
    public static final int BYTES = TEXELS * Integer.BYTES;

    // ---- [DELTA] S3 (2026-11-20) **LA ESCALERA POR PROFUNDIDAD SE HA BORRADO.** ----
    //
    // Que era: una rejilla 2D de celdas de 4 bloques (64x64) con un arbol de clusters, escrita en
    // filas de abajo del MISMO atlas, que dibujaba la COLA de la luz (lo que pasa de `nivel`
    // bloques) hasta +-128. Tenia su propio registro de emisores (`LadderEmitters`, barrido a 4
    // chunks/frame), su mapa de alturas (`LadderHeights`), su cache (`LadderCache`) y su contrato
    // en CPU (`ArbolLuz`/`PaseLuz`): ~155 KB de codigo que calculaban lo que ahora calcula el
    // campo. S1/S2 ya midieron que su aporte en el campo cercano era del 4 %; con la caja a
    // 16x4x16 (S4) el near tier cubre su mismo rango con la oclusion EXACTA (1 bloque, no 4) y
    // una sola ley. Se borra entera: no queda como "red de seguridad" (una capa apagada no
    // existe, landmine 102).
    //
    // Lo que se queda: la ley (`organellium_ley.glsl`), la oclusion (`orgTransmitencia255`), la
    // piramide de ocupacion, el atlas del near tier y el far tier como resolucion gruesa.
    // Puerta: `SinEscaleraTest`. (⌒‿⌒)
/** La altura REAL de las imagenes. Antes sumaba las filas de la escalera; ya no hay. */
public static final int ATLAS_H_TOTAL = ATLAS_H;

    /** Slot del selector de texturas = binding del `@Sampler` en TerrainPipelineBase. */
    public static final int SLOT = 6;

    /**
     * [DELTA] P8-bis (2026-10-21): EL SLOT DE LA SOMBRA DE LAS ENTIDADES (1 byte por BLOQUE).
     *
     * <p>Es un slot APARTE del campo (6): la sombra tiene su propia resolucion (bloque) y su propio
     * atlas (1 MB), asi que no puede vivir en el atlas del campo (que es de 2x2x2).</p>
     *
     * <p>El binding (10) y el indice de textura (10, por el nombre {@code Sampler10}) son cosas
     * distintas: el binding es el hueco del descriptor set y el indice lo resuelve
     * {@code SamplerTextureSlot}. Ver {@code TerrainPipelineBase}.</p>
     */
    public static final int SLOT_SHADOW = 10;

    // [DELTA] P8-ter (2026-10-21): LA RESOLUCION DE LA SOMBRA (CONFIGURABLE).
    //
    // QUE ES EL "LATTICE" (N): cuantos SUB-BLOQUES tiene cada bloque en el atlas de sombra. El
    // General (2026-10-21): "la sombra esta algo distanciada del modelo" => porque la silueta se
    // cuantiza al BLOQUE (hasta 1 bloque de error). Con N=2 la sombra pega al modelo a 1/2 de
    // bloque; con N=4, a 1/4 (pero el atlas pesa 67 MB).
    //
    // EL PRECIO (medido el 2026-10-21 con `scripts/fps_measure.ps1`, 30 mobs): ver `CHANGELOG.md`.
    // El default (1) es el que salio como "el rendimiento excelente" del General.
    //
    // EL LAYOUT (un SOLO layout parametrizado por N, no dos):
    //   - una seccion = 16^3 bloques = (16N)^3 sub-bloques;
    //   - el tile = una seccion: las rebanadas de z (16N) en una rejilla de GRID x GRID, cada celda
    //     de (16N) x (16N) => el tile = (GRID * 16N) de lado, con GRID = ceil(sqrt(16N));
    //   - el atlas = 16 tiles por fila (el anillo) => 16 * GRID * 16N de lado.
    //     N=1 => GRID=4 => tile 64  => atlas 1024  (1 MB)
    //     N=2 => GRID=6 => tile 192 => atlas 3072  (9,4 MB)
    //     N=4 => GRID=8 => tile 512 => atlas 8192  (67 MB)
    //
    // ESPEJO EXACTO del compute `field_shadow.csh` y del include de lectura `organellium_shadow.glsl`:
    // si divergen, la sombra sale corrida (un bloque).
    //
    // POR QUE NO SON `static final`: el nivel se LEЕ al arrancar (el atlas se crea con ese tamano) y
    // la lectura del archivo del jugador necesita `FMLPaths` (que en el inicializador estatico de
    // la clase todavia no esta listo) => se calculan en `init()` (ver `initShadowLayout`).
    public static int SHADOW_LATTICE = 1;
    /** Los sub-bloques por eje dentro de una seccion (16 bloques * N). */
    public static int SHADOW_SUB = 16;
    /** La rejilla de rebanadas de z (ceil(sqrt(SHADOW_SUB)): 4, 6, 8). */
    public static int SHADOW_GRID = 4;
    /** El tile = una seccion de sub-bloques (GRID * SUB de lado). */
    public static int SHADOW_TILE_W = 64;
    public static int SHADOW_TILE_H = 64;
    /**
     * [DELTA] S4 (2026-11-20): TILES POR FILA DEL ATLAS DE SOMBRA = ceil(sqrt(SLOTS)).
     *
     * <p>Habia UN tile por seccion del anillo y las filas eran 16 (la caja 8x4x8). Con 16x4x16 son
     * 1.024 secciones => 32 por fila. Si se queda en 16, `slot / 16` llega a 63 en un atlas de 16
     * filas de tile: la sombra de las ultimas secciones se LEE de fuera del atlas (basura) y el
     * compute ESCRIBE fuera. Espejo de `SHADOW_TILES_ROW` en `organellium_atlas.glsl` y de los dos
     * `slot % SHADOW_TILES_ROW` (`field_shadow.csh` y `organellium_shadow.glsl`). (x_x)</p>
     */
    // [DELTA] S5-P0 (2026-11-22): DERIVADO, no el literal 32. El javadoc de arriba ya decia
    // "= ceil(sqrt(SLOTS))" pero el codigo tenia 32 escrito a mano: coincidia solo porque la caja era
    // 16x4x16 (1.024). Al cambiar la caja, el atlas de sombra seguia en 32 filas y las secciones
    // 1024..N escribian fuera (landmine 186). Ahora el numero sale de SLOTS y la puerta
    // `CajaEspejoTest` comprueba que el shader dice lo mismo. (x_x)
    public static final int SHADOW_TILES_ROW = (int) Math.ceil(Math.sqrt(SLOTS));
    public static int SHADOW_ATLAS_W = SHADOW_TILES_ROW * 64;
    public static int SHADOW_ATLAS_H = SHADOW_TILES_ROW * 64;
    public static int SHADOW_TEXELS = SHADOW_ATLAS_W * SHADOW_ATLAS_H;

    /**
     * [DELTA] P8-ter (2026-10-21): calcula el layout de la sombra con el lattice pedido.
     *
     * <p>Se llama UNA vez, al principio de {@link #init()} (antes de crear el atlas).</p>
     */
    private static void initShadowLayout() {
        // [DELTA] LUMINA (2026-10-21): la resolucion la pide el USUARIO (`organellium.lumina.resolution`,
        // o la clave vieja `organellium.light.shadow.lattice`); el valor effective lo decide
        // `LuminaConfig.lightResolution()` (que ya aplica el -D > archivo > default y recorta a 1/2/4).
        int n = team.visceral.organellium.glue.config.LuminaConfig.lightResolution();
        // [DELTA] LUMINA PERF (2026-12-02) **EL ATLAS DE SOMBRA PEDIA 2 GB, Y EL PASE ESTA APAGADO.**
        //
        // MEDIDO con `[memoria]` (el inventario nuevo de arriba): con `organellium.lumina.resolution=4`
        // (el default) el atlas salia de **46.080 x 46.080 = 2.025 MB**. La cuenta: el lado del tile es
        // `ceil(sqrt(16N)) * 16N` (N=4 => 512) y las filas son `ceil(sqrt(SLOTS))` = 90 para la caja de
        // 20 => 90 * 512. Con la caja vieja (256 secciones, 16 filas) eran 16 * 512 = 8.192 = 67 MB,
        // que es lo que decia el comentario del include. Al crecer la caja, el atlas crecio SIN QUE
        // NADIE LO MIRARA (el coste va como N^4 x filas^2) y como el pase esta APAGADO por defecto
        // (`organellium.lumina.entityShadows=false`) no habia sintoma: solo 2 GB de VRAM reservados.
        //
        // DOS ARREGLOS, con el mismo dato:
        //   1. SOMBRAS APAGADAS => atlas de 1x1 y `N = 0` en el UBO. El shader (que ya recibe N)
        //      devuelve "sin sombra" sin tocar la imagen, asi que el tamano no importa. Ahorro: los
        //      2.025 MB enteros.
        //   2. SOMBRAS ENCENDIDAS => el lattice se RECORTA hasta que el atlas quepa en 8.192 px
        //      (67 MB). Con la caja de 20 eso deja N=1 (5.760 = 33 MB): el "1 byte por 4 bloques" no
        //      cabe en ninguna tarjeta junto a una caja de 8.000 secciones, y es mejor decirlo en el log
        //      que pedir 2 GB y que el driver devuelva un error silencioso.
        if (!team.visceral.organellium.render.lighting.EntityShadowSources.ENABLED) {
            SHADOW_LATTICE = 0;                 // 0 = apagado (el shader lo lee y no muestrea)
            SHADOW_SUB = 16;
            SHADOW_GRID = 4;
            SHADOW_TILE_W = 64;
            SHADOW_TILE_H = 64;
            SHADOW_ATLAS_W = 1;
            SHADOW_ATLAS_H = 1;
            SHADOW_TEXELS = 1;
            shadowDebug = false;
            return;
        }
        // El recorte: mientras el atlas pase de `SHADOW_ATLAS_MAX`, se baja el lattice (4 -> 2 -> 1).
        int pedido = n;
        while (n > 1 && ladoDelAtlas(n) > SHADOW_ATLAS_MAX) {
            n /= 2;
        }
        SHADOW_LATTICE = n;
        SHADOW_SUB = 16 * n;
        SHADOW_GRID = (int) Math.ceil(Math.sqrt(SHADOW_SUB));
        SHADOW_TILE_W = SHADOW_GRID * SHADOW_SUB;
        SHADOW_TILE_H = SHADOW_TILE_W;
        SHADOW_ATLAS_W = SHADOW_TILES_ROW * SHADOW_TILE_W;
        SHADOW_ATLAS_H = SHADOW_TILES_ROW * SHADOW_TILE_H;
        SHADOW_TEXELS = SHADOW_ATLAS_W * SHADOW_ATLAS_H;
        if (n != pedido) {
            Initializer.LOGGER.warn("[OrganelliumField] sombra: lattice {} pedido NO cabe "
                            + "({} px de lado, el tope es {}); se usa {} ({} px, {} MB)",
                    pedido, ladoDelAtlas(pedido), SHADOW_ATLAS_MAX, n, SHADOW_ATLAS_W,
                    (SHADOW_ATLAS_W * (long) SHADOW_ATLAS_H) / (1024 * 1024));
        }
        // El modo debug de la sombra (instrumento): el mismo camino de lectura (el -D manda).
        shadowDebug = "true".equalsIgnoreCase(flagString("organellium.light.shadow.debug"));
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): el lado del atlas de sombra para un lattice dado.
     *
     * <p>{@code filas * tile}, con {@code tile = ceil(sqrt(16N)) * 16N}. Es la MISMA cuenta que el
     * include GLSL (`organellium_shadow.glsl`), y esta aqui para poder preguntar "cabe?" antes de
     * crear la imagen. (o_-)</p>
     */
    private static int ladoDelAtlas(int n) {
        int sub = 16 * n;
        int grid = (int) Math.ceil(Math.sqrt(sub));
        return SHADOW_TILES_ROW * grid * sub;
    }

    /** [DELTA] LUMINA PERF (2026-12-02): el tope de lado del atlas de sombra (8192 px = 67 MB). */
    private static final int SHADOW_ATLAS_MAX = 8192;

    /**
     * [DELTA] P8-ter (2026-10-21): lee un flag de la LUZ: -D explicito, luego el archivo del
     * jugador, luego null.
     *
     * <p>POR QUE EL ARCHIVO (ademas del -D): el camino de pruebas (los scripts) pasa los flags por
     * -D al GRADLE, y el CACHE DE CONFIGURACION de Gradle puede reusar una configuracion vieja =>
     * el cliente recibe el valor de la corrida que creo la cache (medido el 2026-10-21: el flag del
     * lattice 2 llego como 1). Escribiendo la clave en {@code config/organellium-engine.properties}
     * (el archivo que el propio juego escribe) el instrumento queda INMUNE a eso: el cliente lo lee
     * al arrancar.</p>
     *
     * <p>EL ORDEN: el -D explicito MANDA (es el contrato del archivo: "los flags -D explicitos
     * tienen prioridad sobre este archivo").</p>
     */
    private static String flagString(String key) {
        return team.visceral.organellium.glue.config.OrganelliumFlags.get(key);
    }

    /** Nombre del uniform por el que se resuelve el origen (vec4f_uniformMap). */
    public static final String UNIFORM = "u_OrgField";

    /** xyz = origen de la caja en bloques RELATIVO A CAMARA; w = habilitado. */
    private static final MappedBuffer ORG = new MappedBuffer(4 * Float.BYTES);

    /**
     * [DELTA] F0 (2026-10-19): xyz = origen de la caja en SECCIONES DE MUNDO (exacta, entera); w = 0.
     *
     * <p>POR QUE OTRO UNIFORM Y NO REUSAR {@code u_OrgField}: el shader muestrea por posicion de
     * MUNDO y el indice del anillo depende de la SECCION DE MUNDO. Si el shader dedujera la seccion a
     * partir de la camara (que es lo que hay en {@code u_OrgField}), la luz se correria un bloque en el
     * borde de seccion cuando la camara de la CPU y la de la GPU difieren un instante. Con la origen
     * en secciones EXACTAS, la cuenta es entera y no hay coma flotante en el medio.
     *
     * <p>Es el tercer lugar coordinado (campo Java + entrada en {@code Uniforms} + miembro GLSL): los
     * tres o ninguno.
     */
    private static final MappedBuffer ORG_SEC = new MappedBuffer(4 * Float.BYTES);

    private static final int WORKGROUP = 64;
    /**
     * [DELTA] F0 (2026-10-19): push constant del horneado = 8 ints = 32 bytes:
     * {@code secX, secY, secZ} (la seccion de MUNDO que se hornea), {@code range} (el alcance en
     * bloques), {@code orgX, orgY, orgZ} (la origen de la CAJA en secciones de mundo) y el relleno.
     *
     * <p>POR QUE LA CAJA VIAJA EN EL PUSH CONSTANT: la caja se mueve con el jugador y puede moverse
     * entre el frame que encola el horneado y el dispatch. Si el shader la dedujera, hornearia la
     * seccion equivocada. Con la caja explicita, el compute DESCARTA (return) la seccion que ya no
     * esta en la caja.
     */

    // [DELTA] LUMINA 2.0 P3 (2026-11-18): 9 uints, no 8. El noveno es el interruptor de la PENUMBRA
    // (el cono de 5 rayos). Va en el push constant -y no en una constante de compilacion- para que el
    // A/B sea una corrida; y el espejo de CPU tiene que leer EL MISMO flag, o `[FieldProbe]` compara
    // un camino contra el otro y da DESAJUSTES en todas las muestras con silueta.
    private static final int PUSH_SIZE = 11 * Integer.BYTES;
    private static final ByteBuffer PUSH = ByteBuffer.allocateDirect(PUSH_SIZE).order(ByteOrder.nativeOrder());

    private static VulkanImage image;
    /**
     * [DELTA] F15 (2026-11-17, noche 9): EL ATLAS DEL ALBEDO (el color de superficie de cada bloque).
     *
     * <p>Mismo tamano y layout que el campo (1 muestra por bloque, 256 tiles del anillo). Lo llena
     * {@link SectionAlbedo} desde el MapColor de vanilla y lo sube {@link #uploadAlbedo} con el MISMO
     * compute de subida del cache (que escribe donde le apunten el binding). Lo lee el splat (binding 7)
     * para el rebote fino. 4 MB.</p>
     */
    private static VulkanImage albedoImage;

    /**
     * [DELTA] MEMORIA (2026-12-10) <b>EL COLOR DEL ALBEDO, EN SU PROPIA IMAGEN Y A DEMANDA.</b>
     *
     * <p>El tinte solo necesita la MARCA (1 B por muestra, {@link #albedoImage} en R8, 31 MB). El
     * COLOR de superficie lo gastan la GI y el rebote fino, que estan apagados por defecto: esta
     * imagen es de 1x1 hasta que se encienden (125 MB solo entonces), el mismo patron que
     * {@code giImage}. Al encenderla en caliente se crea al tamano del atlas y se SIEMBRA desde la
     * R8 con {@link #expandPipeline}. (o_-)</p>
     */
    private static VulkanImage albedoColorImage;

    /**
     * [DELTA] MEMORIA (2026-12-10): EL PASE QUE SIEMBRA LA RGBA8 DESDE LA R8 al encender el color.
     *
     * <p>La imagen de color nueva nace vacia; sin sembrarla, el tinte y la GI leerian "sin subir"
     * hasta que cada seccion se rebarrera (miles de frames). El compute copia la marca a r y pone el
     * NEUTRO en gba -EXACTAMENTE lo que {@code SectionAlbedo.activarColor} siembra en la CPU-, y deja
     * a cero lo que no es una marca valida. Se despacha UNA vez, en el frame siguiente al encendido.
     * (^_^)</p>
     */
    private static ComputePipeline expandPipeline;
    private static final ByteBuffer EXPAND_PUSH =
            ByteBuffer.allocateDirect(2 * Integer.BYTES).order(ByteOrder.nativeOrder());
    private static volatile boolean expandirAlbedoPendiente;

    /** El readback de la MARCA (R8): el gemelo de {@link #readbackPipeline} (RGBA8) para la sonda. */
    private static ComputePipeline readbackMarcaPipeline;

    /**
     * [DELTA] P2 (2026-10-20): EL COMPOSITO (B) = el campo horneado (A) + la luz DINAMICA.
     *
     * <p>El VERTEX lee ESTA (es la que se bindea al slot {@link #SLOT}): asi la luz de la antorcha en
     * la mano pasa por el MISMO volumen, el mismo falloff y la misma oclusion que la de las antorchas
     * colocadas, y se ve igual POR CONSTRUCCION (antes era un segundo camino por pixel, y se veia
     * "pesima" comparado con el del mundo: el reporte del General).
     *
     * <p>El splat ({@code basic/field_splat/field_splat.csh}) lee A y escribe B, cada frame entero =>
     * la luz dinamica NO se acumula de un frame a otro.
     */
    private static VulkanImage composite;

    /**
     * [DELTA] (2026-11-14) EL DESTINO TEMPORAL DEL DIFUMINADO (la pasada separable lo necesita).
     *
     * <p>Mismo formato y tamano que {@link #composite}. La pasada horizontal escribe aqui y la
     * vertical vuelve al composito, asi que el vertex sigue leyendo la MISMA imagen de siempre (no hay
     * que rebindear ningun sampler ni tocar el include de lectura). 4 MB. (o_-)</p>
     */
    private static VulkanImage blurImage;

    /**
     * [DELTA] P1 LUMINA-P (2026-11-17, noche 12): EL PRIMER NIVEL DE LA PIRAMIDE (L1, 8^3 por
     * seccion). 1024 x 128 RGBA8 = <b>512 KB</b>. La llena `field_reduce.csh` desde el composito.
     *
     * <p>En P1 NO se bindea a ningun sampler: existe para medir el coste de construirla. Si la fase
     * P2 la usa, el vertex empezara a leerla para lo lejano y la cola 2D desaparece.</p>
     */
    private static VulkanImage piramideL1;

    /** [DELTA] P2 LUMINA-P (2026-11-17): L2 (4^3, 256x64 = 64 KB) y L3 (2^3, 64x32 = 8 KB). (o_-) */
    private static VulkanImage piramideL2;
    private static VulkanImage piramideL3;

    /** Telemetria de P1: cuantas reducciones se han encolado (una por frame con la clave ON). */
    private static long reducciones;
    /** La traza de P1 se escribe UNA vez (si no, un log por frame). */
    private static boolean piramideTraza;

    /**
     * Cuantos texeles del atlas son CAMPO (debajo van las filas de la escalera).
     *
     * <p>[DELTA] S4 (2026-11-20): era el literal 256 (la altura de la caja 8x4x8). Con 16x4x16 el
     * campo ocupa 1.024 filas y el blur se quedaba en el primer cuarto: la otra mitad del mundo no
     * se difuminaba y la costura se veia como un borde de 512 bloques. Se deriva. (x_x)</p>
     */
    private static final int BLUR_FILAS = ATLAS_H;

    /**
     * [DELTA] MEMORIA (2026-12-10) <b>CUANTOS TILES CABEN EN EL TEMPORAL DEL BLUR.</b>
     *
     * <p>El temporal ya NO es el atlas entero (125 MiB): el kernel del blur se recorta DENTRO de cada
     * tile (no cruza tiles), asi que cada tile se procesa aislado y el temporal solo necesita los
     * tiles de la OLA que se este difuminando, indexados por su posicion EN LA LISTA y no por su slot
     * del atlas. 256 tiles = 256 x 256 x 16 x 4 B = <b>4 MiB</b>. En regimen la lista trae ~8 tiles:
     * una sola ola. (o_-)</p>
     */
    private static final int BLUR_FRANJA_TILES = 256;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>CUANTOS GRUPOS DE TRABAJO TIENE UN TILE.</b>
     *
     * <p>El shader declara {@code local_size_x = 64} y cada grupo cubre 64 texeles de una FILA: un
     * tile mide {@code TILE_W} de ancho (trozos de 64) por {@code TILE_H} de alto, o sea este numero
     * de grupos. El despacho es {@code (BLUR_TROZOS_POR_TILE, tilesSucios)}: si el 64 de Java y el
     * {@code local_size_x} del shader divergen, el difuminado deja franjas sin tocar (y no falla:
     * pinta menos). La puerta `BlurPorListaTest` compara los dos numeros. (x_x)</p>
     */
    private static final int BLUR_GRUPO = 64;
    private static final int BLUR_TROZOS_POR_TILE = (TILE_W / BLUR_GRUPO) * TILE_H;
    // [DELTA] (2026-11-15) EL PUSH CRECE PARA LLEVAR LA MASCARA DEL SPLAT (8 uints mas).
    //
    // POR QUE EL BLUR TAMBIEN LA NECESITA: el blur es B -> T -> B, o sea MODIFICA el composito. Si el
    // splat solo recompuso 2 tiles y el blur difumina los 256, esos 254 se difuminan SOBRE SI MISMOS
    // cada frame => la luz se desparramaria sola (dos pasadas de 4/1/1 por frame, sin nada que la
    // devuelva a su sitio; el splat solo reescribe los que recompone). Con la mascara, cada tile se
    // difumina EXACTAMENTE la vez que se recompone.
    // [DELTA] LUMINA PERF (2026-12-02): LOS DOS PARAMETROS, NADA MAS. La mascara (250 uints = 1.000 B)
    // viajaba aqui y el push llegaba a 1.008 B: por encima del minimo garantizado (128 B) y de lo que
    // dan casi todas las de escritorio (256), y sin una sola comprobacion. Ahora es un SSBO.
    private static final int BLUR_PUSH_SIZE = 3 * Integer.BYTES;
    private static final ByteBuffer BLUR_PUSH =
            ByteBuffer.allocateDirect(BLUR_PUSH_SIZE).order(ByteOrder.nativeOrder());
    private static ComputePipeline bakePipeline;
    private static ComputePipeline splatPipeline;
    /** [DELTA] (2026-11-14) el compute del difuminado (dos pasadas separables por frame). */
    private static ComputePipeline blurPipeline;
    /**
     * [DELTA] P1 LUMINA-P (2026-11-17, noche 12): el compute de la REDUCCION de la piramide. Uno
     * solo para los cuatro niveles (el nivel va en el push constant). (o_-)
     */
    private static ComputePipeline reducePipeline;
    /** Si el splat reescribio B ENTERO este frame (entonces B es pristina y se puede difuminar). */
    private static boolean blurFresh;

    // ---- [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES ----
    //
    // El atlas de sombra: 1 byte por MUESTRA (la misma grilla que el campo), con lo que la entidad
    // tapa. Lo escribe el compute `basic/field_shadow/field_shadow` (que proyecta la silueta de cada
    // entidad a lo largo de la luz que la ilumina) y lo lee el composito (`field_splat.csh`), que
    // hace `luz *= (1 - sombra * k)`.
    //
    // TODO EL CALCULO DE LA SOMBRA ES DE GPU: la CPU solo publica la lista de entidades (un memcpy de
    // un par de KB; el General lo dijo claro: la luz es para GPU, la CPU esta en el worldgen).
    private static VulkanImage shadowAtlas;
    private static ComputePipeline shadowPipeline;
    // [DELTA] P8-ter (2026-10-21): 12 palabras + [DELTA] 2026-12-02: 4 mas = 16 (64 bytes):
    // orgX, orgY, orgZ, range, count, k, strict, mode, lattice, atlasW, atlasH, pad1,
    // nSlots (cuantos tiles borrar; 0 = ninguno, <0 = no cabe la lista), pad2, pad3, pad4.
    // TIENE QUE COINCIDIR con el bloque de push constant de `field_shadow.csh` (los tres o ninguno).
    private static final int SHADOW_PUSH_SIZE = 16 * Integer.BYTES;
    private static final ByteBuffer SHADOW_PUSH =
            ByteBuffer.allocateDirect(SHADOW_PUSH_SIZE).order(ByteOrder.nativeOrder());
    private static long shadowRuns;

    // ---- [DELTA] P4 (2026-10-20): EL CACHE DE LA ILUMINACION ----
        // [DELTA] P4 (2026-10-20): LA SUBIDA (una seccion del cache al atlas) y el READBACK
    // guardarlo). Los dos son computes propios: el atlas es una imagen de la GPU, y la CPU no
    // puede escribir en ella ni leerla directamente.
    private static ComputePipeline uploadPipeline;
    private static ComputePipeline readbackPipeline;
    // [DELTA] S5-L128 (2026-11-23): EL READBACK POR SECCION (cache). Copia SOLO los tiles de las
    // secciones a guardar (saveCount <= READBACK_MAX_TILES), en un buffer COMPACTO, en vez del atlas
    // entero. Sin esto, BOX_Y=16 (atlas 67 MB) reserva 268 MB host por el anillo. Shader y pipeline
    // PROPIOS porque `field_readback` lo COMPARTE la sonda de albedo (copia el atlas entero). (o_-)
    private static ComputePipeline readbackSeccionesPipeline;
    private static net.vulkanmod.vulkan.memory.StorageBuffer slotListBuffer;
    private static final int TILE_TEXELS = TILE_W * TILE_H;      // 4096
    private static final int READBACK_MAX_TILES = 32;            // tope por readback (drena en tandas)
    private static final ByteBuffer READBACK_PUSH_SEC =
            ByteBuffer.allocateDirect(8 * Integer.BYTES).order(ByteOrder.nativeOrder());

    /** El buffer de la subida: los valores de UNA seccion (16 KB con lattice 16). */
    private static StorageBuffer uploadBuffer;

    /**
     * [DELTA] (2026-11-19, T3-w) **EL ALBEDO TIENE SU PROPIO BUFFER.**
     *
     * <p>{@code uploadBuffer} lo comparten la subida del CACHE (una seccion, offset 0) y la del
     * ALBEDO (hasta {@code ALBEDO_UPLOADS_PER_FRAME} secciones, un trozo cada una). Compartirlo
     * significa que el {@code reset()} de uno tira los offsets del otro y que una redimension del
     * albedo puede mover el buffer debajo de un dispatch del cache. Dos consumidores, dos buffers.</p>
     */
    private static StorageBuffer uploadBufferAlbedo;
    private static final ByteBuffer UPLOAD_STAGING =
            ByteBuffer.allocateDirect(OrganelliumField.SAMPLES_PER_SECTION * Integer.BYTES)
                    .order(ByteOrder.nativeOrder());
    /**
     * [DELTA] LUMINA 2.0 P2b-2 (2026-11-19): **EL READBACK ES UN ANILLO DE `framesNum` BUFFERS.**
     *
     * <p>EL DEFECTO QUE CIERRA (defecto 1 de la seccion 15.2): el readback se despachaba **solo con la
     * cola de horneado VACIA**, o sea solo con el jugador quieto. Andando la cola casi nunca esta
     * vacia => el cache casi no se escribe, y G12 mide un acierto sobre un cache que nunca se lleno.
     *
     * <p>POR QUE ES SEGURO LEERLO SIN ESPERAR: `Renderer.beginFrame` ya hace `vkWaitForFences` sobre
     * el fence de la ranura que va a reescribir, asi que al empezar el frame N el command buffer de
     * `framesNum` frames antes esta TERMINADO. Con un anillo de `framesNum` buffers, el slot `s` se
     * lee `framesNum` frames despues de haberse escrito: su fence ya se espero y el dato es el de la
     * GPU, sin ningun `vkWaitForFences` nuevo en el hilo de render (es el mismo patron que
     * `LodCulling.prepareAabbFrame`). (o_-)</p>
     *
     * <p>Y LO QUE NO PUEDE PASAR: guardar un tile que ya NO es el que se horneo con esa clave. Por eso
     * cada seccion del anillo se CANCELA (hash centinela) si se vuelve a hornear, si se sube del cache
     * o si la caja se mueve (el slot del anillo puede pasar a otra seccion). Un valor guardado con la
     * clave equivocada no da error: da luz equivocada al reabrir, que es peor. (x_x)</p>
     */
    private static final int RING_MAX = 4;
    private static int ringReadback;
    private static StorageBuffer[] readbackBuffers;
    private static ByteBuffer[] readbackStages;
    private static final int[][] RB_QUEUE = new int[RING_MAX][SLOTS * 3];
    private static final long[][] RB_HASH = new long[RING_MAX][SLOTS * 3];
    private static final int[] RB_COUNT = new int[RING_MAX];
    private static final long[] RB_FRAME = new long[RING_MAX];
    private static int rbNext;
    /** [DELTA] P2b-2: el ultimo frame que despacho un readback y cada cuantos se despacha uno. (o_-) */
    private static long rbUltimoFrame = -1;
    private static final int RB_CADA_FRAMES = 2;
    /** Las secciones del anillo que se cancelaron (su tile pudo cambiar antes de leerlo). (o_-) */
    private static long cacheDescartadas;

    static {
        java.util.Arrays.fill(RB_FRAME, -1L);
    }
    /** Las secciones que se suben desde el cache (no se hornean). */
    private static final int[] CACHED_QUEUE = new int[SLOTS * 3];
    private static int cachedCount;

    /**
     * [DELTA] LUMINA 2.0 P2b (2026-11-18): LAS SECCIONES SERVIDAS POR EL CACHE, ACUMULADO.
     *
     * <p>`cachedCount` se pone a 0 en cuanto `uploadCached` lo consume, asi que en la telemetria vale
     * siempre 0 y **no dice nada**. Medir el cache con el era medir el humo: el "762 -> 215 horneados"
     * de dos corridas sobre el mismo mundo parecia un 72 % de ahorro y era, sobre todo, el mundo ya
     * generado (la carpeta del cache estaba ahi, pero NADIE habia comprobado que se leyera).</p>
     */
    private static long cachedTotal;
    /** Las secciones horneadas (con su hash de contenido), para guardarlas en el cache. */
    private static final int[] SAVE_QUEUE = new int[SLOTS * 3];
    private static final long[] SAVE_HASH = new long[SLOTS * 3];
    private static int saveCount;
    private static long cacheUploads;
    private static long cacheSaves;
    private static boolean pipelineFailed;
    private static boolean layoutReady;
    private static long bakes;
    /** Horneados desde la ultima marca completa: el atlas esta entero al llegar a SLOTS. (o_-) */
    private static int bakesDesdeMundo;
    /**
     * [DELTA] P2 (2026-10-20): CUANTOS SPLATS CORRIERON (telemetria) y cuantas fuentes dinamicas
     * habia en el ULTIMO. El ultimo numero se usa para decidir si hay que correr el splat con CERO
     * fuentes (para resetear el composito) o si se puede saltar (el caso normal: la luz dinamica esta
     * apagada por defecto y el composito ya es el campo horneado).
     */
    private static long splats;
    private static int lastSplatSources;

    /**
     * [DELTA] P2 (2026-10-19): push constant del SPLAT = 8 ints = 32 bytes:
     * {@code orgX, orgY, orgZ} (la origen de la CAJA en secciones de mundo) y {@code count} (cuantas
     * fuentes dinamicas hay). Los rellenos sobran (el compute los exige a 4 bytes).
     * [DELTA] P3 (2026-10-20): despues del `count` va `kFar` (el peso de la luz TRANSPORTADA, un
     * float) => el push pasa a {orgX, orgY, orgZ, count, kFar, pad, pad, pad}.
     * [DELTA] LUMINA PERF (2026-12-02): **LA MASCARA YA NO VIAJA AQUI.** Son los OCHO uints de
     * parametros (32 B); la mascara de tiles sucios va en un SSBO (`dirtyMaskBuffer`), que no tiene el
     * techo del push y cuyo tamano sale de `SLOTS`. Con la mascara dentro el push era de 1.032 B.
     */
    private static final int SPLAT_PUSH_SIZE = 9 * Integer.BYTES;
    private static final ByteBuffer SPLAT_PUSH =
            ByteBuffer.allocateDirect(SPLAT_PUSH_SIZE).order(ByteOrder.nativeOrder());

    /**
     * [DELTA] P1 LUMINA-P (2026-11-17, noche 12): push constant de la REDUCCION = 4 uints = 16 B:
     * {@code srcDim, dstDim, tilesPerRow, _pad}. Con esos tres numeros el MISMO kernel hace 16->8,
     * 8->4, 4->2 y 2->1: no hay un shader por nivel. (o_-)
     */
    private static final int REDUCE_PUSH_SIZE = 4 * Integer.BYTES;
    private static final ByteBuffer REDUCE_PUSH =
            ByteBuffer.allocateDirect(REDUCE_PUSH_SIZE).order(ByteOrder.nativeOrder());

    /** [DELTA] P4 (2026-10-20): los push constants de la SUBIDA (la seccion) y del READBACK (el tamano del atlas). */
    // [DELTA] P4-fix (2026-10-20): el push de la SUBIDA es de 10 ints (40 bytes), NO de 8: el shader
    // (`field_upload.csh`) declara 10 uints y el codigo escribia 9 en un buffer de 8 => el noveno
    // putInt reventaba con BufferOverflowException, y como pasaba en CADA frame, el log se llenaba
    // de stack traces (eso era parte del "lag" que reporto el General).
    private static final int UPLOAD_PUSH_SIZE = 10 * Integer.BYTES;
    private static final ByteBuffer UPLOAD_PUSH =
            ByteBuffer.allocateDirect(UPLOAD_PUSH_SIZE).order(ByteOrder.nativeOrder());
    private static final ByteBuffer READBACK_PUSH =
            ByteBuffer.allocateDirect(MASK_INTS * Integer.BYTES).order(ByteOrder.nativeOrder());

    /** Los datos de cada seccion subida (el int[] de 512 muestras). */
    private static final int[][] CACHED_DATA = new int[SLOTS][];

    /**
     * [DELTA] S4-duodecies (2026-11-22) <b>LA SECCION DUEÑA DE CADA SLOT DEL ANILLO.</b>
     *
     * <p><b>EL BUG QUE CIERRA</b> (medido): el cache perdia casi todo lo que horneaba. En la sesion
     * real del General `sinGuardar=2682` contra `guardadas=?`, y en G12 el brazo frio guardaba 1167
     * de 3431 horneados. La causa era `cancelarAnilloEntero()`: al MOVERSE la caja (que pasa cada
     * pocos bloques de camara) se cancelaban <b>TODOS</b> los pendientes, aunque su seccion siguiera
     * siendo la dueña de su slot y su tile siguiera siendo el suyo. El slot es una mascara, pero
     * "mascara" no significa "ha cambiado de dueño": eso solo pasa cuando OTRA seccion hornea en
     * ese slot.</p>
     *
     * <p>Con este registro la cancelacion es selectiva: solo se tira lo que de verdad fue
     * sobrescrito. Es la diferencia entre "el cache casi no se llena" (G12 al 0-14 %) y un cache que
     * guarda la caja que el jugador acaba de ver.</p>
     *
     * <p>Se anota cuando un tile se escribe en el atlas: en el horneado y en la subida del cache.
     * `Integer.MIN_VALUE` = slot sin dueño conocido (nunca coincide con una seccion real). (x_x)</p>
     */
    /**
     * [DELTA] S4-quaterdecies (2026-11-22) <b>LA CLAVE CON LA QUE ESE SLOT YA SE GUARDO.</b>
     *
     * <p>MEDIDO en G12: el brazo caliente pedia `secY=15` en ficheros que existian con solo 2
     * entradas -o sea el frio NO guardo la caja entera, solo lo que le dio tiempo a drenar el anillo
     * de readback-. Con este registro la cobertura deja de depender del drenaje: un barrido cada
     * {@link #BARRIDO_CADA} frames encula <b>solo</b> las secciones cuyo tile tiene una clave distinta
     * de la ya guardada. En regimen cuesta CERO (todo coincide); al entrar a una zona nueva guarda lo
     * que falte sin esperar a que el anillo rote. (o_-)</p>
     */
    private static final long[] SLOT_SAVED_HASH = new long[SLOTS];
    /**
     * [DELTA] LUMINA PERF (2026-12-21): POOL DE `int[4096]` PARA EL READBACK DEL CACHE. Antes cada
     * tile extraido hacia `new int[SAMPLES_PER_SECTION]` (16 KB) => ~115 MB/s de basura y pausas de
     * GC de ~10 ms que caian dentro de `guardar`. El array vuelve al pool cuando el hilo de disco
     * termina de guardarlo. (^o^)
     */
    private static final java.util.concurrent.ConcurrentLinkedQueue<int[]> MUESTRAS_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /**
     * Cada cuantos frames se barre la caja buscando tiles sin guardar.
     *
     * <p>[DELTA] S5-A4 (2026-11-22): de 150 (5 s) a 60 (2 s). MEDIDO en la escena `visita`: con 5 s el
     * barrido solo guardo **384 de 1024** secciones en los 35 s de la primera estancia (el volcado de
     * `disco` lo confirma: `secY=14..17` con 256 entradas, ni una de la caja de arriba), asi que al
     * volver la mitad de las consultas eran `SIN-ENTRADA` aunque el cache estuviera bien escrito. El
     * objetivo del barrido es que al salir de una zona este TODO lo horneado; 2 s lo consigue dentro de
     * una visita normal y el coste es el mismo readback que ya se hacia. (x_x)</p>
     */
    private static final int BARRIDO_CADA = 60;

    // [DELTA] S5-A2 -> S5-A4c (2026-11-22) **AQUI VIVIA EL APLAZAMIENTO DEL HORNEADO Y SE QUITO.**
    //
    // Se anadio para que un horneado que llegaba mientras la rejilla se recolocaba no pagara el trabajo
    // del disco con una clave indecidible. MEDIDO en la escena `visita`: (a) el arreglo de raiz de verdad
    // era el hash POR SECCION (S5-A3: 12 -> 496 aciertos), y (b) el aplazamiento introdujo una ruta de
    // perdida: el aparcadero se llenaba y las secciones se tiraban SIN hornear (`tilesValidos=308` con
    // `apagados=716` y `pendientes=0`). Un "no lo se" se HORNEA (landmine 169) y no hay estado que pueda
    // perder una seccion: menos piezas, el mismo acierto. (x_x)


    /**
     * [DELTA] S4-quaterdecies: TOPE de tiles por barrido. Sin tope, al entrar a una zona nueva el
     * barrido encolaba las 1024 secciones y el readback las extrae TODAS en el hilo de render (16 MB de
     * memcpy) => un tiron cada 5 s. Con 192 por pasada (3 MB) el coste cabe en el frame y la caja
     * entera se guarda en 6 pasadas (30 s), que es de sobra para una sesion. (x_x)
     */
    private static final int BARRIDO_TOPE = 256;   // [DELTA] S5-A4: un readback cubre 1024 (o_-)

    private static int barridoCursor;
    /**
     * [DELTA] LUMINA PERF (2026-12-21): cuantos slots mira cada frame el barrido del cache. 32 es
     * 8000/32 = 250 frames por vuelta (~4 s a 60 fps) y ~0,03 ms/frame; antes era una pasada de las
     * 8.000 de golpe cada 60 frames (el pico de 5-6 ms). (o_-)
     */
    private static final int BARRIDO_SLOTS = 32;

    private static long ultimoBarrido;

    private static final int[] SLOT_SEC_X = new int[SLOTS];
    private static final int[] SLOT_SEC_Y = new int[SLOTS];
    private static final int[] SLOT_SEC_Z = new int[SLOTS];

    static {
        java.util.Arrays.fill(SLOT_SEC_X, Integer.MIN_VALUE);
        java.util.Arrays.fill(SLOT_SEC_Y, Integer.MIN_VALUE);
        java.util.Arrays.fill(SLOT_SEC_Z, Integer.MIN_VALUE);
    }

    /** Anota que el tile de esa seccion es el que hay AHORA en su slot del anillo. (o_-) */
    private static void anotarDuenoDelSlot(int wx, int wy, int wz) {
        int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        SLOT_SEC_X[slot] = wx;
        SLOT_SEC_Y[slot] = wy;
        SLOT_SEC_Z[slot] = wz;
    }

    /** true si el tile que hay en el slot sigue siendo el de ESA seccion. (o_-) */
    private static boolean sigueSiendoSuTile(int wx, int wy, int wz) {
        int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
        if (slot < 0 || slot >= SLOTS) {
            return false;
        }
        return SLOT_SEC_X[slot] == wx && SLOT_SEC_Y[slot] == wy && SLOT_SEC_Z[slot] == wz;
    }

    /** [DELTA] LUMINA PERF (2026-12-21): tareas de cache encoladas al hilo escritor (tope 256). (o_-) */
    private static final java.util.concurrent.atomic.AtomicInteger CACHE_PENDIENTES =
            new java.util.concurrent.atomic.AtomicInteger();

    /** El hilo que escribe el cache en disco (nunca el del render). */
    private static final java.util.concurrent.ExecutorService CACHE_WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "OrganelliumCache");
                t.setDaemon(true);
                return t;
            });

    // ---- [DELTA] C3: la lista de secciones sucias ----
    /**
     * [DELTA] F0 (2026-10-19): una bandera por slot del ATLAS (o sea, por anillo). La cola es la lista
     * compacta (el barrido de 256 es gratis, pero la cola evita recorrer las 256 por frame solo para
     * encontrar las pocas sucias).
     */
    private static final boolean[] DIRTY = new boolean[SLOTS];

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **LA SECCION QUE TOCA EL JUGADOR NO ESPERA A LA RAFAGA.**
     *
     * <p>MEDIDO en la sesion de las 13:46 (`run-client.log`): `cambio de bloque en (4,-3,-8)
     * horneado en **314 frame(s)**` y despues cinco cambios a 0 frames. La causa NO era el
     * horneado: `markDirtyAroundWorld` empuja la seccion cambiada, pero `encolarDirecto` salia por
     * `if (DIRTY[slot]) return;` porque la rafaga del arranque YA habia encolado las 8.000
     * secciones. La seccion se quedaba donde estuviera en esa cola y el jugador veia la luz vieja
     * mientras el campo horneaba dos minutos de mundo.</p>
     *
     * <p>ESTA BANDERA ES SOLO UNA VENTAJA: se pone al marcar un cambio de bloque y el bucle de
     * horneado la prefiere UNA vez (gana a `PRIORIDAD_CERCANIA`). Se apaga al sacarla de la cola.
     * No cambia QUE se hornea ni con que datos: solo el ORDEN. (o_-)</p>
     */
    private static final boolean[] URGENTE = new boolean[SLOTS];
    /** Cuantas secciones tienen `URGENTE` puesta (evita barrer la cola cuando no hay ninguna). */
    private static int urgentesPendientes;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>EL BORRADOR DEL "ESTA SECCION ENTRA".</b>
     *
     * <p>Existe para que mover la caja recorra la cola UNA vez. Antes se llamaba a
     * {@code removeQueueSlot(slot)} por cada seccion que entraba y cada llamada barria la cola
     * entera: con 400 que entran y 8.000 en cola son 3,2 millones de vueltas, y cada una con dos
     * divisiones (`ringSlot`). Solo se toca bajo `DIRTY_LOCK`. (x_x)</p>
     */
    private static final boolean[] ENTRAN_SLOTS = new boolean[SLOTS];

    /**
     * [DELTA] P7-fix (2026-10-20): EL TOPE DE LA COLA DE HORNEADO.
     *
     * <p>SON 2 x SLOTS, no SLOTS: la cola puede tener DOS entradas del mismo slot (la de la seccion
     * que salio y la de la que entro, si el mundo cambio entre medias) => con el tope viejo (256) la
     * cola se llenaba antes de tiempo y las secciones que sobraban se perdian (con el tile
     * invalidado => NEGRO PARA SIEMPRE).
     */
    private static final int QUEUE_MAX = SLOTS * 2;
    /** [DELTA] S5-V39: por encima de esto NO se ordena la cola (O(n^2) = 176 ms con 8000). (x_x) */
    private static final int ORDEN_MAX = 512;

    /**
     * [DELTA] P3-fix (2026-10-20): QUE TILES DEL ATLAS TIENEN DATO VALIDO (uno por slot del anillo).
     *
     * <p>POR QUE ESTE DATO HACE FALTA: el atlas es un ANILLO por seccion de MUNDO, asi que el tile de
     * un slot lo hereda la seccion que entra en la caja (con la luz que tenia antes, de otro sitio) y
     * las secciones que todavia no se han horneado tienen lo que hubiera en la imagen (basura). El
     * NEAR TIER no le importa (solo lee los tiles cerca de la camara, que estan horneados), pero el FAR
     * TIER lee TODO el atlas (2048 celdas x 64 muestras) => transportaba esa basura por todo el
     * volumen: el "velo gris fluctuante" en la noche y las cuevas que no estaban oscuras.
     *
     * <p>El far tier consulta esta mascara (un bit por slot) y las celdas cuyo tile no es valido no
     * aportan luz ni abren sus caras => la luz no se cuela por donde no hay dato.
     */
    private static final boolean[] BAKED = new boolean[SLOTS];
    /**
     * [DELTA] S5-V8 (2026-11-23) **EL HORNEADO NO ESCRIBE UN TILE NEGRO Y LO DA POR BUENO.**
     *
     * <p>MEDIDO en la planicie (16 antorchas aisladas, 32 de separacion): 4 secciones salian con su
     * pozo del campo y 12 con el tile COMPLETAMENTE VACIO (`maxTileLuma=0.00000`, sonda en
     * coordenadas de mundo). El horneado habia corrido (`horneadas=12641` para una caja de 8000),
     * pero esas secciones se hornearon ANTES de que el barrido de emisores escribiera su registro
     * (van a 4-16 slots por frame sobre 8000). El tile queda a cero y BAKED=true: el composito lo
     * lee, ve 0 y manda vanilla. Un tile valido y negro NO se reintenta nunca.</p>
     *
     * <p>La regla es la del proyecto -un "no lo se" se HORNEA- pero DESPUES: mientras el registro de
     * emisores de la seccion no este marcado, la seccion vuelve al fondo de la cola. El tope de
     * esperas evita que una seccion de un chunk que no carga nunca (sin emisores jamas) bloquee la
     * cola: pasadas {@link #ESPERAS_EMISORES_MAX} vueltas se hornea igual, como antes. (x_x)</p>
     */
    private static final int[] esperasEmisores = new int[SLOTS];
    /** Vueltas que una seccion puede esperar a que su registro de emisores este marcado. (o_-) */
    private static final int ESPERAS_EMISORES_MAX = 240;    /** La mascara empaquetada (256 bits = 8 uints), que es lo que se sube a la GPU. */
    /** [DELTA] S5-V38 (2026-11-24): el frame en que cada slot espero por ultima vez. Ver `bake`. (x_x) */
    private static final long[] esperaFrame = new long[SLOTS];
    private static long bakeStamp;
    /** [DELTA] S5-V39: secciones horneadas con la vecindad SIN registrar (la puerta, contada). */
    private static int sinEmisores;
    /**
     * [DELTA] LUMINA (2026-11-30): secciones que se SACARON de la cola sin hornear porque su rejilla
     * de ocupacion era la de cortesia. `>0` = el fantasma existia y esta puerta lo paro. (x_x)
     */
    private static int sinGrillaBake;

    /**
     * [DELTA] LUMINA (2026-11-30): <b>LA PUERTA DEL HORNEADO SIN REJILLA</b>, con interruptor.
     *
     * <p>ON (defecto): una seccion cuya rejilla de ocupacion es todavia la de cortesia (ceros porque
     * el chunk no estaba) NO se hornea; el composito entrega vanilla hasta que el dato llegue, y el
     * paso "no lo se -&gt; lo se" (`VoxelOccupancyBuffer.invalidaTile`) la re-encola sola. OFF: el
     * comportamiento anterior (se hornea a ciegas y la rejilla vacia se lee como aire).</p>
     *
     * <p>POR QUE HAY INTERRUPTOR: la puerta cambia CUANTO se hornea (medido en el banco: 30.000
     * secciones sacadas de la cola en 40 s), y su efecto VISUAL en partida esta SIN MEDIR. Si el
     * jugador reporta "la luz tarda en salir", `organellium.light.field.esperarGrilla=false` en el
     * archivo del motor devuelve el comportamiento viejo sin recompilar. (o_-)</p>
     */
    static final boolean ESPERAR_GRILLA =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.field.esperarGrilla", true);
    /** [DELTA] S5-V39: las esperas mas largas que ha necesitado una seccion, en frames. */
    private static int esperaMax;

    /**
     * [DELTA] LUMINA (2026-12-01) **EL DENOMINADOR DEL FANTASMA: cuantos tiles se hornearon con el
     * HALO A CIEGAS.**
     *
     * <p>La puerta {@link #ESPERAR_GRILLA} mira la rejilla de la SECCION, y hasta hoy nadie miraba la
     * de sus 26 VECINAS. Pero el march de oclusion del horneado las recorre, y `opacidadRel` devuelve
     * 0 (aire) cuando una seccion no tiene dato: una seccion propia con rejilla buena rodeada de
     * vecinas de cortesia hornea la luz ATRAVESANDO sus paredes, y eso se ve como luz donde no hay
     * fuente (el reporte que nos persigue desde el principio). Sin este contador, "el fantasma no
     * existe" y "el fantasma existe y no lo miramos" se ven igual en el log (landmine 222). (x_x)</p>
     */
    private static long haloDesconocido;

    /** [DELTA] LUMINA (2026-12-01): el peor halo medido (0..26) en la ventana. (o_-) */
    private static int haloPeor;

    /**
     * Cuantas de las 26 vecinas (fuera de la caja no cuentan: de ahi no va a llegar dato nunca) NO
     * tienen rejilla certificada. 0 = el horneado de esta seccion se puede creer su oclusion. (o_-)
     */
    static int vecinosSinGrilla(int sx, int sy, int sz) {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return 0;
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        int faltan = 0;
        for (int dy = -1; dy <= 1; dy++) {
            int wy = sy + dy;
            if (wy < oy || wy >= oy + VoxelOccupancyBuffer.BOX_Y) {
                continue;
            }
            for (int dz = -1; dz <= 1; dz++) {
                int wz = sz + dz;
                if (wz < oz || wz >= oz + VoxelOccupancyBuffer.BOX_Z) {
                    continue;
                }
                for (int dx = -1; dx <= 1; dx++) {
                    int wx = sx + dx;
                    if (wx < ox || wx >= ox + VoxelOccupancyBuffer.BOX_X) {
                        continue;
                    }
                    if ((dx | dy | dz) == 0) {
                        continue;           // la propia: esa ya la exige ESPERAR_GRILLA (o_-)
                    }
                    int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                    if (!EstadoSeccion.tieneOcupacion(slot, wx, wy, wz)) {
                        faltan++;
                    }
                }
            }
        }
        return faltan;
    }

    /** Turnos de {@link #turnoEmisores}: se hornea, se espera y sigue la cola, o se corta el frame. */
    static final int HORNEAR = 0;
    /** La seccion espera al registro de emisores: se deja en el fondo y el resto de la cola sigue. */
    static final int ESPERAR = 1;
    /** Ya espero en ESTE frame: no hay otra seccion y el horneado del frame se corta. (o_-) */
    static final int ESPERAR_CORTE = 2;

    /**
     * [DELTA] S5-V39 (2026-11-24): LA VECINDAD TIENE QUE ESTAR REGISTRADA, no solo la seccion.
     *
     * <p><b>LO QUE FALTABA</b>: el horneado de una seccion lee los EMISORES de sus 27 vecinas (el
     * halo). Mirar solo el slot propio deja dos agujeros: (1) el halo aporta luz, asi que una vecina
     * sin barrer deja el tile sin esa luz; (2) las vecinas pueden llegar antes o despues que la
     * propia. MEDIDO en la escena `estres` con el gate del slot propio: 16 de 24 emisores apagados
     * con `tilesValidos=8000`.</p>
     *
     * <p>Las vecinas FUERA de la caja no se esperan: de ahi no va a llegar dato nunca y el borde
     * esperaria para siempre. (x_x)</p>
     */
    static boolean vecindadLista(int sx, int sy, int sz) {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return true;                    // sin caja anclada no hay nada que esperar (ni slots)
        }
        for (int dy = -1; dy <= 1; dy++) {
            int wy = sy + dy;
            if (wy < oy || wy >= oy + VoxelOccupancyBuffer.BOX_Y) {
                continue;
            }
            for (int dz = -1; dz <= 1; dz++) {
                int wz = sz + dz;
                if (wz < oz || wz >= oz + VoxelOccupancyBuffer.BOX_Z) {
                    continue;
                }
                for (int dx = -1; dx <= 1; dx++) {
                    int wx = sx + dx;
                    if (wx < ox || wx >= ox + VoxelOccupancyBuffer.BOX_X) {
                        continue;
                    }
                    if ((ValidezSlots.bits(VoxelOccupancyBuffer.ringSlot(wx, wy, wz))
                            & ValidezSlots.BIT_EMISORES) == 0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * [DELTA] S5-V38 (2026-11-24): que hacer con una seccion sacada de la cola cuyo registro de
     * emisores todavia no esta marcado.
     *
     * <p><b>EL BUG QUE CIERRA</b> (medido en la escena `estres`: 23 de 33 luces apagadas y
     * `tilesValidos=8000`): la cola es LIFO, asi que re-encolar la seccion que espera la dejaba
     * ARRIBA otra vez, el bucle la volvia a sacar y las {@link #ESPERAS_EMISORES_MAX} esperas se
     * gastaban en UN SOLO frame. La seccion se horneaba NEGRA con el registro vacio, su tile quedaba
     * `BAKED=true` y no se reintentaba nunca. El tope tiene que contar FRAMES, que es lo que dice su
     * javadoc ("240 vueltas"), no iteraciones del bucle. (x_x)</p>
     *
     * @param listo lo que diga {@link #vecindadLista} para esta seccion.
     * @return {@link #HORNEAR}, {@link #ESPERAR} o {@link #ESPERAR_CORTE}.
     */
    static int turnoEmisores(int slot, boolean listo, long stamp) {
        if (listo) {
            esperasEmisores[slot] = 0;
            return HORNEAR;
        }
        if (esperasEmisores[slot] >= ESPERAS_EMISORES_MAX) {
            sinEmisores++;                  // se agoto la paciencia: se hornea a ciegas (y se cuenta)
            return HORNEAR;
        }
        if (esperaFrame[slot] == stamp) {
            return ESPERAR_CORTE;
        }
        esperaFrame[slot] = stamp;
        esperasEmisores[slot]++;
        if (esperasEmisores[slot] > esperaMax) {
            esperaMax = esperasEmisores[slot];
        }
        return ESPERAR;
    }

    private static final int[] BAKED_MASK = new int[MASK_INTS];
    private static final ByteBuffer BAKED_STAGING =
            ByteBuffer.allocateDirect(MASK_INTS * Integer.BYTES).order(ByteOrder.nativeOrder());
    private static StorageBuffer bakedMaskBuffer;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>LA MASCARA DE TILES SUCIOS, EN UN BUFFER.</b>
     *
     * <p><b>QUE ARREGLA</b>: viajaba en los push constants del splat y del blur (250 uints = 1.000 B,
     * 1.032 B con los parametros). El minimo que la API obliga a soportar son 128 B y en escritorio casi
     * todas dan 256, o sea que el limite se pasaba por 4x y <b>NADIE lo comprobaba</b>: en una tarjeta
     * que lo rechace el pipeline no se crea y el campo se queda muerto. Ademas el blur declaraba
     * {@code mask[32]} mientras Java empujaba 250 uints: leia fuera de su array declarado.</p>
     *
     * <p><b>POR QUE ES EL PRERREQUISITO DE LA CAJA CONFIGURABLE</b>: la mascara crece con la caja
     * (24^3 = 1.728 B, 32^3 = 4.096 B). En un buffer el tamano lo deriva Java de {@code SLOTS} y no hay
     * techo. (^_^)</p>
     */
    private static StorageBuffer dirtyMaskBuffer;
    private static final ByteBuffer DIRTY_STAGING =
            ByteBuffer.allocateDirect(MASK_INTS * Integer.BYTES).order(ByteOrder.nativeOrder());

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>LA LISTA COMPACTA DE TILES SUCIOS (la que despacha el blur).</b>
     *
     * <p><b>POR QUE UNA LISTA Y NO LA MASCARA</b>: con la mascara, el despacho del difuminado tiene que
     * recorrer el atlas entero (el shader no sabe que tiles estan puestos sin mirarlos uno a uno): 64 x
     * 8.000 = 512.000 grupos por pasada y dos pasadas por frame, para trabajar en OCHO tiles. Con la
     * lista, el despacho es {@code (64, nTiles)} = 512 grupos y el trabajo util es el mismo. El
     * lanzamiento sobrante crece con la caja (con 24 son 1,77 millones).</p>
     *
     * <p><b>QUIEN LA LLENA</b>: {@code subirMascaraSucia}, de la MISMA mascara y en el MISMO frame que
     * el splat. Las dos cosas tienen que salir del mismo dato o el blur difuminaria tiles que el splat
     * no recompuso (y el suavizado se acumularia sobre si mismo). (o_-)</p>
     */
    private static StorageBuffer dirtyListBuffer;
    private static final ByteBuffer LISTA_STAGING =
            ByteBuffer.allocateDirect(VoxelOccupancyBuffer.SLOTS * Integer.BYTES)
                    .order(ByteOrder.nativeOrder());
    /** Cuantos tiles hay en la lista de este frame (lo que se despacha). (o_-) */
    private static int listaSuciosCount;
    /** [DELTA] P4-fix: el ultimo numero de tiles validos que se logueo (para no spamear). */
    private static int lastValidosLog = -1;
    private static long lastValidosLogNs;
    /**
     * [DELTA] F0 (2026-10-19): la cola guarda la SECCION DE MUNDO de cada entrada (3 ints), no el slot.
     *
     * <p>POR QUE LA SECCION Y NO EL SLOT: si la caja se mueve entre el marcado y el horneado, un slot
     * relativo a la caja apuntaria a otra seccion (la luz caeria en el lugar equivocado). Con la
     * seccion de mundo, el horneado usa la seccion que se marco, y el compute la descarta si ya no esta
     * dentro de la caja.
     */
    private static final int[] QUEUE = new int[QUEUE_MAX * 3];
    private static int queueCount;

    // ================== [DELTA] S5-D2 (2026-11-23): LO QUE QUEDA DETRAS NO SE HORNEA (⌒‿⌒) ==================
    //
    // QUE ARREGLA: el General pidio "si no ve las luces para nada (como la de las cuevas), que no se
    // calculen". El caso seguro y medible es el HEMISFERIO TRASERO: un cambio de luz detras de la
    // camara no aporta a ningun pixel (el bloom tiene su propia oclusion desde el ojo, y la luz
    // directa no cruza la pared). Diferirlo ahorra ese horneado mientras no se gira.
    //
    // POR QUE EL CONO Y NO EL FRUSTUM DEL RENDER: el frustum vive en `net/vulkanmod/**` (track ajeno)
    // y su convencion de matrices hay que medirla. Un cono trasero de ~120 grados es un SUPERCONJUNTO
    // conservador: nunca difiere algo que se pueda ver, solo lo que esta claramente a la espalda.
    // La cueva DETRAS DE UNA PARED DELANTE sigue sin cubrirse: eso exige el frustum + oclusion del
    // render y queda declarado como pendiente.
    //
    // LO QUE NO SE DIFIERE NUNCA: la capa que ENTRA al mover la caja (`markDirtyOnBoxMove` escribe la
    // cola directa), porque ahi esta el parche negro de P7-fix. Solo se difieren los cambios de mundo
    // (`pushDirty`).
    private static final int[] DEFERRED = new int[QUEUE_MAX * 3];
    private static int deferredCount;
    private static final boolean[] DEFERRED_MARCA = new boolean[SLOTS];
    /** 1 = diferir lo que esta detras (default; OFF es el brazo del A/B). */
    private static final boolean DIFERIR_ATRAS =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.diferirAtras", "true"));
    /**
     * [DELTA] S1-ter (2026-12-15): 1 = SOLTAR la pagina de lo que queda detras. Medido con el
     * instrumento del atlas: son 330 tiles de 2.953 validos => ~11 MB. OFF por defecto hasta que
     * la foto juzgue el salto al volver a mirar (cae a la luz de vanilla por cobertura 0, nunca
     * a negro). (o_-)
     */
    private static final boolean SOLTAR_ATRAS =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.light.atlas.soltar", false);
    /**
     * [DELTA] S5-D2b (2026-11-23): EL FRUSTUM EXACTO.
     *
     * <p>[DELTA] LUMINA PERF (2026-12-03): <b>ENCENDIDO POR DEFECTO.</b> Estaba apagado "hasta
     * validar la convencion", pero nadie publicaba la matriz: el camino no existia y no habia nada
     * que validar. Ahora la publica el feed cada frame desde la MISMA proyeccion que usa el terreno
     * (`VRenderSystem.projectionMatrix` x model-view del evento), y el que decide es
     * `valeHornearAhora`. Se puede apagar con {@code organellium.light.field.frustum=false}. (o_-)</p>
     */
    private static final boolean FRUSTUM_EXACTO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.frustum", "true"));
    /**
     * [DELTA] S5-B1 (2026-11-23): EL A/B DEL PRE-PASE DE VECINAS, EN CALIENTE.
     *
     * <p>El pre-pase solo es una optimizacion si el bucle de 27 vecinas por muestra es caro. Para
     * medirlo hace falta apagarlo SIN recompilar: viaja en el push constant (10º uint), no en un
     * `#define`. `false` = el camino viejo (recorre las 27 siempre). (o_-)</p>
     */
    private static final boolean FILTRAR_VECINAS =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.light.field.vecinas", true);

    /**
     * [DELTA] LUMINA (2026-11-30): **CUANTOS TAPS LEE EL VERTICE DEL TERRENO** (8, 4 o 1).
     *
     * <p><b>POR QUE EXISTE</b>: el A/B sin tope de fps (`lagA..lagF`) cerro que el campo cuesta
     * +10,00 ms por frame y que TODO es trabajo por vertice del terreno: mirando al CIELO el frame
     * vale 3,38 ms (igual que con el campo apagado) y `splat`/`blur`/horneado valen ~0. El muestreo
     * son 8 `texelFetch` por vertice contra un atlas de 131 MB, y con la rejilla centrada
     * (`rel - 0.5`) `fr` vale 0,5 en los tres ejes => los 8 corners pesan y NINGUNO se salta.</p>
     *
     * <p>8 = trilineal (IDENTIDAD bit a bit: el shader ni entra al `if`). 4 = nearest en Y. 1 =
     * nearest en los tres ejes. Se normaliza a esos tres valores para que un numero raro del archivo
     * no deje el muestreo a medias. Lo lee `Uniforms.vec1f_uniformMap` por nombre (`u_OrgTaps`) y el
     * shader solo lo usa con `conGradiente == false` (entidades intactas). (o_-)</p>
     */
    private static final int TAPS = normalizaTaps(
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.light.field.taps", 8));

    /**
     * [DELTA] LUMINA (2026-11-30): el `vec4` de `u_OrgTaps` que viaja en el UBO del VERTICE del
     * terreno. Se escribe UNA vez (el valor es de arranque, no por frame) y se publica como
     * `MappedBuffer` porque `Uniforms.vec4f_uniformMap` resuelve vec4 por buffer mapeado. (o_-)
     */
    private static final MappedBuffer TAPS_BUF = tapsBufInicial();

    private static MappedBuffer tapsBufInicial() {
        MappedBuffer b = new MappedBuffer(4 * Float.BYTES);
        // OJO: `putFloat(i, v)` toma `i` como OFFSET EN BYTES, no como indice de float (el bug que
        // dejo el vec4 con basura en `setOrigin`): 0, 4, 8, 12. (o_O)
        b.putFloat(0, (float) TAPS);
        // [DELTA] LUMINA PERF (2026-12-21): y = 1 si el atlas de BRICKS esta activo. El vertex del
        // terreno lo usa para no entrar en la rama del brick cuando esta apagado (default): se
        // ahorra un hash FNV + un texelFetch + claves por vertice. (o_-)
        b.putFloat(4, BrickAtlasGpu.activo() ? 1.0f : 0.0f);
        b.putFloat(8, 0.0f);
        b.putFloat(12, 0.0f);
        return b;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): **EL ATLAS DE ESQUINAS** (el promedio 2x2x2 del composito
     * por ESQUINA de bloque, precalculado por `field_corner.csh`).
     *
     * <p><b>POR QUE</b>: MEDIDO en vista 24 (ablacion con una constante en lugar del muestreo) el
     * muestreo del campo por vertice cuesta ~0,93 ms de GPU (opaco 2,23 -> 1,46 ms). Son 8
     * `texelFetch` contra el atlas de 125 MB por vertice, y el vertice del terreno cae en una
     * esquina con `fr = 0,5`: el resultado es el promedio de las 8 muestras alrededor de la esquina,
     * el mismo numero que comparten las 24-48 caras de esa esquina. Aqui se guarda UNA vez y el
     * vertex lee UN texel (`Sampler12`).</p>
     *
     * <p><b>CUANDO SE USA</b>: solo con TODOS los tiles frescos (`u_OrgTaps.z = 1`). Cualquier
     * escritura del composito (horneado, splat, blur, suelta de pagina) marca sucias las esquinas
     * dependientes; mientras quede alguna sucia (o haya habido cambio este frame) el vertex usa el
     * camino de 8 taps de siempre: cero regresion. (o_-)</p>
     *
     * <p><b>MEDIDO Y APAGADO POR DEFECTO (21-12)</b>: A/B pareado limpio a vista 24 (1280x720,
     * `z-v24-sin` con este flag OFF contra `z-v24-esquinas` con ON, misma GPU): ON 224 fps, GPU
     * 3,758 ms, CPU-busy 2,082 contra OFF 244 fps, GPU 3,614 ms, CPU-busy 1,602. El `opaco` por
     * ventana es IDENTICO (1,78/1,79/2,08/2,19 contra 1,78/1,79/1,92/2,11): los 8 `texelFetch` de
     * una esquina caen en 2-4 lineas de cache del mismo tile, asi que 8 o 1 valen lo mismo; y la
     * ablacion de 0,93 ms era la COMPOSICION que cuelga de `fld.a`, no el muestreo. Encima cuesta
     * 126 MB y ~1 ms de GPU por frame mientras rellena la cola tras mover la caja. Se queda como
     * experimento con flag (OFF), no como camino por defecto. (x_x)</p>
     */
    private static final boolean ESQUINAS = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.light.field.corner", false);
    /** El slot del selector = binding del `@Sampler` en `TerrainPipelineBase`. (o_-) */
    private static final int SLOT_ESQUINAS = 12;
    private static VulkanImage esquinas;
    private static ComputePipeline cornerPipeline;
    /** Tiles de esquina filtrados por frame (tope); en regimen no se procesa ninguno. (o_-) */
    private static final int CORNER_BUDGET = 512;
    private static final int CORNER_GRUPO = 64;
    private static final int CORNER_TROZOS_POR_TILE = (TILE_W / CORNER_GRUPO) * TILE_H;
    private static final int CORNER_PUSH_SIZE = 4 * Integer.BYTES;
    private static final ByteBuffer CORNER_PUSH =
            ByteBuffer.allocateDirect(CORNER_PUSH_SIZE).order(ByteOrder.nativeOrder());
    /** Un bit por slot del anillo: esquinas que no reflejan ya el composito. (o_-) */
    private static final int[] ESQUINAS_SUCIAS = new int[MASK_INTS];
    private static StorageBuffer cornerListBuffer;
    private static final ByteBuffer CORNER_LIST_STAGING =
            ByteBuffer.allocateDirect(CORNER_BUDGET * Integer.BYTES).order(ByteOrder.nativeOrder());
    /**
     * [DELTA] LUMINA PERF (2026-12-21): reloj del deferido. Una suelta de pagina (`soltar`) puede
     * llegar de otro hilo y su bind a CERO se envia en el `flush` del final del tick: la esquina
     * dependiente NO se puede recalcular hasta que el composito ya este a cero (2 frames). (o_-)
     */
    private static volatile long esquinasEpoch;
    private static volatile long esquinasUltimoCambio = -10L;
    private static boolean esquinasFrescas;
    private static long esquinasTiles;
    private static long esquinasFramesListos;
    private static boolean esquinasTraza;

    /** Coseno del borde del cono trasero: -0,5 = 120 grados de apertura total. */
    private static final float COS_TRASERO = -0.5f;
    /** Al girar mas de ~25 grados se vuelcan las diferidas (cos 25 = 0,906). */
    private static final float COS_VOLCADO = 0.906f;
    /** La mirada de la camara, del frame; la pone `tick`. */
    private static float lookX;
    private static float lookY;
    private static float lookZ;
    private static boolean lookValida;
    private static float ultimoLookX;
    private static float ultimoLookY;
    private static float ultimoLookZ;
    private static boolean ultimoLookValida;
    /** La camara del frame (para la geometria del cono). */
    private static double camFieldX;
    private static double camFieldY;
    private static double camFieldZ;

    /**
     * [DELTA] S5-D2: ¿el punto (sx,sy,sz) esta DETRAS del cono trasero? Funcion PURA (se prueba sin
     * GPU). Un punto pegado a la camara NO se difiere (la direccion no esta definida). (o_-)
     */
    static boolean detras(double cx, double cy, double cz, double lx, double ly, double lz,
                          double sx, double sy, double sz, float cosTrasero) {
        double dx = sx - cx;
        double dy = sy - cy;
        double dz = sz - cz;
        double d2 = dx * dx + dy * dy + dz * dz;
        if (d2 < 1.0) {
            return false;                 // pegado a la camara: no se difiere
        }
        return (dx * lx + dy * ly + dz * lz) / Math.sqrt(d2) < cosTrasero;
    }

    private static void diferir(int wx, int wy, int wz) {
        int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
        if (DEFERRED_MARCA[slot]) {
            return;                       // ya esta diferida
        }
        if (deferredCount >= QUEUE_MAX) {
            // Sin hueco: se encola normal. Un diferido NUNCA se pierde (misma ley que la cola).
            encolarDirecto(wx, wy, wz);
            return;
        }
        DEFERRED_MARCA[slot] = true;
        DEFERRED[deferredCount * 3] = wx;
        DEFERRED[deferredCount * 3 + 1] = wy;
        DEFERRED[deferredCount * 3 + 2] = wz;
        deferredCount++;
        // [DELTA] S1-ter (2026-12-15): la seccion queda DETRAS => su tile puede volver a CERO. La
        // mascara de validez la excluye del splat en el mismo frame (se sube cada frame desde
        // BAKED) y el horneado la re-reclama sola cuando vuelva: entra por esta misma lista.
        if (SOLTAR_ATRAS && BAKED[slot] && ResidenciaAtlas.actual() != null) {
            BAKED[slot] = false;
            ResidenciaAtlas.actual().soltar(slot);
            marcarEsquinasDeSlot(slot);
        }
    }

    /** [DELTA] S5-D2: al girar (o al mover la caja) las diferidas vuelven a la cola. (o_-) */
    private static void volcarDiferidas() {
        for (int i = 0; i < deferredCount; i++) {
            int wx = DEFERRED[i * 3];
            int wy = DEFERRED[i * 3 + 1];
            int wz = DEFERRED[i * 3 + 2];
            DEFERRED_MARCA[VoxelOccupancyBuffer.ringSlot(wx, wy, wz)] = false;
            encolarDirecto(wx, wy, wz);
        }
        deferredCount = 0;
    }

    private static void limpiarDiferidas() {
        for (int i = 0; i < deferredCount; i++) {
            DEFERRED_MARCA[VoxelOccupancyBuffer.ringSlot(
                    DEFERRED[i * 3], DEFERRED[i * 3 + 1], DEFERRED[i * 3 + 2])] = false;
        }
        deferredCount = 0;
    }

    private static long bakesTotal;
    private static long bakesSkippedFrames;
    /** [DELTA] 2026-10-19: cuantas veces se movio la caja (telemetria del ancla; ver `tick`). */
    private static long boxMoves;

    /** Ultimo origen visto: si la caja se movio, el mapeo slot -> seccion es OTRO => todo sucio. */
    private static int lastOriginSx = Integer.MIN_VALUE;
    private static int lastOriginSy;
    private static int lastOriginSz;
    /** Ultimo alcance horneado: si cambia, TODOS los valores guardados son de otro falloff. */
    private static int lastRange = -1;

    /**
     * [DELTA] C3: candado de la cola de sucios. Los EVENTOS de bloque (colocar/romper) llegan en el
     * hilo del SERVIDOR y el horneado corre en el del RENDER (mismo JVM en singleplayer): sin candado,
     * `queueCount` se corrompe y una seccion marcada se pierde (o el indice se sale del array). El
     * candado se toma pocas veces por cambio, no por frame.
     */
    private static final Object DIRTY_LOCK = new Object();

    /**
     * [DELTA] C3: posiciones de bloque que cambiaron, pendientes de traducir a secciones sucias.
     *
     * <p><b>Por que una cola y no marcar directo desde el evento</b>: `BlockEvent.BreakEvent` y
     * `EntityPlaceEvent` se disparan ANTES del cambio. Marcar ahi haria hornear el estado VIEJO y la
     * actualizacion real volveria a esperar el barrido de la grilla (~1 s). Con la cola, el drenado
     * ocurre en el tick del render SIGUIENTE, cuando el mundo ya cambio.
     */
    // [DELTA] S5-V44 (2026-11-24): 256 -> 4.096. Con 768 huecos, un `fill` de plataforma (20.000
    // bloques) desbordaba la cola y los cambios de las LUCES que llegaban despues se descartaban.
    // 4.096 huecos = 48 KB: absorbe una escena normal y, si no llega, el descarte ya no pierde el
    // dato (invalida el sello y el barrido relee). (x_x)
    private static final int[] PENDING_BLOCKS = new int[4096 * 3];
    private static int pendingBlocks;

    // ---- [DELTA] 2026-10-19: LATENCIA (el instrumento) ----
    /**
     * [DELTA] 2026-10-19: contador de FRAMES. Sirve para medir la latencia entre "el cambio de bloque
     * se aplico" y "su seccion se horneo" (que es lo que el General ve como "la luz tarda un
     * segundo"). No es un invento: es el unico numero que responde la pregunta.
     */
    private static long frame;
    /** [DELTA] 2026-10-19: cambios de bloque aplicados AL INSTANTE (por el drenado). */
    private static long changesInstant;
    /** [DELTA] 2026-10-19: frame en el que se aplico el ULTIMO cambio de bloque. */
    private static long changeFrame = -1;
    /** [DELTA] 2026-10-19: seccion del ultimo cambio (para poder medir cuando se horneo). */
    private static int changeSecX = Integer.MIN_VALUE;
    private static int changeSecY;
    private static int changeSecZ;
    /** [DELTA] 2026-10-19: latencia medida (en frames) del ultimo cambio: -1 = todavia no se horneo. */
    private static long changeLatencyFrames = -1;
    /** [DELTA] 2026-10-19: cuantas latencias se han medido (y cuantas salieron en el mismo frame). */
    private static long latencySamples;
    private static long latencySameFrame;

    private static boolean traced;
    /**
     * [DELTA] P7 (2026-10-20): LA VERSION DEL MUNDO (los emisores o la geometria cambiaron).
     *
     * <p>Se incrementa cada vez que se marca una seccion como sucia (que pasa cuando cambian los
     * emisores de una seccion, cuando cambia su solidez, o cuando el jugador coloca/rompe un bloque).
     * El far tier depende SOLO de eso (no de los valores horneados) => con esta version el gather no
     * se recalcula frame a frame para obtener el mismo resultado.
     */
    private static long worldVersion;
    /** La ultima version del mundo que vio el far tier (para no recalcularlo si no cambio nada). */
    private static long lastFarVersion = -1;
    /** [DELTA] S4-septies (2026-11-21): cuando se dejo correr el gather (la cadencia del incendio). */
    private static long lastGatherMs;

    /**
     * [DELTA] S4-octies (2026-11-21) **EL COALESCER DEL REFRESCO DE SECCIONES.**
     *
     * <p>MEDIDO en la partida del General con 297 emisores: `grillaRefrescos=37464` en 3 min (~208/s) y
     * cada refresco son DOS barridos de 4.096 bloques (la grilla + la lista de emisores). El primer
     * cambio de una seccion sigue siendo instantaneo; los siguientes dentro de la ventana se acumulan
     * (la relectura completa los ve todos). 0 = sin coalescer (el A/B). Log: `coalescidos=`.</p>
     */
    public static final int REFRESCO_MIN_MS = Math.max(0, Math.min(2000,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.light.grilla.coalesce.ms", 250)));

    /** La ultima seccion refrescada en cada slot del anillo y cuando (el coalescer). (o_-) */
    private static final long[] SLOT_KEY = new long[VoxelOccupancyBuffer.SLOTS];
    private static final long[] SLOT_MS = new long[VoxelOccupancyBuffer.SLOTS];
    /** Cuantos cambios de bloque se acumularon en la ventana (telemetria). (o_-) */
    private static long coalescidos;

    /**
     * [DELTA] LUMINA PERF (2026-12-02): **CAMBIOS QUE NO TOCAN LA LUZ Y AUN ASI LA REHORNEABAN.**
     *
     * <p>MEDIDO en la partida del General (`run-client.log`, 00:39-00:40, con 3.361 emisores de
     * fuego y lava): los tramos de TARJETA del campo dieron `horneado=3,66  fuentes=1,20
     * splat=1,04  blur=2,55 ms` (p50) = 8,87 ms sobre un frame de 13,45 ms: el 68 % del frame era
     * el campo, y el horneado no bajaba nunca porque la cola no se vaciaba (`pendientes=1.436..
     * 1.749` con el tope en 8 secciones/frame).</p>
     *
     * <p>LA CAUSA: el fuego y la lava CAMBIAN DE ESTADO SIN CAMBIAR DE LUZ. Un bloque de fuego
     * envejece (`age` 0..15), la lava cambia de nivel, el trigo crece: cada uno de esos cambios
     * llega al cliente por `setServerVerifiedBlockState` y se trataba como si la luz hubiera
     * cambiado =&gt; 27 secciones sucias (la seccion y su halo) y dos relecturas de 4.096 bloques.
     * Con 3.000 bloques ardiendo eso es un chorro continuo que el tope de 8 no alcanza.</p>
     *
     * <p>LA REGLA (exacta, no una aproximacion): la luz del campo es funcion de (a) lo que EMITE el
     * bloque, (b) lo que OCLUYE y (c) el albedo del rebote. Si `getLightEmission()` y
     * {@link VoxelOccupancy#codigoDe} no cambian -y el rebote esta apagado, que es el default- el
     * horneado daria BIT A BIT el mismo resultado. Saltarselo no es "no actualizar la luz": es no
     * rehornear algo que ya esta bien. (o_-)</p>
     */
    private static long neutros;
    // [DELTA] S5-V43 (2026-11-24) **EL CAMBIO ACUMULADO SE VUELCA O SE PIERDE.**
    //
    // MEDIDO en la escena `estres`: la mitad de las secciones quedaba con el tile NEGRO
    // (`v=0x0`, `autoridad=0`) aunque su bloque existe y vanilla lo enciende. El coalescer decide
    // "este cambio lo vera el refresco de despues" y ese refresco solo llega si HAY OTRO CAMBIO:
    // con un `setblock` suelto (una antorcha) dentro de la ventana de 250 ms no llega nunca, y el
    // sello ya esta puesto => la seccion no se vuelve a mirar. Aqui se apunta la seccion acumulada
    // y se vuelca cuando la ventana vence, que es lo que el comentario del coalescer prometia. (x_x)
    private static final boolean[] COAL_PEND = new boolean[VoxelOccupancyBuffer.SLOTS];
    private static final int[] COAL_POS = new int[VoxelOccupancyBuffer.SLOTS * 3];
    /** Cuantos volcados del coalescer se hicieron (telemetria: si es 0, no habia acumulados). (o_-) */
    private static long vuelcos;
    /** [DELTA] S5-V44: cambios de bloque descartados por la cola llena (y re-leidos por el sello). */
    private static long descartados;
    /** [DELTA] S4-ter (2026-11-20): cuando se imprimio la telemetria del far tier por ultima vez. */
    private static long lastFarLogNs;
    /**
     * [DELTA] P6 (2026-10-20): ultima vez que se imprimio la telemetria periodica (ns).
     *
     * <p>EMPIEZA EN 0, NO EN {@code Long.MIN_VALUE}: con {@code Long.MIN_VALUE} la resta
     * {@code nowNs - lastTelemetryNs} DESBORDA (el resultado es negativo) => la comparacion
     * {@code > 3e9} nunca es cierta => la telemetria se imprimia UNA vez y jamas mas (medido: el
     * primer log trajo los numeros del primer tick y despues silencio).
     */
    private static long lastTelemetryNs;

    /** [DELTA] L2-P9: se llama al publicar la telemetria: la ventana empieza de cero. */
    private static void reiniciarVentanaBakes() {
        bakesVentanaMax = 0;
        bakeMsVentanaMax = 0.0;
        bakesVentana = 0;
    }
    /** Traza de `u_OrgField`: se loguea cuando CAMBIA (bounded), para poder verificarlo en el momento
     * de la foto y no solo en el primer frame. */
    private static int originLogs;
    private static int lastLoggedX = Integer.MIN_VALUE;
    private static int lastLoggedY;
    private static int lastLoggedZ;

    private OrganelliumField() {
    }

    public static VulkanImage image() {
        return image;
    }

    public static boolean ready() {
        return image != null && layoutReady;
    }

    /**
     * El TOPE del alcance de la luz directa, en bloques.
     *
     * <p>[DELTA] P1 (2026-10-20): antes era el radio de la luz DINAMICA (el slider del jugador). Ahora
     * es el tope: el alcance real de un emisor es su NIVEL (14-15, el de vanilla) y este valor solo lo
     * recorta (sirve para el A/B). Con 15 el halo de un cambio son 27 secciones, no 125.
     */
    public static int range() {
        if (RANGE_OVERRIDE > 0) {
            return Math.max(4, Math.min(RANGE_MAX, RANGE_OVERRIDE));
        }
        return LIGHT_LEVEL_MAX;
    }

    /** Cuantos anillos de secciones hay que mirar (y marcar sucios) para cubrir el alcance. */
    public static int halo() {
        int nb = (range() + 15) / 16;
        return Math.max(1, Math.min(4, nb));
    }

    /**
     * El trabajo por frame: asegura la textura y hornea las secciones SUCIAS (hasta
     * {@link #BAKES_PER_FRAME}).
     *
     * <p>[DELTA] P2 (2026-10-20): ademas del horneado, corre el SPLAT de la luz dinamica (la
     * antorcha en la mano y los mobs van al MISMO volumen que la luz del mundo). Por eso el metodo
     * necesita el numero de fuentes dinamicas y la posicion de la camara (las fuentes llegan
     * RELATIVAS a la camara y el campo trabaja en mundo).
     *
     * @param dynSources cuantas fuentes dinamicas hay este frame (0 = ninguna).
     * @param camX la posicion de la camara en el mundo.
     */
    /**
     * [DELTA] LUMINA PERF (2026-12-01): MARCA DE TARJETA dentro del campo (ver `FrameTimer.MARCAS`).
     *
     * <p>Se llama SIEMPRE, corra o no el pase: una marca que falta tumba la lectura de las ocho. Un
     * tramo de 0,00 ms no es un error, es la verdad (ese pase no corrio). (o_-)</p>
     */
    private static void marcaGpu(VkCommandBuffer cb, int marca) {
        if (cb == null) {
            return;
        }
        long tMarca = MedidorCampo.t();
        net.vulkanmod.vulkan.FrameTimer t = net.vulkanmod.vulkan.FrameTimer.instance();
        if (t != null) {
            t.cmdMarca(cb, net.vulkanmod.vulkan.Renderer.getCurrentFrame(), marca);
        }
        MedidorCampo.suma(MedidorCampo.MARCAS_GPU, tMarca);
    }

    public static void tick(VkCommandBuffer cb, int dynSources, double camX, double camY, double camZ,
                            float lx, float ly, float lz) {
        if (!ENABLED || cb == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-21): frame de las esquinas. (o_-)
        esquinasEpoch++;
        // [DELTA] DISECCION (2026-12-20): reloj del tick y lo acumulado antes de el, para cerrar el
        // RESTO (trabajo no atribuido a ninguna pieza). Va al PRINCIPIO: incluye la camara/mirada. (o_-)
        long tTodo = MedidorCampo.t();
        long acumInicio = MedidorCampo.totalAcum();
        long tMirada = MedidorCampo.t();
        // [DELTA] LUMINA PERF (2026-12-01): entrada del reparto de la TARJETA (ver `FrameTimer.MARCAS`). (o_-)
        marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_ENTRADA);
        // [DELTA] S5-D2 (2026-11-23): la camara y la mirada del frame. Se guardan aqui porque
        // `pushDirty` (que puede llegar desde el mixin de cambio de bloque) no las tiene. Al girar
        // mas de ~25 grados, las secciones DIFERIDAS vuelven a la cola: lo de atras se hornea cuando
        // pasa a estar delante, no antes. (⌒‿⌒)
        camFieldX = camX;
        camFieldY = camY;
        camFieldZ = camZ;
        double l2 = (double) lx * lx + (double) ly * ly + (double) lz * lz;
        if (l2 > 1.0e-6) {
            double ln = Math.sqrt(l2);
            lookX = (float) (lx / ln);
            lookY = (float) (ly / ln);
            lookZ = (float) (lz / ln);
            if (ultimoLookValida
                    && (lookX * ultimoLookX + lookY * ultimoLookY + lookZ * ultimoLookZ)
                            < COS_VOLCADO) {
                synchronized (DIRTY_LOCK) {
                    volcarDiferidas();
                }
            }
            ultimoLookX = lookX;
            ultimoLookY = lookY;
            ultimoLookZ = lookZ;
            ultimoLookValida = true;
            lookValida = true;
        } else {
            lookValida = false;
        }
        MedidorCampo.suma(MedidorCampo.MIRADA, tMirada);
        // [DELTA] (2026-11-14) EL MEDIDOR: todo lo que cuesta el campo en este frame (ver `Perfil`).
        // Se cierra en el `finally`, asi que tambien cuenta si algo lanza.
        long tPerfil = team.visceral.organellium.render.sonda.Perfil.t();
        try {
            if (!ensureImage() || !ensurePipeline()) {
                return;
            }
            int sx = VoxelOccupancyBuffer.originSx();
            int sy = VoxelOccupancyBuffer.originSy();
            int sz = VoxelOccupancyBuffer.originSz();
            int range = range();
            boolean firstTime = (lastOriginSx == Integer.MIN_VALUE);
            boolean originMoved = (sx != lastOriginSx || sy != lastOriginSy || sz != lastOriginSz);
            boolean rangeMoved = (range != lastRange);
            if (originMoved || rangeMoved) {
                // [DELTA] LUMINA (2026-12-01): el COSTE DE MARCAR (`markDirty*` recorre la caja y
                // consulta los sellos) va a su propia pieza del medidor. Es el candidato numero uno al
                // tiron de "moverme entre chunks": se paga ENTERO en el frame en que la caja se mueve.
                // [DELTA] LUMINA PERF (2026-12-02): el COSTE DE MARCAR va partido en TRES motivos
                // (ver `MedidorCampo.SUCIO_*`). La pieza unica daba 252,97 ms y no decia cual de los
                // tres caminos pagaba el frame: marcarlo todo, la capa que entra, o la cola.
                long tCancela = MedidorCampo.t();
                // [DELTA] P2b-2 / S4-duodecies: LA CAJA SE MOVIO. Solo se cancelan los pendientes
                // cuyo slot lo ocupa YA otra seccion (`cancelarPendientesReasignados`); los que
                // siguen teniendo su tile se guardan, que por la mascara se tiraban TODOS. (x_x)
                cancelarPendientesReasignados();
                MedidorCampo.suma(MedidorCampo.SUCIO_COLA, tCancela);
                int oldX = lastOriginSx;
                int oldY = lastOriginSy;
                int oldZ = lastOriginSz;
                lastOriginSx = sx;
                lastOriginSy = sy;
                lastOriginSz = sz;
                lastRange = range;
                // [DELTA] F0 (2026-10-19): QUE HAY QUE RE-HORNear. El alcance cambia => TODOS los
                // valores guardados son de otro falloff. La caja se mueve => con el ANILLO las
                // secciones que siguen dentro conservan su luz: solo hay que re-hornear la columna que
                // entra (y el halo de la que sale, que es la que pierde a su vecino).
                int marked;
                long tMarca = MedidorCampo.t();
                if (firstTime || rangeMoved) {
                    marked = markDirtyAllSections();
                    MedidorCampo.suma(MedidorCampo.SUCIO_TODO, tMarca);
                } else {
                    marked = markDirtyOnBoxMove(oldX, oldY, oldZ);
                    MedidorCampo.suma(MedidorCampo.SUCIO_MUEVE, tMarca);
                }
                // [DELTA] S5-C1 (2026-11-23): ESTA es la unica causa que pide la rafaga de 128: la capa
                // que ENTRA (su tile es de otra seccion y su mascara se apaga). Se pide por SECCIONES
                // marcadas, no por frame: la rafaga dura exactamente lo que dura la capa. Una colada de
                // lava NO pasa por aqui y se drena al techo estable. (⌒‿⌒)
                rafagaRestante = Math.max(rafagaRestante, marked);
                // [DELTA] S5-D2 (2026-11-23): al mover la caja, las DIFERIDAS vuelven a la cola. Las
                // que salieron de la caja se descartan en el bake (comprueba el AABB); no se queda
                // nada colgado con coordenadas de la caja vieja. (o_-)
                long tVolcar = MedidorCampo.t();
                synchronized (DIRTY_LOCK) {
                    volcarDiferidas();
                }
                MedidorCampo.suma(MedidorCampo.SUCIO_COLA, tVolcar);
                // [DELTA] 2026-10-19: TELEMETRIA del movimiento de caja. Es el instrumento del bug
                // "formas de bloques que fluctuan": el ancla (VoxelOccupancyProbe) puede OSCILAR en un
                // borde de seccion y esto se dispara por frame (256 secciones sucias cada vez). Sin esta
                // linea, "se mueve cada 16 bloques" y "se mueve cada frame" se ven IDENTICO desde afuera
                // (las dos son "el campo se ve raro"). Bounded: 20 lineas + 1 cada 50.
                boxMoves++;
                if (boxMoves <= 20 || boxMoves % 50 == 0) {
                    Initializer.LOGGER.info("[OrganelliumField] caja movida #{}: origen=({},{},{}) "
                                    + "alcance={} => {} secciones sucias (si esto aparece muchas veces por "
                                    + "segundo, el ANCLA esta oscilando: -Dorganellium.light.box.sticky)",
                            boxMoves, sx, sy, sz, range, marked);
                }
            }
            // [DELTA] 2026-10-19: EL CAMBIO DE BLOQUE, AL INSTANTE. El camino normal es el tick de la
            // grilla (`VoxelOccupancyProbe.tick`), que corre ANTES que este y deja el dato ya subido
            // a la GPU; esta llamada es el CAMINO DE RESERVA (si la grilla no corrio este frame, el
            // cambio se aplica ahora y la GPU lo ve en el siguiente: un frame de diferencia, no un
            // segundo).
            // [DELTA] 2026-10-19: LA SEGUNDA LLAMADA A `applyPendingBlockChanges` SE QUITA.
            // Escribe los emisores en el staging DESPUES de que `SectionEmitters.tick` los subiera a
            // la GPU => el staging y la GPU quedan con distinto contenido, y el compute puede hornear
            // con los emisores VIEJOS (la sonda [FieldProbe] lo delata: la GPU con menos luz que el
            // espejo de CPU). El camino correcto es el de `VoxelOccupancyProbe.tick`, que corre
            // ANTES de las dos subidas.
            long bakesBefore = bakes;
            // [DELTA] P4 (2026-10-20): PRIMERO LAS SECCIONES DEL CACHE (aparecen al instante, sin
            // hornear), y despues el horneado de las que no estan en el cache.
            int cachedBefore = cachedCount;
            // [DELTA] S5-V40 (2026-11-24): EL CACHE, MEDIDO APARTE. `uploadCached` lee del DISCO
            // (32 KB por seccion) dentro del tick: si las rafagas de `campo=70..85 ms` son suyas,
            // el arreglo es de I/O y no de computo, y sin esta pieza no se distingue. (x_x)
            long tCache = MedidorCampo.t();
            uploadCached(cb);
            MedidorCampo.suma(MedidorCampo.CACHE, tCache);
            team.visceral.organellium.render.sonda.Perfil.suma(
                    team.visceral.organellium.render.sonda.Perfil.CACHE, tCache);
        // [DELTA] F15 (2026-11-17, noche 9): EL ALBEDO (las secciones sucias, hasta 8 por frame).
        long tAlbedo = MedidorCampo.t();
        uploadAlbedo(cb);
        MedidorCampo.suma(MedidorCampo.ALBEDO, tAlbedo);
            // [DELTA] (2026-11-15) LA MASCARA DEL SPLAT: se limpia AQUI (antes de hornear) y la llenan
            // el horneado y la subida del cache; `splat` la usa para saltarse lo que no cambio.
            java.util.Arrays.fill(SPLAT_MASK, 0);
            long tHorneado = MedidorCampo.t();
            bake(cb, range);
            // [DELTA] LUMINA PERF (2026-12-01): marca de TARJETA al cerrar el horneado. INCONDICIONAL:
            // una marca que falta tumba la lectura de las ocho (ver `FrameTimer.MARCAS`). (o_-)
            marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_HORNEADO);
            MedidorCampo.suma(MedidorCampo.HORNEADO, tHorneado);
            team.visceral.organellium.render.sonda.Perfil.suma(
                    team.visceral.organellium.render.sonda.Perfil.HORNEADO, tHorneado);
            // [DELTA] P3 (2026-10-20): EL FAR TIER (el grafo de celdas con propagacion).
            //
            // EL ORDEN importa: (1) el near tier esta al dia (el horneado); (2) el far tier recalcula
            // su FUENTE y la APERTURA si el near cambio (o si la caja se movio => las celdas del mundo
            // cambiaron de slot => hay que resetear la luz); (3) las iteraciones de Jacobi (la
            // propagacion, K por frame); (4) el composito, que suma la luz transportada al near tier.
            //
            // La fuente se recalcula SOLO cuando el near cambio: el costo son 2048 celdas x 64
            // muestras => 131.000 lecturas (no es gratis, pero tampoco es por frame).
            // [DELTA] P4: las secciones del cache tambien cambian el near tier (se suben tal cual) => el far
            // tier tiene que recalcular su fuente.
            boolean nearChanged = (bakes != bakesBefore) || (cachedBefore > 0);
            // [DELTA] P7 (2026-10-20): EL FAR TIER YA NO SE RECALCULA CADA FRAME.
            //
            // QUE DEPENDE EL FAR TIER DE: los EMISORES y la GEOMETRIA (la visibilidad). NO depende de
            // los valores horneados del near tier (que cambian cada vez que se re-hornea una seccion,
            // o sea, casi siempre). Antes se recalculaba con cada horneado => 2048 celdas x 27
            // secciones x la visibilidad, frame a frame, para obtener el MISMO resultado.
            // AHORA: se recalcula cuando el MUNDO cambia de verdad (un emisor nuevo, un bloque
            // colocado/roto) o cuando la caja se mueve (las celdas son de mundo).
            boolean worldChanged = (worldVersion != lastFarVersion);
            // [DELTA] LUMINA PERF (2026-12-01): ¿la luz lejana puede cambiar el compuesto? Con la cola
            // apagada (default desde 01-12) sus DOS pesos son 0, asi que no. Y entonces un cambio de
            // mundo no justifica recomponer nada: el horneado ya marca sus secciones. (o_-)
            final boolean FAR_APORTA = OrganelliumFarField.K_FAR > 0.0f
                    || OrganelliumFarField.BOUNCE_SCALE > 0.0f;
            // [DELTA] P3-fix: la mascara de tiles validos se sube ANTES de que la lean el far tier y
            // el composito (los dos la necesitan). Va fuera del `if` del far tier porque el composito
            // la usa siempre.
            long tMascara = MedidorCampo.t();
            uploadBakedMask(cb);
            MedidorCampo.suma(MedidorCampo.MASCARA, tMascara);

            // [DELTA] S5-V39 (2026-11-24): EL FAR TIER, MEDIDO APARTE. Corre dentro del tick y su
            // gather son 8.192 celdas x 64 muestras: sin esta pieza, "el campo cuesta 75 ms" no
            // distingue el horneado del gather (y son dos arreglos distintos). (x_x)
            long tLejos = MedidorCampo.t();

            if (OrganelliumFarField.ENABLED) {
                // [DELTA] P5: el far tier ahora es un GATHER (no una difusion): se recalcula cuando
                // cambia el near tier o la caja (no hace falta reset ni iteraciones).
                //
                // [DELTA] S4-septies (2026-11-21) **LA CADENCIA: UN INCENDIO NO PUEDE GATHERAR CADA
                // FRAME.** MEDIDO por el General jugando: "cuando prendes muchas cosas en fuego hay un
                // lag brutal". Un bloque de fuego que aparece o se apaga es un cambio de mundo =>
                // `worldVersion++` => el gather se pedia OTRA VEZ, y con cientos de emisores son
                // millones de visitas de seccion por frame. Ahora el gather tiene un tope de frecuencia
                // (`organellium.light.far.cadencia.ms`, 200 ms = 5/s): los cambios se ACUMULAN (no se
                // toca `lastFarVersion`) y el siguiente gather los ve todos juntos. Lo forzado (primer
                // frame, caja movida, cambio de mundo) NO se frena: ahi el retardo se notaria.
                boolean farCambio = worldChanged || originMoved || firstTime;
                long ahoraGather = System.currentTimeMillis();
                if (farCambio && !firstTime && !originMoved
                        && (ahoraGather - lastGatherMs) < OrganelliumFarField.CADENCIA_MS) {
                    farCambio = false;
                }
                // [DELTA] (2026-12-17) EL GATHER NO CORRE SI NO APORTA: con la cola apagada sus dos
                // pesos valen 0 y el splat lo multiplica por cero. MEDIDO en el banco (`lava1`):
                // k_far=0.0, gain=0.0, pedido=false y aun asi gathers=28 y `lejos`=1,2 ms de GPU en
                // cada gather. El primero SI se hace: sus imagenes (gather y rebote) las enlaza el
                // splat aunque pesen 0, y una imagen jamas escrita tiene contenido INDEFINIDO. (o_-)
                if (farCambio && (FAR_APORTA || firstTime)) {
                    lastGatherMs = ahoraGather;
                    OrganelliumFarField.updateSource(cb, true);
                    lastFarVersion = worldVersion;
                }
                // [DELTA] P7.4 (2026-10-20): EL REBOTE corre TODOS los frames (es lo que acumula los
                // saltos: cada frame la luz recorre una celda mas => los rebotes de 2, 3 y 4 saltos
                // salen gratis, con un frame de retardo por salto, que es el retardo que aceptamos).
                // [DELTA] LUMINA PERF (2026-12-01): EL REBOTE NO CORRE SI NO APORTA. Corre todos los
                // frames por diseno (acumula un salto de luz por frame), pero con la cola apagada su
                // peso es 0: sigue haciendo el pase sobre las 8.192 celdas para sumar CERO. MEDIDO:
                // con la mascara ya arreglada, este tramo es lo que quedaba de los 3 ms. (x_x)
                //
                // [DELTA] LUMINA PERF (2026-12-01, CORRECCION): **PERO SUS IMAGENES SE CREAN
                // SIEMPRE.** Apagar el pase sin preparar las imagenes dejo `bounceImage()` en null y
                // el splat -que las enlaza aunque su peso sea 0- reventaba con NPE y `DEVICE_LOST` a
                // los 6 s de sesion. La preparacion va aparte del pase, y el splat la comprueba. (x_x)
                OrganelliumFarField.prepararImagenes();
                if (FAR_APORTA) {
                    OrganelliumFarField.updateBounce(cb);
                }
                // [DELTA] S4-ter (2026-11-20) LA TELEMETRIA DEL FAR TIER, CADA 3 s.
                //
                // POR QUE: el `gathers=1` que se veia era el del PRIMER tick (esa linea se imprime una
                // sola vez, cuando todavia no hay emisores) y estaba haciendo diagnosticar a ciegas:
                // "el far no llega a 95 bloques" se puede deber a que el gather NO SE REPITIO despues
                // de que el barrido encontrara la lava. Con `gathers` y `estable` en el log, esa duda
                // se cierra leyendo. (x_x)
                long ahoraFar = System.nanoTime();
                if (ahoraFar - lastFarLogNs > 3_000_000_000L) {
                    lastFarLogNs = ahoraFar;
                    Initializer.LOGGER.info("[far] {}", OrganelliumFarField.stats());
                    // [DELTA] S5 (2026-11-21) **LA SONDA DE LA GRILLA: la opacidad de puntos que se
                    // piden por flag, leida del MISMO staging que sube la GPU.**
                    //
                    // POR QUE: `lejos-sombra2` da un resultado imposible (un muro de 1.722 bloques
                    // ocluye MENOS que uno de 882: detras no se tapa nada). El `OccupancyProbe` compara
                    // GPU contra CPU y diria "OK" aunque los dos ignorasen el muro, asi que hace falta
                    // preguntar por puntos CONCRETOS. Uso: `-ExtraCfg
                    // "organellium.light.occupancy.puntos=20,200,-6;20,200,-20"` (muro / aire detras).
                    // Si el punto del MURO da 0, el muro no llego a la grilla y el bug es de arriba
                    // (el camino de cambios de bloque), no del far tier. (x_x)
                    String puntos = team.visceral.organellium.glue.config.OrganelliumFlags
                            .get("organellium.light.occupancy.puntos");
                    if (puntos != null && !puntos.isEmpty()) {
                        StringBuilder sb = new StringBuilder("[ocupacion]");
                        for (String p : puntos.split(";")) {
                            String[] xyz = p.trim().split(",");
                            if (xyz.length != 3) {
                                continue;
                            }
                            try {
                                int px = Integer.parseInt(xyz[0].trim());
                                int py = Integer.parseInt(xyz[1].trim());
                                int pz = Integer.parseInt(xyz[2].trim());
                                sb.append(" (").append(px).append(',').append(py).append(',').append(pz)
                                        .append(")=").append(VoxelOccupancyBuffer.opacidadRel(px, py, pz));
                            } catch (NumberFormatException e) {
                                sb.append(" [mal: ").append(p).append("]");
                            }
                        }
                        Initializer.LOGGER.info(sb.toString());
                    }
                }
            }
            // [DELTA] LUMINA PERF (2026-12-01): la version se pone al dia cuando el far NO APORTA.
            // No basta con `!ENABLED` (que es "motor encendido", no "el jugador lo quiere"): con la
            // cola apagada `K_FAR` y `BOUNCE_SCALE` valen 0 y el splat no suma NADA de esa fuente,
            // asi que un cambio de mundo no cambia el compuesto. Antes la marca solo se ponia al dia
            // en un gather (5/s) y entre medias `worldChanged` era true en TODOS los frames. (x_x)
            if (!OrganelliumFarField.ENABLED
                    || (OrganelliumFarField.K_FAR <= 0.0f && OrganelliumFarField.BOUNCE_SCALE <= 0.0f)) {
                lastFarVersion = worldVersion;
            }
            team.visceral.organellium.render.sonda.Perfil.suma(
                    team.visceral.organellium.render.sonda.Perfil.LEJOS, tLejos);
            MedidorCampo.suma(MedidorCampo.LEJOS, tLejos);
            // [DELTA] LUMINA PERF (2026-12-02): marca del far tier. Incondicional (ver `FrameTimer`).
            marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_LEJOS);
            // [DELTA] P2 (2026-10-20): EL SPLAT DE LA LUZ DINAMICA (despues del horneado: lee el campo
            // horneado y escribe el composito). Las fuentes se suben por transferencia y el compute las
            // lee; la barrera de la subida la pone el propio splat.
            // [DELTA] DISECCION (2026-12-20): los envios de CPU a GPU (fuentes dinamicas + sombras de
            // entidad) y el pase de sombra, cada uno con su reloj. (o_-)
            long tEnvios = MedidorCampo.t();
            if (dynSources > 0) {
                DynLightSplatSources.upload(cb, camX, camY, camZ);
            }
            // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (antes del splat, que la lee).
            // La CPU solo publica la lista de entidades (un memcpy); el calculo de la sombra es TODO
            // de GPU (el compute `field_shadow`).
            if (EntityShadowSources.ENABLED) {
                EntityShadowSources.upload(cb, camX, camY, camZ);
            }
            MedidorCampo.suma(MedidorCampo.ENVIOS, tEnvios);
            // [DELTA] LUMINA PERF (2026-12-02): LAS SUBIDAS, CERRADAS AQUI. Este tramo es CPU->GPU
            // (mascara, fuentes dinamicas, sombras de entidad) y antes vivia dentro de `fuentes`
            // mezclado con el pase de sombra, que es trabajo de tarjeta de otra clase. (o_-)
            marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_SUBIDAS);
            long tSombraCpu = MedidorCampo.t();
            shadowEntities(cb);
            MedidorCampo.suma(MedidorCampo.SOMBRA, tSombraCpu);
            // [DELTA] LUMINA PERF (2026-12-02): y el pase de sombra, cerrado aparte.
            marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_SOMBRA);
            // [DELTA] (2026-11-14) EL COMPOSITO DUERME CUANDO NADA CAMBIA (ver `SLEEP_ENABLED`).
            //
            // POR QUE AQUI: `nearChanged` ya dice si el near tier cambio este frame (incluye los bakes
            // y las secciones que llegan del cache) y el far tier ya corrio (asi que `estable()` sabe
            // si el rebote termino). Lo unico que hay que mirar aparte son las fuentes dinamicas.
            // [DELTA] LUMINA 2.0 P6-bis (2026-11-18): LA VENTANA DE LA GI. La difusion avanza UN
            // bloque por frame, asi que un cambio tiene que mantener el campo despierto los 24 frames
            // siguientes (24 bloques de alcance). Sin esto, el composito se durmiria a la primera y la
            // GI se quedaria a medio camino: el pasillo se veria a medio iluminar y sin moverse.
            if (GI_ENABLED && (originMoved || nearChanged || worldChanged || firstTime)) {
                giFramesRestantes = GI_FRAMES;
            }
            boolean giVivo = GI_ENABLED && giFramesRestantes > 0;
            // [DELTA] P6-quater: un cambio EN CALIENTE despierta el campo (y ademas obliga a recomponer
            // TODOS los tiles: apagar la GI tiene que quitar el valor de los 256).
            boolean enCaliente = despiertoFrames > 0;
            // [DELTA] LUMINA PERF (2026-12-03): las sombras de entidad tambien cambian el composito
            // (el splat lee su atlas). Se miran ANTES de decidir el sueño: si se movio un proyector,
            // el frame no puede dormir. (o_-)
            int sombraCount = EntityShadowSources.count();
            int sombraSlots = EntityShadowSources.slotCount();
            boolean sombrasCambiaron = sombraCount != lastSombraCount || sombraSlots != lastSombraSlots;
            long tDecision = MedidorCampo.t();
            boolean dormir = SLEEP_ENABLED
                    && !giVivo
                    && !enCaliente
                    && !originMoved
                    && !nearChanged
                    && !sombrasCambiaron
                    && dynSources == lastSplatSources
                    && (dynSources == 0 || DynLightSplatSources.firma() == lastSplatFirma)
                    // [DELTA] DISECCION (2026-12-20): CON LA COLA APAGADA SU ESTABILIDAD NO CUENTA.
                    // MEDIDO en el banco (`reboteRestante=24` fijo, `dormidos=0` en 12 ventanas): el
                    // rebote se arma al cargar el mundo y solo AVANZA cuando el far tier corre, asi
                    // que con `K_FAR=0` y `BOUNCE_SCALE=0` (default) no llega a 0 NUNCA y el
                    // composito no duerme jamas: splat+blur con GPU 0,01-0,34 ms por frame para
                    // recomponer lo mismo. Si el far no aporta, su rebote no puede bloquear el sueno. (o_-)
                    && (!FAR_APORTA || OrganelliumFarField.estable());
            MedidorCampo.suma(MedidorCampo.DECISION, tDecision);
            if (dormir) {
                splatsSaltados++;
                // [DELTA] LUMINA PERF (2026-12-01): el pase no corrio, pero las TRES marcas se escriben
                // igual: el tramo sale ~0, que es la verdad (no hubo trabajo). Si se saltaran, la
                // lectura fallaria y se perderia la medida de TODOS los tramos. (x_x)
                marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_SPLAT);
                marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_BLUR);
            } else {
                if (giVivo) {
                    giFramesRestantes--;
                }
                if (enCaliente) {
                    despiertoFrames--;
                }
                // [DELTA] (2026-11-15) LA MASCARA: si algo mas que el horneado cambio este frame, se
                // recomponen las 256. El far tier y el rebote son de la CAJA ENTERA (una celda de 8
                // bloques suma a muchas secciones), las fuentes dinamicas tambien barren una zona, y las
                // secciones del cache cambian `fieldA` sin pasar por la cola. Una seccion de menos es
                // luz vieja en pantalla: ante la duda, todo a 1.
                // [DELTA] LUMINA PERF (2026-12-01): CADA PUERTA, CONTADA. La mascara completa es lo
                // que hace que el splat recorra las 8.000 secciones (el 90 % del coste del campo):
                // sin saber cual la llena, se arregla la que no es. (x_x)
                // [DELTA] LUMINA PERF (2026-12-03) **LA LUZ DINAMICA Y LAS SOMBRAS TAMBIEN LLENAN LA
                // MASCARA.**
                //
                // MEDIDO en la partida del General (100 fps, "la luz va a 10"): `splats=582` en ~1700
                // frames y `splatSecciones=0/8000`, con `dormidos=0`. El campo NO dormia; el SPLAT se
                // saltaba por `splatBits == 0` (`splatsVacios`). La mascara solo se llenaba si cambiaba
                // el NUMERO de fuentes (`dynSources != lastSplatSources`), y la antorcha de la mano es
                // SIEMPRE 1: al moverla, moverse la camara o moverse una entidad, la cuenta no cambia
                // => el composito se quedaba con la luz del ultimo horneado y la luz dinamica, las
                // sombras y el difuminado iban a saltos (cada vez que otra puerta llenaba la mascara).
                // La FIRMA si distingue el movimiento: se compara antes de decidir. (x_x)
                int firmaActual = (dynSources == 0) ? lastSplatFirma : DynLightSplatSources.firma();
                long tMascaraSplat = MedidorCampo.t();
                int[] fuentesAhora = fuentesActuales();
                if (dynSources != lastSplatSources) {
                    mascaraCompleta(0);
                } else if (firmaActual != lastSplatFirma) {
                    // La fuente se MOVIO (o cambio de intensidad/color): antes se marcaban las ocho
                    // mil secciones enteras. Ahora, SOLO las secciones al alcance de su posicion
                    // NUEVA y de la VIEJA (la vieja hay que borrarla). [DELTA] 2026-12-16 (o_-)
                    if (FAR_APORTA || GI_ENABLED) {
                        // El far tier y la GI escriben MAS ALLA del alcance del nucleo: recortar
                        // dejaria luz vieja pegada en los tiles. Con ellos vivos, mascara completa.
                        mascaraCompleta(8);
                    } else {
                        marcarAlcanceFuentes(fuentesUltimas);
                        marcarAlcanceFuentes(fuentesAhora);
                    }
                } else if (sombrasCambiaron) {
                    // Los proyectores de sombra se movieron: el atlas de sombra cambio y el splat lo lee.
                    mascaraCompleta(9);
                } else if (originMoved) {
                    mascaraCompleta(1);
                } else if (firstTime) {
                    mascaraCompleta(2);
                } else if (worldChanged && FAR_APORTA) {
                    // [DELTA] LUMINA PERF (2026-12-01): solo si la luz lejana APORTA. Con la cola
                    // apagada (K_FAR y BOUNCE_SCALE a 0, el default) un cambio de mundo no cambia el
                    // compuesto: llenar la mascara era pagar 8.000 secciones por nada. (x_x)
                    mascaraCompleta(3);
                } else if (cachedCount > cachedBefore) {
                    mascaraCompleta(4);
                } else if (giVivo) {
                    mascaraCompleta(5);
                } else if (enCaliente) {
                    mascaraCompleta(6);
                } else if (!OrganelliumFarField.estable() && FAR_APORTA) {
                    // y el rebote sin asentar es lo mismo: si su peso es 0, no hay nada que esperar.
                    mascaraCompleta(7);
                }
                lastSplatFirma = firmaActual;
                fuentesUltimas = fuentesAhora;
                lastSombraCount = sombraCount;
                lastSombraSlots = sombraSlots;
                MedidorCampo.suma(MedidorCampo.MASCARA, tMascaraSplat);
                // [DELTA] LUMINA PERF (2026-12-01): la marca que separa el tramite del compute.
                // [DELTA] LUMINA PERF (2026-12-02): el tramite ya no es un solo tramo: `lejos`,
                // `subidas` y `sombra` se cierran cada uno en su sitio (ver `FrameTimer.MARCAS`).
                long tSplat = MedidorCampo.t();
                splat(cb, dynSources);
                // [DELTA] LUMINA PERF (2026-12-01): marca de TARJETA al cerrar el splat. (o_-)
                marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_SPLAT);
                MedidorCampo.suma(MedidorCampo.SPLAT, tSplat);
                team.visceral.organellium.render.sonda.Perfil.suma(
                        team.visceral.organellium.render.sonda.Perfil.SPLAT, tSplat);
                // [DELTA] (2026-11-14) EL DIFUMINADO DEL COMPOSITO: la sombra suave (y el borde del charco).
                long tBlur = MedidorCampo.t();
                blur(cb);
                // [DELTA] LUMINA PERF (2026-12-21): el composito cambio (horneado, splat o blur):
                // las esquinas de esos tiles y de sus vecinos +1 quedan sucias. (o_-)
                if (splatBits > 0 || bakes != bakesBefore || cachedBefore > 0) {
                    marcarEsquinasDeMascara();
                }
                // [DELTA] LUMINA PERF (2026-12-01): marca de TARJETA al cerrar el difuminado. (o_-)
                marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_BLUR);
                MedidorCampo.suma(MedidorCampo.BLUR, tBlur);
                team.visceral.organellium.render.sonda.Perfil.suma(
                        team.visceral.organellium.render.sonda.Perfil.BLUR, tBlur);
            }
            // [DELTA] LUMINA PERF (2026-12-21): el atlas de ESQUINAS, con presupuesto, y su tira
            // `z` de `u_OrgTaps` (1 = el vertex lee 1 texel; 0 = camino de 8 taps de siempre). (o_-)
            actualizarEsquinas(cb);
            // [DELTA] S3 (2026-11-20): AQUI ESTABA LA ESCALERA. `ladder(cb)` escribia en el COMPOSITO
            // la cola de la luz lejana (rejilla 2D de celdas de 4 bloques con su propio registro de
            // emisores y su arbol de clusters). Se ha borrado entera: con la caja a 16x4x16 (S4) el
            // near tier cubre +-128 con 1 muestra por bloque y la oclusion exacta, y el far tier sigue
            // poniendo la resolucion gruesa que haga falta. Los cuatro pases que quedan (bake, splat,
            // blur, gi) escriben el MISMO compósito, asi que no hay una cuarta capa que pueda mentir.
            // [DELTA] P4 (2026-10-20): GUARDAR EL CACHE. Solo con la cola de horneado VACIA (el juego
            // quieto): el readback del atlas es un STALL (la CPU espera a la GPU) y hacerlo mientras
            // se camina costaria FPS. La escritura al disco va en un hilo aparte.
            // [DELTA] DISECCION (2026-12-20): el guardado del cache fuera de la sombra de las piezas
            // (`barridoDeCaja` + readbacks): era la mitad del `campo` que no tenia dueno. (o_-)
            long tGuardar = MedidorCampo.t();
            saveToCache(cb);
            MedidorCampo.suma(MedidorCampo.GUARDAR, tGuardar);
            long tAccesorios = MedidorCampo.t();
            probeAlbedo(cb);            // [DELTA] T3-l: la sonda del albedo, a peticion
            // El fragment lo lee como sampler: el binding tiene que estar puesto CADA frame (el
            // selector puede rebindearse, y `bindShaderTextures` corre antes de cada dibujo del
            // terreno). `bindOwnedTexture` marca el slot para que ese rebind NO lo pise con blanco.
            // [DELTA] P2 (2026-10-20): lo que se bindea es el COMPOSITO (B = campo + luz dinamica),
            // no el horneado (A). El codigo de muestreo del shader no cambia: es la misma textura.
            VTextureSelector.bindOwnedTexture(SLOT, composite);
            // [DELTA] P8-bis (2026-10-21): EL ATLAS DE SOMBRA (1 byte por BLOQUE) al slot 10, que es
            // el que lee el VERTEX del terreno. Mismo mecanismo que el composite: `bindOwnedTexture`
            // lo marca como "de Organellium" para que el rebind del vendor no lo pise con blanco.
            // [DELTA] (2026-11-16) LUMINA DISPERSA: REPARTIR EL COMPOSITO EN BRICKS, AL FINAL.
            //
            // EL BUG QUE ARREGLA (reportado por el General: "las antorchas no iluminan junto a la lava"):
            // el compósito lo escriben TRES cosas -el splat, el blur y la ESCALERA-, y yo repartia entre
            // la segunda y la tercera. La escalera escribe el compósito DESPUES => el brick se quedaba con
            // el compósito de antes, y como su TAG seguia casando, el vértice leia luz RANCIA (sin la
            // escalera, y sin lo que cambiara en el far tier). Con la lava al lado, que cambia cada frame,
            // se ve como antorchas que no iluminan.
            //
            // LA REGLA: un brick NO puede ser mas viejo que el compósito, o no se puede confiar en el tag
            // (el tag dice "estas muestras son de esta clave", NO "estan frescas"). Por eso ahora se
            // reparte TODO (las 256 secciones) en el ultimo momento, justo antes de publicar. Medido: 256
            // dispatches por frame cuestan ~0,06 ms de `campo`; es el precio de que el tag signifique algo.
            // [DELTA] LUMINA 2.0 P2/P4 (2026-11-18): EL REPARTO SOLO SI EL COMPOSITO CAMBIO.
            //
            // POR QUE (y por que asi, que es lo que importa): el brick NO puede ser mas viejo que el
            // composito, o su tag MIENTE -dice "estas muestras son de esta clave", no "estan frescas"-
            // y el vertice lee luz rancia (el bug de "las antorchas no iluminan junto a la lava", que
            // ya costo una corrida). La version anterior lo resolvia repartiendo las 256 secciones
            // TODOS los frames (~0,06 ms) y ademas se comia el ahorro de `dormir`: con el campo
            // dormido seguia pagando 256 dispatches para escribir exactamente lo mismo.
            //
            // AHORA (S3, 2026-11-20): se reparte solo si el compuesto se toco este frame (`!dormir` =
            // splat+blur corrieron). La escalera ya no existe, asi que no hay un cuarto escritor que
            // pueda dejar el brick con luz rancia. Si no se toco, los bricks YA son el compuesto:
            // repartir seria trabajo tirado, no frescura.
            // [DELTA] S2 (2026-11-20): y con la feature APAGADA no se reparte nada. Antes se pagaban 256
            // dispatches por frame (~0,06 ms de `campo`) para escribir un atlas que el vertice no lee
            // (con `activo()` en false el slot 11 lleva BLANCO y el tag nunca casa). El default volvio a
            // `false` por la medida de `charco-cenital`: ver el javadoc de `BrickAtlasGpu.activo`.
            // [DELTA] S3 (2026-11-20): ya no hay escalera que escriba el composito DESPUES del splat,
            // asi que la unica condicion es la de siempre: repartir si el campo no duerme.
            if (!dormir && BrickAtlasGpu.activo()) {
                repartirBricks(cb);
            }
            // [DELTA] LUMINA PERF (2026-12-01): fin del reparto de la TARJETA dentro del campo, FUERA
            // del `if` de los bricks: con la feature apagada (el default) esa marca no se escribia
            // NUNCA y la lectura de las ocho fallaba entera (`n/a` en todo). (x_x)
            marcaGpu(cb, net.vulkanmod.vulkan.FrameTimer.M_FIN_CAMPO);
            if (shadowAtlas != null) {
                VTextureSelector.bindOwnedTexture(SLOT_SHADOW, shadowAtlas);
            }
            // [DELTA] (2026-11-15) LUMINA DISPERSA: LA TABLA DE PAGINAS DE LOS BRICKS (slot 11).
            // Va aqui por lo mismo que el campo y la sombra: el rebind del vendor corre ANTES de cada
            // dibujo del terreno, asi que el slot hay que reponerlo cada frame.
            // APAGADO por defecto (`organellium.light.brick.enabled=false`): mientras no haya corrida
            // con el encendido, esto no hace nada. La clase se traga sus propios fallos y se apaga
            // sola, para que un error del camino opt-in no tumbe el frame del terreno (landmine 119).
            BrickAtlasGpu.tick();
            MedidorCampo.suma(MedidorCampo.ACCESORIOS, tAccesorios);
            // [DELTA] P6 (2026-10-20): LA TELEMETRIA PERIODICA.
            //
            // POR QUE UN LOG Y NO SOLO UN COMANDO: el General prueba en JUEGO NORMAL y no quiere
            // comandos que recordar. Con esta linea, el log dice SOLO lo que hace falta para saber si
            // el near tier tiene materia prima:
            //   emisores=0            => no hay ninguna luz colocada en la caja => el campo esta
            //                             NECESARIAMENTE negro (no hay luz de bloques ni color).
            //   seccionesViejas>0     => hay secciones de la caja con el dato de otra => la luz que
            //                             se ve es de otro sitio (la "filtracion").
            //   tilesValidos=0        => la mascara no llega a la GPU => el composito BORRA la luz
            //                             horneada (el sintoma: "no hay luz en absoluto").
            long nowNs = System.nanoTime();
            if (nowNs - lastTelemetryNs > 3_000_000_000L) {
                long tTelemetria = MedidorCampo.t();
                lastTelemetryNs = nowNs;
                // [DELTA] L2-P9: los numeros del presupuesto que se imprimen son los de ESTA ventana;
                // la siguiente empieza a contar de cero.
                int bakesMaxImp = bakesVentanaMax;
                double msMaxImp = bakeMsVentanaMax;
                int bakesImp = bakesVentana;
                reiniciarVentanaBakes();
                // [DELTA] LUMINA PERF (2026-12-01): los motivos de la mascara son de ESTA ventana. (o_-)
                // [DELTA] P6 (2026-10-20): EL INDICE DEL JUGADOR DENTRO DE LA CAJA. Es EL numero que
                // demuestra si el campo lo cubre: si sale fuera (o negativo), el campo NO existe para el
                // jugador (su luz y sus sombras son 0) y el mundo se ve 100% vanilla. La caja es de
                // 8x4x8 secciones => los indices validos son 0..7, 0..3, 0..7.
                int pxs = (int) Math.floor(camX / 16.0);
                int pys = (int) Math.floor(camY / 16.0);
                int pzs = (int) Math.floor(camZ / 16.0);
                // [DELTA] S5-V40: las escrituras sin chunk y sus reparaciones (ver `SectionEmitters`).
                long[] dudas = SectionEmitters.dudasYReparaciones();
                // [DELTA] LUMINA PERF (2026-12-03): huerfanas VISIBLES (debe ser 0) y omitidas por
                // estar fuera de la vista (correctas: entran al girar). Una pasada, dos numeros. (o_-)
                int[] huerf = diagnosticoHuerfanos();
                // [DELTA] LUMINA PERF (2026-12-03): de lo que SE VE, cuanto manda LUMINA y cuanto vanilla.
                int[] vis = estadoVisible();
                Initializer.LOGGER.info("[OrganelliumField] emisores={} seccionesConEmisores={} "
                                + "seccionesViejas={} tilesValidos={} hornados={} pendientes={} "
                                + "apagados={} huerfanos={} fueraVista={} rescatadas={} omitidasVista={} "
                                + "grillaRefrescos={} grillaCambios={} "
                                + "grillaBuilds={} grillaEvic={} grillaBudget={} sinCertificado={} grillaFaltan={} "
                                + "coalescidos={} neutros={} vuelcos={} descartados={} "
                                + "splats={} dormidos={} splatSecciones={}/" + SLOTS + " splatTrabajo={} marcasFuente={} fuentesN=" + team.visceral.organellium.render.chunk.DynLightSource.splatCount() + " blurTiles={}"
                                + " reboteRestante={} mascaraCompleta[{}] "
                                + "atlasEntero={} transiciones[hechas={} evitadas={}] sombrasVacias={} albedo={} cache={} bricks={} gi={} "
                                + "horneadoMax={}@{}ms horneadoVentana={} presupuesto={}ms tarjeta={}ms/s "
                                + "prioridad={} vista={}% visHorneada={} visSinGrilla={} visSinHornear={} visTotal={} vecinosCostura={} jugadorEnLaCaja=({},{},{}) validez={} diferidas={} "
                                + "sinEmisores={} esperaMax={} dudas={} reparadas={} "
                                + "sinGrillaHornado={} datosTardios={} "
                                // [DELTA] LUMINA (2026-12-01): el halo a ciegas y los dos contadores del
                                // barrido de la grilla. Van aqui porque es la linea que se lee cuando
                                // hay luz rara: `haloDesconocido>0` es la unica prueba de que el
                                // horneado tuvo que atravesar una pared. (x_x)
                                + "haloDesconocido={} haloPeor={} {} "
                                // [DELTA] LUMINA PERF (2026-12-01): el reparto del barrido de la rejilla
                                // (cuantas secciones por frame y cuanto duro el bloque mas caro, con
                                // cuantas secciones dentro) y cuantas veces el chunk NO estaba cargado.
                                // Los dos numeros que separan "espera" de "volumen". (x_x)
                                + "rejilla[{}] {} {} emisoresCortes={} albedo={} "
                                + EstadoSeccion.stats(),
                        SectionEmitters.totalInBox(), SectionEmitters.sectionsWithEmittersInBox(),
                        staleSections(), tilesValidos(), bakes, queueCount,
                        invalidosEnCaja(), huerf[0], huerf[1], rescatadas, omitidasVista,
                        VoxelOccupancyBuffer.refreshCalls(), VoxelOccupancyBuffer.solidityChanges(),
                        VoxelOccupancy.builds(), VoxelOccupancy.evictions(),
                        VoxelOccupancy.budgetEfectivo(), VoxelOccupancyBuffer.certificadosSinDato(),
                        VoxelOccupancyBuffer.faltantes(),
                        coalescidos, neutros, vuelcos, descartados,
                        splats, splatsSaltados, splatBits, splatTrabajo, fuentesMarcadas, listaSuciosCount, OrganelliumFarField.restantes(),
                        motivosMascara(),
                        campoListo(), transicionesHechas, transicionesEvitadas, sombrasVacias, SectionAlbedo.stats()
                                + " tinteVistos(" + SectionEmitters.tinteVistos() + ")",
                        // [DELTA] LUMINA 2.0 P2b (2026-11-18): LAS SECCIONES QUE VINIERON DEL CACHE.
                        // Sin este numero, "el cache no se nota" no distingue "no hay cache" de "hay
                        // cache y no aporta" -que es exactamente lo que paso desde P1 con el alfa-.
                        // [DELTA] (2026-11-19, T2-A): EL HIT, no solo las servidas. `cachedTotal`
                        // contra `bakesTotal` es lo que responde "el cache acierta" (G12); antes
                        // solo se publicaba el numerador y el denominador estaba en otro campo de la
                        // misma linea, que es como se publica un 100 % que no lo es.
                        cacheResumen(),
                        // [DELTA] LUMINA 2.0 P2 (2026-11-18): EL ESTADO DE LOS BRICKS, EN EL LOG.
                        // Un camino que no dice si esta encendido ni cuanto trabaja es un camino que
                        // miente (landmine 131). `off` = el vertice lee el atlas de secciones; `on
                        // paquetes=N` = lleva N repartos (256 secciones por frame con el campo despierto).
                        BrickAtlasGpu.resumen(),
                        // [DELTA] P6-bis (2026-11-18): LA GI EN UNA PALABRA: `off`, o
                        // `on difusiones=N framesRestantes=M`. Un camino que no dice si corre no existe.
                        GI_ENABLED
                                ? ("on difusiones=" + gis + " framesRestantes=" + giFramesRestantes
                                        + " salto=" + (SALTO_ENABLED ? "4b" : "off")
                                        + " escala=" + GI_ESCALA_PCT + "%")
                                : "off",
                        // [DELTA] L2-P9 (2026-11-18): EL PRESUPUESTO MEDIDO (G9). Va al final a
                        // proposito: el orden de los argumentos de un log de 30 numeros se rompe solo.
                        bakesMaxImp, String.format(java.util.Locale.ROOT, "%.2f", msMaxImp),
                        bakesImp, String.format(java.util.Locale.ROOT, "%.1f", bakeMsActual),
                        String.format(java.util.Locale.ROOT, "%.2f", msSeccionGpu),
                        PRIORIDAD_CERCANIA ? "cerca" : "lifo",
                        porcentajeVisible(),
                        vis[0], vis[1], vis[2], vis[3], vecinosCostura,
                        pxs - VoxelOccupancyBuffer.originSx(),
                        pys - VoxelOccupancyBuffer.originSy(),
                        pzs - VoxelOccupancyBuffer.originSz(),
                        // [DELTA] S5-V (2026-11-23): la autoridad de los slots en CADA ventana (no
                        // solo en el primer tick): `ocupacion=8000 emisores=8000` es el estado sano;
                        // un numero bajo con `tilesValidos` alto delata un slot reciclado. (o_-)
                        ValidezSlots.stats(),
                        // [DELTA] S5-D2: los cambios de luz esperando a que la camara gire. (o_-)
                        deferredCount,
                        // [DELTA] S5-V39: LA PUERTA, CONTADA (landmine 222: una puerta sin contador
                        // es una puerta que miente). `sinEmisores>0` = se horneo con la vecindad sin
                        // registrar (tile negro probable); `esperaMax` dice cuanto espero la que mas.
                        sinEmisores, esperaMax, dudas[0], dudas[1],
                        // [DELTA] LUMINA (2026-11-30): las DOS puertas nuevas del fantasma. `sinGrilla`
                        // = sacadas de la cola por no tener rejilla (no se horneo: vanilla), y
                        // `datosTardios` = el dato llego despues y se re-horneo el halo. (x_x)
                        sinGrillaBake, VoxelOccupancyBuffer.datosTardios(),
                        haloDesconocido, haloPeor, VoxelOccupancyBuffer.medidor(),
                        VoxelOccupancyBuffer.ventanaGrilla(), ChunksCargados.stats(),
                        VoxelOccupancyBuffer.censoColumnas(),
                        SectionEmitters.cortes(), SectionEmitters.albedoSaltado());
                // [DELTA] LUMINA PERF (2026-12-01): los motivos se cierran DESPUES de publicarlos.
                // Antes se reiniciaban antes del log y salia siempre `ninguno` (el contador
                // mentia igual que la puerta que tenia que vigilar). (x_x)
                reiniciarMotivosMascara();
                // [DELTA] LUMINA PERF (2026-12-01): la ventana de la rejilla se cierra al publicarla. (o_-)
                VoxelOccupancyBuffer.reiniciarVentana();
                SectionEmitters.reiniciarCortes();
                SectionEmitters.reiniciarAlbedoSaltado();
                MedidorCampo.suma(MedidorCampo.TELEMETRIA, tTelemetria);
            }
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OrganelliumField] el horneado fallo", t);
        } finally {
            // [DELTA] 2026-10-19: EL FRAME SE CUENTA AL FINAL, no al principio. Motivo: el drenado
            // de los cambios de bloque corre ANTES de este metodo (en el tick de la grilla) y el
            // horneado corre aqui => si el contador subiera al principio, el drenado y el horneado
            // verian numeros distintos y la latencia mediria 1 frame de mas. Con el contador al
            // final, "latencia=0" significa exactamente "el cambio se ve en el MISMO frame".
            frame++;
            team.visceral.organellium.render.sonda.Perfil.suma(
                    team.visceral.organellium.render.sonda.Perfil.CAMPO, tPerfil);
            // [DELTA] DISECCION (2026-12-20): cierra el RESTO del tick (ver `MedidorCampo.RESTO`). (o_-)
            long ahoraTick = MedidorCampo.t();
            long transcurrido = ahoraTick - tTodo;
            long medido = MedidorCampo.totalAcum() - acumInicio;
            if (transcurrido > medido) {
                MedidorCampo.apuntaNs(MedidorCampo.RESTO, transcurrido - medido);
            }
        }
        // [DELTA] S1 atlas disperso (2026-12-15): se cierra el frame AQUI - los binds que el frame
        // acumulo se envian a la MISMA cola ANTES de que el command buffer se someta (orden de cola
        // = correccion sin semaforos).
        if (ResidenciaAtlas.actual() != null) {
            long tAtlas = MedidorCampo.t();
            ResidenciaAtlas.actual().flush();
            MedidorCampo.suma(MedidorCampo.ATLAS, tAtlas);
        }
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): EL CAMBIO CON SU ESTADO VIEJO *Y* EL NUEVO, PARA PODER
     * DECIDIR SI TOCA LA LUZ.
     *
     * <p>Ver {@link #neutros}. Se llama desde `ClientLevel.setServerVerifiedBlockState` en HEAD, que
     * es el unico punto donde el estado VIEJO todavia esta en el mundo (despues ya no existe).</p>
     */
    public static void noteBlockChange(LevelReader level, net.minecraft.core.BlockPos pos,
                                       net.minecraft.world.level.block.state.BlockState nuevo) {
        if (!ENABLED || level == null || pos == null || nuevo == null) {
            return;
        }
        noteBlockChangeEstados(level, pos, level.getBlockState(pos), nuevo);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **EL CAMBIO CON SU ESTADO VIEJO DE VERDAD.**
     *
     * <p>POR QUE EXISTE: el mixin de {@code ClientLevel.setServerVerifiedBlockState} lee el estado
     * viejo con {@code getBlockState}, pero el CLIENTE ya aplico el bloque por PREDICCION antes de
     * que llegue la confirmacion. MEDIDO con el instrumento (sesion 15:29): al poner una linterna
     * el mixin veia {@code viejo=lantern nuevo=lantern} (mismo=true), lo tomaba por "la luz no
     * cambia" y lo DESCARTABA. Resultado: la antorcha/linterna nunca disparaba el rehorneado y su
     * luz solo aparecia cuando el barrido lento volvia a pasar; la lava, el fuego y la amatista
     * (que crecen en el SERVIDOR, sin prediccion) llegaban como {@code air -> lava} y SI se veian
     * al instante. Es exactamente el "solo la lava es inmediata" del General.</p>
     *
     * <p>Este metodo recibe el par VIEJO->NUEVO real (lo trae el hook de render del cliente,
     * {@code LevelRenderer.setBlockDirty(pos, oldState, newState)}), asi que la colocacion Y la
     * rotura de una luz se notan en el mismo frame, vengan de prediccion o del servidor. (x_x)</p>
     */
    public static void noteBlockChangeEstados(LevelReader level, net.minecraft.core.BlockPos pos,
                                              net.minecraft.world.level.block.state.BlockState viejo,
                                              net.minecraft.world.level.block.state.BlockState nuevo) {
        if (!ENABLED || level == null || pos == null || viejo == null || nuevo == null) {
            return;
        }
        if (laLuzNoCambia(viejo, nuevo, level, pos)) {
            neutros++;
            return;                       // la luz ya es la que va a quedar: no hay nada que rehornear
        }
        noteBlockChange(pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): "ESTE CAMBIO NO PUEDE MOVER LA LUZ". Funcion PURA (salvo la
     * cache por estado de {@link VoxelOccupancy}), para poder fijarla en un test.
     *
     * <p>Las tres cosas que el horneado lee de un bloque: lo que emite, lo que ocluye y (solo con el
     * rebote encendido) su albedo. Si las tres son iguales, el resultado del horneado es el mismo y
     * marcarlo sucio es trabajo tirado. (o_-)</p>
     */
    public static boolean laLuzNoCambia(net.minecraft.world.level.block.state.BlockState viejo,
                                        net.minecraft.world.level.block.state.BlockState nuevo,
                                        LevelReader level, net.minecraft.core.BlockPos pos) {
        if (viejo == nuevo) {
            return true;
        }
        if (viejo.getBlock() != nuevo.getBlock()) {
            // OTRO BLOQUE = otro EMISOR aunque la emision coincida (glowstone y linterna marina dan
            // 15 y no tienen el mismo color): que lo decida el horneado y no una tabla. (o_-)
            return false;
        }
        if (viejo.getLightEmission() != nuevo.getLightEmission()) {
            return false;                 // se encendio o se apago algo (antorcha, horno, lava, fuego)
        }
        if (VoxelOccupancy.codigoDe(viejo, level, pos.getX(), pos.getY(), pos.getZ())
                != VoxelOccupancy.codigoDe(nuevo, level, pos.getX(), pos.getY(), pos.getZ())) {
            return false;                 // cambio lo que TAPA (muro, cristal, agua, losa)
        }
        // El rebote (GI) mira el ALBEDO. Con el apagado -el default- no entra en la cuenta; si se
        // enciende, un cambio de color sin cambio de emision TAMBIEN cambia la luz que se ve.
        return !GI_ENABLED || viejo.getMapColor(level, pos) == nuevo.getMapColor(level, pos);
    }

    /**
     * Anota un bloque que cambio. NO marca sucio todavia: ver {@link #PENDING_BLOCKS}.
     *
     * <p>[DELTA] 2026-10-19: QUIEN LLAMA ESTO. El camino real es el cliente: el mixin
     * {@code render/mixin/lighting/MixinClientLevelBlockChange} engancha
     * {@code ClientLevel.setServerVerifiedBlockState} (la unica escritura de bloque verificada por el
     * servidor que llega al cliente). Los eventos de bloque de NeoForge ({@code BlockEvent.BreakEvent}
     * y {@code BlockEvent.EntityPlaceEvent}) NO sirven para esto: se disparan en el SERVIDOR
     * (comprobado en las fuentes de NeoForge 21.1.250) y el subscriber era {@code Dist.CLIENT} =&gt;
     * nunca se ejecutaban en el cliente (codigo muerto).
     */
    public static void noteBlockChange(int x, int y, int z) {
        if (!ENABLED) {
            return;                           // el sistema de luz esta apagado: no encolar nada
        }
        synchronized (DIRTY_LOCK) {
            if (pendingBlocks + 3 <= PENDING_BLOCKS.length) {
                PENDING_BLOCKS[pendingBlocks++] = x;
                PENDING_BLOCKS[pendingBlocks++] = y;
                PENDING_BLOCKS[pendingBlocks++] = z;
            } else {
                // [DELTA] S5-V44 (2026-11-24) **UN CAMBIO DESCARTADO NO PUEDE DEJAR EL SELLO PUESTO.**
                //
                // La cola son 768 huecos y un `fill` de plataforma mete 20.000 cambios: se llena y
                // los `setblock` de las LUCES que llegan despues se tiraban EN SILENCIO. Su seccion
                // conservaba el sello de la ultima lectura (con `count=0`, porque la luz aun no
                // estaba) y el barrido no la volvia a mirar: el tile quedaba NEGRO con vanilla por
                // debajo. MEDIDO en `estres6`: `coalescidos=28245`, `reparadas=4273` y la mitad de
                // los emisores con `v=0x0`. Ahora el descarte INVALIDA el sello de emisores de esa
                // seccion, asi que el barrido la relee (y su tile se rehornea por el camino de
                // siempre). El coste es una relectura, que es lo que hacia falta. (x_x)
                // [DELTA] S5-V45 (2026-11-24) **Y SE MARCA LA SECCION, NO EL BLOQUE.** MEDIDO en
                // `estres7`: un `fill` de plataforma mete ~316.000 cambios y la cola drena 1.280/s,
                // asi que `descartados=313.759`: el aluvion no deja pasar ni los `setblock` de las
                // LUCES. Invalidar el sello de cada descartado (S5-V44) tampoco sirve: 313.000
                // invalidaciones compiten con el barrido y lo ahogan. El volcado del coalescer ya
                // tiene UNA entrada por slot: se apunta ahi (8.000 como mucho) y el refresco entra
                // una vez por seccion, con guardia de caja. (x_x)
                descartados++;
                int sxD = x >> 4;
                int syD = y >> 4;
                int szD = z >> 4;
                int slotD = VoxelOccupancyBuffer.ringSlot(sxD, syD, szD);
                if (slotD >= 0 && slotD < VoxelOccupancyBuffer.SLOTS) {
                    COAL_PEND[slotD] = true;
                    COAL_POS[slotD * 3] = sxD;
                    COAL_POS[slotD * 3 + 1] = syD;
                    COAL_POS[slotD * 3 + 2] = szD;
                }
            }
        }
    }

    /**
     * [DELTA] 2026-10-19: APLICA LOS CAMBIOS DE BLOQUE AL INSTANTE. Es el arreglo de la LATENCIA
     * ("al colocar un bloque, la luz tarda un segundo en aparecer").
     *
     * <p>POR QUE ESTO Y NO SOLO MARCAR SUCIO: el horneado lee DOS datos que vivian en un barrido
     * AMORTIZADO de 4 secciones por frame (=> 256/4 = 64 frames = ~1 s a 60 fps):
     * <ul>
     *   <li>la GRILLA de ocupacion (que bloque ocluye): si el muro que pone el jugador no esta en la
     *       grilla, la luz lo ATRAVIESA (el reporte "sigue iluminando a traves");</li>
     *   <li>los EMISORES de la seccion: si la antorcha que acaba de poner no esta en la lista, el
     *       shader no la ve y la luz tarda ~1 s en aparecer.</li>
     * </ul>
     * Marcar la seccion como sucia solo hace que se RE-HORNEE, pero con el dato viejo => el mismo
     * resultado. Por eso el cambio se aplica aqui, en el tick de la grilla, ANTES de subirla a la GPU.
     *
     * <p>POR QUE SE LLAMA DESDE EL TICK DE LA GRILLA ({@code VoxelOccupancyProbe.tick}) Y NO DESDE
     * ESTE: el orden del frame es grilla -> emisores -> horneado. Si el cambio se aplicara aqui (en el
     * horneado), la grilla y los emisores se{subieron} con el dato viejo y el efecto tardaria UN frame
     * mas. Con este orden, el cambio se ve en el MISMO frame en que se aplica.
     *
     * <p>EL COSTO: un cambio de bloque cuesta DOS refrescos de seccion (la grilla y los emisores:
     * 2 x 4096 lecturas de bloque, ~0,2 ms) y SOLO si la seccion es nueva en esta pasada. Los
     * eventos de bloque son raros (el jugador coloca/rompe), asi que no hay presupuesto que repartir.
     * Un muro de 20 bloques en la misma seccion = 1 refresco, no 20.
     */
    public static void applyPendingBlockChanges(LevelReader level) {
        if (level == null) {
            return;                           // sin mundo: no hay nada que leer (se intenta luego)
        }
        // [DELTA] S5-V43 (2026-11-24): EL VOLCADO DEL COALESCER. Se recorre la mascara (8.000
        // booleanos, ~0,02 ms) y se refresca lo que ya espero su ventana. Sin esto, un cambio
        // aislado dentro de la ventana se quedaba en "lo vera el siguiente" para siempre.
        if (REFRESCO_MIN_MS > 0) {
            long ahoraV = System.currentTimeMillis();
            int oxV = VoxelOccupancyBuffer.originSx();
            int oyV = VoxelOccupancyBuffer.originSy();
            int ozV = VoxelOccupancyBuffer.originSz();
            for (int sl = 0; sl < VoxelOccupancyBuffer.SLOTS; sl++) {
                if (!COAL_PEND[sl] || ahoraV - SLOT_MS[sl] < REFRESCO_MIN_MS) {
                    continue;
                }
                COAL_PEND[sl] = false;
                int cx = COAL_POS[sl * 3];
                int cy = COAL_POS[sl * 3 + 1];
                int cz = COAL_POS[sl * 3 + 2];
                // OJO: si la seccion ya NO esta en la caja, su refresco no vale para nada y ademas
                // escribiria en el slot de OTRA (el anillo se recicla). Se descarta. (x_x)
                if (oxV == Integer.MIN_VALUE
                        || cx < oxV || cx >= oxV + VoxelOccupancyBuffer.BOX_X
                        || cy < oyV || cy >= oyV + VoxelOccupancyBuffer.BOX_Y
                        || cz < ozV || cz >= ozV + VoxelOccupancyBuffer.BOX_Z) {
                    continue;
                }
                VoxelOccupancyBuffer.refreshSection(level, cx, cy, cz, true);
                SectionEmitters.writeSlot(level, -1, cx, cy, cz);
                vuelcos++;
            }
        }
        int[] scratch = new int[3 * 64];
        // Las secciones ya barreadas en esta pasada (un muro de 20 bloques = 1 barrido, no 20).
        long[] doneSections = new long[64];
        int doneCount = 0;
        while (true) {
            int n;
            synchronized (DIRTY_LOCK) {
                n = Math.min(64, pendingBlocks / 3);
                if (n == 0) {
                    return;
                }
                System.arraycopy(PENDING_BLOCKS, 0, scratch, 0, n * 3);
                int rest = pendingBlocks - n * 3;
                System.arraycopy(PENDING_BLOCKS, n * 3, PENDING_BLOCKS, 0, rest);
                pendingBlocks = rest;
            }
            for (int i = 0; i < n; i++) {
                int x = scratch[i * 3];
                int y = scratch[i * 3 + 1];
                int z = scratch[i * 3 + 2];
                int sx = x >> 4;
                int sy = y >> 4;
                int sz = z >> 4;
                // Una seccion se trabaja UNA SOLA VEZ por pasada (un muro de 20 bloques en la misma
                // seccion = 1 refresco, no 20).
                long key = sectionKey(sx, sy, sz);
                boolean already = false;
                for (int k = 0; k < doneCount; k++) {
                    if (doneSections[k] == key) {
                        already = true;
                        break;
                    }
                }
                // [DELTA] S4-octies (2026-11-21) **EL COALESCER: UN INCENDIO NO PUEDE RELEER LA
                // SECCION ENTERA 200 VECES POR SEGUNDO.**
                //
                // MEDIDO en la partida del General con 297 emisores: `grillaRefrescos=37464` en 3 min
                // (~208/s), y cada refresco es `copySection32` + `writeSlot` = DOS barridos de 4.096
                // bloques. Con fuego cada bloque que prende o se apaga pide el refresco de SU seccion.
                // El primer cambio de una seccion sigue siendo INSTANTANEO (la antorcha recien puesta
                // se ve en el mismo frame, que era el motivo del camino instantaneo); los siguientes
                // dentro de la ventana se ACUMULAN y entran juntos en el refresco de despues (la
                // relectura completa los ve todos, no se pierde ninguno).
                boolean refrescar = true;
                if (!already) {
                    int slot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
                    long ahoraMs = System.currentTimeMillis();
                    if (SLOT_KEY[slot] == key && ahoraMs - SLOT_MS[slot] < REFRESCO_MIN_MS) {
                        refrescar = false;
                        COAL_PEND[slot] = true;          // [DELTA] S5-V43: se vuelca al vencer
                        COAL_POS[slot * 3] = sx;
                        COAL_POS[slot * 3 + 1] = sy;
                        COAL_POS[slot * 3 + 2] = sz;
                    } else {
                        SLOT_KEY[slot] = key;
                        SLOT_MS[slot] = ahoraMs;
                    }
                }
                if (!already && !refrescar) {
                    coalescidos++;
                    continue;             // el refresco de esta seccion lo vera todo
                }
                if (!already) {
                    if (doneCount < doneSections.length) {
                        doneSections[doneCount++] = key;
                    }
                    // (1) LA GRILLA: la seccion entera del bloque, YA. Antes esto tardaba hasta 1 s
                    // (el barrido de 4 secciones por frame) y, peor, NUNCA reflejaba el cambio (la
                    // cache por seccion no se invalidaba). `refreshSection` invalida la cache y
                    // reescribe la seccion en el staging (que es lo que se sube a la GPU y lo que lee
                    // el espejo de CPU).
                    //
                    // [DELTA] P8 (2026-10-21): `invalidateCache = true` => la cache de esta seccion
                    // se invalida y se RELEE EL MUNDO => el bloque nuevo entra en la grilla => el
                    // march de oclusion lo ve => EL MURO TAPA (era el bug: la cache no se invalidaba
                    // nunca, asi que la luz atravesaba todo lo que el jugador ponia).
                    VoxelOccupancyBuffer.refreshSection(level, sx, sy, sz, true);
                    // (2) LOS EMISORES de la seccion, ya: si no, la antorcha recien puesta no existe
                    // para el shader hasta el siguiente barrido (~1 s).
                    SectionEmitters.writeSlot(level, VoxelOccupancyBuffer.ringSlot(sx, sy, sz), sx, sy, sz);
                }
                // [DELTA] LUMINA PERF (2026-12-03) **LA SECCION TOCADA, MARCADA COMO DEL JUGADOR.**
                //
                // MEDIDO: el campo apaga la luz en 0 frames, pero el lightmap de la MALLA sigue
                // pintado hasta que su subida sale de la cola (`[rebuild] p50=6835 ms` con
                // `pendientes=1211`). `SectionGraph.PLAYER_FIRST` y el carril de `TaskDispatcher`
                // miran `RenderSection.isDirtyFromPlayer()`, y ese flag solo lo pone
                // `WorldRenderer.setSectionDirty(..., true)`. Se marca AQUI y no en el mixin porque
                // este bucle ya deduplica por seccion (`doneSections`): un `fill` de 20.000 bloques
                // marca 27 secciones una vez, no 540.000. Corre en el tick del campo (hilo de
                // render). (o_-)
                // Solo el camino CLASICO: es el que alimenta `TaskDispatcher`, `PLAYER_FIRST` y el
                // carril de subidas (los logs `[rebuild]`/`[pipe]` son suyos). El camino de
                // Organellium/Cauce (`[Cauce] n=2..8` por ventana) es otro motor y no pasa por
                // `RenderSection.isDirtyFromPlayer()`. (o_-)
                net.vulkanmod.render.chunk.WorldRenderer wr =
                        net.vulkanmod.render.chunk.WorldRenderer.getInstance();
                if (wr != null && level instanceof net.minecraft.client.multiplayer.ClientLevel cl) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            for (int dx = -1; dx <= 1; dx++) {
                                // Por VECINO: fuera de la rejilla `SectionGrid` hace floorMod y
                                // marcaria otra seccion (rebuild inutil justo cuando la cola esta
                                // llena). (o_-)
                                if (!cl.getChunkSource().hasChunk(sx + dx, sz + dz)) {
                                    continue;
                                }
                                // [DELTA] LUMINA PERF (2026-12-03) **SOLO LA SECCION DEL BLOQUE VA
                                // AL CARRIL DEL JUGADOR; LOS VECINOS, A LA COLA NORMAL.**
                                //
                                // MEDIDO (reporte del General: "los bloques que yo pongo tardan
                                // mucho en bakearse, pero la lava que se mueve naturalmente no").
                                // El LATIDO del campo es 0 frames (24 de 24 cambios, max 2), asi que
                                // lo que tarda es el RE-MALLADO: `[rebuild] ... jugador=1
                                // ms_media=6167` = una seccion espero 6 SEGUNDOS en la cola. Y casi
                                // todo lo que hay en esa cola era `jugador=` porque CADA cambio de
                                // bloque marcaba 27 secciones con prioridad de jugador (3x3x3). El
                                // carril del jugador se llenaba con 26 vecinos por bloque y el
                                // bloque que el jugador acaba de poner esperaba detras de ellos.
                                //
                                // Los vecinos NO necesitan prioridad: para una antorcha su GEOMETRIA
                                // no cambia (no ocluye caras) y su lightmap de vanilla queda tapado
                                // por nuestro campo (que cubre el mismo radio). La lava se ve rapida
                                // justo por esto: sus cambios de nivel salen `neutros` y no marcan
                                // ninguna seccion. Ahora el carril del jugador lleva UNA seccion por
                                // bloque puesto, no 27, y la cola normal absorbe el resto. Si un
                                // bloque SOLIDO tapa caras, la rejilla de vanilla ya ensucia a los
                                // vecinos por `setBlocksDirty` (LevelRendererMixin:233). (x_x)
                                boolean centro = dx == 0 && dy == 0 && dz == 0;
                                wr.setSectionDirty(sx + dx, sy + dy, sz + dz, centro);
                            }
                        }
                    }
                }
                // (3) EL CAMPO: la seccion cambiada y su halo. `markDirtyAroundWorld` los empuja del
                // mas lejos al mas cerca => la seccion cambiada se hornea PRIMERO (en este frame).
                markDirtyAroundWorld(sx, sy, sz);
                // [DELTA] (2026-12-17) LO TRANSLUCIDO SE LEE MAS LEJOS DE LO QUE SE HORNEA. El tinte
                // del vidrio viaja por el rayo hasta donde llega el emisor (~15 bloques): una seccion
                // a 2 de distancia cuya luz lo cruza conserva el tinte VIEJO hasta que algo la
                // re-hornee (el "tarda mucho en actualizar" del General). Radio 2 = 5x5x5 entra
                // todas las que pueden ver el rayo, y solo se paga en cambios de vidrio. (o_-)
                net.minecraft.world.level.block.state.BlockState cambiado =
                        level.getBlockState(new net.minecraft.core.BlockPos(x, y, z));
                if (VoxelOccupancy.indiceDeTinte(cambiado) >= 0
                        || cambiado.getBlock() instanceof net.minecraft.world.level.block.HalfTransparentBlock) {
                    markDirtyAroundWorld(sx, sy, sz, 2);
                }
                changesInstant++;
                changeFrame = frame;
                changeSecX = sx;
                changeSecY = sy;
                changeSecZ = sz;
                changeLatencyFrames = -1;
            }
        }
    }

    /**
     * Clave de seccion para deduplicar los barridos de emisores de una misma pasada.
     *
     * <p>[DELTA] 2026-10-19: NO SE PUEDE EMPAQUETAR CON SHIFTS. La version anterior
     * ({@code (sx << 42) | (sy << 21) | sz}) rompe con coordenadas NEGATIVAS: el signo de {@code sx}
     * llena los bits altos y el OR se come los de {@code sy} y {@code sz} =&gt; dos secciones
     * distintas podem dar la MISMA clave =&gt; se saltaria el barrido de emisores de una seccion
     * =&gt; la antorcha recien puesta no aparece hasta el barrido (la latencia que se queria
     * arreglar). Aqui se mezcla con multiplicadores impares (un hash): lo unico que hace falta es
     * que dos secciones distintas NO den la misma clave.
     */
    private static long sectionKey(int sx, int sy, int sz) {
        long h = (long) sx * 0x9E3779B97F4A7C15L;
        h ^= (long) sy * 0xC2B2AE3D27D4EB4FL;
        h ^= (long) sz * 0x165667B19E3779F9L;
        return h;
    }

    /**
     * [DELTA] F0 (2026-10-19): marca una seccion de MUNDO (y su halo) como sucia: su luz y su
     * oclusion cambiaron.
     *
     * <p>La seccion es de MUNDO (no la posicion dentro de la caja) y la bandera va por el ANILLO (una
     * bandera por slot del atlas). El halo se recorta a la CAJA: fuera de la caja no hay dato (ni de
     * emisores ni de solidez) => hornearlo seria trabajo tirado.
     *
     * <p>[DELTA] 2026-10-19: ORDEN POR DISTANCIA (del halo mas LEJOS al mas cerca). La cola se
     * consume del FONDO (LIFO) => lo ULTIMO que se empuja es lo PRIMERO que se hornea. Con este
     * orden, la seccion que cambio (la que el jugador esta mirando) se hornea en el PRIMER frame y
     * sus vecinas en los siguientes. Antes el orden era el del bucle (dx,dy,dz) y la seccion
     * cambiada podia quedar en medio de la cola => el cambio se notaba ~0,3 s tarde (que es lo que
     * el General ve como "la luz tarda un segundo": el halo son cientos de secciones y el
     * presupuesto por frame son 8).
     */
    public static void markDirtyAroundWorld(int wx, int wy, int wz) {
        markDirtyAroundWorld(wx, wy, wz, halo());
    }

    /**
     * [DELTA] (2026-12-17) EL MISMO HALO CON RADIO EXPLICITO, para cambios que se LEEN MAS LEJOS DE
     * LO QUE HORNEA.
     *
     * <p>POR QUE: el tinte del cristal se aplica al HORNEAR, y el rayo de una seccion lee el color de
     * las celdas de vidrio que cruza hasta donde llega el emisor (~15 bloques). Un cambio de vidrio
     * refresca su seccion y el halo de horneado, pero una seccion a 2 de distancia cuya luz cruza ese
     * vidrio se queda con el tinte VIEJO hasta que algo la re-hornee (el "tarda mucho en
     * actualizar" del General). Con radio 2 (5x5x5) entran todas las secciones que pueden ver el
     * rayo. Solo se paga en cambios de vidrio, que son raros. (o_-)
     */
    public static void markDirtyAroundWorld(int wx, int wy, int wz, int nb) {
        // [DELTA] P7 (2026-10-20): EL MUNDO CAMBIO (los emisores o la geometria). El far tier depende
        // de esto => su gather se recalcula. Sin esta seÃ±al, el far tier se recalculaba en cada
        // horneado (frame a frame) para obtener el mismo resultado.
        worldVersion++;
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;                       // la caja todavia no existe
        }
        // [DELTA] 2026-10-19: una CORTEZA por iteracion (de lejos a cerca). La distancia es la de
        // CHEBYSHEV (la de las secciones: el halo son anillos de secciones, no una esfera).
        for (int shell = nb; shell >= 0; shell--) {
            for (int dy = -shell; dy <= shell; dy++) {
                for (int dz = -shell; dz <= shell; dz++) {
                    for (int dx = -shell; dx <= shell; dx++) {
                        int adx = dx < 0 ? -dx : dx;
                        int ady = dy < 0 ? -dy : dy;
                        int adz = dz < 0 ? -dz : dz;
                        int d = adx > ady ? (adx > adz ? adx : adz) : (ady > adz ? ady : adz);
                        if (d != shell) {
                            continue;       // solo la corteza de este radio
                        }
                        int nx = wx + dx;
                        int ny = wy + dy;
                        int nz = wz + dz;
                        int rx = nx - ox;
                        int ry = ny - oy;
                        int rz = nz - oz;
                        if (rx < 0 || rx >= BOX_X || ry < 0 || ry >= BOX_Y || rz < 0 || rz >= BOX_Z) {
                            continue;       // fuera de la caja: sin dato
                        }
                        pushDirty(nx, ny, nz);
                        // [DELTA] LUMINA PERF (2026-12-03) **EL HALO DE UN CAMBIO TAMBIEN ES URGENTE.**
                        //
                        // MEDIDO en la partida del General: al poner VARIAS luces "se bakean en una
                        // cola muy, muy lenta". La seccion del cambio salia en 0 frames (urgencia),
                        // pero su HALO competia con las 2.000-4.000 secciones de la caja por cercania
                        // al centro, asi que el charco se quedaba cortado en el borde de seccion
                        // durante segundos. El halo de un cambio son 26 secciones y todas estan a UN
                        // bloque: se hornean ya o el cambio no se ve entero. (x_x)
                        marcarUrgente(nx, ny, nz);
                    }
                }
            }
        }
    }

    /**
     * Marca sucio por POSICION DE BLOQUE de MUNDO. Lo usan los eventos de colocacion/ruptura (via
     * instantanea, sin esperar el barrido de la grilla) y el refresco de la grilla.
     */
    public static void markDirtyAtBlock(int worldX, int worldY, int worldZ) {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        int sx = (worldX >> 4) - ox;
        int sy = (worldY >> 4) - oy;
        int sz = (worldZ >> 4) - oz;
        if (sx < 0 || sx >= BOX_X || sy < 0 || sy >= BOX_Y || sz < 0 || sz >= BOX_Z) {
            return;                       // fuera de la caja: el campo no la cubre
        }
        markDirtyAroundWorld(worldX >> 4, worldY >> 4, worldZ >> 4);
    }

    /**
     * [DELTA] F0 (2026-10-19): TODAS las secciones de la caja. Se usa solo cuando el ALCANCE de la luz
     * cambia (el falloff guardado es de otro) y en la PRIMERA vez (no hay nada horneado todavia).
     *
     * <p>ORDEN POR DISTANCIA AL JUGADOR. La cola se consume del FONDO (LIFO), asi que para que lo
     * PRIMERO que se hornee sea lo que el jugador esta mirando, se empuja del mas LEJOS al mas cerca.
     * El centro de la caja ES el jugador (el ancla es su seccion) => no hace falta Minecraft aca.
     *
     * @return cuantas secciones quedaron marcadas
     */
    public static int markDirtyAllSections() {
        // [DELTA] (2026-11-17) el atlas se rehace ENTERO: el campo no se muestrea hasta que acabe.
        bakesDesdeMundo = 0;
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return 0;
        }
        int cx = ox + BOX_X / 2;
        int cy = oy + BOX_Y / 2;
        int cz = oz + BOX_Z / 2;
        int[] order = new int[SLOTS];
        for (int i = 0; i < SLOTS; i++) {
            order[i] = i;
        }
        // [DELTA] S5-V39 (2026-11-24) **EL ORDEN ES UNA HEURISTICA, Y CON 8.000 SECCIONES CUESTA 176 ms.**
        //
        // MEDIDO en `estres` (`caja movida #1` => 8000 secciones sucias): el peor frame del arranque
        // dio `campo=176 ms`. Este selection sort es O(n^2): con las 256 secciones de la caja vieja
        // eran 32K comparaciones, pero SLOTS es 8000 => 32 MILLONES, y cada una con dos divisiones.
        // Por encima de `ORDEN_MAX` no se ordena: la rafaga hornea la caja entera en ~62 frames y el
        // "cerca primero" deja de notarse, mientras que el tiron si. (x_x)
        int ordenar = (SLOTS <= ORDEN_MAX) ? SLOTS : 0;
        for (int i = 0; i < ordenar; i++) {
            int best = i;
            int bestD = -1;
            for (int j = i; j < SLOTS; j++) {
                int s = order[j];
                int x = s % BOX_X;
                int rest = s / BOX_X;
                int z = rest % BOX_Z;
                int y = rest / BOX_Z;
                int dx = x - cx;
                int dy = y - cy;
                int dz = z - cz;
                int d = dx * dx + dy * dy + dz * dz;
                if (d > bestD) {
                    bestD = d;
                    best = j;
                }
            }
            int tmp = order[i];
            order[i] = order[best];
            order[best] = tmp;
        }
        // [DELTA] LUMINA PERF (2026-12-02): cuanto de este bloque es ESPERAR el candado. El hilo del
        // servidor lo toma con cada evento de bloque (los `fill` de una escena meten miles) y con la
        // caja entera por marcar el frame puede quedarse aqui quieto: eso no se arregla optimizando
        // el bucle, se arregla no compartiendo el candado. (x_x)
        long tEspera = MedidorCampo.t();
        synchronized (DIRTY_LOCK) {
            MedidorCampo.suma(MedidorCampo.SUCIO_ESPERA, tEspera);
            queueCount = 0;
            // [DELTA] LUMINA PERF (2026-12-03): la ventaja de urgencia es de la cola anterior. (o_-)
            java.util.Arrays.fill(URGENTE, false);
            urgentesPendientes = 0;
            for (int i = 0; i < SLOTS; i++) {
                DIRTY[i] = false;
            }
            // Del mas lejos al mas cerca => el LIFO saca primero lo mas cerca del jugador.
            for (int i = 0; i < SLOTS; i++) {
                int s = order[i];
                int bx = s % BOX_X;
                int rest = s / BOX_X;
                int bz = rest % BOX_Z;
                int by = rest / BOX_Z;
                pushDirty(ox + bx, oy + by, oz + bz);
            }
        }
        return SLOTS;
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): **EL RESETEO DEL CAMBIO DE MUNDO (G16/G19).**
     *
     * <p>Lo llama el unico detector ({@link ReseteoNivel}) cuando el {@code Level} o la dimension
     * cambian. <b>Todo</b> lo que el campo tiene en la CPU es de un mundo concreto, y nada de eso se
     * puede llevar al siguiente:</p>
     *
     * <ul>
     *   <li><b>los tiles</b> ({@link #BAKED} y {@link #BAKED_MASK}): un tile "valido" del Overworld es
     *       luz de otro sitio leida como si fuera de aqui (el far tier la transporta).</li>
     *   <li><b>la cola de horneado</b> ({@code QUEUE}/{@link #DIRTY}): secciones de mundo que ya no
     *       existen para este campo. Se tiran en vez de hornear basura.</li>
     *   <li><b>la cache EN VUELO</b> ({@code cachedCount}, {@code saveCount}, el ANILLO de readback):
     *       un readback lanzado antes del cambio escribiria tiles del Overworld en la carpeta del
     *       Nether, que es justo la contaminacion que este reset existe para impedir. El directorio se
     *       olvida al mismo tiempo ({@code OrganelliumFieldCache.olvidarDirectorio}).</li>
     *   <li><b>la GI y el rebote</b>: son acumulados por frame. Se despachan sus kernels con K = 0 /
     *       se rearma el rebote, porque apagar un buffer que se SUMA cada frame no lo apaga
     *       (landmine 139).</li>
     *   <li><b>el origen recordado</b> ({@link #lastOriginSx}): a {@code MIN_VALUE} para que la proxima
     *       pasada marque las 256 secciones sucias (el atlas se rehace entero, {@link #campoListo}
     *       espera).</li>
     * </ul>
     *
     * <p>Lo que NO puede hacer este metodo (y se dice en voz alta): el COMPOSITO es una imagen de la
     * GPU y sigue teniendo los tiles del mundo anterior hasta que se rehornean. Con las 256 secciones
     * en cola y el presupuesto de P9 (2 ms/frame) eso son pocos frames y cae detras de la pantalla de
     * carga; lo que el reset garantiza es que <b>nada viejo se vuelve a PRODUCIR</b>. (x_x)</p>
     */
    public static void reiniciarMundo() {
        synchronized (DIRTY_LOCK) {
            java.util.Arrays.fill(DIRTY, false);
            java.util.Arrays.fill(BAKED, false);
            queueCount = 0;
            // [DELTA] LUMINA PERF (2026-12-03): otro mundo, otra cola: la urgencia no se hereda. (o_-)
            java.util.Arrays.fill(URGENTE, false);
            urgentesPendientes = 0;
            // y el barrido de rescate empieza por el slot 0 del mundo nuevo. (o_-)
            rescateCursor = 0;
            pendingBlocks = 0;
            // [DELTA] S5-D2 (2026-11-23): otro mundo, otra vista. Las diferidas no valen y la mirada
            // se olvida (hasta el primer tick del mundo nuevo no se difiere nada). (x_x)
            limpiarDiferidas();
        }
        lookValida = false;
        ultimoLookValida = false;
        // [DELTA] S5-C3: otro mundo, otra cola: el presupuesto vuelve al base (o la primera sesion
        // con muchas luces arrancaria con el techo del mundo anterior). (o_-)
        bakeMsActual = BAKE_BUDGET_MS;
        framesColaAlta = 0;
        framesColaBaja = 0;
        java.util.Arrays.fill(BAKED_MASK, 0);
        java.util.Arrays.fill(SPLAT_MASK, 0);
        splatBits = 0;
        // ---- la cache: la de este mundo se tira ENTERA (incluido lo que esta en vuelo) ----
        cachedCount = 0;
        saveCount = 0;
        // [DELTA] P2b-2: el anillo entero. Lo que estuviera en vuelo es de OTRO mundo: sus claves no
        // valen y sus tiles tampoco (`RB_FRAME[s] = -1` = slot libre, se puede reusar).
        java.util.Arrays.fill(RB_FRAME, -1L);
        java.util.Arrays.fill(RB_COUNT, 0);
        rbUltimoFrame = -1;
        java.util.Arrays.fill(CACHED_DATA, null);
        java.util.Arrays.fill(SLOT_SAVED_HASH, 0L);   // [DELTA] S4-quaterdecies: otro mundo, otras claves (o_-)
        ultimoBarrido = 0L;
        java.util.Arrays.fill(SLOT_SEC_X, Integer.MIN_VALUE);
        java.util.Arrays.fill(SLOT_SEC_Y, Integer.MIN_VALUE);
        java.util.Arrays.fill(SLOT_SEC_Z, Integer.MIN_VALUE);
        // ---- el atlas: la proxima pasada lo marca todo y `campoListo` espera ----
        lastOriginSx = Integer.MIN_VALUE;
        lastOriginSy = 0;
        lastOriginSz = 0;
        lastRange = -1;
        bakesDesdeMundo = 0;
        // ---- lo que se SUMA cada frame: hay que vaciarlo, no solo apagarlo ----
        giLimpiar = true;
        giFramesRestantes = 0;
        despiertoFrames = 0;
        lastSplatSources = 0;
        lastSplatFirma = 0;
        // ---- el far tier depende de `worldVersion` ----
        worldVersion++;
        lastFarVersion = -1;
        OrganelliumFarField.reiniciarMundo();
    }

    /**
     * [DELTA] P10b-2: el estado del campo en UNA linea, para el log del cambio de mundo. Sin estos
     * numeros, "se reseteo" no se puede distinguir de "no se reseteo nada" en el log (y el bug que
     * esto cierra se veia justamente asi: nada). (o_-)
     */
    public static String resumenReset() {
        return "tiles=" + tilesValidos() + "/" + SLOTS
                + " pendientes=" + pending()
                + " cacheEnVuelo=" + cachedCount
                + " guardados=" + saveCount
                + " readback=" + readbackEnVuelo() + "/" + ringDeReadback();
    }

    /**
     * [DELTA] F0 (2026-10-19): el halo de la COLUMNA QUE SALE (las secciones que pierden a su
     * vecino) es parte del arreglo.
     *
     * <p>POR QUE: el compute solo mira vecinos DENTRO de la caja. Al mover la caja, la seccion que
     * SALE ya no es vecina de nadie =&gt; las secciones que quedan (y que estaban a su alcance)
     * PIERDEN su luz =&gt; su valor cambia y hay que re-hornearlas. Sin re-hornearlas, el atlas queda
     * con la luz de la ventana anterior y la sonda [FieldProbe] reporta un DESAJUSTE (la suma del
     * atlas no es la de la referencia). El costo: el halo son `2*halo()+1` columnas en vez de una.
     *
     * <p>El kill-switch {@code -Dorganellium.light.field.ring.trailing=false} apaga ese halo (solo se
     * re-hornea la columna que entra: 32-64 secciones). Es mas rapido, pero la sonda PUEDE dar
     * DESAJUSTES =&gt; es un instrumento de MEDIDA, no un modo de produccion.
     */
    private static final boolean RING_TRAILING =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.ring.trailing", "true"));

    /**
     * [DELTA] F0 (2026-10-19): LA CAJA SE MOVIO. Que hay que re-hornear (y que NO).
     *
     * <p>Con el ANILLO, el slot de una seccion de MUNDO no depende de la caja => las secciones que
     * SIGUEN dentro de la caja conservan su luz (no hay que re-hornear las 256: eso era el 0,53 s
     * medido, y durante ese tiempo el atlas describia OTRA seccion =&gt; "la luz fluctua" y "se filtra
     * luz cerca mio", los dos reportes del General).
     *
     * <p>Lo que SI hay que re-hornear:
     * <ul>
     *   <li>La COLUMNA QUE ENTRA: son las secciones nuevas de la caja. Su dato (emisores y solidez)
     *       no estaba, y ademas aporta a sus vecinas (de ahi el halo).</li>
     *   <li>El HALO DE LA COLUMNA QUE SALE: las secciones que quedan dentro de la caja pero que
     *       TENIAN en cuenta a la seccion que sale cambian de valor, porque el compute solo mira
     *       vecinos DENTRO de la caja (fuera no hay dato). Sin re-hornearlas, el atlas queda con la
     *       luz de la ventana anterior y la sonda [FieldProbe] reportaria un DESAJUSTE.</li>
     * </ul>
     *
     * <p>Devuelve cuantas secciones quedan marcadas (telemetria: "se movio la caja" y "se marcaron
     * 32" es el dato que dice si el arreglo funciona).
     */
    private static int markDirtyOnBoxMove(int oldX, int oldY, int oldZ) {
        int nx = VoxelOccupancyBuffer.originSx();
        int ny = VoxelOccupancyBuffer.originSy();
        int nz = VoxelOccupancyBuffer.originSz();
        if (nx == Integer.MIN_VALUE) {
            return 0;
        }
        int[] marks = new int[SLOTS * 3];
        int[] dist = new int[SLOTS];
        int n = 0;
        for (int bx = 0; bx < BOX_X; bx++) {
            for (int by = 0; by < BOX_Y; by++) {
                for (int bz = 0; bz < BOX_Z; bz++) {
                    int wx = nx + bx;
                    int wy = ny + by;
                    int wz = nz + bz;
                    // (1) LA SECCION QUE SIGUE DENTRO DE LA CAJA NO SE TOCA.
                    //
                    // POR QUE (el bug del 2026-10-20: "tras poner una antorcha la luz desaparece
                    // permanentemente tras unos segundos y la luz parpadea cada tanto antes de
                    // desaparecer, el parpadeo es lento y de oscuridad a luz total"):
                    // el slot del ANILLO de una seccion es funcion de la seccion de MUNDO => una
                    // seccion que sigue dentro conserva su slot Y su tile horneado. Y su LUZ no
                    // cambio: la luz de una seccion es una propiedad del MUNDO (los emisores de su
                    // halo), no de la caja.
                    // ANTES se marcaba el "halo del eje que se movio" => en una caja de 8x4x8
                    // secciones, cualquier movimiento vertical marcaba las 256 => la MASCARA de
                    // tiles validos se ponia a CERO en toda la caja => el composito (que borra el
                    // tile invalido) dejaba el mundo SIN LUZ DE BLOQUES => y el horneado (8
                    // secciones por frame) tardaba 32 frames en volver => con el juego a 5-20 fps
                    // eran de 1 a 6 SEGUNDOS de oscuridad que volvian DE A POCO (el "parpadeo
                    // lento de oscuridad a luz total"). Y si la caja se movia otra vez en medio,
                    // la cola se llenaba y algunas secciones se perdian => su tile quedaba NEGRO
                    // PARA SIEMPRE ("la luz desaparece y no vuelve").
                    if (wx >= oldX && wx < oldX + BOX_X
                            && wy >= oldY && wy < oldY + BOX_Y
                            && wz >= oldZ && wz < oldZ + BOX_Z) {
                        continue;
                    }
                    // (2) LA QUE ENTRA: su slot del anillo lo hereda la que salio (datos de otro
                    // sitio) => hay que re-hornearla. Y SOLO ella.
                    int dx = bx - BOX_X / 2;
                    int dy = by - BOX_Y / 2;
                    int dz = bz - BOX_Z / 2;
                    dist[n] = dx * dx + dy * dy + dz * dz;
                    marks[n * 3] = wx;
                    marks[n * 3 + 1] = wy;
                    marks[n * 3 + 2] = wz;
                    n++;
                }
            }
        }
        // Selection sort por distancia DESCENDENTE (el LIFO saca primero lo mas cerca del jugador).
        // [DELTA] S5-V39: acotado por el mismo motivo que en `markDirtyAllSections` (O(n^2)). (o_-)
        int ordenar = (n <= ORDEN_MAX) ? n : 0;
        for (int i = 0; i < ordenar; i++) {
            int best = i;
            int bestD = -1;
            for (int j = i; j < n; j++) {
                if (dist[j] > bestD) {
                    bestD = dist[j];
                    best = j;
                }
            }
            if (best != i) {
                int t0 = marks[i * 3];
                int t1 = marks[i * 3 + 1];
                int t2 = marks[i * 3 + 2];
                marks[i * 3] = marks[best * 3];
                marks[i * 3 + 1] = marks[best * 3 + 1];
                marks[i * 3 + 2] = marks[best * 3 + 2];
                marks[best * 3] = t0;
                marks[best * 3 + 1] = t1;
                marks[best * 3 + 2] = t2;
                int td = dist[i];
                dist[i] = dist[best];
                dist[best] = td;
            }
        }
        long tEspera2 = MedidorCampo.t();
        synchronized (DIRTY_LOCK) {
            MedidorCampo.suma(MedidorCampo.SUCIO_ESPERA, tEspera2);
            // [DELTA] P6 (2026-10-20): EL SCROLL DE LA MASCARA (la pieza que faltaba).
            //
            // EL ATLAS ES UN ANILLO (el "scroll"): el slot de una seccion es su posicion de MUNDO
            // modulo el tamano de la caja => cuando la caja se mueve, la seccion que ENTRA recibe el
            // slot de la que SALIO => SU TILE TIENE LA LUZ DE OTRO SITIO.
            //
            // El ANILLO (el scroll) es lo que hace barato el movimiento (las secciones que siguen
            // dentro conservan su luz, sin re-hornear las 256). Lo que faltaba era el LIBRO DE CUENTAS
            // del scroll: la MASCARA de tiles validos. Sin invalidarla, el composito leia el tile
            // ajeno como si fuera el suyo => la luz filtrada de otra seccion (el reporte del General:
            // "filtraciones de color rojo al sobrevolar, muy esporadicas y sin origen aparente") y los
            // parches que aparecen y desaparecen.
            //
            // EL ARREGLO: al moverse la caja, los tiles de las secciones que ENTRAN se INVALIDAN (la
            // mascara los pone a 0 => sin luz filtrada) y se re-hornEAN (el horneado los vuelve a
            // marcar como validos). Es el scroll completo: los datos se mueven con la caja Y el libro
            // de cuentas se actualiza con ellos.
            // [DELTA] P7-fix (2026-10-20): SOLO LAS QUE ENTRAN. Las que siguen dentro conservan su
            // tile (y su luz) => la mascara NO se toca ahi => el mundo no se apaga cuando la caja se
            // mueve (el bug: "la luz desaparece y no vuelve", con parpadeo lento).
            // La mascara de las que ENTRAN se invalida aqui (una vez por seccion, con su slot).
            // Primero se sacan las entradas que ya no estan en la caja: hornearlas es trabajo tirado
            // (el compute las descarta) y ocupan el slot del anillo de la seccion que ENTRO.
            dropStaleQueue(nx, ny, nz);
            // [DELTA] LUMINA PERF (2026-12-02) **LA COLA SE RECORRE UNA VEZ, NO UNA POR SECCION.**
            //
            // MEDIDO (`lago-sucio`, 12:48:56): `sucioMueve=166,78 ms` en el frame del movimiento, y
            // `sucioEspera` no llega ni a 0,05 ms => no era el candado, era el bucle. La version
            // anterior llamaba a `removeQueueSlot(slot)` por seccion y cada llamada barria la cola
            // entera con dos divisiones por entrada: 400 que entran x 8.000 en cola = 3,2 millones.
            // Ahora se marcan los slots que entran y se compacta la cola UNA sola vez. El resultado
            // es el MISMO (las entradas de esos slots salen y `DIRTY` se apaga), con una pasada.
            for (int i = 0; i < n; i++) {
                ENTRAN_SLOTS[VoxelOccupancyBuffer.ringSlot(marks[i * 3], marks[i * 3 + 1],
                        marks[i * 3 + 2])] = true;
            }
            if (n > 0) {
                sacarDeLaCola(ENTRAN_SLOTS);   // sin secciones que entran no hay nada que sacar
            }
            for (int i = 0; i < n; i++) {
                int wx = marks[i * 3];
                int wy = marks[i * 3 + 1];
                int wz = marks[i * 3 + 2];
                int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                // La entrada VIEJA de ese slot (la de la seccion que salio) ya salio en la pasada de
                // arriba; aqui solo se apaga la bandera del slot (que es de la seccion que salio) y se
                // invalida el tile. Si la bandera quedara levantada, la seccion que entra no se podria
                // encolar y su luz no se calcularia NUNCA.
                ENTRAN_SLOTS[slot] = false;
                DIRTY[slot] = false;
                BAKED[slot] = false;
                // [DELTA] S1 atlas disperso (2026-12-15): el slot cambia de dueno => el contrato
                // suelta sus paginas (el pool las recupera al cerrar el frame si nadie las reclama).
                if (ResidenciaAtlas.actual() != null) {
                    ResidenciaAtlas.actual().soltar(slot);
                }
                marcarEsquinasDeSlot(slot);
                // [DELTA] S5-V6 (2026-11-23) **AQUI NO SE DIFIERE, Y ERA EL BUG DE "LA LUZ NO
                // VUELVE".**
                //
                // Esta capa INVALIDA el tile (`BAKED = false`) porque el slot del anillo pasa a ser
                // de OTRA seccion. Un tile invalidado NO es "luz vieja": el composito lo BORRA. Si
                // ademas el rehorneado se aplaza (el cono trasero de S5-D2), la seccion se queda
                // NEGRA hasta que la mires, y el bloque a tus PIES siempre esta detras de la mirada.
                //
                // MEDIDO en la partida del General: `caja movida #3` invalido 314 tiles
                // (`mascara 8000 -> 7686`), `diferidas` paso de 0 a 118 y la mascara NO volvio; la
                // sonda en el bloque del jugador dio `maxTileLuma 0,51 -> 0,00` y `autoridad 0,8 ->
                // 0,0` en un segundo. El comentario de `pushDirty` ya decia que esta capa no pasa
                // por el diferido; el codigo hacia lo contrario. (x_x)
                //
                // [DELTA] LUMINA PERF (2026-12-03) **Y AHORA SI SE MIRA LA VISTA, PORQUE YA NO HACE
                // FALTA HORNEARLA PARA NO VERLA NEGRA.** El "parche negro" de S5-V6 era de cuando el
                // tile invalido se componia a NEGRO; desde R2 un tile sin dato entrega VANILLA
                // (alfa 0 = "no lo se" => manda el lightmap de la malla). Asi que omitir una seccion
                // que no se ve no deja hueco: deja vanilla, que es lo que ya habia. La seccion entra
                // sola en cuanto la miras (el barrido de rescate la devuelve a la cola). (o_-)
                if (!valeHornearAhora(wx, wy, wz)) {
                    omitidasVista++;
                    continue;
                }
                encolarDirecto(wx, wy, wz);
            }        }
        return n;
    }

    /**
     * [DELTA] F0 (2026-10-19): los valores de UN eje que quedan afectados por el movimiento de la
     * caja en ese eje. El array es de posiciones RELATIVAS a la caja nueva.
     *
     * <p>Se marcan los valores que ENTRAN (no estaban en la caja vieja: su dato es nuevo) y, solo si
     * {@code markLeaving} esta puesto, los valores que SALEN (estaban en la vieja y ya no: sus vecinas
     * pierden a su vecino). El halo (los {@code nb} anillos de secciones de alcance) se aplica a los
     * dos.
     */
    private static boolean[] axisAffected(int oldOrigin, int newOrigin, int size, int nb,
                                          boolean markLeaving) {
        boolean[] flags = new boolean[size];
        if (oldOrigin == newOrigin) {
            return flags;
        }
        int enterLo;
        int enterHi;
        int leaveLo;
        int leaveHi;
        if (newOrigin > oldOrigin) {
            enterLo = oldOrigin + size;      // el primero que entra
            enterHi = newOrigin + size - 1;  // el ultimo
            leaveLo = oldOrigin;             // el primero que sale
            leaveHi = newOrigin - 1;         // el ultimo
        } else {
            enterLo = newOrigin;
            enterHi = oldOrigin - 1;
            leaveLo = newOrigin + size;
            leaveHi = oldOrigin + size - 1;
        }
        // ENTRA: se recorta al rango de la caja nueva.
        for (int v = Math.max(enterLo, newOrigin); v <= Math.min(enterHi, newOrigin + size - 1); v++) {
            markAxisRange(flags, newOrigin, v, nb, size);
        }
        // SALE: se recorta al rango de la caja vieja.
        if (markLeaving) {
            for (int v = Math.max(leaveLo, oldOrigin); v <= Math.min(leaveHi, oldOrigin + size - 1); v++) {
                markAxisRange(flags, newOrigin, v, nb, size);
            }
        }
        return flags;
    }

    /** Marca las posiciones de la caja nueva que estan a `nb` secciones (o menos) de `worldValue`. */
    private static void markAxisRange(boolean[] flags, int newOrigin, int worldValue, int nb, int size) {
        int rlo = worldValue - nb - newOrigin;
        int rhi = worldValue + nb - newOrigin;
        for (int r = Math.max(0, rlo); r <= Math.min(size - 1, rhi); r++) {
            flags[r] = true;
        }
    }

    /**
     * Saca de la cola las secciones que ya no estan en la caja (la caja se movio entre el marcado y el
     * horneado) y libera su bandera.
     *
     * <p>POR QUE IMPORTA: una entrada vieja ocupa el slot del ANILLO de la seccion que ENTRO (el
     * anillo tiene periodo BOX). Si se dejara, la seccion nueva no se podria encolar (la bandera
     * sigue levantada) y su luz nunca se calcularia.
     */
    private static void dropStaleQueue(int ox, int oy, int oz) {
        int w = 0;
        for (int i = 0; i < queueCount; i++) {
            int wx = QUEUE[i * 3];
            int wy = QUEUE[i * 3 + 1];
            int wz = QUEUE[i * 3 + 2];
            int rx = wx - ox;
            int ry = wy - oy;
            int rz = wz - oz;
            if (rx < 0 || rx >= BOX_X || ry < 0 || ry >= BOX_Y || rz < 0 || rz >= BOX_Z) {
                DIRTY[VoxelOccupancyBuffer.ringSlot(wx, wy, wz)] = false;
                continue;
            }
            if (w != i) {
                QUEUE[w * 3] = wx;
                QUEUE[w * 3 + 1] = wy;
                QUEUE[w * 3 + 2] = wz;
            }
            w++;
        }
        queueCount = w;
    }

    /**
     * [DELTA] P7-fix (2026-10-20): SACA DE LA COLA TODAS LAS ENTRADAS DE UN SLOT DEL ANILLO.
     *
     * <p>POR QUE: el anillo tiene periodo BOX => el slot de la seccion que ENTRA es el mismo que
     * tenia la seccion que SALIO. Si la entrada vieja se quedara, la seccion nueva no se podria
     * encolar (la bandera DIRTY sigue levantada) => su tile se queda NEGRO PARA SIEMPRE (el
     * sintoma "la luz desaparece y no vuelve").
     */
    /**
     * [DELTA] LUMINA PERF (2026-12-02): **SACA DE LA COLA TODOS LOS SLOTS MARCADOS, EN UNA PASADA.**
     *
     * <p>Es el sustituto del bucle que sacaba la cola una vez POR SECCION entrante. Misma
     * semantica (sale toda entrada cuyo slot este marcado y su `DIRTY` se apaga), pero O(queueCount)
     * en vez de O(entrantes x queueCount). Se llama con `DIRTY_LOCK` tomado. (o_-)</p>
     */
    private static void sacarDeLaCola(boolean[] slots) {
        int w = 0;
        for (int i = 0; i < queueCount; i++) {
            int wx = QUEUE[i * 3];
            int wy = QUEUE[i * 3 + 1];
            int wz = QUEUE[i * 3 + 2];
            int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
            if (slots[slot]) {
                DIRTY[slot] = false;
                continue;
            }
            if (w != i) {
                QUEUE[w * 3] = wx;
                QUEUE[w * 3 + 1] = wy;
                QUEUE[w * 3 + 2] = wz;
            }
            w++;
        }
        queueCount = w;
    }

    // ------------------------------------------------------------------ [DELTA] P4: EL CACHE

    /**
     * [DELTA] P4 (2026-10-20): LA SUBIDA DE LAS SECCIONES QUE VIENEN DEL CACHE.
     *
     * <p>Una seccion que se marco sucia puede venir del cache (si su hash de contenido coincide con
     * el del mundo de ahora). Entonces NO se hornea: se sube tal cual al atlas => la luz aparece AL
     * INSTANTE en vez de esperar su turno en la cola de horneado.
     *
     * <p>La subida es un compute: la CPU pone los 512 valores en un SSBO y el compute los coloca en
     * el tile de la seccion (el atlas es una imagen de la GPU: la CPU no puede escribir en ella).
     */
    private static void uploadCached(VkCommandBuffer cb) {
        if (cachedCount == 0 || uploadPipeline == null) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // La imagen a GENERAL (la escribe este compute).
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    image.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

            // [DELTA] LUMINA 2.0 (2026-11-19) **UN TROZO POR SECCION Y UN SOLO `reset()` POR FRAME.
            // ESTE ERA EL BUG DEL "trozeado / cuadrado / parpadeante".**
            //
            // Aqui habia `uploadBuffer.reset()` DENTRO del bucle con `BufferResource(..., 0, ...)`: N
            // subidas al MISMO offset 0 y N dispatches que, al ejecutarse al final del command buffer,
            // leian TODOS el contenido de la ULTIMA seccion. Cada seccion servida del cache recibia el
            // tile de OTRA: parches de 16x16 bloques y un parche distinto cada frame. Es EXACTAMENTE la
            // landmine 164(b), que ya se pago en `uploadAlbedo` el 19-11: un camino de subida que
            // comparte buffer entre secciones necesita UN offset por seccion.
            //
            // MEDIDO el 19-11 (reporte del General con captura): el dato del DISCO esta sano
            // (`cache_tile.py`: gradientes radiales limpios, maxNivel 119..255, ceros en las esquinas) y
            // el cache sirve ~1.200 secciones por sesion => el destrozo era la subida, no el fichero. Con
            // el cache sirviendo 12 secciones (antes de P2b-3) el defecto casi no se veia. (x_x)
            //
            // OJO CON EL SITIO DEL `reset()`: va FUERA del bucle. Dentro (`if (uploadBuffer == null)`)
            // solo se resetea el frame en que se crea, y a partir del segundo el buffer se iria llenando
            // de copias hasta desbordar. La puerta `SubidasOffsetsTest` exige la POSICION, no solo que
            // haya un reset.
            if (uploadBuffer == null) {
                uploadBuffer = new StorageBuffer(SAMPLES_PER_SECTION * Integer.BYTES * SLOTS,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            uploadBuffer.reset();             // uno por FRAME: el bucle solo APPENDEA

            for (int i = 0; i < cachedCount; i++) {
                int wx = CACHED_QUEUE[i * 3];
                int wy = CACHED_QUEUE[i * 3 + 1];
                int wz = CACHED_QUEUE[i * 3 + 2];
                int[] samples = CACHED_DATA[i];
                if (samples == null) {
                    continue;
                }
                // [DELTA] S4-duodecies: el atlas acaba de recibir el tile de ESTA seccion. (o_-)
                anotarDuenoDelSlot(wx, wy, wz);
                UPLOAD_STAGING.clear();
                // [DELTA] P4-fix (2026-10-20): PUT RELATIVO (el absoluto no avanza la posicion => el
                // flip dejaba remaining=0 => se subian 0 bytes => el cache no subia nada).
                for (int s = 0; s < samples.length && s < SAMPLES_PER_SECTION; s++) {
                    // [DELTA] LUMINA 2.0 P2b (2026-11-18): **EL ALFA VIAJA (SE ACABO EL `& 0x00FFFFFF`).**
                    //
                    // HISTORIA: el 17-11 se puso `& 0x00FFFFFF` para que el cache "pueda tenIR, NO
                    // mandar", porque habia salido un parche con luz de otro mundo. En aquella ley el
                    // alfa era la COBERTURA y el color se usaba fuera de el (`max`), asi que borrarlo
                    // dejaba el tile aportando color. Con la ley de LUMINA 2.0 (P1) el alfa es EL NIVEL y
                    // la composicion es `mix(leyVanilla, propio, autoridad)`: un alfa 0 deja
                    // `autoridad = 0` y el color del tile NO SE USA NUNCA. O sea que desde P1 el cache no
                    // aportaba NADA y nadie se entero (no da error: da "el cache no se nota").
                    //
                    // POR QUE AHORA ES SEGURO: `OrganelliumFieldCache.hash` no es el contenido de la
                    // seccion, es el de su HALO (±1 seccion de ocupacion Y de emisores) mas el alcance.
                    // El valor horneado es funcion EXACTAMENTE de eso, asi que un hash que coincide
                    // significa que la luz es la misma: el parche de "otro mundo" no puede volver por
                    // construccion. Y la HUELLA (texto de los kernels + modo de penumbra) cubre nuestra
                    // aritmetica, que el hash no ve.
                    UPLOAD_STAGING.putInt(samples[s]);
                }
                UPLOAD_STAGING.flip();
                // `recordCopyCmd` es APPEND y deja el offset de esta copia en `getUsedBytes()`.
                long offsetCopia = uploadBuffer.getUsedBytes();
                uploadBuffer.recordCopyCmd(UPLOAD_STAGING);

                // La barrera de la subida (TRANSFERENCIA -> COMPUTE).
                VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(1, stack);
                fillBarrier(inBarrier.get(0), uploadBuffer.getId(), 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

                UPLOAD_PUSH.clear();
                UPLOAD_PUSH.putInt(wx);
                UPLOAD_PUSH.putInt(wy);
                UPLOAD_PUSH.putInt(wz);
                // La origen de la caja: el compute comprueba que la seccion siga siendo de la caja
                // (si no, el slot del anillo es de otra seccion y se corromperia el atlas).
                UPLOAD_PUSH.putInt(VoxelOccupancyBuffer.originSx());
                UPLOAD_PUSH.putInt(VoxelOccupancyBuffer.originSy());
                UPLOAD_PUSH.putInt(VoxelOccupancyBuffer.originSz());
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.putInt(0);
                // [DELTA] P4-fix: el shader declara 10 uints (secX, secY, secZ, orgX, orgY, orgZ y
                // 4 de relleno) => hay que escribir 10, no 9 (con 9 el noveno putInt reventaba el
                // buffer y la subida NUNCA ocurria).
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.flip();
                // [DELTA] S1 atlas disperso (2026-12-15): la subida del cache ESCRIBE el tile de A
                // (no escribe B) => se reclama la pagina del slot antes del dispatch.
                if (ResidenciaAtlas.actual() != null) {
                    ResidenciaAtlas.actual().reclamar(VoxelOccupancyBuffer.ringSlot(wx, wy, wz), cb);
                }
                uploadPipeline.bind(cb);
                uploadPipeline.pushConstants(cb, UPLOAD_PUSH);
                uploadPipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(image.getImageView()),
                        new ComputePipeline.BufferResource(uploadBuffer.getId(), offsetCopia,
                                (long) SAMPLES_PER_SECTION * Integer.BYTES));
                // [DELTA] (2026-11-14) UN HILO POR MUESTRA (el shader no tiene bucle): con lattice 16 son
                // 4096 / 64 = 64 grupos. Con el 8 de antes solo se subirian 512 de las 4096 muestras
                // y las otras 3584 del tile se quedarian con la luz anterior (un tile a cuartos).
                uploadPipeline.dispatch(cb, SAMPLES_PER_SECTION / 64, 1, 1);
                cacheUploads++;
                // [DELTA] (2026-11-15) LUMINA DISPERSA: una seccion servida del CACHE tambien tiene su
                // luz (se sube sin hornear) => tambien tiene sus 8 bricks. Sin esto, en un mundo ya
                // jugado -donde casi todo viene del cache- la tabla se quedaria casi vacia y el vertice
                // no encontraria nada. `wx/wy/wz` son SECCIONES (misma convencion que el horneado).
                BrickPool.altaSeccion(wx, wy, wz);
                // [DELTA] P2b-2: esta subida TAMBIEN escribe el tile => si la seccion estaba en el
                // anillo de guardado, su dato ya no es el que se iba a guardar. (x_x)
                cancelarEnAnillo(wx, wy, wz);
            }
            cachedTotal += cachedCount;
        cachedCount = 0;
        } catch (Throwable t) {
            cachedCount = 0;
            Initializer.LOGGER.error("[OrganelliumField] fallo la subida del cache", t);
        }
    }

    /**
     * Cuantas secciones de albedo pueden subir por frame (TECHO; quien corta en regimen es
     * {@link #ALBEDO_NS}). Era 8 fijo: con el cliente a 18 fps eso son 144/s contra un productor de
     * ~320/s, asi que la cola crecia sin freno (medido: `sucias=6896` de 8000).
     */
    private static final int ALBEDO_UPLOADS_PER_FRAME = 64;
    /** El presupuesto REAL de la subida del albedo: 0,5 ms por frame (independiente de los fps). (o_-) */
    private static final long ALBEDO_NS = 500_000L;
    /** Telemetria: cuantas secciones de albedo se han subido. */
    private static long albedoUploads;

    /**
     * [DELTA] F15 (2026-11-17, noche 9): LA SUBIDA DEL ALBEDO, por seccion.
     *
     * <p>MISMO PATRON que {@link #uploadCached} y el MISMO compute (`field_upload.csh` escribe donde le
     * apunten el binding: aqui, {@code albedoImage}). La CPU llena los 4096 valores en el staging y el
     * compute los coloca en su tile con las MISMAS constantes del atlas => no hay segunda formula de
     * layout que pueda divergir.</p>
     *
     * <p>El alfa del albedo es la MARCA de "subido" ({@code SectionAlbedo.pon} lo pone a 255): una
     * imagen nueva nace SIN limpiar, y el splat descarta lo que no este marcado (la landmine de
     * siempre). (o_-)</p>
     */
    private static void uploadAlbedo(VkCommandBuffer cb) {
        if (uploadPipeline == null || albedoImage == null) {
            return;
        }
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return;                     // sin caja no hay posicion de mundo que escribir al push
        }
        int subidas = 0;
        try (MemoryStack stack = stackPush()) {
            // [DELTA] (2026-11-19, T3-j) **LA IMAGEN DEL ALBEDO TIENE QUE ESTAR EN `GENERAL` O LAS
            // ESCRITURAS SE DESCARTAN EN SILENCIO.** Aqui no habia NINGUNA transicion: el
            // `imageStore` de `field_upload.csh` caia sobre el layout que dejara el frame anterior
            // (`SHADER_READ_ONLY` si el splat la habia leido como sampler) y el vendor lo tiraba sin
            // error, sin warning y sin contador. Es la landmine 133, que ya costo tres veces lo
            // mismo (el composito, las cascadas del sol y el atlas de bricks).
            //
            // MEDIDO el 19-11 (escena del cristal, instrumento `w = 7`): el array de host tiene 44
            // muestras con alfa 235 (`enArray=44`, contadas una a una) y el croma del campo sigue
            // siendo 0,549/0,541 (gris) con el tinte OFF y ON. La CPU entrega el dato y la GPU no lo
            // ve: el unico eslabon sin layout era este. (x_x)
            VulkanImage.transitionLayout(stack, cb, albedoImage, 0,
                    albedoImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            // [DELTA] MEMORIA (2026-12-10): LA SIEMBRA de la imagen de COLOR recien creada, desde la
            // marca R8. Va ANTES de cualquier subida y este frame NO sube nada: si escribiera
            // antes, la siembra la pisaria con el NEUTRO. El siguiente frame ya escribe color real.
            if (expandirAlbedoPendiente && albedoColorImage != null && expandPipeline != null) {
                expandirAlbedoPendiente = false;
                VulkanImage.transitionLayout(stack, cb, albedoColorImage, 0,
                        albedoColorImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
                EXPAND_PUSH.clear();
                EXPAND_PUSH.putInt(ATLAS_W);
                EXPAND_PUSH.putInt(ATLAS_H_TOTAL);
                EXPAND_PUSH.flip();
                expandPipeline.bind(cb);
                expandPipeline.pushConstants(cb, EXPAND_PUSH);
                expandPipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(albedoImage.getImageView()),
                        new ComputePipeline.StorageImageResource(albedoColorImage.getImageView()));
                expandPipeline.dispatch(cb, (ATLAS_W * ATLAS_H_TOTAL + 63) / 64, 1, 1);
                VulkanImage.transitionLayout(stack, cb, albedoColorImage, 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                return;
            }
            if (albedoColorImage != null && albedoColorImage.width == ATLAS_W) {
                VulkanImage.transitionLayout(stack, cb, albedoColorImage, 0,
                        albedoColorImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            if (uploadBufferAlbedo == null) {
                // DOS copias por seccion cuando el color esta encendido (marca -> R8, ARGB -> RGBA8):
                // el buffer se dimensiona para las dos (128 KB por debajo del ruido).
                uploadBufferAlbedo = new StorageBuffer(SectionAlbedo.SAMPLES * Integer.BYTES
                        * ALBEDO_UPLOADS_PER_FRAME * 2,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            uploadBufferAlbedo.reset();    // un solo reset por FRAME: cada subida va a su trozo (T3-v)
            // [DELTA] S5-V5 (2026-11-23) **DOS BUGS DEL MISMO BUCLE, LOS DOS MUDOS.**
            //
            // (a) SE PERDIA UNA SECCION POR FRAME: el `slot` se tomaba ANTES de comprobar el tope y
            //     el que sobraba se descartaba con `SUCIA = false` => esa seccion no se subia NUNCA.
            //     Medido en la partida del General: `albedo[sucias=6896]` de 8000 con la cola
            //     creciendo, y `enArray` sin censo.
            // (b) EL PRESUPUESTO ERA POR FRAME (8) y con el cliente a ~18 fps son 144/s contra un
            //     productor de ~320/s (95.517 refrescos en 5 min): la cola crece, llega al tope del
            //     anillo (8000) y ahi se pisan entradas. Ahora corta el RELOJ (0,5 ms) con el mismo
            //     techo, que es lo que hace que no dependa de los fps (landmine 80 otra vez: un
            //     contador por frame no mide nada cuando el frame se cae).
            long t0Albedo = System.nanoTime();
            for (int i = 0; i < ALBEDO_UPLOADS_PER_FRAME; i++) {
                if (i > 0 && System.nanoTime() - t0Albedo > ALBEDO_NS) {
                    break;                  // presupuesto agotado: NO se toma el siguiente (o_-)
                }
                int slot = SectionAlbedo.tomarSucia();
                if (slot < 0) {
                    break;
                }
                // la posicion de MUNDO de ese slot (la seccion que lo ocupa AHORA)
                //
                // [DELTA] (2026-11-19, T3-o) **EL SLOT ES UNA MASCARA, NO UNA POSICION EN LA
                // CAJA.** Aqui se decodificaba `slot` como si fuera `(x, y, z)` DENTRO de la caja y
                // se le sumaba el origen. Pero `ringSlot` es
                // `((sy&3)*BOX_Z + (sz&7))*BOX_X + (sx&7)`: el slot guarda las coordenadas de MUNDO
                // modulo la caja, no la posicion relativa. Con el origen alineado (multiplo de 8)
                // las dos cosas coinciden y el bug no se ve; con el origen en -3 (el caso de la
                // escena del cristal) la seccion reconstruida era OTRA, `field_upload.csh`
                // recalculaba el slot con ella y el tile del albedo aterrizaba en un slot ajeno.
                //
                // MEDIDO el 19-11, cuatro pasos: (a) el array de host tiene 44 celdas con alfa 235
                // (`enArray=44`); (b) la sonda de GPU del albedo ve 1209 texeles con alfa de tinte
                // (el dato LLEGA); (c) el campo horneado es IDENTICO con el tinte ON y OFF
                // (777 cromaticos en los dos); (d) con el shader forzado a devolver AZUL PURO en
                // el rango, el campo sigue igual => `orgTinteDeBloque` no encuentra el alfa en la
                // celda que visita. Era este decode. (x_x)
                //
                // [DELTA] (2026-11-19, T3-s) **LA SECCION SE LE PREGUNTA AL SELLO, NO SE DEDUCE DEL
                // SLOT.** El slot es una mascara de las coordenadas de mundo: con el slot y el origen
                // solo se puede adivinar, y la adivinanza falla justo cuando la seccion ya no esta en
                // la caja (que es cuando el shader descarta la subida y el tile se queda con el dato
                // viejo). MEDIDO el 19-11: el array de host tiene la pared del cristal completa (44
                // celdas con alfa 235 en (0..5, 8..11, 0) de la seccion (0,12,0)) y el tile 0 de la
                // GPU no tiene nada en la celda (0,8,0) y si 129 tintes en (3..8, 0, 10) -otra
                // seccion, de otro momento-. El sello dice la verdad y es gratis. (x_x)
                int[] sec = new int[3];
                if (!SectionEmitters.seccionDeSlot(slot, sec)) {
                    continue;                 // slot sin sello: no hay seccion que subir
                }
                int x = sec[0] - ox;
                int y = sec[1] - VoxelOccupancyBuffer.originSy();
                int z = sec[2] - VoxelOccupancyBuffer.originSz();
                if (x < 0 || x >= VoxelOccupancyBuffer.BOX_X
                        || y < 0 || y >= VoxelOccupancyBuffer.BOX_Y
                        || z < 0 || z >= VoxelOccupancyBuffer.BOX_Z) {
                    continue;                 // la seccion ya no esta en la caja: el tile es de otra
                }
                UPLOAD_STAGING.clear();
                for (int s = 0; s < SectionAlbedo.SAMPLES; s++) {
                    // [DELTA] MEMORIA (2026-12-10): la imagen R8 solo guarda el PRIMER componente
                    // => se sube la MARCA en el byte bajo (el color tiene su propia imagen).
                    UPLOAD_STAGING.putInt(SectionAlbedo.muestraMarca(slot, s));
                }
                UPLOAD_STAGING.flip();
                // [DELTA] (2026-11-19, T3-v) **CADA SUBIDA EN SU TROZO DEL BUFFER.**
                //
                // Esto era `uploadBuffer.reset()` + copia + `BufferResource(..., 0, ...)`: las 8
                // subidas del frame escribian en el OFFSET 0 del MISMO buffer y los 8 dispatches -que
                // se ejecutan despues, al final del command buffer- leian TODOS el ultimo contenido.
                // Resultado: solo una seccion de cada 8 llegaba bien, y las otras siete se quedaban
                // con el tile de otra. MEDIDO el 19-11 con la comparacion array-vs-GPU: 3891 de 4096
                // muestras coincidian y las 205 que no eran justo las construidas por los `fill` del
                // banco -entre ellas la celda del cristal, que salia 0xff000000 (aire)-. (x_x)
                //
                // `recordCopyCmd` es APPEND y deja el offset de esta copia en `getOffset()`, asi que
                // basta con resetear el buffer UNA vez por frame y pasar ese offset al binding.
                long offsetCopia = uploadBufferAlbedo.getUsedBytes();
                uploadBufferAlbedo.recordCopyCmd(UPLOAD_STAGING);
                VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(1, stack);
                fillBarrier(inBarrier.get(0), uploadBufferAlbedo.getId(), 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

                UPLOAD_PUSH.clear();
                UPLOAD_PUSH.putInt(sec[0]);
                UPLOAD_PUSH.putInt(sec[1]);
                UPLOAD_PUSH.putInt(sec[2]);
                UPLOAD_PUSH.putInt(ox);
                UPLOAD_PUSH.putInt(VoxelOccupancyBuffer.originSy());
                UPLOAD_PUSH.putInt(VoxelOccupancyBuffer.originSz());
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.putInt(0);
                // [DELTA] P4-fix: el shader declara 10 uints => hay que escribir 10 (con 9 reventaba).
                UPLOAD_PUSH.putInt(0);
                UPLOAD_PUSH.flip();
                uploadPipeline.bind(cb);
                uploadPipeline.pushConstants(cb, UPLOAD_PUSH);
                uploadPipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(albedoImage.getImageView()),
                        new ComputePipeline.BufferResource(uploadBufferAlbedo.getId(), offsetCopia,
                                SectionAlbedo.SAMPLES * Integer.BYTES));
                uploadPipeline.dispatch(cb, SectionAlbedo.SAMPLES / 64, 1, 1);
                // [DELTA] MEMORIA (2026-12-10): EL COLOR, si su imagen esta llena (GI/rebote). Misma
                // seccion, mismo push: solo cambia el destino y el dato (ARGB en vez de la marca).
                if (albedoColorImage != null && albedoColorImage.width == ATLAS_W) {
                    UPLOAD_STAGING.clear();
                    for (int s = 0; s < SectionAlbedo.SAMPLES; s++) {
                        UPLOAD_STAGING.putInt(SectionAlbedo.muestra(slot, s));
                    }
                    UPLOAD_STAGING.flip();
                    long offsetColor = uploadBufferAlbedo.getUsedBytes();
                    uploadBufferAlbedo.recordCopyCmd(UPLOAD_STAGING);
                    VkBufferMemoryBarrier.Buffer inBarrierColor = VkBufferMemoryBarrier.calloc(1, stack);
                    fillBarrier(inBarrierColor.get(0), uploadBufferAlbedo.getId(), 0L, VK_WHOLE_SIZE,
                            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrierColor, null);
                    uploadPipeline.bindResources(cb,
                            new ComputePipeline.StorageImageResource(
                                    albedoColorImage.getImageView()),
                            new ComputePipeline.BufferResource(uploadBufferAlbedo.getId(),
                                    offsetColor, SectionAlbedo.SAMPLES * Integer.BYTES));
                    uploadPipeline.dispatch(cb, SectionAlbedo.SAMPLES / 64, 1, 1);
                }
                subidas++;
            }
            // [DELTA] T3-j: y al terminar, lo escrito queda visible a los que LEEN el albedo en el
            // mismo frame (el horneado y el splat lo hacen con `imageLoad`). Se deja en GENERAL, que
            // es el layout que los dos piden. (o_-)
            if (subidas > 0) {
                try (MemoryStack stack2 = stackPush()) {
                    VulkanImage.transitionLayout(stack2, cb, albedoImage, 0,
                            VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                    if (albedoColorImage != null && albedoColorImage.width == ATLAS_W) {
                        VulkanImage.transitionLayout(stack2, cb, albedoColorImage, 0,
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                    }
                }
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la subida del albedo", t);
        }
        albedoUploads += subidas;
    }

    // ---- [DELTA] (2026-11-19, T3-l) LA SONDA DEL ALBEDO: LO QUE HAY EN LA IMAGEN DE LA GPU ----

    /**
     * **LEER EL ALBEDO DE VUELTA, PORQUE EL ARRAY DE HOST NO ES LA IMAGEN.**
     *
     * <p>Medido el 19-11: el array de host tiene las 44 muestras de la pared con alfa 235 (contadas una
     * a una, `enArray=44`) y el campo horneado sigue gris (`w = 7`: croma 0,549 OFF y 0,541 ON, o sea
     * 0,5 = blanco). La CPU entrega el dato; la duda es si la GPU lo recibe. Esta sonda contesta esa
     * pregunta y ninguna otra: cuantos texeles de `albedoImage` caen en el rango de tinte.</p>
     *
     * <p>Se reutiliza el pipeline del cache (`field_readback`, imagen + buffer) apuntandolo a
     * `albedoImage`: el shader copia `r | g<<8 | b<<16 | a<<24` tal cual, que es exactamente el dato
     * que necesita el conteo. Buffers PROPIOS para no pisar el readback del cache (que guarda a
     * disco). (o_-)</p>
     */
    private static boolean albedoProbePedido;
    /** [DELTA] T2-A2: la lectura la pidio un comando (y su resumen se imprime). (o_-) */
    private static boolean albedoProbePedidoPorComando;
    private static int albedoProbeWait = -1;
    private static net.vulkanmod.vulkan.memory.StorageBuffer albedoProbeBuffer;
    private static java.nio.ByteBuffer albedoProbeStaging;
    private static String albedoProbeResumen = "sin sonda";

    /** [DELTA] T3-m: true = la sonda lee el CAMPO HORNEADO (`fieldA`) en vez del albedo. (o_-) */
    private static boolean albedoProbeCampo;
    /**
     * [DELTA] S1-diagnostico (2026-12-16): la sonda alterna A (horneado) y B (compuesto) en cada
     * ciclo, para ver en la MISMA corrida cual de los dos tiene luz en el texel. Con A identico
     * entre cajas y B a cero, el defecto esta en quien escribe B; con los dos iguales, en la
     * muestra del vertice. (o_-)
     */
    private static boolean sondaLeeCompuesto;
    /** Que imagen se leyo en el ciclo que esta en vuelo (la etiqueta de la linea). */
    private static boolean sondaUltimaCompuesto;

    // ---- [DELTA] (2026-11-19, T2-A2) LA SONDA DE UN BLOQUE FIJO: EL INSTRUMENTO DE G3 ----
    //
    // QUE MIDE: la luz del CAMPO en un bloque del MUNDO, leida una vez cada `sondaFijaCadencia`
    // frames. Con la camara moviendose, el valor de ese bloque no puede cambiar: si cambia, hay
    // parpadeo (el defecto que G3 prohibe, "0 fuera de cambios de mundo").
    //
    // POR QUE NO SIRVE UNA FOTO: el parpadeo es TEMPORAL y la foto congela un frame. Ya paso en este
    // proyecto: dos capturas con la MISMA config difieren 0,01 % de luma y eso tapa cualquier
    // temblor de un frame suelto.
    //
    // POR QUE NO SIRVE MIRAR EL VERTICE: el valor de un vertice depende de donde esta la camara y de
    // que trozo del atlas le toco; el bloque del mundo es el invariante. La sonda lo traduce a su
    // texel (seccion -> slot del anillo -> (lx,ly,lz)) y lee ESE texel, no un resumen. (o_-)
    private static boolean sondaFija;
    private static int sondaFijaX;
    private static int sondaFijaY;
    private static int sondaFijaZ;
    private static int sondaFijaCadencia = 20;
    private static int sondaFijaEspera;
    private static long sondaFijaN;
    private static float sondaUltimaLuma = -1.0f;
    private static float sondaMaxSalto;
    private static long sondaCambios;
    // [DELTA] (2026-12-16) El resumen de la lectura ANTERIOR del atlas (el ciclo alterna A y B): con
    // los tres numeros iguales, las dos imagenes son el mismo dato en todo el atlas. (o_-)
    private static boolean censoTieneAnterior;
    private static long censoSumaAnterior;
    private static long censoHashAnterior;
    private static int censoAlfaAnterior;

    /**
     * Enciende la sonda de un bloque FIJO (G3). Devuelve la frase que se le contesta al comando, que
     * lleva el valor EFECTIVO (landmine 131): sin el, "no parpadea" y "la sonda no corre" son la
     * misma foto. (o_-)
     */
    public static String encenderSondaFija(int x, int y, int z, int cadencia) {
        sondaFija = true;
        sondaFijaX = x;
        sondaFijaY = y;
        sondaFijaZ = z;
        sondaFijaCadencia = Math.max(1, cadencia);
        sondaFijaEspera = 0;
        sondaFijaN = 0;
        sondaUltimaLuma = -1.0f;
        sondaMaxSalto = 0.0f;
        sondaCambios = 0;
        return "sonda FIJA en (" + x + "," + y + "," + z + ") cada " + sondaFijaCadencia
                + " frames (lee el CAMPO en la GPU; una linea [sonda fija] por lectura)";
    }

    /** Apaga la sonda fija y devuelve el resumen de la serie. (o_-) */
    public static String apagarSondaFija() {
        sondaFija = false;
        return sondaFijaResumen();
    }

    /** El resumen de la serie: lo que se publica en la puerta G3. (o_-) */
    public static String sondaFijaResumen() {
        return "sonda fija " + (sondaFija ? "ON" : "OFF") + " (" + sondaFijaX + "," + sondaFijaY + ","
                + sondaFijaZ + ") lecturas=" + sondaFijaN
                + " maxSalto=" + String.format(java.util.Locale.ROOT, "%.5f", sondaMaxSalto)
                + " cambios=" + sondaCambios;
    }

    /** [DELTA] T3-l: pide una lectura del albedo de la GPU (la paga el proximo frame). (o_-) */
    public static void pedirSondaAlbedo() {
        albedoProbePedido = true;
        albedoProbeCampo = false;
        albedoProbePedidoPorComando = true;
    }

    /** [DELTA] T3-m: lo mismo, pero sobre el CAMPO que escribio el horneado (`fieldA`). */
    public static void pedirSondaCampo() {
        albedoProbePedido = true;
        albedoProbeCampo = true;
        albedoProbePedidoPorComando = true;
    }

    /** [DELTA] T3-l: el ultimo resultado, para la telemetria. */
    public static String albedoProbeResumen() {
        return albedoProbeResumen;
    }

    private static void probeAlbedo(VkCommandBuffer cb) {
        if (readbackPipeline == null || albedoImage == null || TEXELS <= 0) {
            return;
        }
        // [DELTA] T2-A2 (G3): la serie de un bloque FIJO. Se pide sola cada `sondaFijaCadencia`
        // frames (no hace falta un comando por muestra) y mide el CAMPO, no el albedo: lo que
        // parpadea es la luz. (o_-)
        if (sondaFija) {
            if (sondaFijaEspera > 0) {
                sondaFijaEspera--;
            } else if (!albedoProbePedido && albedoProbeWait <= 0) {
                albedoProbePedido = true;
                albedoProbeCampo = true;
                sondaFijaEspera = sondaFijaCadencia;
            }
        }
        // La lectura va 2 frames despues del dispatch: la GPU puede no haberlo ejecutado todavia
        // (el mismo truco de `saveToCache` y de la sonda [FieldProbe]).
        if (albedoProbeWait > 0) {
            albedoProbeWait--;
            if (albedoProbeWait == 0) {
                leerSondaAlbedo();
            }
            return;
        }
        if (!albedoProbePedido) {
            return;
        }
        albedoProbePedido = false;
        try (MemoryStack stack = stackPush()) {
            if (albedoProbeBuffer == null) {
                albedoProbeBuffer = new net.vulkanmod.vulkan.memory.StorageBuffer(
                        TEXELS * Integer.BYTES, net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
                albedoProbeStaging = java.nio.ByteBuffer.allocateDirect(TEXELS * Integer.BYTES)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            }
            // La imagen tiene que estar en GENERAL: es la misma leccion de `uploadAlbedo` (landmine 133).
            ComputePipeline sonda = albedoProbeCampo ? readbackPipeline : readbackMarcaPipeline;
            if (sonda == null) {
                return;
            }
            VulkanImage imgSonda = albedoProbeCampo
                    ? (sondaLeeCompuesto ? composite : image) : albedoImage;
            sondaUltimaCompuesto = sondaLeeCompuesto;
            VulkanImage.transitionLayout(stack, cb, imgSonda, 0,
                    imgSonda.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            READBACK_PUSH.clear();
            READBACK_PUSH.putInt(ATLAS_W);
            READBACK_PUSH.putInt(ATLAS_H);      // solo las filas de secciones (la escalera va aparte)
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.putInt(0);
            READBACK_PUSH.flip();
            sonda.bind(cb);
            sonda.pushConstants(cb, READBACK_PUSH);
            sonda.bindResources(cb,
                    new ComputePipeline.StorageImageResource(imgSonda.getImageView()),
                    new ComputePipeline.BufferResource(albedoProbeBuffer.getId(), 0, VK_WHOLE_SIZE));
            // El siguiente ciclo lee la otra imagen.
            sondaLeeCompuesto = !sondaLeeCompuesto;
            sonda.dispatch(cb, TEXELS / 64, 1, 1);
            VkBufferMemoryBarrier.Buffer outBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(outBarrier.get(0), albedoProbeBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, outBarrier, null);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la sonda del albedo", t);
            albedoProbeResumen = "fallo";
            return;
        }
        albedoProbeWait = 2;
    }

    /**
     * [DELTA] (2026-11-19, T2-A2) **EL TEXEL DE UN BLOQUE DEL MUNDO, EN UNA LINEA.**
     *
     * <p>El camino es el mismo que usan el horneado, el splat y la subida -y el `FieldTileIndexTest`
     * exige que sea el mismo-: seccion -> `ringSlot` -> tile del atlas -> (lx, ly, lz). Si la sonda
     * leyera por otro camino, estaria midiendo otra cosa. El nivel va en el ALFA (0..255 = nivel
     * 0..15) y la luma se calcula del rgb, que es lo que aplica el vertex.</p>
     *
     * <p>Un bloque FUERA de la caja es un dato, no un fallo: dice que la serie no mide nada y que la
     * puerta no tiene sujeto (por eso se imprime `fuera`). (o_-)</p>
     */
    private static void leerSondaFija(java.nio.IntBuffer ints) {
        int sx = sondaFijaX >> 4;
        int sy = sondaFijaY >> 4;
        int sz = sondaFijaZ >> 4;
        int slot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
        if (slot < 0 || slot >= SLOTS) {
            Initializer.LOGGER.info("[sonda fija] n={} ({},{},{}) FUERA de la caja (slot={})",
                    sondaFijaN, sondaFijaX, sondaFijaY, sondaFijaZ, slot);
            return;
        }
        int lx = sondaFijaX & LATTICE_MASK;
        int ly = sondaFijaY & LATTICE_MASK;
        int lz = sondaFijaZ & LATTICE_MASK;
        int tileX = atlasTileX(sx, sy, sz);
        int tileY = atlasTileY(sx, sy, sz);
        int texelX = tileX * TILE_W + ly * LATTICE + lx;
        int texelY = tileY * TILE_H + lz;
        int v = ints.get(texelY * ATLAS_W + texelX);
        int r = v & 0xFF;
        int g = (v >>> 8) & 0xFF;
        int bl = (v >>> 16) & 0xFF;
        int a = (v >>> 24) & 0xFF;
        float luma = (0.2126f * r + 0.7152f * g + 0.0722f * bl) / 255.0f;
        float salto = sondaUltimaLuma < 0.0f ? 0.0f : Math.abs(luma - sondaUltimaLuma);
        if (sondaUltimaLuma >= 0.0f && salto > 0.0f) {
            sondaCambios++;
        }
        if (salto > sondaMaxSalto) {
            sondaMaxSalto = salto;
        }
        sondaUltimaLuma = luma;
        sondaFijaN++;
        // [DELTA] S5-L128: el fade de la caja en ESTE bloque (espejo de `orgFieldFade`). (o_-)
        float fade = fadeDeCaja(sondaFijaX, sondaFijaY, sondaFijaZ);
        // [DELTA] (2026-11-19, T2-A2) **EL TECHO DE LA SECCION, EN LA MISMA LECTURA (G8).**
        // "El charco no supera a la fuente" se puede medir sin foto: el maximo de luma del TILE al
        // que pertenece la sonda no puede pasar del nivel de la fuente. Se publica el maximo y el
        // nivel del maximo; el juicio es `maxTileLuma <= lumaDeLaFuente` con la sonda puesta EN la
        // fuente. Sin esto habria que adivinar en la foto cual pixel es la antorcha. (o_-)
        int maxLuma255 = -1;
        int maxNivel = -1;
        for (int yy = 0; yy < TILE_H; yy++) {
            for (int xx = 0; xx < TILE_W; xx++) {
                int vv = ints.get((tileY * TILE_H + yy) * ATLAS_W + tileX * TILE_W + xx);
                int l = (int) (0.2126f * (vv & 0xFF) + 0.7152f * ((vv >>> 8) & 0xFF)
                        + 0.0722f * ((vv >>> 16) & 0xFF) + 0.5f);
                if (l > maxLuma255) {
                    maxLuma255 = l;
                    maxNivel = (((vv >>> 24) & 0xFF) * 15 + 127) / 255;
                }
            }
        }
        // [DELTA] (2026-12-16) **EL CENSO DEL ATLAS ENTERO.** El readback ya trae TODOS los texeles al
        // host, pero hasta hoy solo se publicaba uno: con eso no se puede distinguir "el atlas es
        // legible y el vertice lee otra cosa" de "la residencia deja paginas sin atar y casi todo se
        // lee a cero". Se cuenta, con el MISMO camino del layout que el shader (`tileX`/`tileY`):
        // `dato` = algun texel no nulo, `alfa` = algun texel con cobertura. Se compara con
        // `tilesValidos` del log: si el censo es mucho menor, el atlas no es legible entero. (o_-)
        int tilesConDato = 0;
        int tilesConAlfa = 0;
        long sumaCenso = 0L;
        long hashCenso = 0xcbf29ce484222325L;
        int alfaCenso = 0;
        for (int sl = 0; sl < SLOTS; sl++) {
            int tx = tileX(sl);
            int ty = tileY(sl);
            boolean dato = false;
            boolean alfa = false;
            for (int yy = 0; yy < TILE_H; yy++) {
                int fila = (ty * TILE_H + yy) * ATLAS_W + tx * TILE_W;
                for (int xx = 0; xx < TILE_W; xx++) {
                    int vv = ints.get(fila + xx);
                    sumaCenso += vv;
                    hashCenso = (hashCenso ^ (vv & 0xFFFFFFFFL)) * 0x100000001b3L;
                    if ((vv >>> 24) != 0) {
                        alfaCenso++;
                    }
                    if (vv != 0) {
                        dato = true;
                    }
                    if ((vv >>> 24) != 0) {
                        alfa = true;
                    }
                }
            }
            if (dato) {
                tilesConDato++;
            }
            if (alfa) {
                tilesConAlfa++;
            }
        }
        // [DELTA] (2026-12-16) **A CONTRA B, ENTEROS.** La fusion de las dos imagenes del atlas en
        // una sola es el camino de memoria que no toca la ley: solo vale si el compuesto no cambia
        // NINGUN texel respecto al horneado. Se compara el resumen de ESTA lectura con el de la
        // anterior (el ciclo alterna A y B), asi que `ABIguales=true` es "las dos imagenes son el
        // mismo dato en todo el atlas". (o_-)
        boolean hayPar = censoTieneAnterior;
        boolean abIguales = hayPar && censoSumaAnterior == sumaCenso
                && censoHashAnterior == hashCenso && censoAlfaAnterior == alfaCenso;
        censoTieneAnterior = true;
        censoSumaAnterior = sumaCenso;
        censoHashAnterior = hashCenso;
        censoAlfaAnterior = alfaCenso;
        Initializer.LOGGER.info("[sonda fija] imagen={} n={} ({},{},{}) slot={} texel=({},{}) v=0x{} nivel={} "
                        + "luma={} fade={} autoridad={} salto={} maxSalto={} cambios={} maxTileLuma={} nivelDelMax={} "
                        // [DELTA] LUMINA (2026-11-30): LA REJILLA, EN LA MISMA LINEA. `grilla=self/abajo` es
                        // lo que la CPU cree del staging (0..3: 0 aire, 3 cubo lleno). Separa "el atlas
                        // pinta luz y el staging dice AIRE" (dato podrido) de "el staging dice piedra y el
                        // atlas pinta luz igual" (ley del horneado). Sin esto, el fantasma no tiene bando.
                        + "grilla={}/{} atlasCenso={}/{} de {} par={} suma={} alfaTex={} hash=0x{}",
                sondaUltimaCompuesto ? "B(compuesto)" : "A(horneado)",
                sondaFijaN, sondaFijaX, sondaFijaY, sondaFijaZ, slot, texelX, texelY,
                Integer.toHexString(v), a * 15 / 255,
                String.format(java.util.Locale.ROOT, "%.5f", luma),
                String.format(java.util.Locale.ROOT, "%.3f", fade),
                String.format(java.util.Locale.ROOT, "%.3f", (a / 255f) * fade),
                String.format(java.util.Locale.ROOT, "%.5f", salto),
                String.format(java.util.Locale.ROOT, "%.5f", sondaMaxSalto), sondaCambios,
                String.format(java.util.Locale.ROOT, "%.5f", maxLuma255 / 255.0f), maxNivel,
                VoxelOccupancyBuffer.opacidadRel(sondaFijaX, sondaFijaY, sondaFijaZ),
                VoxelOccupancyBuffer.opacidadRel(sondaFijaX, sondaFijaY - 1, sondaFijaZ),
                tilesConDato, tilesConAlfa, SLOTS,
                abIguales, censoSumaAnterior, censoAlfaAnterior, Long.toHexString(censoHashAnterior));
    }

    /**
     * [DELTA] S5-L128 (2026-11-23): EL FADE DE LA CAJA, EN LA SONDA.
     *
     * <p>ESPEJO de `orgFieldFade` (`organellium_field.glsl`): 1 dentro, 0 en el borde de 8 bloques.
     * Sin este numero la sonda dice si el CAMPO tiene luz en un bloque, pero NO si el shader la va a
     * usar: a 128 bloques del jugador la luz puede estar en el atlas y aun asi no aplicarse porque el
     * bloque cae en el fade o fuera de la caja. `autoridad = nivel/15 * fade` es lo que el vertice
     * pinta, y es el numero de la META de lanzamiento (`docs/plans/lanzamiento-lumina.md`). (⌒‿⌒)</p>
     */
    static float fadeDeCaja(int x, int y, int z) {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return 0f;
        }
        float[] rel = {x - (float) ox * 16,
                y - (float) VoxelOccupancyBuffer.originSy() * 16,
                z - (float) VoxelOccupancyBuffer.originSz() * 16};
        float[] ext = {VoxelOccupancyBuffer.BOX_X * 16f, VoxelOccupancyBuffer.BOX_Y * 16f,
                VoxelOccupancyBuffer.BOX_Z * 16f};
        float edge = Float.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            if (rel[i] < 0f || rel[i] >= ext[i]) {
                return 0f;                      // fuera de la caja: el shader no lee el campo
            }
            edge = Math.min(edge, Math.min(rel[i], ext[i] - rel[i]));
        }
        return Math.max(0f, Math.min(1f, edge / 8f));
    }

    /** [DELTA] T3-l: el conteo. Si `conTinte` es 0 y el host dice 44, el viaje esta roto. (x_x) */
    /** [DELTA] T3-s: la seccion que el sello le asigna al slot 0, para el log de la sonda. (o_-) */
    private static String seccionSello0() {
        int[] sec = new int[3];
        if (!SectionEmitters.seccionDeSlot(0, sec)) {
            return "sin sello";
        }
        return "(" + sec[0] + "," + sec[1] + "," + sec[2] + ") origen=("
                + VoxelOccupancyBuffer.originSx() + "," + VoxelOccupancyBuffer.originSy()
                + "," + VoxelOccupancyBuffer.originSz() + ")";
    }

    /**
     * [DELTA] (2026-11-19, T3-u) **EL ARRAY DE HOST CONTRA EL TILE DE LA GPU, MUESTRA A MUESTRA.**
     *
     * <p>Las dos preguntas anteriores ya tienen respuesta (el host tiene el dato; la GPU escribe el
     * tile entero) y sin embargo el tile sale a CERO. Contar coincidencias dice, en una cifra, si el
     * tile 0 contiene el array o no: 4096 = la subida funciona y el problema es de lectura; 0 = el
     * tile es de otra seccion u otra epoca.</p>
     *
     * <p>Se compara con el ORDEN DEL SHADER (`s = lx | lz<<4 | ly<<8`, texel `(ly*16+lx, lz)`), que
     * es el mismo que usa `SectionAlbedo.pon`, para no meter una tercera formula. (o_-)</p>
     */
    private static String compararTile0(java.nio.IntBuffer ints) {
        int iguales = 0;
        int distintos = 0;
        int primeroS = -1;
        for (int s = 0; s < SectionAlbedo.SAMPLES; s++) {
            int lx = s & 15;
            int lz = (s >> 4) & 15;
            int ly = (s >> 8) & 15;
            int texel = lz * ATLAS_W + (ly * 16 + lx);
            int host = SectionAlbedo.muestra(0, s);
            int gpu = ints.get(texel);
            // [DELTA] MEMORIA (2026-12-10): en R8, el readback devuelve (marca,0,0,1) y el host
            // (marca,NEUTRO): solo el byte de la marca es comparable. Con color, el entero entero.
            boolean igual = SectionAlbedo.conColor() ? host == gpu : (host & 0xFF) == (gpu & 0xFF);
            if (igual) {
                iguales++;
            } else {
                distintos++;
                if (primeroS < 0 && (host & 0xFF) != 0) {
                    primeroS = s;
                }
            }
        }
        String extra = primeroS < 0 ? "" : " primerDistinto s=" + primeroS
                + " host=0x" + Integer.toHexString(SectionAlbedo.muestra(0, primeroS))
                + " gpu=0x" + Integer.toHexString(ints.get((((primeroS >> 4) & 15) * ATLAS_W)
                        + ((((primeroS >> 8) & 15) * 16) + (primeroS & 15))));
        return "iguales=" + iguales + " distintos=" + distintos + extra;
    }

    private static void leerSondaAlbedo() {
        try {
            albedoProbeBuffer.readInto(albedoProbeStaging, TEXELS * Integer.BYTES);
            albedoProbeStaging.rewind();
            java.nio.IntBuffer ints = albedoProbeStaging.asIntBuffer();
            int conTinte = 0;
            int vacios = 0;
            int cromaticos = 0;
            int ejemplo = 0;
            int primeroTinte = -1;
            for (int i = 0; i < TEXELS; i++) {
                int v = ints.get(i);
                // [DELTA] MEMORIA (2026-12-10): el ALBEDO lleva la MARCA en el byte BAJO y el color en
                // gba (antes: ARGB). El CAMPO no cambio (rgb luz, alfa nivel): cada sonda decodifica
                // SU layout. (x_x)
                int a;
                int r;
                int g;
                int bl;
                if (albedoProbeCampo) {
                    a = (v >>> 24) & 0xFF;
                    r = v & 0xFF;
                    g = (v >>> 8) & 0xFF;
                    bl = (v >>> 16) & 0xFF;
                    if (a == 0 && r == 0 && g == 0 && bl == 0) {
                        vacios++;
                    }
                } else {
                    a = v & 0xFF;
                    r = (v >>> 8) & 0xFF;
                    g = (v >>> 16) & 0xFF;
                    bl = (v >>> 24) & 0xFF;
                    if (a == 0) {
                        vacios++;        // en R8 "sin subir" es marca 0 (el readback devuelve a=1)
                    }
                }
                int maxc = Math.max(r, Math.max(g, bl));
                int minc = Math.min(r, Math.min(g, bl));
                if (maxc >= 24 && maxc - minc >= 10) {
                    if (cromaticos == 0) {
                        ejemplo = v;
                    }
                    cromaticos++;
                }
                // [DELTA] (2026-11-19, T3-x): el TILE del primer tinte. Los 40 texeles del cristal
                // estan en un atlas de 1 M: sin el tile no se sabe si llegaron al suyo. (o_-)
                if (primeroTinte < 0 && a >= SectionAlbedo.ALFA_TINTE_BASE
                        && a <= SectionAlbedo.ALFA_TINTE_TOPE) {
                    primeroTinte = i;
                }
                if (a >= SectionAlbedo.ALFA_TINTE_BASE && a <= SectionAlbedo.ALFA_TINTE_TOPE) {
                    conTinte++;
                }
            }
            // [DELTA] T3-p: **EL TILE 0, NO EL ATLAS ENTERO.** Los 44 texeles del cristal son un
            // 0,004 % del atlas: contarlos en el total no distingue nada (los tres brazos daban
            // exactamente 777 cromaticos). El tile 0 es el de la seccion del cristal (rslot 0), y
            // sus 256x16 texeles se cuentan aparte. Ademas se lee la celda del propio bloque
            // (0,200,0) => muestra (lx=0, ly=8, lz=0) => x=0*256+8*16+0=128, y=0.
            int tileTinte = 0;
            int tileNoVacio = 0;
            for (int yy = 0; yy < 16; yy++) {
                for (int xx = 0; xx < 256; xx++) {
                    int v = ints.get(yy * ATLAS_W + xx);
                    // [DELTA] MEMORIA (2026-12-10): la marca del albedo va en el byte bajo.
                    int al = albedoProbeCampo ? ((v >>> 24) & 0xFF) : (v & 0xFF);
                    boolean noVacio = albedoProbeCampo ? (v != 0) : (al != 0);
                    if (noVacio) {
                        tileNoVacio++;
                    }
                    if (al >= SectionAlbedo.ALFA_TINTE_BASE && al <= SectionAlbedo.ALFA_TINTE_TOPE) {
                        tileTinte++;
                    }
                }
            }
            int celda = ints.get(0 * ATLAS_W + 128);
            // [DELTA] T3-r: **DONDE ESTAN LOS TINTES DEL TILE 0.** El conteo dice que hay 129 y la
            // celda del cristal sale 0x0: o el tile no es esa seccion, o el indice esta mal. Se
            // traducen los primeros 6 a (lx, ly, lz) de la seccion para verlo de un vistazo. (x_x)
            StringBuilder mapa = new StringBuilder();
            int pinta = 0;
            for (int yy = 0; yy < 16 && pinta < 6; yy++) {
                for (int xx = 0; xx < 256 && pinta < 6; xx++) {
                    int v = ints.get(yy * ATLAS_W + xx);
                    int al = albedoProbeCampo ? ((v >>> 24) & 0xFF) : (v & 0xFF);
                    if (al >= SectionAlbedo.ALFA_TINTE_BASE && al <= SectionAlbedo.ALFA_TINTE_TOPE) {
                        int ly = xx / 16;
                        int lx = xx % 16;
                        mapa.append(" (").append(lx).append(",").append(ly).append(",").append(yy)
                                .append(")=").append(Integer.toHexString(al));
                        pinta++;
                    }
                }
            }
            albedoProbeResumen = (albedoProbeCampo ? "CAMPO" : "ALBEDO") + " texeles=" + TEXELS
                    + " conTinte=" + conTinte + " vacios=" + vacios
                    + " cromaticos=" + cromaticos + " ejemplo=0x" + Integer.toHexString(ejemplo)
                    + " || TILE0 tinte=" + tileTinte + " noVacio=" + tileNoVacio
                    + " celda(0,200,0)=0x" + Integer.toHexString(celda)
                    + " donde:" + mapa
                    + " || SELLO0=" + seccionSello0()
                    + " hostCelda=" + Integer.toHexString(SectionAlbedo.muestra(0, 8 << 8))
                    + " || ARRAYvsGPU " + compararTile0(ints)
                    + (primeroTinte < 0 ? "" : " || primerTinte idx=" + primeroTinte
                            + " slot=" + (((primeroTinte / ATLAS_W) / 16) * 16
                                    + ((primeroTinte % ATLAS_W) / 256))
                            + " lx=" + (((primeroTinte % ATLAS_W) % 256) % 16)
                            + " ly=" + ((((primeroTinte % ATLAS_W) % 256)) / 16)
                            + " lz=" + ((primeroTinte / ATLAS_W) % 16));
            if (sondaFija) {
                leerSondaFija(ints);
            }
            // La sonda generica del albedo solo se imprime cuando la pidio un humano (o el conteo de
            // tintes). La serie de G3 va por su propia linea, una por lectura, para que el parser no
            // tenga que distinguir "resumen" de "muestra" (landmine 151: 30 numeros y el orden baila).
            boolean pedidoPorComando = albedoProbePedidoPorComando;
            albedoProbePedidoPorComando = false;
            if (!sondaFija || pedidoPorComando) {
                Initializer.LOGGER.info("[sonda albedo] {} (host dice tenidos={})",
                        albedoProbeResumen, SectionAlbedo.tenidos());
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la lectura de la sonda del albedo", t);
            albedoProbeResumen = "fallo al leer";
        }
    }

    /**
     * [DELTA] P4 (2026-10-20): GUARDAR EL CACHE (el near tier ya horneado, en disco).
     *
     * <p>SOLO con la cola de horneado VACIA (el juego quieto): el readback del atlas es un **STALL**
     * (la CPU espera a la GPU) y hacerlo mientras se camina costaria FPS.
     *
     * <p>El readback copia el atlas entero (512 KB) a un buffer legible por la CPU; despues se extraen
     * los tiles de las secciones horneadas y se guardan (en un hilo aparte: el disco no puede bloquear
     * el render).
     */
    /**
     * [DELTA] P4 (2026-10-20): GUARDAR EL CACHE (el near tier ya horneado, en disco).
     *
     * <p>[DELTA] LUMINA 2.0 P2b-2 (2026-11-19): **YA NO EXIGE LA COLA VACIA.** El readback del atlas
     * llevaba un `pending() > 0 => return`: solo se guardaba con el jugador QUIETO, y andando la cola
     * casi nunca se vacia => el cache casi no se llenaba y G12 media el acierto de un cache vacio
     * (defecto 1 de la seccion 15.2). Ahora hay un anillo de `framesNum` buffers: se despacha el
     * readback del frame N y se lee en el N+`framesNum`, cuando `beginFrame` ya espero el fence de esa
     * ranura (`LodCulling.prepareAabbFrame` hace exactamente lo mismo con sus buffers). Cero
     * `vkWaitForFences` nuevos en el hilo de render. (o_-)</p>
     */
    private static void saveToCache(VkCommandBuffer cb) {
        if (!OrganelliumFieldCache.ENABLED || readbackSeccionesPipeline == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-21): el barrido de la caja es INCREMENTAL (32 slots por
        // frame, cursor persistente). Antes recorria las 8.000 posiciones cada 60 frames y llamaba
        // a `OrganelliumFieldCache.hash` (27 vecinos x 2 mapas) en cada una: eso era el pico de
        // `guardar` de 5-6 ms que se veia cada ~2 s en la diseccion del 20-12. (o_-)
        barridoDeCaja();
        int ring = ringDeReadback();
        // (1) LEER lo que ya vencio. `frame - RB_FRAME[s] >= ring`: el fence de ese frame ya se
        // espero, asi que la GPU TERMINO de escribir el buffer. Nada de "2 frames y a ver". (o_-)
        for (int s = 0; s < ring; s++) {
            if (RB_FRAME[s] >= 0 && frame - RB_FRAME[s] >= ring) {
                leerReadback(s);
            }
        }
        // (2) DESPACHAR el siguiente, si hay algo que guardar y el slot esta LIBRE.
        if (saveCount == 0) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-21): NO ENCOLAR MAS ESCRITURAS QUE LAS QUE EL HILO DE DISCO
        // PUEDE VACIAR. MEDIDO en `p0c`: el barrido re-encolaba las 8.000 secciones al entrar y los
        // readbacks de 32 tiles salian a ~200/s; el StrictMachine quedaba cientos de `int[4096]`
        // (16 KB cada uno) en cola => una pausa de GC de 12 ms dentro de `guardar`. Con tope 256
        // tareas la cola de memoria esta acotada (~4 MB) y el cache va al ritmo del disco. (o_-)
        if (CACHE_PENDIENTES.get() >= 256) {
            return;
        }
        // El readback es una copia del atlas ENTERO (512 KB): no hace falta uno por frame. Con uno
        // cada RB_CADA_FRAMES el caudal ya sobra (cada uno lleva hasta SLOTS secciones). (o_-)
        if (rbUltimoFrame >= 0 && frame - rbUltimoFrame < RB_CADA_FRAMES) {
            return;
        }
        int slot = rbNext % ring;
        if (RB_FRAME[slot] >= 0) {
            return;                     // su readback aun no se ha leido: no se pisa el buffer
        }
        rbNext = (rbNext + 1) % ring;
        // EL SNAPSHOT: lo que se guarda son las secciones de ESTE instante. `saveCount` vuelve a cero
        // para que el horneado siga apuntando las suyas mientras este readback esta en vuelo. (o_-)
        // [DELTA] S5-L128: DRENAR POR TANDAS. El buffer de readback esta acotado a READBACK_MAX_TILES
        // tiles; si la cola trae mas, se copian los primeros y el RESTO SE QUEDA para el siguiente
        // readback. Sin esto, o el buffer tendria que ser el atlas entero (lo que queremos evitar) o se
        // perderian secciones (cache incompleto). (o_-)
        int n = Math.min(saveCount, READBACK_MAX_TILES);
        System.arraycopy(SAVE_QUEUE, 0, RB_QUEUE[slot], 0, n * 3);
        System.arraycopy(SAVE_HASH, 0, RB_HASH[slot], 0, n);
        RB_COUNT[slot] = n;
        int resto = saveCount - n;
        if (resto > 0) {
            System.arraycopy(SAVE_QUEUE, n * 3, SAVE_QUEUE, 0, resto * 3);
            System.arraycopy(SAVE_HASH, n, SAVE_HASH, 0, resto);
        }
        saveCount = resto;
        try (MemoryStack stack = stackPush()) {
            if (readbackBuffers == null) {
                readbackBuffers = new StorageBuffer[RING_MAX];
                readbackStages = new ByteBuffer[RING_MAX];
            }
            if (readbackBuffers[slot] == null) {
                // [DELTA] S5-L128: ACOTADO a READBACK_MAX_TILES tiles (no TEXELS): ~8 MB por anillo.
                readbackBuffers[slot] = new StorageBuffer(
                        READBACK_MAX_TILES * TILE_TEXELS * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
                readbackStages[slot] = java.nio.ByteBuffer.allocateDirect(
                        READBACK_MAX_TILES * TILE_TEXELS * Integer.BYTES)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            }
            if (slotListBuffer == null) {
                slotListBuffer = new net.vulkanmod.vulkan.memory.StorageBuffer(
                        READBACK_MAX_TILES * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            // [DELTA] S5-L128: la lista de SLOTS (uno por seccion a copiar), en el orden de RB_QUEUE.
            for (int k = 0; k < n; k++) {
                int qwx = RB_QUEUE[slot][k * 3];
                int qwy = RB_QUEUE[slot][k * 3 + 1];
                int qwz = RB_QUEUE[slot][k * 3 + 2];
                slotListBuffer.putInt(k * Integer.BYTES,
                        VoxelOccupancyBuffer.ringSlot(qwx, qwy, qwz));
            }
            READBACK_PUSH_SEC.clear();
            READBACK_PUSH_SEC.putInt(n);
            READBACK_PUSH_SEC.putInt(TILE_W);
            READBACK_PUSH_SEC.putInt(TILE_H);
            READBACK_PUSH_SEC.putInt(TILES_PER_ROW);
            READBACK_PUSH_SEC.putInt(TILE_TEXELS);
            READBACK_PUSH_SEC.putInt(0);
            READBACK_PUSH_SEC.putInt(0);
            READBACK_PUSH_SEC.flip();
            readbackSeccionesPipeline.bind(cb);
            readbackSeccionesPipeline.pushConstants(cb, READBACK_PUSH_SEC);
            readbackSeccionesPipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(image.getImageView()),
                    new ComputePipeline.BufferResource(readbackBuffers[slot].getId(), 0,
                            VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(slotListBuffer.getId(), 0, VK_WHOLE_SIZE));
            // n tiles * TILE_TEXELS texeles, de 64 en 64.
            int totalTiles = n * TILE_TEXELS;
            readbackSeccionesPipeline.dispatch(cb, (totalTiles + 63) / 64, 1, 1);

            // LA BARRERA DE LA SALIDA (despues del dispatch, no antes): lo que escriba el compute
            // tiene que ser visible a la CPU (que la lee con un memcpy del buffer mapeado).
            VkBufferMemoryBarrier.Buffer outBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(outBarrier.get(0), readbackBuffers[slot].getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, outBarrier, null);
        } catch (Throwable t) {
            RB_COUNT[slot] = 0;
            RB_FRAME[slot] = -1;
            Initializer.LOGGER.error("[OrganelliumField] fallo el readback del cache", t);
            return;
        }
        RB_FRAME[slot] = frame;
        rbUltimoFrame = frame;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): PREASIGNAR EL ANILLO DEL READBACK AL CREAR LOS PIPELINES
     * (durante la entrada al mundo) en vez de que la primera lectura de cache pague ~6 ms de
     * `new StorageBuffer` en mitad de la partida (medido: pico de `guardar` en dos ventanas de
     * `p0b`). Son `ringDeReadback()` buffers pequenos (32 tiles). (o_-)
     */
    private static void prepararReadback() {
        if (!OrganelliumFieldCache.ENABLED || readbackBuffers != null
                || readbackSeccionesPipeline == null) {
            return;
        }
        int ring = ringDeReadback();
        readbackBuffers = new StorageBuffer[RING_MAX];
        readbackStages = new ByteBuffer[RING_MAX];
        int bytes = READBACK_MAX_TILES * TILE_TEXELS * Integer.BYTES;
        for (int s = 0; s < ring; s++) {
            readbackBuffers[s] = new StorageBuffer(bytes,
                    net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            readbackStages[s] = java.nio.ByteBuffer.allocateDirect(bytes)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        }
        if (slotListBuffer == null) {
            slotListBuffer = new net.vulkanmod.vulkan.memory.StorageBuffer(
                    READBACK_MAX_TILES * Integer.BYTES,
                    net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
        }
    }

    /**
     * [DELTA] P2b-2: CUANTOS BUFFERS TIENE EL ANILLO. Es el `framesNum` del renderer: esa es la
     * unica cantidad de frames con la que se puede afirmar que un command buffer ya termino (su fence
     * se espera al empezar el frame siguiente de la MISMA ranura). Se acota a {@link #RING_MAX} por
     * VRAM (cada buffer son 512 KB). (o_-)
     */
    private static int ringDeReadback() {
        if (ringReadback <= 0) {
            int n = 3;
            try {
                n = Math.max(1, Math.min(RING_MAX, net.vulkanmod.vulkan.Renderer.getFramesNum()));
            } catch (Throwable t) {
                n = 3;                  // sin renderer (un test): 3 frames es de sobra
            }
            ringReadback = n;
        }
        return ringReadback;
    }

    /** [DELTA] P2b-2: cuantos readbacks estan EN VUELO (la telemetria del anillo). (o_-) */
    private static int readbackEnVuelo() {
        int n = 0;
        int ring = ringReadback <= 0 ? 0 : ringReadback;
        for (int s = 0; s < ring; s++) {
            if (RB_FRAME[s] >= 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] P2b-2: **CANCELAR UNA SECCION DEL ANILLO.**
     *
     * <p>Se llama cuando el tile de esa seccion puede cambiar ANTES de que su readback se lea: al
     * volver a hornearla y al subirla del cache. Si no se cancelara, se guardaria el tile NUEVO con la
     * clave VIEJA, y al reabrir el mundo esa luz seria la de otro momento... sin un solo error. Es el
     * fallo mas caro de esta pieza, y por eso el hash centinela es la marca de cancelado (un hash real
     * nunca vale {@link OrganelliumFieldCache#HASH_INDECIDIBLE}). (x_x)</p>
     */
    private static void cancelarEnAnillo(int wx, int wy, int wz) {
        int ring = ringReadback <= 0 ? 0 : ringReadback;
        for (int s = 0; s < ring; s++) {
            int n = RB_COUNT[s];
            int[] q = RB_QUEUE[s];
            long[] hs = RB_HASH[s];
            for (int i = 0; i < n; i++) {
                if (hs[i] != OrganelliumFieldCache.HASH_INDECIDIBLE
                        && q[i * 3] == wx && q[i * 3 + 1] == wy && q[i * 3 + 2] == wz) {
                    hs[i] = OrganelliumFieldCache.HASH_INDECIDIBLE;
                    cacheDescartadas++;
                }
            }
        }
    }

    /**
     * [DELTA] P2b-2 / S4-duodecies: los pendientes cuyo slot YA NO ES SUYO se cancelan.
     *
     * <p>Antes esto cancelaba TODO al moverse la caja, y como la caja sigue a la camara, el cache
     * perdia casi todo lo horneado (`sinGuardar=2682` en la sesion real; 1167 de 3431 en G12). Ahora
     * se pregunta al registro de dueños: mientras el slot siga teniendo el tile de esa seccion, el
     * guardado vale (el valor es suyo y la clave es la de su contenido). (o_-)</p>
     */
    private static void cancelarPendientesReasignados() {
        int ring = ringReadback <= 0 ? 0 : ringReadback;
        for (int s = 0; s < ring; s++) {
            int n = RB_COUNT[s];
            for (int i = 0; i < n; i++) {
                long h = RB_HASH[s][i];
                if (h == OrganelliumFieldCache.HASH_INDECIDIBLE) {
                    continue;
                }
                int[] q = RB_QUEUE[s];
                if (!sigueSiendoSuTile(q[i * 3], q[i * 3 + 1], q[i * 3 + 2])) {
                    RB_HASH[s][i] = OrganelliumFieldCache.HASH_INDECIDIBLE;
                    cacheDescartadas++;
                }
            }
        }
    }

    /**
     * [DELTA] P4: LA LECTURA DEL READBACK de un slot (memcpy, sin espera: el fence ya se espero) y la
     * escritura al disco en un hilo aparte. (o_-)
     */
    /**
     * [DELTA] S4-quaterdecies: encola las secciones RESIDENTES cuyo tile no se ha guardado con su
     * clave actual. Es idempotente (una seccion ya guardada no vuelve a entrar) y no toca nada si el
     * campo no esta horneado. (o_-)
     */
    private static void barridoDeCaja() {
        if (!OrganelliumFieldCache.ENABLED || VoxelOccupancyBuffer.originSx() == Integer.MIN_VALUE) {
            return;
        }
        int puestos = 0;
        for (int k = 0; k < BARRIDO_SLOTS && puestos < BARRIDO_TOPE; k++) {
            int slot = barridoCursor;
            barridoCursor = (barridoCursor + 1) % SLOTS;
            if (!BAKED[slot]) {
                continue;
            }
            int wx = SLOT_SEC_X[slot];
            int wy = SLOT_SEC_Y[slot];
            int wz = SLOT_SEC_Z[slot];
            if (wx == Integer.MIN_VALUE || !sigueSiendoSuTile(wx, wy, wz)) {
                continue;                   // el slot no tiene el tile de esa seccion
            }
            long clave = OrganelliumFieldCache.hash(wx, wy, wz);
            if (clave == OrganelliumFieldCache.HASH_INDECIDIBLE || clave == SLOT_SAVED_HASH[slot]) {
                continue;                   // sin dato, o ya guardada con esta misma clave
            }
            synchronized (DIRTY_LOCK) {
                if (saveCount >= SLOTS) {
                    break;
                }
                SAVE_QUEUE[saveCount * 3] = wx;
                SAVE_QUEUE[saveCount * 3 + 1] = wy;
                SAVE_QUEUE[saveCount * 3 + 2] = wz;
                SAVE_HASH[saveCount] = clave;
                saveCount++;
                puestos++;
            }
        }
    }

    private static void leerReadback(int slot) {
        int n = RB_COUNT[slot];
        try {
            readbackBuffers[slot].readInto(readbackStages[slot], n * TILE_TEXELS * Integer.BYTES);
            readbackStages[slot].rewind();
            java.nio.IntBuffer ints = readbackStages[slot].asIntBuffer();
            for (int i = 0; i < n; i++) {
                long hash = RB_HASH[slot][i];
                if (hash == OrganelliumFieldCache.HASH_INDECIDIBLE) {
                    continue;           // cancelada: su tile ya no es el de esa clave
                }
                int wx = RB_QUEUE[slot][i * 3];
                int wy = RB_QUEUE[slot][i * 3 + 1];
                int wz = RB_QUEUE[slot][i * 3 + 2];
                int[] samples = MUESTRAS_POOL.poll();
                if (samples == null) {
                    samples = new int[SAMPLES_PER_SECTION];
                }
                if (!extractTile(ints, i, samples)) {
                    MUESTRAS_POOL.offer(samples);
                    continue;
                }
                cacheSaves++;
                // [DELTA] S5-V11 (2026-11-23) **UN INSTRUMENTO NO ENVENENA EL CACHE.**
                //
                // MEDIDO: las corridas con `sondaEmisores=true` escriben valores de DEPURACION en los
                // tiles (el contador, el org, la firma) y este guardado los metia en el cache de disco
                // como si fueran luz. Las corridas siguientes los servian y las mediciones se
                // contaminaban entre si: aparecio un tile con la firma de OTRA seccion, imposible de
                // explicar. Con esto el instrumento mide y no deja rastro. (x_x)
                // [DELTA] S4-quaterdecies: "guardada con esta clave" (el barrido no la repite). (o_-)
                SLOT_SAVED_HASH[VoxelOccupancyBuffer.ringSlot(wx, wy, wz)] = hash;
                final int fx = wx;
                final int fy = wy;
                final int fz = wz;
                final long fhash = hash;
                final int[] fsamples = samples;
                CACHE_PENDIENTES.incrementAndGet();
                CACHE_WRITER.execute(() -> {
                    try {
                        OrganelliumFieldCache.save(fx, fy, fz, fhash, fsamples);
                    } finally {
                        CACHE_PENDIENTES.decrementAndGet();
                        MUESTRAS_POOL.offer(fsamples);
                    }
                });
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la lectura del cache", t);
        } finally {
            RB_COUNT[slot] = 0;
            RB_FRAME[slot] = -1;
        }
    }

    /**
     * [DELTA] P4: el tile de una seccion (sus 512 muestras) del atlas leido, en el orden
     * (lx, ly, lz) que espera el compute de subida.
     */
    private static boolean extractTile(java.nio.IntBuffer ints, int i, int[] out) {
        // [DELTA] S5-L128: el tile i del buffer COMPACTO (un tile tras otro), no del atlas entero.
        // Dentro del tile, el orden es el de siempre: (lz*TILE_W + ly*LATTICE + lx). ESPEJO del
        // shader `field_readback_secciones.csh` (id -> k, local -> y*TILE_W + x). (o_-)
        int base = i * TILE_TEXELS;
        for (int s = 0; s < SAMPLES_PER_SECTION; s++) {
            int lx = s & LATTICE_MASK;
            int lz = (s >> LATTICE_LOG) & LATTICE_MASK;
            int ly = (s >> (2 * LATTICE_LOG)) & LATTICE_MASK;
            out[s] = ints.get(base + lz * TILE_W + ly * LATTICE + lx);
        }
        return true;
    }

    private static void pushDirty(int wx, int wy, int wz) {
        // [DELTA] S5-D2 (2026-11-23): un cambio de luz DETRAS de la camara no aporta a ningun pixel
        // (el bloom tiene su oclusion desde el ojo y la luz directa no cruza la pared): se difiere
        // hasta que se gire. La capa de la caja NO pasa por aqui (`markDirtyOnBoxMove`), asi que el
        // parche negro de P7-fix no se toca. (⌒‿⌒)
        // [DELTA] S5-D2b: con `frustum=true` el criterio es el EXACTO (fuera del volumen de vision),
        // no solo el cono trasero. OFF por defecto hasta validar la convencion de la matriz. (o_-)
        if (DIFERIR_ATRAS && (mirandoAtras(wx, wy, wz)
                || (FRUSTUM_EXACTO && !FrustumCampo.visible(wx, wy, wz)))) {
            synchronized (DIRTY_LOCK) {
                diferir(wx, wy, wz);
            }
            return;
        }
        encolarDirecto(wx, wy, wz);
    }

    /** [DELTA] LUMINA PERF (2026-12-03): secciones que la capa que ENTRA dejo sin hornear por vista. */
    private static long omitidasVista;

    /** [DELTA] LUMINA PERF (2026-12-03): vecinos de CARA encolados para cerrar una costura de seccion. */
    private static long vecinosCostura;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): **PONE POR DELANTE UNA SECCION QUE YA ESTA EN LA COLA.**
     *
     * <p>La usan los cambios de bloque (su seccion y su halo). No encola nada: si la seccion no estaba
     * en la cola, el llamante ya la encolo y el LIFO la deja arriba; esto es para que gane tambien a
     * `PRIORIDAD_CERCANIA`, que es lo que dejo el halo esperando detras de miles de secciones. Tope
     * `URGENTE_MAX` para que un `fill` de 20.000 bloques no convierta la cola entera en urgente. (o_-)
     */
    private static void marcarUrgente(int wx, int wy, int wz) {
        synchronized (DIRTY_LOCK) {
            if (urgentesPendientes >= URGENTE_MAX) {
                return;
            }
            int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
            if (DIRTY[slot] && !URGENTE[slot]) {
                URGENTE[slot] = true;
                urgentesPendientes++;
            }
        }
    }

    /** Tope de secciones urgentes a la vez (un cambio son 27; un `fill`, muchos mas). */
    private static final int URGENTE_MAX = 256;

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **¿MERECE LA PENA HORNEAR ESTA SECCION AHORA?**
     *
     * <p>La pregunta del General, textual: "¿por que carajos bakeamos todas las luces de las cuevas
     * cuando el jugador todavia ni puede verlas?". Tenia razon: la caja son 8.000 secciones de
     * 320 bloques de alto y el horneado gastaba el presupuesto en cuevas que estan debajo, fuera del
     * campo de vision. Medido en la sesion de las 14:28: `horneadoVentana=4111` en ~3 s (1.370
     * secciones/s) rebajando una y otra vez lo mismo, mientras el jugador seguia viendo vanilla.</p>
     *
     * <p>ORDEN DE LA DECISION:</p>
     * <ol>
     *   <li><b>Cerca</b> (48 bloques): SIEMPRE. El suelo bajo los pies esta "detras" de la mirada y
     *       es lo primero que se nota si su tile esta viejo.</li>
     *   <li><b>Frustum exacto</b> ({@link FrustumCampo}, ya publicado por el feed): manda.</li>
     *   <li>Sin frustum (arranque/menu), el <b>cono trasero</b> de D2, que es conservador.</li>
     * </ol>
     *
     * <p>OMITIR ES SEGURO PORQUE UN TILE SIN DATO ENTREGA VANILLA (contrato de R2), no negro. Y no
     * se pierde para siempre: {@link #rescatarHuerfanos()} la devuelve a la cola en cuanto pasa el
     * test (girar la camara basta). (o_-)</p>
     */
    private static boolean valeHornearAhora(int sx, int sy, int sz) {
        if (lookValida) {
            double dx = sx * 16.0 + 8.0 - camFieldX;
            double dy = sy * 16.0 + 8.0 - camFieldY;
            double dz = sz * 16.0 + 8.0 - camFieldZ;
            if (dx * dx + dy * dy + dz * dz <= CERCA_VISTA2) {
                return true;
            }
        }
        if (FrustumCampo.activo()) {
            return FrustumCampo.visible(sx, sy, sz);
        }
        return !(DIFERIR_ATRAS && mirandoAtras(sx, sy, sz));
    }

    /** Radio (bloques) que se hornea aunque no se vea: el suelo bajo los pies. 3 secciones. */
    private static final double CERCA_VISTA2 = 48.0 * 48.0;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): **QUE TANTO DE LA CAJA SE VE, EN %** (muestra de 258 slots).
     *
     * <p>Es el numero que valida la CONVENCION de la matriz sin foto: un valor normal es 15-45 %;
     * 0 % o 100 % significa que el frustum esta invertido o que no hay matriz, y entonces la
     * omision por vista hay que apagarla (`organellium.light.field.frustum=false`). Coste: 258
     * pruebas de AABB, una vez por ventana de telemetria (3 s). (x_x)</p>
     */
    static int porcentajeVisible() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE || !FrustumCampo.activo()) {
            return -1;                     // sin caja o sin matriz: no hay numero que dar
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        int total = 0;
        int visibles = 0;
        for (int s = 0; s < SLOTS; s += 31) {
            int bx = s % BOX_X;
            int rest = s / BOX_X;
            int bz = rest % BOX_Z;
            int by = rest / BOX_Z;
            total++;
            if (FrustumCampo.visible(ox + bx, oy + by, oz + bz)) {
                visibles++;
            }
        }
        return total == 0 ? -1 : (100 * visibles) / total;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): **DE LO QUE EL JUGADOR VE, CUANTO ES LUMINA.**
     *
     * <p>Es el numero que explica el "parche": de las secciones dentro del volumen de vision, cuantas
     * tienen su tile HORNEADO (manda nuestro campo) y cuantas entregan VANILLA (sin grilla o sin
     * hornear). Si `horneada` no es casi el 100 % de lo visible, el jugador esta viendo una mezcla de
     * las dos leyes y eso es exactamente el parche rectangular. Muestra de 1/97 de los slots, una vez
     * por ventana de telemetria. (x_x)</p>
     *
     * @return {visibles horneadas, visibles SIN_GRILLA, visibles SIN_HORNEAR, visibles totales}
     */
    static int[] estadoVisible() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE || !FrustumCampo.activo()) {
            return new int[]{0, 0, 0, -1};
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        int horneadas = 0;
        int sinGrilla = 0;
        int sinHornear = 0;
        int total = 0;
        for (int s = 0; s < SLOTS; s += 97) {
            int bx = s % BOX_X;
            int rest = s / BOX_X;
            int bz = rest % BOX_Z;
            int by = rest / BOX_Z;
            int wx = ox + bx;
            int wy = oy + by;
            int wz = oz + bz;
            if (!FrustumCampo.visible(wx, wy, wz)) {
                continue;
            }
            total++;
            switch (EstadoSeccion.estado(VoxelOccupancyBuffer.ringSlot(wx, wy, wz), wx, wy, wz)) {
                case EstadoSeccion.LISTO:
                    horneadas++;
                    break;
                case EstadoSeccion.SIN_GRILLA:
                    sinGrilla++;
                    break;
                case EstadoSeccion.SIN_HORNEAR:
                    sinHornear++;
                    break;
                default:
                    break;
            }
        }
        return new int[]{horneadas, sinGrilla, sinHornear, total};
    }

    /** [DELTA] S5-D2: la geometria del cono trasero con la camara del frame. (o_-) */
    private static boolean mirandoAtras(int wx, int wy, int wz) {
        if (!lookValida) {
            return false;                 // sin camara (arranque) no se difiere nada
        }
        return detras(camFieldX, camFieldY, camFieldZ, lookX, lookY, lookZ,
                wx * 16.0 + 8.0, wy * 16.0 + 8.0, wz * 16.0 + 8.0, COS_TRASERO);
    }

    /** El cuerpo de siempre: mete la seccion en la cola (o en el overflow) sin preguntar por la vista. */
    private static void encolarDirecto(int wx, int wy, int wz) {
        synchronized (DIRTY_LOCK) {
            int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
            // [DELTA] P7-fix (2026-10-20): LA MASCARA NO SE TOCA AQUI.
            //
            // POR QUE: el tile de esta seccion SIGUE SIENDO SU LUZ (es la luz de ESTA seccion, la
            // que ya estaba horneada) => no hay que apagarlo. Antes se apagaba (BAKED=false) y el
            // composito BORRABA la luz de la seccion mientras esperaba su turno en la cola => cada
            // cambio de bloque (y cada movimiento de caja) dejaba un parche NEGRO que tardaba
            // frames en volver => el "parpadeo lento de oscuridad a luz total" del General.
            //
            // LA MASCARA SOLO SE APAGA CUANDO EL TILE PERTENECE A OTRA SECCION (el scroll del anillo
            // = el movimiento de la caja), que es `markDirtyOnBoxMove`. Ahi si: el tile es de otro
            // sitio y hay que apagarlo hasta re-hornearlo.
            if (DIRTY[slot]) {
                // [DELTA] LUMINA PERF (2026-12-03): YA ESTA EN LA COLA, PERO EL JUGADOR ACABA DE
                // CAMBIARLA => se adelanta (ver `URGENTE`). MEDIDO: sin esto el primer cambio de la
                // sesion espero 314 frames detras de la rafaga de arranque. (x_x)
                if (!URGENTE[slot]) {
                    URGENTE[slot] = true;
                    urgentesPendientes++;
                }
                return;                       // ya esta en la cola
            }
            // [DELTA] P7-fix (2026-10-20): LA COLA NUNCA PIERDE UNA SECCION.
            //
            // ANTES: `if (queueCount >= SLOTS) return;` => la seccion se perdia CON EL TILE INVALIDADO
            // (BAKED=false) y sin estar en la cola => NADA la iba a hornear nunca mas => su tile
            // quedaba NEGRO PARA SIEMPRE. Eso es el "la luz desaparece y no vuelve" del General: la
            // cola se llenaba (256) porque el movimiento de caja marcaba las 256 secciones, y lo que
            // se marcaba DESPUES se perdia.
            //
            // AHORA: si la cola esta llena, la seccion va a una lista de REINTENTO (no se pierde) y
            // en cuanto hay hueco, se encola normal.
            if (queueCount >= QUEUE_MAX) {
                overflowAdd(wx, wy, wz);
                return;
            }
            DIRTY[slot] = true;
            // [DELTA] LUMINA 2.0 P2b-1 (2026-11-19): **EL INTENTO DEL CACHE YA NO VIVE AQUI.**
            //
            // Aqui se pedia la clave al staging en el instante del MARCADO, que es justo el frame en
            // que la caja se acaba de anclar: el anillo estaba a cero y la clave de las 256 secciones
            // era "hash de vacio" => `servidas=12, rechazadas=894` (G12). El intento se hace ahora en
            // `bake`, cuando la seccion va a hornearse y el staging de su halo YA es el del mundo. (x_x)
            QUEUE[queueCount * 3] = wx;
            QUEUE[queueCount * 3 + 1] = wy;
            QUEUE[queueCount * 3 + 2] = wz;
            queueCount++;
        }
    }

    /**
     * [DELTA] P7-fix (2026-10-20): LA LISTA DE REINTENTO (las secciones que no entraron en la cola
     * porque estaba llena). NO se pierden: en cuanto la cola tiene hueco, entran.
     */
    private static final int[] OVERFLOW = new int[SLOTS * 3];
    private static int overflowCount;

    private static void overflowAdd(int wx, int wy, int wz) {
        if (overflowCount >= SLOTS) {
            return;                       // no hay mas lugar (imposible en la practica)
        }
        OVERFLOW[overflowCount * 3] = wx;
        OVERFLOW[overflowCount * 3 + 1] = wy;
        OVERFLOW[overflowCount * 3 + 2] = wz;
        overflowCount++;
    }

    /**
     * [DELTA] P7-fix (2026-10-20): PASA LA LISTA DE REINTENTO A LA COLA (cuando hay hueco).
     *
     * <p>Solo las secciones que SIGUEN en la caja: las demas ya no las necesita nadie (su slot lo
     * tiene la seccion que entro, que ya esta encolada).
     */
    private static void drainOverflow() {
        if (overflowCount == 0) {
            return;
        }
        synchronized (DIRTY_LOCK) {
            int ox = VoxelOccupancyBuffer.originSx();
            int oy = VoxelOccupancyBuffer.originSy();
            int oz = VoxelOccupancyBuffer.originSz();
            if (ox == Integer.MIN_VALUE) {
                return;
            }
            int w = 0;
            for (int i = 0; i < overflowCount; i++) {
                int wx = OVERFLOW[i * 3];
                int wy = OVERFLOW[i * 3 + 1];
                int wz = OVERFLOW[i * 3 + 2];
                int rx = wx - ox;
                int ry = wy - oy;
                int rz = wz - oz;
                boolean enCaja = rx >= 0 && rx < BOX_X && ry >= 0 && ry < BOX_Y && rz >= 0 && rz < BOX_Z;
                int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                boolean encolada = DIRTY[slot] || enCola(wx, wy, wz);
                if (enCaja && !encolada && queueCount < QUEUE_MAX) {
                    BAKED[slot] = false;
                    DIRTY[slot] = true;
                    QUEUE[queueCount * 3] = wx;
                    QUEUE[queueCount * 3 + 1] = wy;
                    QUEUE[queueCount * 3 + 2] = wz;
                    queueCount++;
                    continue;               // entro en la cola: no hace falta reintentarlo
                }
                if (!enCaja) {
                    continue;               // salio de la caja: no hace falta
                }
                // Se queda en la lista de reintento (la cola sigue llena o ya estaba encolada).
                OVERFLOW[w * 3] = wx;
                OVERFLOW[w * 3 + 1] = wy;
                OVERFLOW[w * 3 + 2] = wz;
                w++;
            }
            overflowCount = w;
        }
    }

    /** Â¿Esta seccion (de mundo) esta en la cola de horneado? */
    private static boolean enCola(int wx, int wy, int wz) {
        for (int i = 0; i < queueCount; i++) {
            if (QUEUE[i * 3] == wx && QUEUE[i * 3 + 1] == wy && QUEUE[i * 3 + 2] == wz) {
                return true;
            }
        }
        return false;
    }

    /**
     * [DELTA] (2026-11-15) LA POSICION DEL TILE de una seccion en el ATLAS DE SECCIONES, para el repaso a
     * bricks. El kernel NO la deduce: el anillo depende de la caja y ya vive aqui (`ringSlot`), y dos
     * copias de `orgRingSlot` es exactamente la landmine 107.
     */
    public static int atlasTileX(int sx, int sy, int sz) {
        return tileX(VoxelOccupancyBuffer.ringSlot(sx, sy, sz));
    }

    /** La fila del tile de la seccion en el atlas de secciones. (o_-) */
    public static int atlasTileY(int sx, int sy, int sz) {
        return tileY(VoxelOccupancyBuffer.ringSlot(sx, sy, sz));
    }

    /**
     * [DELTA] S1-bis (2026-12-15): EL LAYOUT AGRUPADO, espejo exacto de `orgTileX`/`orgTileY` de
     * `organellium_layout.glsl`: los 8 slots CONSECUTIVOS comparten pagina, asi que una racha
     * valida ocupa paginas enteras y una suelta arrastra una sola. Si una de las dos copias
     * cambia, la luz se escribe en un tile y se lee de otro: sin error de compilacion. (x_x)
     */
    public static int tileX(int slot) {
        return (slot / ORG_TILES_POR_PAGINA) % TILES_PER_ROW;
    }

    /** La fila de tile del slot: manda la fila de pagina, el resto es la posicion en el grupo. (o_-) */
    public static int tileY(int slot) {
        return (slot / ORG_TILES_POR_PAGINA) / TILES_PER_ROW * ORG_TILES_POR_PAGINA
                + slot % ORG_TILES_POR_PAGINA;
    }

    /**
     * [DELTA] F2 del rediseno del atlas (2026-12-16): LA VICTIMA DEL DESALOJO.
     *
     * <p>Recorre los slots reclamados y elige, con {@link PoliticaResidencia#victima}, el que no se
     * ve y esta mas lejos. No se elige nunca uno pendiente: su re-horneado devolveria la pagina y el
     * pico no bajaria (medido en `vista1`). Si todo se ve, devuelve -1 y se prefiere crecer.</p>
     */
    private static int victimaDeDesalojo() {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE || ResidenciaAtlas.actual() == null) {
            return -1;
        }
        int mejor = -1;
        double mejorD = -1;
        for (int s = 0; s < SLOTS; s++) {
            if (!BAKED[s] || DIRTY[s]) {
                continue;
            }
            int sx = ox + s % VoxelOccupancyBuffer.BOX_X;
            int t = s / VoxelOccupancyBuffer.BOX_X;
            int sz = oz + t % VoxelOccupancyBuffer.BOX_Z;
            int sy = oy + t / VoxelOccupancyBuffer.BOX_Z;
            if (valeHornearAhora(sx, sy, sz)) {
                continue;                          // en vista (o cerca): no se toca
            }
            double dx = sx * 16.0 + 8.0 - camFieldX;
            double dy = sy * 16.0 + 8.0 - camFieldY;
            double dz = sz * 16.0 + 8.0 - camFieldZ;
            double d = dx * dx + dy * dy + dz * dz;
            if (d > mejorD) {
                mejorD = d;
                mejor = s;
            }
        }
        return mejor;
    }

    /** Suelta la pagina de un slot desalojado: la mascara lo excluye ya y el cache lo restaura. (o_-) */
    private static void desalojarSlot(int slot) {
        BAKED[slot] = false;
        if (ResidenciaAtlas.actual() != null) {
            ResidenciaAtlas.actual().soltar(slot);
        }
        marcarEsquinasDeSlot(slot);
    }

    /**
     * [DELTA] S1-ter (2026-12-15): EL RESIDENTE DEL ATLAS Y EL PREMIO EXACTO DE LA SUELTA.
     *
     * <p>`soltables` = tiles DIFERIDOS (detras de la camara) que siguen horneados y por tanto
     * reclamando pagina: es exactamente lo que se liberaria al soltar lo que no se ve, medido
     * antes de cablear nada. `validos` = tiles horneados hoy. (o_-)</p>
     */
    public static String residenciaResumen() {
        ResidenciaAtlas r = ResidenciaAtlas.actual();
        if (r == null) {
            return "off";
        }
        int validos = 0;
        for (boolean b : BAKED) {
            if (b) {
                validos++;
            }
        }
        int soltables = 0;
        for (int i = 0; i < deferredCount; i++) {
            int slot = VoxelOccupancyBuffer.ringSlot(DEFERRED[i * 3], DEFERRED[i * 3 + 1],
                    DEFERRED[i * 3 + 2]);
            if (slot >= 0 && slot < SLOTS && BAKED[slot]) {
                soltables++;
            }
        }
        return r.stats() + " soltables=" + soltables + " validos=" + validos;
    }

    /**
     * [DELTA] (2026-11-15) REPARTE EN BRICKS LAS SECCIONES QUE EL SPLAT ACABA DE RECOMPONER.
     *
     * <p>Lee `composite` (lo que lee el vertice) y escribe los 8 bricks de cada seccion marcada en
     * `SPLAT_MASK`. El decode del slot del anillo a seccion de mundo es el MISMO que usa
     * `markDirtyAllSections` (`bx = slot % BOX_X`, luego `bz`, luego `by`): si se cruzara, se repartiria
     * una seccion en los bricks de otra.</p>
     */
    private static void repartirBricks(VkCommandBuffer cb) {
        if (composite == null) {
            return;
        }
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;                                   // la caja todavia no existe
        }
        int tilesPorFila = ATLAS_W / TILE_W;
        // [DELTA] LUMINA 2.0 P2-fix (2026-11-18): EL CICLO DE LAYOUT DEL ATLAS DE BRICKS, alrededor del
        // reparto. Sin el, las escrituras del compute se descartan en silencio en cuanto el vendor
        // enlaza el atlas como sampler (medido: cobertura 0 % con paquetes=885.248). Ver
        // `BrickAtlasGpu.abrirEscritura`.
        try (MemoryStack stack = stackPush()) {
            BrickAtlasGpu.abrirEscritura(stack, cb);
        }
        for (int slot = 0; slot < SLOTS; slot++) {
            int bx = slot % BOX_X;
            int rest = slot / BOX_X;
            int bz = rest % BOX_Z;
            int by = rest / BOX_Z;
            int wx = ox + bx;
            int wy = oy + by;
            int wz = oz + bz;
            // [DELTA] LUMINA 2.0 P2-fix (2026-11-18): EL TILE ES EL DEL ANILLO, NO EL DE LA CAJA.
            //
            // MEDIDO: el A/B atlas contra bricks dejaba 1,58 % de pixeles con diferencia >0,05 y la
            // luma global 4,8 % mas baja, en REGIONES RECTANGULARES (del tamano de un brick). La causa
            // era esta: aqui se pasaba `slot` (el INDICE DE LA CAJA, 0..255) como posicion del tile,
            // pero el atlas de secciones indexa por el ANILLO (`orgRingSlot`), que es la seccion de
            // MUNDO modulo la caja. O sea que el brick de cada seccion se llenaba con la luz de OTRA
            // seccion del atlas: el tag casaba (la clave es la correcta) y el dato no.
            // ESPEJO: `fieldSample` lee `orgRingSlot(worldSec)`.
            int anillo = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
            BrickAtlasGpu.empaquetar(cb, composite, anillo % tilesPorFila, anillo / tilesPorFila,
                    wx, wy, wz);
        }
        try (MemoryStack stack = stackPush()) {
            BrickAtlasGpu.cerrarLectura(stack, cb);
        }
    }

    /** Secciones pendientes de hornear (telemetria: sin esto, "no hay luz" y "no se horneo" se ven
     * IDENTICO desde afuera). */
    public static int pending() {
        synchronized (DIRTY_LOCK) {
            return queueCount;
        }
    }

    private static boolean ensureImage() {
        if (image != null) {
            return true;
        }
        // [DELTA] P8-ter (2026-10-21): EL LAYOUT DE LA SOMBRA se resuelve AQUI (no en el inicializador
        // estatico de la clase): el nivel se lee del -D o del archivo del jugador, y el archivo
        // necesita `FMLPaths` (que todavia no esta listo en el class-init). Esto va ANTES de crear el
        // atlas de sombra (que se dimensiona con este nivel).
        initShadowLayout();
        // SAMPLED (lo lee el fragment) | STORAGE (lo escribe el compute). La `usage` va en la
        // IMAGEN, no en el view: por eso alcanza con `getImageView()` para el storage image, sin
        // `setLevelViews` (eso es para imagenes con mips, y esta no tiene).
        image = VulkanImage.builder(ATLAS_W, ATLAS_H_TOTAL)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                // [DELTA] S1 atlas disperso (2026-12-15): si el aparato y el formato lo soportan
                // (AtlasDisperso), la imagen nace con residencia dispersa; si no, es la de siempre.
                .setDisperso(true)
                // Textura ENTERA: el filtrado lineal es invalido, y ademas el atlas lo haria sangrar
                // entre tiles vecinos (que son otra zona del mundo).
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        // [DELTA] P2 (2026-10-20): EL COMPOSITO (B). Mismo formato y mismo tamano que A; la escribe
        // el horneado (copiando A) y el splat (A + la luz dinamica). LA QUE LEE EL VERTEX.
        composite = VulkanImage.builder(ATLAS_W, ATLAS_H_TOTAL)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setDisperso(true)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        // [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS (ver `ESQUINAS`). Mismo formato y
        // tamano que el composito; imagen NORMAL (no dispersa): 125 MB residentes. (o_-)
        if (ESQUINAS) {
            esquinas = VulkanImage.builder(ATLAS_W, ATLAS_H_TOTAL)
                    .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                    .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
            synchronized (DIRTY_LOCK) {
                java.util.Arrays.fill(ESQUINAS_SUCIAS, -1);
                int resto = SLOTS & 31;
                if (resto != 0) {
                    ESQUINAS_SUCIAS[MASK_INTS - 1] = (1 << resto) - 1;
                }
            }
            esquinasFrescas = false;
        }
        // [DELTA] S1 (2026-12-15): el contrato y el pool de la residencia dispersa (null si el
        // atlas salio normal). Se crea UNA vez, con el atlas. Si falla, NO tumba el campo (el
        // arranque se rompia entero con una excepcion aqui: nunca mas). (x_x)
        try {
            ResidenciaAtlas.crear(image, composite,
                    OrganelliumField::victimaDeDesalojo, OrganelliumField::desalojarSlot);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[atlas] la residencia dispersa fallo; el atlas sigue como imagen normal", t);
        }
        // [DELTA] (2026-11-14) EL TEMPORAL DEL DIFUMINADO: mismo formato y tamano que B (la pasada
        // horizontal escribe aqui; la vertical vuelve a B). No se bindea a ningun sampler.
        blurImage = VulkanImage.builder(TILE_W, BLUR_FRANJA_TILES * TILE_H)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        // [DELTA] P1 LUMINA-P (2026-11-17, noche 12): L1 DE LA PIRAMIDE. Solo STORAGE: en P1 no lo lee
        // ningun sampler (y en P2 lo leera un compute de reconstruccion, no el fragment, para no
        // gastar un sampler mas en el vertex).
        if (team.visceral.organellium.glue.config.LuminaConfig.piramideEnabled()) {
            piramideL1 = VulkanImage.builder(PIRAMIDE_L1_W, PIRAMIDE_L1_H)
                    .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                    .setUsage(VK_IMAGE_USAGE_STORAGE_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
            piramideL2 = VulkanImage.builder(PIRAMIDE_L2_W, PIRAMIDE_L2_H)
                    .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                    .setUsage(VK_IMAGE_USAGE_STORAGE_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
            piramideL3 = VulkanImage.builder(PIRAMIDE_L3_W, PIRAMIDE_L3_H)
                    .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                    .setUsage(VK_IMAGE_USAGE_STORAGE_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
        }
        // [DELTA] F15 (2026-11-17, noche 9): EL ATLAS DEL ALBEDO. Mismo layout que el campo; lo llena
        // la CPU (el MapColor no vive en la GPU) con el compute de subida del cache. Nace SIN limpiar
        // => el splat solo cuenta un albedo con su ALFA a 255 (la marca de "subido", ver
        // SectionAlbedo.pon). 4 MB.
        albedoImage = VulkanImage.builder(ATLAS_W, ATLAS_H_TOTAL)
                // [DELTA] MEMORIA (2026-12-10): R8 (solo la MARCA: 31 MB en vez de 125). El COLOR
                // tiene su propia imagen y solo se paga cuando la GI/rebote esta encendido.
                .setFormat(VK_FORMAT_R8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        // [DELTA] MEMORIA (2026-12-10): EL COLOR DEL ALBEDO, A DEMANDA (el patron de la GI): 1x1 si
        // la GI/rebote viene apagado, el atlas si viene encendido. En caliente lo crece
        // `asegurarAlbedoColorCompleta`.
        crearAlbedoColorImage((GI_ENABLED || BOUNCE_FINE_ENABLED) ? ATLAS_W : 1,
                (GI_ENABLED || BOUNCE_FINE_ENABLED) ? ATLAS_H_TOTAL : 1);
        // [DELTA] LUMINA 2.0 P6-bis (2026-11-18): LA GI (el frame anterior y el actual son la misma
        // imagen: el kernel la lee como compuesto y la escribe como giOut en OTRA imagen... ojo, en
        // `giOut` escribe ESTA, y lee `composite`. Por eso el ping-pong no necesita dos buffers: el
        // compuesto hace de "anterior" y esta de "actual".
        //
        // [DELTA] LUMINA PERF (2026-12-02): **CON LA GI APAGADA ESTA IMAGEN ES DE 1x1.** Es una funcion
        // que viene apagada de fabrica (`organellium.lumina.bounce=false`) y costaba 125 MB de
        // tarjeta. El tamano de verdad lo pone `crearGiImage`, y `asegurarGiCompleta` lo crea si el
        // jugador enciende la GI en caliente. (o_-)
        crearGiImage(GI_ENABLED ? ATLAS_W : 1, GI_ENABLED ? ATLAS_H_TOTAL : 1);
        // [DELTA] P8 (2026-10-21): EL ATLAS DE SOMBRA DE LAS ENTIDADES.
        // [DELTA] P8-bis (2026-10-21): A RESOLUCION DE BLOQUE (1 byte por bloque, NO por muestra de
        // 2x2x2): la silueta del mob se ve con el detalle real (era "lo que mas duele"). 1 MB.
        // Lo escribe el compute de la sombra y lo lee el VERTEX del terreno (el splat ya no lo lee:
        // el shadow se aplica al campo en el terreno, a resolucion de bloque).
        // OJO: R8_UNORM y NO R8_UINT: el `VulkanImage.Builder.formatSize()` solo conoce R8_UNORM (1
        // byte) y cualquier otro cae en `default -> 0` => la imagen se crea con un tamano de 0 => una
        // image invalida => DEVICE LOST en el primer frame (medido el 2026-10-21, dos veces).
        // OJO: el usage necesita TRANSFER_DST porque se limpia con `vkCmdClearColorImage` (la spec lo
        // exige: sin ese usage, el driver tira DEVICE_LOST al primer clear).
        shadowAtlas = VulkanImage.builder(SHADOW_ATLAS_W, SHADOW_ATLAS_H)
                .setFormat(VK_FORMAT_R8_UNORM)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT
                        | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        Initializer.LOGGER.info("[OrganelliumField] campo {}x{} ({}) listo: {} muestras, {} B, slot {}",
                ATLAS_W, ATLAS_H, "R8G8B8A8_UINT", TOTAL_SAMPLES, BYTES, SLOT);
        // [DELTA] LUMINA PERF (2026-12-02): EL INVENTARIO DE MEMORIA, EN EL LOG.
        //
        // POR QUE: el objeto del punto 4 de `lumina-rendimiento-2.md` es la MEMORIA ("que corra en PCs
        // mucho peores"), y hasta hoy el numero que se citaba era una cuenta a mano sobre las
        // constantes. Un presupuesto que no esta en el log no se puede vigilar: si manana una imagen
        // nueva entra sin que nadie mire, aparece en esta linea. Se publica UNA vez, al crear el campo.
        logMemoria();
        // [DELTA] P8-ter (2026-10-21): el nivel de la sombra (el flag `organellium.light.shadow.lattice`).
        // Se loguea SIEMPRE (no es un instrumento): es el valor con el que se creo el atlas, y sin el
        // no se puede explicar un "la sombra sale corrida" (el sintoma de un layout divergente).
        Initializer.LOGGER.info("[OrganelliumField] sombra: lattice={} ({} sub-bloques por bloque), "
                        + "atlas {}x{} ({} MB), tile {}", SHADOW_LATTICE, SHADOW_LATTICE,
                SHADOW_ATLAS_W, SHADOW_ATLAS_H,
                (SHADOW_ATLAS_W * (long) SHADOW_ATLAS_H) / (1024 * 1024), SHADOW_TILE_W);
        // [DELTA] LUMINA 2.0 P3 (2026-11-18): EL MODO DE LA PENUMBRA, EN EL LOG Y SIEMPRE.
        //
        // POR QUE: esta es la leccion de la misma noche -un flag que cambia lo que se ve y no sale en
        // el log es un flag que MIENTE-. Con el cono, un A/B puede dar "no cambia nada" y no se sabe
        // si es que el efecto es pequeño o si el flag no llego al cliente (los -D viajan por Gradle,
        // y esa fue justo la trampa de `rebote=`). Aqui se ve el valor con el que se horneo.
        Initializer.LOGGER.info("[OrganelliumField] penumbra={} (0=off, 1=solo extendidas, 2=todas)",
                PENUMBRA_MODO);
        // [DELTA] LUMINA (2026-11-30): la puerta del horneado sin rejilla, EN EL LOG. Un camino que
        // no dice si esta encendido ni cuanto trabaja es un camino que miente (landmine 131), y esta
        // puerta cambia CUANTO se hornea: si alguien reporta "la luz tarda en salir", este es el
        // primer numero que hay que mirar. (o_-)
        Initializer.LOGGER.info("[OrganelliumField] esperarGrilla={} (ON = una seccion sin rejilla "
                        + "NO se hornea: entrega vanilla hasta que llegue el dato)",
                ESPERAR_GRILLA);
        // [DELTA] LUMINA 2.0 P2 (2026-11-18): LOS FLAGS DEL INSTRUMENTO, EN EL LOG.
        //
        // POR QUE: el modo debug viaja en `u_OrgField.w` (2 = campo, 3 = mascara de sombra, 4 = crudos,
        // 5 = terminos, 6 = cobertura de bricks) y NO salia en el log. Dos veces seguidas se leyo una
        // captura creyendo que era el modo 6 y era otro (los colores del 4 y del 5 se parecen), y la
        // conclusion "cobertura 0 %" era falsa en las dos. Un instrumento cuyo modo no se puede
        // verificar no es un instrumento.
        Initializer.LOGGER.info("[OrganelliumField] debug: campo={} sombra={} crudos={} terminos={} "
                        + "bricks={} color={} cola={} sinVanilla={} terminosComp={} => w={}", debug, shadowDebug,
                nivelDebug, terminosDebug, bricksDebug, colorDebug, colaDebug, sinVanilla,
                terminosComp,
                wInstrumento(ENABLED));
        // [DELTA] S5-V11: los tres flags que se leen del ARCHIVO DEL MOTOR, en el log. Un
        // instrumento que no dice si esta encendido se confunde con un defecto (landmine 131). (o_-)
        Initializer.LOGGER.info("[OrganelliumField] flags: vecinas={} diferirAtras={}",
                FILTRAR_VECINAS, DIFERIR_ATRAS);
        return true;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>LA MEMORIA DEL CAMPO, EN UNA LINEA.</b>
     *
     * <p><b>POR QUE EXISTE</b>: el objetivo del punto 4 es que esto quepa en PCs malos, y hasta hoy el
     * numero era una cuenta a mano sobre las constantes. Aqui se suman las IMAGENES REALES (cada una
     * con su ancho, alto y bytes por texel) y los arrays grandes de la CPU. Si manana entra una imagen
     * nueva sin que nadie mire, aparece en esta linea.</p>
     *
     * <p><b>LO QUE SE VE CON ESTO</b>: el campo son CINCO atlas del mismo tamano (horneado, compuesto,
     * temporal del difuminado, albedo y GI) mas el atlas de sombra. Con la caja de 20 son 5 x 131 MB =
     * 655 MB de tarjeta, y con la de 24 son 1,13 GB. Dos de esas cinco (GI y albedo) existen por
     * funciones que estan APAGADAS por defecto: la GI y el rebote fino. (x_x)</p>
     */
    private static void logMemoria() {
        long gpuCampo = bytesGpuCampo();
        long gpuSombra = bytesGpuSombra();
        long heap = bytesHeap();
        Initializer.LOGGER.info("[memoria] LUMINA caja={} ({} secciones): campo={} MB "
                        + "compuesto={} MB esquinas={} MB temporal={} MB albedo={} MB color={} MB gi={} MB "
                        + "(gi y rebote apagados por defecto: su atlas es de 1x1) "
                        + "sombra={} MB | GPU total={} MB | heap: albedoCP={} MB ({}) grilla={} MB "
                        + "emisores={} MB = {} MB",
                BOX_X, SLOTS, MB(image), MB(composite), MB(esquinas), MB(blurImage), MB(albedoImage),
                MB(albedoColorImage), MB(giImage),
                MB(shadowAtlas), MBf(gpuCampo + gpuSombra),
                MBf(SectionAlbedo.residentes()),
                SectionAlbedo.conColor() ? "4 B/muestra: la GI/rebote esta encendido" : "1 B/muestra: sin GI ni rebote",
                MBf(VoxelOccupancyBuffer.BYTES), MBf(SectionEmitters.BYTES), MBf(heap));
    }

    /**
     * [DELTA] MEMORIA (2026-12-10) <b>LA VRAM DEL CAMPO, CONTADA UNA VEZ.</b>
     *
     * <p>Antes esta cuenta vivia dentro de {@code logMemoria} y nadie mas podia leerla; ahora el
     * medidor de RAM la registra como sumidero y la linea {@code [memoria]} la reusa: UNA verdad y
     * dos lectores (landmine de los espejos del mismo numero). (o_-)</p>
     */
    public static long bytesGpuCampo() {
        return mb(image) + mb(composite) + mb(esquinas) + mb(blurImage) + mb(albedoImage)
                + mb(albedoColorImage) + mb(giImage);
    }

    /** [DELTA] MEMORIA (2026-12-10) VRAM del atlas de sombra. (o_-) */
    public static long bytesGpuSombra() {
        return mb(shadowAtlas);
    }

    /** [DELTA] MEMORIA (2026-12-10) Heap propio del campo: albedo + grilla + emisores. (o_-) */
    public static long bytesHeap() {
        return SectionAlbedo.residentes() + VoxelOccupancyBuffer.BYTES + SectionEmitters.BYTES;
    }

    /** Bytes reales de una imagen del campo (0 si no existe todavia). (o_-) */
    private static long mb(VulkanImage img) {
        if (img == null) {
            return 0L;
        }
        // [DELTA] S1 atlas disperso (2026-12-15): en una imagen dispersa lo que cuenta es lo que
        // RESIDE (pagina cero + bloques del pool), no el espacio virtual del atlas entero. (o_-)
        if (img.dispersa() != null) {
            return img.dispersa().residenteBytes();
        }
        return (long) img.width * img.height * img.formatSize;
    }

    private static String MB(VulkanImage img) {
        return MBf(mb(img));
    }

    private static String MBf(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f", bytes / (1024.0 * 1024.0));
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): crea {@code giImage} con el tamano que toca.
     *
     * @param w el ancho (1 cuando la GI esta apagada: nadie la escribe ni la lee)
     * @param h el alto
     */
    private static void crearGiImage(int w, int h) {
        giImage = VulkanImage.builder(w, h)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        // La imagen nueva nace en UNDEFINED: el primer splat la deja en GENERAL antes de bindearla
        // (una imagen NUNCA debe llegar al bind en UNDEFINED, aunque no se lea).
        giLayoutListo = false;
    }

    /**
     * [DELTA] MEMORIA (2026-12-10): EL COLOR DEL ALBEDO (RGBA8: color en rgb, marca en alfa).
     *
     * @param w el ancho (1 cuando la GI y el rebote estan apagados: nadie la escribe ni la lee)
     * @param h el alto
     */
    private static void crearAlbedoColorImage(int w, int h) {
        albedoColorImage = VulkanImage.builder(w, h)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): <b>SI ALGUIEN ENCIENDE LA GI EN CALIENTE, LA IMAGEN DE VERDAD
     * SE CREA AQUI.</b>
     *
     * <p>Con la GI apagada {@code giImage} es de 1x1 (el ahorro de 125 MB). Al encenderla, el kernel
     * escribe {@code BOX_X x BOX_Y x BOX_Z} muestras: con una imagen de 1 texel todos esos
     * {@code imageStore} caen fuera y se descartan EN SILENCIO (la landmine de "no se ve nada y no hay
     * error"). Se recrea al tamano del atlas y se loguea.</p>
     *
     * @return true si hay una imagen del tamano del atlas lista para escribir
     */
    private static boolean asegurarGiCompleta() {
        if (giImage != null && giImage.width == ATLAS_W) {
            return true;
        }
        crearGiImage(ATLAS_W, ATLAS_H_TOTAL);
        Initializer.LOGGER.info("[OrganelliumField] GI: imagen de {}x{} creada en caliente "
                + "({} MB)", ATLAS_W, ATLAS_H_TOTAL, MB(giImage));
        return true;
    }

    /**
     * [DELTA] MEMORIA (2026-12-10): <b>SI ALGUIEN ENCIENDE LA GI/REBOTE EN CALIENTE, LA IMAGEN DE
     * COLOR DEL ALBEDO SE CREA AQUI.</b>
     *
     * <p>La marca (R8) es siempre la misma y no se toca: el tinte sigue leyendo la suya. Lo que se
     * crea es la RGBA8 que leen la GI y el rebote fino, y se SIEMBRA desde la R8 en el frame
     * siguiente ({@code expandPipeline}): sin sembrarla, hasta que cada seccion se rebarrería
     * leerian "sin subir" (miles de frames). (x_x)</p>
     */
    private static void asegurarAlbedoColorCompleta() {
        if (albedoColorImage != null && albedoColorImage.width == ATLAS_W) {
            return;                     // ya esta llena
        }
        if (expandPipeline == null) {
            expandPipeline = new ComputePipeline("basic/field_expand_albedo/field_expand_albedo",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                    2 * Integer.BYTES);
        }
        crearAlbedoColorImage(ATLAS_W, ATLAS_H_TOTAL);
        expandirAlbedoPendiente = true;
        Initializer.LOGGER.info("[OrganelliumField] albedo: imagen de COLOR de {}x{} creada en "
                + "caliente ({} MB). Se siembra desde la R8 en el frame siguiente.",
                ATLAS_W, ATLAS_H_TOTAL, MB(albedoColorImage));
    }

    /**
     * [DELTA] (2026-11-19, T5) **UN SOLO CALCULO DEL `w` DEL INSTRUMENTO, Y DE AQUI BEBEN LOS DOS
     * CONSUMIDORES.**
     *
     * <p>Este ternario estaba escrito DOS veces: una en la linea del log y otra en el {@code putFloat}
     * que manda el valor a la GPU. Al anadir el modo 7 solo se toco el del log: imprimio {@code w=7}
     * mientras la GPU recibia {@code 1}, la foto salio como una escena normal y el instrumento parecio
     * no existir (landmine 158, hermana de la 151). Un numero que se calcula dos veces es una promesa
     * de que algun dia se desincronizan. (x_x)</p>
     *
     * @param enabled si el campo esta encendido (1) o apagado (0); los modos de debug mandan sobre eso
     */
    private static float wInstrumento(boolean enabled) {
        // [DELTA] R0 (2026-11-24) **EL REEMPLAZO NO ES UN MODO: ES `w = 0.5`.** La cadena de
        // instrumentos del vertex es `if (w > 7.5) else if (w > 6.5) ... else if (w > 1.5)`: TODO
        // valor por encima de 1,5 cae en un instrumento y NUNCA llega a la composicion. Se probo con
        // 9 (cayo en la cola) y con 10 (en el color) y las dos fotos eran falso color. El unico
        // valor que significa "encendido y normal" ademas de 1 es cualquier cosa en (0, 1.5].
        // 0,5 no colisiona con nada: `w <= 0` es apagado, `w > 1.5` es instrumento. (x_x)
        if (sinVanilla) {
            return 0.5f;
        }
        // [DELTA] R0: los tres terminos de la composicion. 0,25 esta en (0, 1.5] => la composicion
        // corre igual y el instrumento se aplica AL FINAL, dentro de esa rama. (o_-)
        if (terminosComp) {
            return 0.25f;
        }
        if (identidadDebug) {
            return 11;                       // camino del vertice vs fetch directo, en el mismo pixel
        }
        if (paridadDebug) {
            return 10;                       // la paridad de la seccion que lee el vertice
        }
        if (colaDebug) {
            return 8;                        // el instrumento de la COLA (T9)
        }
        if (colorDebug) {
            return 7;
        }
        if (bricksDebug) {
            return 6;
        }
        if (terminosDebug) {
            return 5;
        }
        if (nivelDebug) {
            return 4;
        }
        if (shadowDebug) {
            return 3;
        }
        if (debug) {
            return 2;
        }
        return enabled ? 1 : 0;
    }

    /**
     * [DELTA] P2 (2026-10-20): EL COMPOSITO (la imagen que lee el vertex: el campo horneado + la luz
     * dinamica). El campo horneado (A) lo expone {@link #image()} (lo usa la sonda).
     */
    public static VulkanImage composite() {
        return composite;
    }

    /**
     * [DELTA] (2026-11-17) TRUE cuando se han horneado al menos SLOTS secciones desde la ultima marca
     * completa: el atlas no tiene restos de otro sitio y el campo se puede muestrear. Mientras sea false,
     * `u_OrgField.w = 0` y los shaders usan la luz de vanilla (ver `setOrigin`). (o_-)
     */
    public static boolean campoListo() {
        return bakesDesdeMundo >= SLOTS;
    }

    /**
     * [DELTA] (2026-11-17, noche 8) **"EL ATLAS TIENE DATO DE AQUI", QUE NO ES LO MISMO QUE "SE HORNEO
     * 256 VECES".**
     *
     * <p>{@link #campoListo()} cuenta HORNEADOS y se resetea cada vez que la caja se mueve, asi que en
     * una carga real se estanca (medido: 217 de 256) y un gate que lo espere no se abre NUNCA. Este
     * predicado responde la pregunta que de verdad importa para verificar: los 256 slots del anillo
     * tienen dato y NINGUNO es de otra seccion (`staleSections`).</p>
     *
     * <p>No promete que el dato sea el de este instante (una seccion puede llevar 3 s sin rehornearse
     * y seguir siendo suya): promete que no es de otro sitio, que es lo que hunde una comparacion
     * byte a byte. (-_-)</p>
     */
    public static boolean atlasCompleto() {
        return tilesValidos() >= SLOTS && staleSections() <= 0;
    }

    /** El MappedBuffer del origen. Lo resuelve `Uniforms` por NOMBRE al construir el pipeline. */
    public static MappedBuffer org() {
        return ORG;
    }

    /**
     * [DELTA] F0 (2026-10-19): el MappedBuffer de la origen de la caja en SECCIONES DE MUNDO. Lo
     * resuelve `Uniforms` por NOMBRE (`u_OrgFieldSec`) al construir el pipeline.
     */
    public static MappedBuffer orgSec() {
        return ORG_SEC;
    }

    /**
     * [DELTA] LUMINA (2026-11-30): el flag de los taps, REDONDEADO a los valores que el shader
     * entiende (8, 4 o 1). Un 6 del archivo dejaria el muestreo "casi" en 4 sin decir cual, y el log
     * publicaria un numero que no es el que corre. (o_-)
     */
    private static int normalizaTaps(int v) {
        if (v <= 2) {
            return 1;
        }
        return v <= 6 ? 4 : 8;
    }

    /**
     * [DELTA] LUMINA (2026-11-30): cuantos taps lee el vertice del terreno, como `vec4` (x = taps;
     * yzw libres). `Uniforms` lo resuelve por NOMBRE (`u_OrgTaps`) al construir el pipeline.
     *
     * <p>Va como `vec4` y no como `float` porque std140 redondea el bloque a multiplo de 16: un
     * `float` suelto dejaria el bloque DECLARADO en 160 B con el buffer de Java en 148 (dos tamanos
     * para el mismo bloque). (o_-)</p>
     */
    public static MappedBuffer tapsBuf() {
        return TAPS_BUF;
    }

    /**
     * Publica el origen de la caja (en BLOQUES, relativo a la camara) + el flag de habilitado.
     *
     * <p>La conversion a relativo-a-camara se hace ACA y no en el shader porque {@code worldPos} del
     * fragment ya es relativo a la camara: restar el origen de mundo en la CPU es una resta por frame, y
     * hacerlo en el shader exigiria pasar tambien la posicion de la camara (mismo criterio que
     * {@link VoxelOccupancyTexture#setOrigin}).
     */
    public static void setOrigin(double originBlockX, double originBlockY, double originBlockZ,
                                 double camX, double camY, double camZ, boolean enabled) {
        // OJO: `MappedBuffer.putFloat(idx, f)` toma `idx` como OFFSET EN BYTES (hace
        // `UNSAFE.putFloat(ptr + idx, f)`), NO como indice de float. Con 0/1/2/3 las escrituras 2..4
        // quedan DESALINEADAS y se pisan entre si => el vec4 queda con basura.
        //
        // MEDIDO (2026-10-19, costo 3 corridas): este era el bug que dejaba el CAMPO INVISIBLE y las
        // SOMBRAS DEL DDA apagadas -- el origen llegaba como denormales (1.42e-38) => `local` caia
        // fuera de la caja => `orgField` devolvia 0 SIEMPRE y `orgSolid` devolvia false SIEMPRE ("sin
        // dato = no ocluye"). El sintoma era "no hay luz" y "no hay sombras", los DOS sin ningun error.
        // Y el log lo tapaba: la unica pista estaba en el VALOR (que nadie miraba) porque el formato
        // del log se veia perfecto. => Todo `putFloat` de un vec4 en este arbol va 0, 4, 8, 12.
        ORG.putFloat(0, (float) (originBlockX - camX));
        ORG.putFloat(4, (float) (originBlockY - camY));
        ORG.putFloat(8, (float) (originBlockZ - camZ));
        // w: 0 = sin dato, 1 = normal, 2 = MODO DEBUG (el fragment pinta el campo crudo). Ver DEBUG.
        // [DELTA] P8-bis (2026-10-21): EL MODO DEBUG DE LA SOMBRA (w = 3) es un instrumento
        // APARTE del debug del campo (w = 2): pinta la MASCARA de sombra (1 = sin sombra; 0,35 = en
        // la sombra) => se ve DIRECTO donde esta la silueta proyectada, sin el ruido de la luz.
        // LO ENCONTRO EL BUG DE "la sombra es un punto" (medido el 2026-10-21: con el modo debug
        // del campo la sombra no se distingue; con la mascara se ve que la sombra se queda PEGADA al
        // mob => las cajas del modelo estan mal colocadas).
        // OJO: es un INSTRUMENTO (default OFF) => avisa al General antes de usarlo en una corrida
        // de juego (no baja el FPS: solo cambia lo que se pinta).
        // [DELTA] (2026-11-17, noche 7) **FUERA EL GATE GLOBAL: LA AUTORIDAD ES POR MUESTRA, NO POR ATLAS.**
        //
        // El defecto original ("el parche solo aparece en un primer iniciado") era real, pero la respuesta
        // -esperar a tener las 256 secciones horneadas- metia un retardo de SEGUNDOS al color de la luz en
        // cada carga de mundo ("al iniciar tardo en colorear las luces"). Y la causa del parche no era el
        // horneado: era el CACHE DE DISCO, que subia tiles de otra sesion con su alfa (su autoridad)
        // intacto. Arreglado en el origen (`uploadCached` ahora sube el cache con alfa 0: el cache puede
        // TEÑIR, nunca mandar), el atlas vacio ya dice la verdad por si solo: una muestra sin hornear
        // tiene alfa 0 => cobertura 0 => manda vanilla. Asi el campo entra SECCION A SECCION, empezando
        // por la del jugador (el barrido va del centro hacia fuera), en el primer frame en que se hornea.
        // 4 = los CRUDOS de LUMINA 2.0 (alfa = nivel, rgb = brillo, azul = nivel de `Position.a`).
        // 5 = los TERMINOS, 6 = la cobertura de bricks, 7 = el COLOR (autoridad / tono / propio).
        //
        // [DELTA] (2026-11-19) **EL `w` SE CALCULA EN UN SOLO SITIO (`wInstrumento`).**
        //
        // Estaba escrito dos veces y al anadir el 7 solo se toco el del log: imprimio `=> w=7` mientras
        // la GPU recibia `1`, y la captura salio como una escena normal (landmine 158). Ahora el log y
        // este uniform llaman a la MISMA funcion, asi que no pueden desincronizarse. (o_-)
        ORG.putFloat(12, wInstrumento(enabled));
        // [DELTA] F0 (2026-10-19): la MISMA origen, en SECCIONES DE MUNDO (exacta). Es lo que usa el
        // shader para calcular el ANILLO del atlas. Los offsets van en BYTES (0, 4, 8, 12): el mismo
        // bug medido que arriba (el `putFloat` toma el offset en bytes, no el indice de float).
        int secX = VoxelOccupancyBuffer.originSx();
        int secY = VoxelOccupancyBuffer.originSy();
        int secZ = VoxelOccupancyBuffer.originSz();
        ORG_SEC.putFloat(0, secX == Integer.MIN_VALUE ? 0.0f : (float) secX);
        ORG_SEC.putFloat(4, secY == Integer.MIN_VALUE ? 0.0f : (float) secY);
        ORG_SEC.putFloat(8, secZ == Integer.MIN_VALUE ? 0.0f : (float) secZ);
        // [DELTA] P8-ter (2026-10-21): EL .w = EL LATTICE DE LA SOMBRA (los sub-bloques por bloque).
        // El .w no lo usaba nadie (era un 0 de relleno) => es el sitio gratis para que el VERTEX
        // sepa el nivel del atlas de sombra que lee (`organellium_shadow.glsl`).
        // OJO: el valor es el MISMO para el UBO del vertex y el del fragment (los dos resuelven el
        // nombre `u_OrgFieldSec` contra este buffer) => los dos lados o ninguno.
        ORG_SEC.putFloat(12, (float) SHADOW_LATTICE);
        if (originLogs < 30) {
            // Se loguea cuando CAMBIA la CAJA (en secciones de mundo), no cuando cambia el valor
            // relativo a la camara: ese cambia en CADA frame en que la camara se mueve (=> 30 lineas
            // de ruido en el log, que es justo el log que hay que leer). Lo que importa es "la caja
            // se movio a tales secciones" (el evento), no "la camara se movio un bloque".
            int qx = secX;
            int qy = secY;
            int qz = secZ;
            if (qx != lastLoggedX || qy != lastLoggedY || qz != lastLoggedZ) {
                originLogs++;
                lastLoggedX = qx;
                lastLoggedY = qy;
                lastLoggedZ = qz;
                Initializer.LOGGER.info("[OrganelliumField] u_OrgField = ({}, {}, {}) w={} "
                                + "(caja en secciones ({}, {}, {}); origen de mundo ({}, {}, {}) "
                                + "menos camara ({}, {}, {})) taps={}",
                        ORG.getFloat(0), ORG.getFloat(4), ORG.getFloat(8), ORG.getFloat(12),
                        qx, qy, qz, originBlockX, originBlockY, originBlockZ, camX, camY, camZ, TAPS);
            }
        }
    }

    private static boolean ensurePipeline() {
        if (bakePipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        // [DELTA] LUMINA PERF (2026-12-02): la caja al compilador, idempotente. El cliente ya lo hizo
        // antes de nacer el renderer; aqui se repite por si este camino se usa desde otro sitio (un
        // test de integracion, un reload). Dos llamadas con el mismo valor no cuestan nada. (o_-)
        net.vulkanmod.vulkan.shader.SPIRVUtils.setOrgDefines(VoxelOccupancyBuffer.definesDeCaja());
        // [DELTA] S4 (2026-11-20): AQUI HABIA `if (SLOTS != 256) throw ...` porque el shader llevaba
        // `const uint SLOTS = 256u` escrito a mano y con la caja grande habria escrito fuera de rango.
        // MEDIDO: con la caja a 16x4x16 eso fue exactamente lo que paso -"el horneado fallo:
        // SLOTS=1024 pero field_bake.csh hardcodea 256"- y el campo se quedo VACIO toda la corrida
        // (la foto salio con vanilla y nada mas, y por eso la redondez no se movio).
        // Ahora el include lo DERIVA (`SLOTS = uint(BOX_X*BOX_Y*BOX_Z)`), asi que la discrepancia es
        // imposible por construccion y la puerta vive en `SinEscaleraTest` (texto), no en un throw que
        // hay que acordarse de editar cada vez que cambia la caja. (o_-)
        // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL HORNEADO LEE EL ALBEDO (binding 2) para TIRAR
        // el color a traves del cristal. Es el MISMO albedo que sube `SectionAlbedo` y que ya lee el
        // rebote fino: no hay imagen nueva, hay un descriptor mas.
        bakePipeline = new ComputePipeline("basic/field_bake/field_bake",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        // [DELTA] S5-V34 (2026-11-24): el horneado ya NO bindea la validez
                        // (era el 6o tipo). El shader no la declara y el sello de Java manda. (x_x)
                }, PUSH_SIZE);
        // [DELTA] P2 (2026-10-20): EL SPLAT (la luz dinamica al mismo volumen). Los mismos 4 tipos:
        // A (se lee), B (se escribe), las fuentes (SSBO) y la ocupacion (SSBO).
        splatPipeline = new ComputePipeline("basic/field_splat/field_splat",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        // [DELTA] P5: la mascara de tiles validos (binding 5 del shader).
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        // [DELTA] P7.4 (2026-10-20): EL REBOTE (binding 6 del shader).
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        // [DELTA] F15 (2026-11-17, noche 9): EL ALBEDO (binding 7 del shader).
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        // [DELTA] P6-bis (2026-11-18): LA GI (binding 8 del shader).
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        // [DELTA] S5-V (2026-11-23): la validez (binding 9 del shader). (o_-)
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        // [DELTA] LUMINA PERF (2026-12-02): LA MASCARA DE TILES SUCIOS (binding 10).
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        // [DELTA] MEMORIA (2026-12-10): EL ALBEDO DE COLOR (binding 11), el que lee
                        // el rebote fino. La marca (binding 7) es R8 y la lee el tinte.
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                SPLAT_PUSH_SIZE);
        // [DELTA] LUMINA 2.0 P6-bis (2026-11-18): EL KERNEL DE LA GI. 4 imagenes (compuesto, horneado,
        // albedo, gi) + la mascara de tiles validos.
        giPipeline = new ComputePipeline("basic/field_gi/field_gi",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                GI_PUSH_SIZE);
        // [DELTA] (2026-11-14) EL DIFUMINADO DEL COMPOSITO: 2 imagenes (src y dst) + la mascara de
        // tiles sucios (binding 2, SSBO desde LUMINA PERF 2026-12-02) y 2 uints de push (8 B).
        blurPipeline = new ComputePipeline("basic/field_blur/field_blur",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                BLUR_PUSH_SIZE);
        // [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS: 1 imagen de lectura (el composito)
        // + 1 de escritura (esquinas) + la lista de tiles a recalcular. (o_-)
        if (ESQUINAS) {
            cornerPipeline = new ComputePipeline("basic/field_corner/field_corner",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    CORNER_PUSH_SIZE);
            if (cornerListBuffer == null) {
                cornerListBuffer = new StorageBuffer(CORNER_BUDGET * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
        }
        // [DELTA] P1 LUMINA-P (2026-11-17, noche 12): LA REDUCCION. Dos storage images (el nivel N y
        // el N+1) y 16 B de push. Sin SSBO: la reduccion no necesita ni mundo ni emisores, solo el
        // atlas que ya esta en GPU.
        if (team.visceral.organellium.glue.config.LuminaConfig.piramideEnabled()) {
            reducePipeline = new ComputePipeline("basic/field_reduce/field_reduce",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                    REDUCE_PUSH_SIZE);
        }
        // [DELTA] P8-bis (2026-10-21): el binding 7 (la sombra) YA NO esta en el splat: la sombra la
        // aplica el VERTEX del terreno (a resolucion de bloque). OJO: los computes declaran su lista
        // de descriptores A MANO (el `ComputePipeline` los recibe por parametro) => los tres sitios
        // tienen que coincidir: el GLSL (los bindings), esta lista y el `bindResources`. Si esta
        // lista tiene un descriptor de mas, el `bindResources` tira "Expected 8 resources, got 7".
        // [DELTA] P4 (2026-10-20): LA SUBIDA (una seccion del cache al atlas) y el READBACK
        // (el atlas a la CPU, para poder guardarlo). Los dos son computes de una imagen + un buffer.
        uploadPipeline = new ComputePipeline("basic/field_upload/field_upload",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                UPLOAD_PUSH_SIZE);
        readbackPipeline = new ComputePipeline("basic/field_readback/field_readback",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                8 * Integer.BYTES);
        // [DELTA] MEMORIA (2026-12-10): el gemelo para la MARCA (R8). Una storage image `readonly`
        // EXIGE calificador de formato fijo, y el campo (RGBA8) y la marca (R8) no lo comparten.
        readbackMarcaPipeline = new ComputePipeline(
                "basic/field_readback_marca/field_readback_marca",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                8 * Integer.BYTES);
        // [DELTA] S5-L128: el readback POR SECCION (cache): imagen + buffer de salida + lista de slots.
        readbackSeccionesPipeline = new ComputePipeline(
                "basic/field_readback_secciones/field_readback_secciones",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                7 * Integer.BYTES);
        // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES. Cuatro recursos: el atlas (se escribe),
        // las entidades (SSBO), los emisores (SSBO) y la ocupacion (SSBO, para la oclusion del emisor
        // dominante).
        shadowPipeline = new ComputePipeline("basic/field_shadow/field_shadow",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                SHADOW_PUSH_SIZE);
        // [DELTA] S4-bis (2026-11-20): LA MASCARA DE TILES VALIDOS NACE AQUI, NO EN LA SUBIDA.
        // MEDIDO: se creaba dentro de `uploadBakedMask`, y si esa subida lanzaba (un staging de 32 B
        // con una mascara de 1.024 bits => `BufferOverflowException`) el buffer se quedaba null y
        // `splat` reventaba con un NPE EN CADA FRAME: el composito no se recompuso nunca (la foto salio
        // con vanilla y `splats=0`). Crearlo con el resto de pipelines quita esa dependencia de orden.
        if (bakedMaskBuffer == null) {
            bakedMaskBuffer = new StorageBuffer(MASK_INTS * Integer.BYTES,
                    net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
        }
        // [DELTA] LUMINA PERF (2026-12-03): los NUEVE computes del campo acaban de pedir su SPIR-V.
        // Esta linea dice si salieron de la cache o si se compilaron: es la unica forma de saber que
        // el GLSL que se edito es el que corre (landmine de las 13:46: `compilados=0` con los
        // shaders editados). (o_-)
        net.vulkanmod.vulkan.shader.SPIRVUtils.logResumenEspirv();
        // [DELTA] LUMINA PERF (2026-12-21): el anillo del readback se crea aqui, no en la primera
        // lectura del cache (que es cuando llegaba el pico de ~6 ms en `guardar`). (o_-)
        prepararReadback();
        return true;
    }

    /**
     * [DELTA] P3-fix (2026-10-20): SUBE LA MASCARA DE TILES VALIDOS (un bit por slot del anillo).
     *
     * <p>Va ANTES de que el far tier lea el atlas: si no, el compute leeria la mascara del frame
     * anterior (un frame de luz de mas, no es grave) pero, peor, si el buffer no existiera el far tier
     * no tendria que leer.
     */
    private static void uploadBakedMask(VkCommandBuffer cb) {
        try (MemoryStack stack = stackPush()) {
            for (int i = 0; i < BAKED_MASK.length; i++) {
                BAKED_MASK[i] = 0;
            }
            synchronized (DIRTY_LOCK) {
                for (int i = 0; i < SLOTS; i++) {
                    if (BAKED[i]) {
                        BAKED_MASK[i >> 5] |= (1 << (i & 31));
                    }
                }
            }
            BAKED_STAGING.clear();
            // [DELTA] P4-fix (2026-10-20): PUT RELATIVO, NO ABSOLUTO. Este es el bug que hacia que
            // NO HUBIERA LUZ DE LOS BLOQUES: con `putInt(indice, valor)` la POSICION no avanza => el
            // `flip()` dejaba `remaining = 0` => `recordCopyCmd` copiaba 0 BYTES => la mascara
            // llegaba toda a CERO en la GPU => el composito veia "ningun tile es valido" => BORRABA
            // la luz horneada (la dinamica no depende de la mascara => ahi si se veia).
            // Con `putInt(valor)` la posicion avanza y el flip deja los 32 bytes.
            for (int i = 0; i < BAKED_MASK.length; i++) {
                BAKED_STAGING.putInt(BAKED_MASK[i]);
            }
            BAKED_STAGING.flip();
            // [DELTA] P4-fix (2026-10-20): TELEMETRIA. Si la mascara no llega a la GPU, el composito
            // BORRA la luz de los bloques (el sintoma: "no hay luz en absoluto"). Esta linea dice cuantos
            // tiles son validos => desde el log se ve si el numero es sensato (0 = la mascara no llega).
            int validos = 0;
            for (int i = 0; i < BAKED_MASK.length; i++) {
                validos += Integer.bitCount(BAKED_MASK[i]);
            }
            if (validos != lastValidosLog) {
                lastValidosLog = validos;
                // [DELTA] P4-fix: rate-limit (el numero cambia cada frame => el log se llenaba).
                long now = System.nanoTime();
                if (now - lastValidosLogNs > 2_000_000_000L) {
                    lastValidosLogNs = now;
                    Initializer.LOGGER.info("[OrganelliumField] mascara de tiles: {}/{} validos",
                            validos, SLOTS);
                }
            }
            if (bakedMaskBuffer == null) {
                bakedMaskBuffer = new StorageBuffer(MASK_INTS * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            bakedMaskBuffer.reset();
            bakedMaskBuffer.recordCopyCmd(BAKED_STAGING);
            // La barrera de la subida (TRANSFERENCIA -> COMPUTE). Sin ella la GPU lee ceros => el far
            // tier creeria que NINGUN tile es valido => no transportaria luz (y el cache tampoco).
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(inBarrier.get(0), bakedMaskBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la subida de la mascara de tiles", t);
        }
    }

    /** El buffer de la mascara (lo lee el far tier). */
    static StorageBuffer bakedMaskBuffer() {
        return bakedMaskBuffer;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): SUBE LA MASCARA DE TILES SUCIOS AL BUFFER (binding 10 del splat,
     * binding 2 del blur).
     *
     * <p><b>POR QUE UN BUFFER Y NO EL PUSH</b>: ver el comentario de {@link #dirtyMaskBuffer}. La
     * barrera TRANSFERENCIA -> COMPUTE es la misma que la de {@code uploadBakedMask}: sin ella la GPU
     * puede leer la mascara del frame anterior y recomponer tiles que no tocaban (la luz se difumina
     * sobre si misma). (o_-)</p>
     */
    private static void subirMascaraSucia(VkCommandBuffer cb) {
        try {
            DIRTY_STAGING.clear();
            for (int i = 0; i < SPLAT_MASK.length; i++) {
                DIRTY_STAGING.putInt(SPLAT_MASK[i]);
            }
            DIRTY_STAGING.flip();
            // [DELTA] LUMINA PERF (2026-12-02): LA LISTA COMPACTA, de la MISMA mascara y en la MISMA
            // pasada. Se recorre tres veces (una por palabra) solo cuando hay bits: en regimen son 250
            // enteros, o sea nada. El orden es el de los slots, que es estable entre frames.
            LISTA_STAGING.clear();
            int n = 0;
            for (int w = 0; w < SPLAT_MASK.length; w++) {
                int bits = SPLAT_MASK[w];
                while (bits != 0) {
                    int b = Integer.numberOfTrailingZeros(bits);
                    LISTA_STAGING.putInt((w << 5) + b);
                    bits &= bits - 1;
                    n++;
                }
            }
            listaSuciosCount = Math.min(n, VoxelOccupancyBuffer.SLOTS);
            LISTA_STAGING.flip();
            if (dirtyMaskBuffer == null) {
                dirtyMaskBuffer = new StorageBuffer(MASK_INTS * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            dirtyMaskBuffer.reset();
            dirtyMaskBuffer.recordCopyCmd(DIRTY_STAGING);
            if (dirtyListBuffer == null) {
                dirtyListBuffer = new StorageBuffer(VoxelOccupancyBuffer.SLOTS * Integer.BYTES,
                        net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
            }
            dirtyListBuffer.reset();
            dirtyListBuffer.recordCopyCmd(LISTA_STAGING);
            try (MemoryStack stack = stackPush()) {
                VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
                fillBarrier(inBarrier.get(0), dirtyMaskBuffer.getId(), 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                fillBarrier(inBarrier.get(1), dirtyListBuffer.getId(), 0L, VK_WHOLE_SIZE,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);
            }
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la subida de la mascara de tiles sucios", t);
        }
    }

    /**
     * [DELTA] P3-fix (2026-10-20): TELEMETRIA de la mascara. `tilesValidos` = cuantos de los 256
     * tiles del anillo tienen dato hornedeado (o sea, el far tier puede usarlos). Si esto es 0, el far
     * tier no transporta nada; si es 256, todo vale.
     */
    static int tilesValidos() {
        int n = 0;
        synchronized (DIRTY_LOCK) {
            for (int i = 0; i < SLOTS; i++) {
                if (BAKED[i]) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * [DELTA] P7-fix (2026-10-20): CUANTAS SECCIONES DE LA CAJA TIENEN EL TILE INVALIDO.
     *
     * <p>El composito BORRA el tile invalido => esas zonas se ven SIN LUZ DE BLOQUES. Es el numero
     * que explica "la luz desaparece": si es grande, hay zonas apagadas.
     */
    static int invalidosEnCaja() {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return 0;
        }
        int n = 0;
        synchronized (DIRTY_LOCK) {
            for (int bx = 0; bx < BOX_X; bx++) {
                for (int by = 0; by < BOX_Y; by++) {
                    for (int bz = 0; bz < BOX_Z; bz++) {
                        if (!BAKED[VoxelOccupancyBuffer.ringSlot(ox + bx, oy + by, oz + bz)]) {
                            n++;
                        }
                    }
                }
            }
        }
        return n;
    }

    /**
     * [DELTA] P7-fix (2026-10-20): LAS SECCIONES "HUERFANAS" = con el tile invalido y NADIE las va a
     * hornear (no estan en la cola y no estan sucias).
     *
     * <p>Este numero DEBE SER 0: si no lo es, hay zonas que quedaron apagadas PARA SIEMPRE (el
     * "la luz desaparece y no vuelve" del General). Es el instrumento que demuestra el arreglo.</p>
     *
     * <p>[DELTA] LUMINA PERF (2026-12-03): **solo cuenta las que el jugador PUEDE VER.** Desde que
     * el horneado se omite a proposito por estar fuera del frustum (ver `valeHornearAhora`), hay
     * secciones "sin hornear y sin cola" que son CORRECTAS: las devuelve el rescate cuando las
     * miras. Contarlas aqui convertiria el gate en ruido. Las que no se ven se cuentan aparte en
     * {@link #diagnosticoHuerfanos()}[1] como `fueraVista`. (o_-)</p>
     */
    static int huerfanos() {
        return diagnosticoHuerfanos()[0];
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): las dos mitades del contador, en UNA pasada.
     *
     * @return {huerfanas VISIBLES (debe ser 0), sin hornear omitidas por estar fuera de la vista
     *         (correctas: el barrido de rescate las devuelve al girar)} (o_-)
     */
    static int[] diagnosticoHuerfanos() {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return new int[]{0, 0};
        }
        int visibles = 0;
        int fuera = 0;
        synchronized (DIRTY_LOCK) {
            for (int bx = 0; bx < BOX_X; bx++) {
                for (int by = 0; by < BOX_Y; by++) {
                    for (int bz = 0; bz < BOX_Z; bz++) {
                        int wx = ox + bx;
                        int wy = oy + by;
                        int wz = oz + bz;
                        int slot = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                        if (BAKED[slot] || DIRTY[slot] || enCola(wx, wy, wz)) {
                            continue;
                        }
                        if (valeHornearAhora(wx, wy, wz)) {
                            visibles++;
                        } else {
                            fuera++;
                        }
                    }
                }
            }
        }
        return new int[]{visibles, fuera};
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03) **UNA SECCION CON DATO Y SIN HORNEAR NO PUEDE QUEDARSE ASI.**
     *
     * <p>MEDIDO en la partida del General (sesion de las 14:10, `run-client.log`):</p>
     *
     * <pre>estado: listo=6653 sinGrilla=400 sinHornear=947 de 8000
     * apagados=957 huerfanos=957   pendientes=0</pre>
     *
     * <p>947 secciones con rejilla y emisores, SIN hornear, y **la cola vacia**: nadie las iba a
     * hornear. El composito entrega vanilla donde el tile no vale, asi que ~12 % de la caja era
     * vanilla y las luces "aparecian en una cola lentisima" (solo las que un cambio de bloque
     * volvia a encolar). Es el defecto que el propio contador denuncia en su javadoc:
     * <b>`huerfanos` DEBE SER 0</b>.</p>
     *
     * <p>En vez de cazar el camino exacto que pierde la seccion (hay cuatro: la capa que entra, el
     * `sinGrillaBake`, el reintento de emisores y el coalescer), el campo se revisa a si mismo:
     * barrido round-robin de 1.024 slots por frame, y lo que este en `SIN_HORNEAR` se devuelve a la
     * cola. Solo ese estado: las `sinGrilla` NO se encolan (se caerian otra vez en el mismo frame y
     * se comerian el presupuesto), y las diferidas se respetan. Coste: leer 1.024 bits, una vez por
     * frame. (o_-)</p>
     */
    private static void rescatarHuerfanos() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        synchronized (DIRTY_LOCK) {
            if (queueCount >= QUEUE_MAX - RESCATE_MAX) {
                return;                   // la cola ya tiene trabajo: no se añade mas presion
            }
            int fin = Math.min(SLOTS, rescateCursor + RESCATE_BARRIDO);
            int devueltas = 0;
            int s = rescateCursor;
            for (; s < fin; s++) {
                if (BAKED[s] || DIRTY[s]) {
                    continue;
                }
                // El slot -> la posicion dentro de la caja, el MISMO convenio que `writeSlot`. (o_-)
                int bx = s % BOX_X;
                int rest = s / BOX_X;
                int bz = rest % BOX_Z;
                int by = rest / BOX_Z;
                int wx = ox + bx;
                int wy = oy + by;
                int wz = oz + bz;
                if (EstadoSeccion.estado(s, wx, wy, wz) != EstadoSeccion.SIN_HORNEAR) {
                    continue;             // sin grilla, sin emisores o ya lista: no toca
                }
                if (DEFERRED_MARCA[s]) {
                    continue;             // detras de la camara: se respeta el diferido
                }
                // [DELTA] LUMINA PERF (2026-12-03): y SOLO si el jugador PUEDE verla. Lo que quedo
                // sin hornear por estar fuera del frustum entra aqui en cuanto giras la camara, que
                // es exactamente el momento en que hace falta. (o_-)
                if (!valeHornearAhora(wx, wy, wz)) {
                    continue;
                }
                DIRTY[s] = true;
                QUEUE[queueCount * 3] = wx;
                QUEUE[queueCount * 3 + 1] = wy;
                QUEUE[queueCount * 3 + 2] = wz;
                queueCount++;
                rescatadas++;
                if (++devueltas >= RESCATE_MAX) {
                    s++;
                    break;
                }
            }
            rescateCursor = (s >= SLOTS) ? 0 : s;
        }
    }

    /** Cuantas secciones devuelve el rescate a la cola por frame (cuarto del ritmo estable). */
    private static final int RESCATE_MAX = 16;
    /** Cuantos slots mira el rescate por frame (8.000 / 1.024 = una vuelta cada 8 frames). */
    private static final int RESCATE_BARRIDO = 1024;
    /** Cursor del barrido de rescate (round-robin; no se reinicia al mover la caja). */
    private static int rescateCursor;
    /** Secciones que el rescate devolvio a la cola (telemetria: si crece, habia huerfanas). */
    private static long rescatadas;

    private static void bake(VkCommandBuffer cb, int range) {
        // [DELTA] S5-V38 (2026-11-24): el sello del frame. Una seccion que espera al registro de
        // emisores se cuenta UNA vez por frame (`esperaFrame`), no una vez por vuelta del bucle. (x_x)
        bakeStamp++;
        // [DELTA] P7-fix (2026-10-20): la lista de REINTENTO entra en la cola antes de hornear (si
        // quedo una seccion afuera porque la cola estaba llena, ahora tiene su turno).
        drainOverflow();
        // [DELTA] LUMINA PERF (2026-12-03): y las que se quedaron SIN cola, tambien (ver el javadoc).
        rescatarHuerfanos();
        if (pending() == 0) {
            bakesSkippedFrames++;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // [DELTA] C2-fix (2026-10-19): LA IMAGEN VUELVE A GENERAL ANTES DE ESCRIBIRLA.
            //
            // MEDIDO (costo 2 corridas, y es el ultimo eslabon del "el campo no se ve"): el vendor
            // transiciona la imagen a SHADER_READ_ONLY_OPTIMAL al BINDEARLA como sampler
            // (`Pipeline.DescriptorSets.needsUpdate` -> `image.readOnlyLayout()`). Un `imageStore`
            // sobre una imagen en ese layout es INVALIDO: la escritura se DESCARTA EN SILENCIO y el
            // campo queda CONGELADO en el estado de los primeros frames (antes de que existiera
            // ninguna antorcha de la escena) => pantalla negra, cero errores, y la sonda OK (porque
            // compara el contenido viejo contra la referencia vieja).
            // El ciclo correcto es GENERAL (compute escribe) <-> SHADER_READ_ONLY (fragment lee), y el
            // `currentLayout` del vendor se mantiene en sincronia porque `transitionLayout` lo asigna.
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    image.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            // [DELTA] P2 (2026-10-20): EL COMPOSITO (B) tambien va a GENERAL (lo escribe este compute
            // y despues el splat). El layout lo lleva el vendor cuando lo bindea como sampler.
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    composite.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            layoutReady = true;

            // [DELTA] C1c: LA BARRERA QUE L1 YA PAGO. Los DOS SSBO (emisores + grilla de ocupacion) se
            // suben por TRANSFERENCIA (vkCmdCopyBuffer) y este compute los LEE. Sin barrera, la GPU lee
            // CEROS: no es un detalle de rendimiento, es requisito de Vulkan, y su ausencia se ve como
            // "no hay luz" o "no hay sombras", nunca como error (medido en L1: gpu=(sum=0,...) con el
            // dato a un memcpy de distancia).
            StorageBuffer emitterBuffer = SectionEmitters.buffer();
            StorageBuffer occupancyBuffer = VoxelOccupancyBuffer.buffer();
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(3, stack);
            fillBarrier(inBarrier.get(0), emitterBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(inBarrier.get(1), occupancyBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            // [DELTA] S5-V (2026-11-23): la mascara de validez (binding 5 del shader) decide que slots
            // de emisores son de SU seccion. Sin la barrera se leeria la duda del frame anterior. (o_-)
            fillBarrier(inBarrier.get(2), ValidezSlots.buffer().getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            bakePipeline.bind(cb);
            // [DELTA] 2026-10-19: PRESUPUESTO ADAPTATIVO. Cuando hay muchas secciones sucias (la
            // tormenta del primer arranque o un cambio de alcance) el presupuesto se sube a 2x: el
            // trabajo TOTAL es el mismo (solo se reparte en menos frames), asi que el costo promedio no
            // sube.
            int budget = BAKES_PER_FRAME;
            // [DELTA] S5-C1 (2026-11-23): LA RAFAGA LA PIDE LA CAJA, NO CUALQUIER COLA. Antes
            // `pending() > 32` metia 128 dispatches por frame igual para un movimiento de caja que
            // para una colada de lava con incendio (el tiron). Ahora `rafagaRestante` solo lo llena
            // `markDirtyOnBoxMove`; una cola de mundo se drena a `BAKE_MAX_ESTABLE`. (⌒‿⌒)
            budget = presupuestoDeFrame(pending(), rafagaRestante, BAKES_PER_FRAME, BAKE_MAX,
                    BAKE_MAX_ESTABLE, BAKE_MAX_COLA);
            // [DELTA] LUMINA PERF (2026-12-02): y el tope de la TARJETA, que es el que manda con
            // fuego denso (8 secciones = 65 ms medidos; ver `BAKE_GPU_MS`). (x_x)
            budget = ajustarPorTarjeta(budget);
            // [DELTA] S5-C3 (2026-11-23): con MUCHAS luces la cola no se vacia con 2 ms; la
            // histeresis sube el techo mientras la cola siga alta y lo devuelve cuando se calma.
            bakeMsActual = ajustarPresupuesto(bakeMsActual, pending(), BAKE_BUDGET_MS,
                    BAKE_BUDGET_MAX_MS);
            // [DELTA] P4-fix (2026-10-20): CON LA CAJA EN MOVIMIENTO (volando) el presupuesto sube
            // mas: la cola se LLENA de secciones que entran (96-192 por movimiento) y mientras no se
            // horneen, su tile es oscuro => se ve un parche que aparece y desaparece (el reporte del
            // General: "en ciertas posiciones da pura sombra, pero justo despues da luz"). El trabajo
            // TOTAL es el mismo (solo se reparte en menos frames) => el costo promedio no sube.
            //
            // [DELTA] L2-P9 (2026-11-18): el numero ya NO se sube a ojo. La rafaga de la caja sigue
            // teniendo su techo (BAKE_MAX), pero quien manda es el RELOJ: `bakeBudgetMs`. Ver arriba.
            // [DELTA] P7-fix (2026-10-20): LA RAFAJA (el movimiento de caja se hornea ENTERO).
            //
            // POR QUE: cuando la caja se mueve, la capa que ENTRA tiene el tile de otra seccion =>
            // su mascara se apaga (hasta que se re-hornea) => el composito la deja NEGRA. Con 8
            // secciones por frame, esa capa (64-128) tardaba 8-16 frames en volver => con el juego
            // a 5-20 fps eran de medio segundo a 3 segundos de PARCHE NEGRO alrededor del jugador =>
            // el "parpadeo lento de oscuridad a luz total" del General.
            //
            // ACA NO HAY NINGUN HUECO: la mascara se sube DESPUES del horneado (en el mismo frame)
            // => si la capa que entra se hornea en este frame, la mascara sale completa => el
            // jugador NO VE NADA (ni un frame de negro).
            //
            // EL TOPE (128) ES POR EL COSTO: 128 dispatches = 65.536 muestras con march en un
            // frame. Es un pico de GPU de unos pocos ms, UNA vez por movimiento de caja (no cada
            // frame). Lo que NO entra en la rafaja (la cascada de los vecinos) se drena al ritmo
            // normal: esas secciones NO se apagan (su tile sigue siendo su luz) => no se ven.
            // [DELTA] S5-C1 (2026-11-23): el `if (pending() > 32) budget = 128` de P7-fix se sustituyo
            // por `presupuestoDeFrame` arriba: la rafaga solo la pide la capa que ENTRO. Lo que NO
            // entra en la rafaga (la cascada de los vecinos) se drena al ritmo estable: esas secciones
            // NO se apagan (su tile sigue siendo su luz) => no se ven.
            // El RELOJ manda: se para al pasar del presupuesto, con BAKES_PER_FRAME como minimo.
            long bakeInicioNs = System.nanoTime();
            long bakePresupuestoNs = (long) (bakeMsActual * 1_000_000.0);
            int bakesEsteFrame = 0;
            double bakeMsEsteFrame = 0.0;
            // [DELTA] F0 (2026-10-19): la origen de la caja en secciones de MUNDO (para el push constant).
            int orgX = VoxelOccupancyBuffer.originSx();
            int orgY = VoxelOccupancyBuffer.originSy();
            int orgZ = VoxelOccupancyBuffer.originSz();
            // [DELTA] S5-A2: ¿la rejilla va con retraso? Se pregunta UNA vez por frame (el coste es
            // un recorrido de 1024 sellos, microsegundos) y no por seccion. (o_-)
            for (int i = 0; i < budget; i++) {
                if (i >= BAKES_PER_FRAME
                        && System.nanoTime() - bakeInicioNs > bakePresupuestoNs) {
                    break;                    // el presupuesto del frame ya esta gastado
                }
                int wx;
                int wy;
                int wz;
                synchronized (DIRTY_LOCK) {
                    if (queueCount == 0) {
                        break;
                    }
                    // (1) CUAL se hornea. Por defecto el MAS CERCANO al jugador (el centro de la caja
                    // es el jugador): mas area de pantalla = mas se nota si su tile esta viejo. Con
                    // `prioridad=false` se queda el LIFO de antes.
                    int elegido = elegirBake(QUEUE, queueCount, URGENTE, urgentesPendientes,
                            orgX + BOX_X / 2, orgY + BOX_Y / 2, orgZ + BOX_Z / 2, PRIORIDAD_CERCANIA);
                    // [DELTA] LUMINA PERF (2026-12-03): el intercambio vale para LAS DOS politicas
                    // (urgencia y cercania). Antes vivia dentro del `else if` y una seccion urgente
                    // elegida por el otro camino NO se movia al fondo: el pop sacaba otra. (x_x)
                    if (elegido != queueCount - 1) {
                        int tx = QUEUE[elegido * 3];
                        int ty = QUEUE[elegido * 3 + 1];
                        int tz = QUEUE[elegido * 3 + 2];
                        QUEUE[elegido * 3] = QUEUE[(queueCount - 1) * 3];
                        QUEUE[elegido * 3 + 1] = QUEUE[(queueCount - 1) * 3 + 1];
                        QUEUE[elegido * 3 + 2] = QUEUE[(queueCount - 1) * 3 + 2];
                        QUEUE[(queueCount - 1) * 3] = tx;
                        QUEUE[(queueCount - 1) * 3 + 1] = ty;
                        QUEUE[(queueCount - 1) * 3 + 2] = tz;
                    }
                    // (2) Se consume del FONDO: si una seccion se vuelve a marcar mientras se
                    // hornea, entra de nuevo y se re-hornea (no se pierde).
                    queueCount--;
                    wx = QUEUE[queueCount * 3];
                    wy = QUEUE[queueCount * 3 + 1];
                    wz = QUEUE[queueCount * 3 + 2];
                    int slotPop = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                    DIRTY[slotPop] = false;
                    // [DELTA] LUMINA PERF (2026-12-03): la ventaja se consume con el pop. Si la
                    // seccion se vuelve a marcar, `encolarDirecto` la pone otra vez. (o_-)
                    if (URGENTE[slotPop]) {
                        URGENTE[slotPop] = false;
                        if (urgentesPendientes > 0) {
                            urgentesPendientes--;
                        }
                    }
                }

                // [DELTA] S5-V8 (2026-11-23) **NO SE HORNEA CON EL REGISTRO DE EMISORES EN DUDA**
                // (ver el javadoc de `esperasEmisores`). Un tile negro marcado como valido manda
                // vanilla para siempre y no hay nada que lo reintente: medido, 12 de 16 antorchas.
                //
                // [DELTA] S5-V38 (2026-11-24) **Y EL REINTENTO NO SE CONSUME EN EL MISMO FRAME.**
                // MEDIDO en la escena `estres` (33 luces, 23 apagadas y `tilesValidos=8000`): la cola
                // es LIFO (`queueCount--` y se lee el ultimo), asi que re-encolar la seccion que espera
                // la dejaba ARRIBA otra vez, el bucle la volvia a sacar y las 240 esperas de
                // `ESPERAS_EMISORES_MAX` se gastaban en UN frame => se horneaba NEGRA con el registro
                // todavia vacio y no se reintentaba nunca. Ahora la que espera se deja en el FONDO
                // (cambio con la de abajo, O(1)) y se reintenta cuando el resto ya tuvo su turno; y
                // `esperaFrame` la cuenta UNA vez por frame, que es lo que significa "240 frames".
                {
                    int slotEm = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);
                    int turno = turnoEmisores(slotEm, vecindadLista(wx, wy, wz), bakeStamp);
                    if (ESPERAR_GRILLA && turno == HORNEAR
                            && !EstadoSeccion.tieneOcupacion(slotEm, wx, wy, wz)) {
                        // [DELTA] LUMINA (2026-11-30) **NO SE HORNEA A CIEGAS: ES EL FANTASMA.**
                        //
                        // MEDIDO en la escena `fantasma1` (30-11): con una losa maciza sellada y la
                        // unica antorcha DENTRO, la sonda a UN bloque de la cara de arriba leia
                        // `nivel=7 luma=0.093` = exactamente `14 - 7 bloques` de distancia a la
                        // antorcha. La rejilla de esa seccion era todavia la de cortesia (ceros) y el
                        // horneado la lee como AIRE => la luz atraviesa la piedra. La seccion sale de
                        // la cola SIN hornear (el composito entrega vanilla: feo, pero no mentira) y
                        // se re-encola sola cuando el dato llega, porque `refreshSection` marca sucio
                        // el paso "no lo se -> lo se". Contador: `sinGrillaBake`. (x_x)
                        sinGrillaBake++;
                        continue;
                    }
                    // [DELTA] LUMINA (2026-12-01): la seccion se va a hornear. Se apunta si su HALO
                    // estaba a ciegas (ver `haloDesconocido`): es el unico numero que dice si el tile
                    // que se va a escribir puede tener luz que atraveso una pared. (x_x)
                    int halo = vecinosSinGrilla(wx, wy, wz);
                    if (halo > 0) {
                        haloDesconocido++;
                        if (halo > haloPeor) {
                            haloPeor = halo;
                        }
                    }
                    if (turno != HORNEAR) {
                        synchronized (DIRTY_LOCK) {
                            if (queueCount > 0) {
                                // al fondo: se intercambia con la de abajo (la mas lejana) y esa
                                // sube a la cabeza; el orden de la cola es una heuristica, no un
                                // contrato, asi que el intercambio no rompe nada. (o_-)
                                int t0 = QUEUE[0];
                                int t1 = QUEUE[1];
                                int t2 = QUEUE[2];
                                QUEUE[0] = wx;
                                QUEUE[1] = wy;
                                QUEUE[2] = wz;
                                QUEUE[queueCount * 3] = t0;
                                QUEUE[queueCount * 3 + 1] = t1;
                                QUEUE[queueCount * 3 + 2] = t2;
                                queueCount++;
                                DIRTY[VoxelOccupancyBuffer.ringSlot(t0, t1, t2)] = true;
                                DIRTY[slotEm] = true;
                            } else if (queueCount < QUEUE_MAX) {
                                QUEUE[0] = wx;
                                QUEUE[1] = wy;
                                QUEUE[2] = wz;
                                queueCount++;
                                DIRTY[slotEm] = true;
                            }
                        }
                        if (turno == ESPERAR) {
                            continue;       // el resto de la cola puede seguir en este frame
                        }
                        break;              // ya espero este frame y no hay otra: se corta aqui
                    }
                }

                // [DELTA] LUMINA 2.0 P2b-1 (2026-11-19): **EL CACHE, EN EL INSTANTE EN QUE EL DATO ES VERDAD.**
                //
                // ANTES se intentaba en `pushDirty` (al marcar) y alli el staging todavia era el de
                // cero o el de la seccion anterior: la clave salia mal y el cache no servia NADA
                // (`servidas=12 horneadas=894`, G12). Aqui la seccion ya lleva su turno en la cola (y
                // el barrido de la caja lleva hecha su capa), asi que `OrganelliumFieldCache.hash`
                // puede contestar "coincide" / "no coincide" / "no lo se".
                //
                // El "no lo se" (halo sin sello) HORNEA, que es lo correcto: un "no lo se" no es un
                // "no vale", y ademas asi la seccion no se queda sin luz esperando un dato que puede
                // no llegar nunca (una seccion del borde de la caja tiene vecinos fuera para siempre).
                // La seccion servida del cache se sube al atlas en el `uploadCached` del frame
                // siguiente (un frame, no un horneado). (o_-)
                if (OrganelliumFieldCache.ENABLED) {
                    long clave = OrganelliumFieldCache.hash(wx, wy, wz);
                    if (clave != OrganelliumFieldCache.HASH_INDECIDIBLE && cachedCount < SLOTS) {
                        int[] delCache = OrganelliumFieldCache.load(wx, wy, wz, clave);
                        if (delCache != null) {
                            CACHED_QUEUE[cachedCount * 3] = wx;
                            CACHED_QUEUE[cachedCount * 3 + 1] = wy;
                            CACHED_QUEUE[cachedCount * 3 + 2] = wz;
                            CACHED_DATA[cachedCount] = delCache;
                            cachedCount++;
                            // El tile va a quedar valido en cuanto la subida corra (el far tier puede
                            // usarlo) y la seccion NO esta esperando horneado (la bandera ya bajo). (o_-)
                            synchronized (DIRTY_LOCK) {
                                BAKED[VoxelOccupancyBuffer.ringSlot(wx, wy, wz)] = true;
                            }
                            continue;          // no se hornea: ya esta
                        }
                    }
                }

                // [DELTA] P2b-2: esta seccion se va a re-hornear => su tile puede cambiar ANTES de que
                // su readback se lea. Sin esta cancelacion se guardaria el tile NUEVO con la clave
                // VIEJA (luz equivocada al reabrir, sin un solo error). (x_x)
                cancelarEnAnillo(wx, wy, wz);

                // [DELTA] (2026-11-15) esta seccion se hornea => su tile hay que recomponerlo.
                marcarMascara(VoxelOccupancyBuffer.ringSlot(wx, wy, wz));

                // [DELTA] C3: UN dispatch = UNA seccion (512 muestras / 64 hilos = 8 iteraciones).
                // [DELTA] F0: el push constant lleva la SECCION DE MUNDO que se hornea y la ORIGEN DE
                // LA CAJA en secciones de mundo (9 ints = 36 bytes; el 9 es la penumbra). El compute usa el ANILLO para el
                // slot del atlas y descarta la seccion si ya no esta en la caja.
                PUSH.clear();
                PUSH.putInt(wx);
                PUSH.putInt(wy);
                PUSH.putInt(wz);
                PUSH.putInt(range);
                PUSH.putInt(orgX);
                PUSH.putInt(orgY);
                PUSH.putInt(orgZ);
                PUSH.putInt(STRICT_OCCLUSION ? 1 : 0);
                // [DELTA] LUMINA 2.0 P3: la PENUMBRA (el cono de 5 rayos) del horneado.
                PUSH.putInt(PENUMBRA_MODO);
                // [DELTA] S5-B1: 1 = pre-pase de vecinas (default); 0 = el camino viejo (27 siempre).
                // Va en el push para que el A/B sea UNA corrida y no un recompilado. (o_-)
                PUSH.putInt(FILTRAR_VECINAS ? 1 : 0);
                // [DELTA] LUMINA PERF (2026-12-02): los grupos que hornearan esta seccion (ver BAKE_WG).
                PUSH.putInt(BAKE_WG);
                PUSH.flip();
                // [DELTA] S1 atlas disperso (2026-12-15): el horneado ESCRIBE este tile en A y en B
                // => se reclama su pagina antes del dispatch (si hace falta, se ata una privada).
                if (ResidenciaAtlas.actual() != null) {
                    ResidenciaAtlas.actual().reclamar(VoxelOccupancyBuffer.ringSlot(wx, wy, wz), cb);
                }
                bakePipeline.pushConstants(cb, PUSH);

                bakePipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(image.getImageView()),
                        new ComputePipeline.StorageImageResource(composite.getImageView()),
                        new ComputePipeline.BufferResource(emitterBuffer.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(occupancyBuffer.getId(), 0, VK_WHOLE_SIZE),
                        // [DELTA] P10b-1: el albedo (el tinte del cristal). Sin este binding el
                        // descriptor queda sin escribir y el dispatch es invalido en Vulkan.
                        new ComputePipeline.StorageImageResource(albedoImage.getImageView()));
                        // [DELTA] S5-V34 (2026-11-24): EL HORNEADO YA NO BINDEA LA VALIDEZ (era el
                        // binding 5 y el ULTIMO de la lista). El shader dejo de declararla porque un
                        // slot sin dato ya no puede restar luz: el sello de Java manda. La barrera de
                        // `ValidezSlots` se queda (es gratis y la usan splat y bloom). (x_x)
                bakePipeline.dispatch(cb, BAKE_WG, 1, 1);
                bakesTotal++;
                bakesEsteFrame++;
                // [DELTA] S5-C1 (2026-11-23): la rafaga se consume con los bakes, no con los frames:
                // dura exactamente la capa que entro, aunque el reloj la reparta en varios. (o_-)
                if (rafagaRestante > 0) {
                    rafagaRestante--;
                }
                // [DELTA] (2026-11-15) LUMINA DISPERSA: dar de alta los 8 bricks de esta seccion.
                //
                // POR QUE AQUI Y NO EN `pushDirty`: `markDirtyOnBoxMove` encola escribiendo QUEUE/BAKED
                // DIRECTO (tiene que apagar la mascara del tile), asi que no pasa por `pushDirty` - y
                // con el alta ahi solo se registraron 4 secciones en 57 s (medido: `ocupados=32/4096`
                // congelado). Este es el UNICO sitio donde una seccion se hornea de verdad, y es el que
                // garantiza que hay alguien que va a escribir esos bricks. `asignar` es idempotente: los
                // re-horneados no ensucian la tabla, asi que en regimen el coste es cero.
                // OJO: si la seccion salio de la caja entre el marcado y el horneado, el compute la
                // DESCARTA (no escribe nada) => se le da de alta el brick igual y el clipmap lo cubre.
                //
                // OJO CON LA CONVENCION (fallo medido 2026-11-15): `wx/wy/wz` aqui YA SON SECCIONES
                // (`pushDirty` y `markDirtyAroundWorld` reciben secciones, no bloques). Con un `>> 4`
                // las 146 secciones horneadas se colapsaron en 4 claves y el log se quedo en
                // `ocupados=32/4096` toda la sesion. La senal fue el numero CONGELADO, no un error.
                BrickPool.altaSeccion(wx, wy, wz);
                // [DELTA] P3-fix (2026-10-20): EL TILE DE ESTA SECCION YA ES VALIDO. El far tier solo
                // usa los tiles horneados (los demas son basura o la luz de otra seccion).
                // OJO: si la seccion salio de la caja entre el marcado y el horneado, el compute la
                // DESCARTA (no escribe nada) => el tile sigue sin ser valido y no hay que marcarlo.
                int bx = wx - orgX;
                int by = wy - orgY;
                int bz = wz - orgZ;
                if (bx >= 0 && bx < BOX_X && by >= 0 && by < BOX_Y && bz >= 0 && bz < BOX_Z) {
                    synchronized (DIRTY_LOCK) {
                        BAKED[VoxelOccupancyBuffer.ringSlot(wx, wy, wz)] = true;
                    }
                    // [DELTA] S4-duodecies: y el TILE de ese slot pasa a ser de ESTA seccion (lo
                    // necesita la cancelacion selectiva del cache). (o_-)
                    anotarDuenoDelSlot(wx, wy, wz);
                    // [DELTA] LUMINA PERF (2026-12-03) **LA COSTURA: EL VECINO DE CARA SE HORNEA.**
                    //
                    // MEDIDO (reporte del General): "algunas se bakean a medias" y parches
                    // RECTANGULARES con borde duro. La causa es la INTERPOLACION del muestreo: un
                    // vertice del terreno que cae en la CARA de una seccion da `fr = 0.5` y mezcla la
                    // muestra de ESTA seccion con la de la VECINA. Si la vecina aun NO esta horneada,
                    // su muestra vale (0,0,0,0), la cobertura interpolada cae a ~0,5 y la composicion
                    // tira a vanilla o hunde la luz: ese escalon de 16 bloques es la costura.
                    //
                    // Horneando las 6 caras en cuanto se hornea el centro, la costura NO EXISTE. Solo
                    // se encola lo que AUN no esta horneado ni en cola, asi que en regimen esto no
                    // cuesta nada: los 6 vecinos de una seccion interior ya estan horneados y el bucle
                    // no hace ni un `encolarDirecto`. Respeta la vista (no hornea lo que no se ve).
                    // (x_x)
                    for (int f = 0; f < 6; f++) {
                        int vx = wx + (f == 0 ? 1 : f == 1 ? -1 : 0);
                        int vy = wy + (f == 2 ? 1 : f == 3 ? -1 : 0);
                        int vz = wz + (f == 4 ? 1 : f == 5 ? -1 : 0);
                        if (vx < orgX || vx >= orgX + BOX_X
                                || vy < orgY || vy >= orgY + BOX_Y
                                || vz < orgZ || vz >= orgZ + BOX_Z) {
                            continue;
                        }
                        int vs = VoxelOccupancyBuffer.ringSlot(vx, vy, vz);
                        boolean falta;
                        synchronized (DIRTY_LOCK) {
                            falta = !BAKED[vs] && !DIRTY[vs];
                        }
                        if (falta && valeHornearAhora(vx, vy, vz)) {
                            encolarDirecto(vx, vy, vz);
                            vecinosCostura++;
                        }
                    }
                }
                // [DELTA] P4 (2026-10-20): EL HASH DE CONTENIDO de la seccion horneada. Se calcula
                // AQUI (despues del horneado) => corresponde al contenido que se horneo => el cache
                // guarda el dato CON SU HASH, y al cargar se comprueba que el mundo no haya cambiado.
                if (OrganelliumFieldCache.ENABLED && saveCount < SLOTS) {
                    long clave = OrganelliumFieldCache.hash(wx, wy, wz);
                    // [DELTA] P2b-1: si la clave no se puede decidir, la seccion NO se guarda. El
                    // valor horneado sale bien (lo unico indecidible era el halo del CACHE), pero un
                    // hash de basura ocuparia una entrada que nunca acertaria. (o_-)
                    if (clave != OrganelliumFieldCache.HASH_INDECIDIBLE) {
                        SAVE_QUEUE[saveCount * 3] = wx;
                        SAVE_QUEUE[saveCount * 3 + 1] = wy;
                        SAVE_QUEUE[saveCount * 3 + 2] = wz;
                        SAVE_HASH[saveCount] = clave;
                        saveCount++;
                    }
                }
                // [DELTA] 2026-10-19: LA LATENCIA, MEDIDA. Cuando se hornea la seccion que cambio,
                // se mide cuantos frames tardo el cambio en verse. Es el numero que responde
                // "la luz tarda un segundo en aparecer": si es 0, el cambio se ve en el frame
                // siguiente al del cambio de bloque.
                if (changeLatencyFrames < 0 && wx == changeSecX && wy == changeSecY && wz == changeSecZ) {
                    changeLatencyFrames = frame - changeFrame;
                    latencySamples++;
                    if (changeLatencyFrames == 0) {
                        latencySameFrame++;
                    }
                    if (latencySamples <= 20 || latencySamples % 50 == 0) {
                        Initializer.LOGGER.info("[OrganelliumField] cambio de bloque en ({},{},{}) "
                                        + "horneado en {} frame(s) (mismoFrame={}/{})",
                                changeSecX, changeSecY, changeSecZ, changeLatencyFrames,
                                latencySameFrame, latencySamples);
                    }
                }
            }

            // [DELTA] L2-P9 (2026-11-18): EL INSTRUMENTO DEL PRESUPUESTO. Lo que G9 mide es "ningun frame
            // por encima del techo", asi que hay que publicar lo que de verdad costo: bakes del frame,
            // ms del frame y el peor de la ventana de telemetria.
            double msFrame = (System.nanoTime() - bakeInicioNs) / 1_000_000.0;
            // [DELTA] LUMINA PERF (2026-12-02): el denominador del tramo de tarjeta del proximo frame.
            seccionesUltimoFrame = bakesEsteFrame;
            if (bakesEsteFrame > bakesVentanaMax) {
                bakesVentanaMax = bakesEsteFrame;
                bakeMsVentanaMax = msFrame;
            }
            bakesVentana += bakesEsteFrame;
            // OJO: NO se deja la imagen lista para el fragment aca. La deja `publishToShaders`, que
            // corre DESPUES de la sonda del campo -- la sonda tambien es un compute y necesita la
            // imagen en GENERAL (su descriptor de storage image lo exige).
            bakes++;
    bakesDesdeMundo++;   // [DELTA] (2026-11-17) para saber cuando el atlas esta entero (campoListo)
        }
    }

    /**
     * [DELTA] P2 (2026-10-20): EL SPLAT DE LA LUZ DINAMICA (la antorcha en la mano, los mobs con
     * antorcha, los items, los mobs ardiendo).
     *
     * <p>Lee el campo horneado (A) y escribe el COMPOSITO (B) = A + el aporte de las fuentes
     * dinamicas, con el MISMO falloff y la MISMA oclusion que el horneado => la luz de la mano se ve
     * igual que la del mundo (antes era un DDA por pixel: un segundo camino, y se veia "pesima").
     *
     * <p>Corre TODOS los frames (la fuente se mueve con el jugador) y reescribe B entero => la luz
     * dinamica NO se acumula de un frame a otro.
     *
     * <p>EL COSTO: un dispatch de 256 workgroups (uno por seccion de la caja) x 512 muestras = 131.072
     * muestras leidas y escritas; el march de oclusion solo corre para las muestras que estan DENTRO
     * del alcance de una fuente (~3.400 por fuente) => ~400.000 pasos por frame con 8 fuentes.
     */
    /**
     * [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (el compute que la proyecta).
     *
     * <p><b>QUE HACE</b>: limpia el atlas de sombra y lanza el compute {@code field_shadow}, que por
     * cada entidad busca su emisor dominante (en GPU, con el SSBO de emisores) y barre su caja a lo
     * largo de la luz =&gt; el factor de sombra por muestra.</p>
     *
     * <p><b>POR QUE ESTO ES BARATO</b>: no hay ningun rayo por muestra (serian 131.072 por frame):
     * el barrido lo hace la entidad (unas 30.000 escrituras en total). Y la CPU no calcula NADA de
     * luz: solo publica la lista de entidades (un memcpy).</p>
     *
     * <p><b>EL ORDEN</b>: va ANTES del splat (que es quien lee el atlas) y DESPUES de la subida de las
     * entidades (que es una copia por transferencia =&gt; necesita su barrera).</p>
     */
    private static void shadowEntities(VkCommandBuffer cb) {
        if (shadowAtlas == null || shadowPipeline == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-01) **EL ATLAS DE SOMBRA NO SE BORRA SI YA ESTA VACIO.**
        //
        // MEDIDO con los cinco tramos de tarjeta: el tramo `fuentes` -lo que hay entre cerrar el
        // horneado y el compute del compuesto- se lleva 2,5-2,8 ms del frame, y este pase es lo que
        // hay dentro. El CLEAR no distingue "no hay ninguna entidad que proyecte" de "hay 40": borra
        // el atlas ENTERO en todos los frames (con el cubo de 4 son 67 millones de texeles, ~9 GB/s
        // de escritura a 135 fps) para dejarlo en blanco.
        //
        // Condicion de salida, y por que es segura: si este frame no hay proyectores, el frame
        // anterior tampoco, la caja no se movio y el atlas esta ya en SHADER_READ_ONLY, entonces el
        // atlas YA ES el que toca (vacio) y nadie lo va a leer mal. El `layout` importa: el vendor NO
        // conoce VK_IMAGE_LAYOUT_GENERAL al bindear como sampler y el cliente revienta en el primer
        // dibujo del terreno (medido el 21-10), asi que nunca se sale dejandolo en GENERAL. (x_x)
        int nAhora = EntityShadowSources.ENABLED ? EntityShadowSources.count() : 0;
        boolean movido = VoxelOccupancyBuffer.originSx() != sombraOrigenX
                || VoxelOccupancyBuffer.originSy() != sombraOrigenY
                || VoxelOccupancyBuffer.originSz() != sombraOrigenZ;
        if (nAhora == 0 && sombraProyectores == 0 && !movido
                && shadowAtlas.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            sombrasVacias++;
            return;
        }
        sombraProyectores = nAhora;
        sombraOrigenX = VoxelOccupancyBuffer.originSx();
        sombraOrigenY = VoxelOccupancyBuffer.originSy();
        sombraOrigenZ = VoxelOccupancyBuffer.originSz();
        try (MemoryStack stack = stackPush()) {
            // [DELTA] P8-bis (2026-10-21): EL ATLAS DE SOMBRA VUELVE A GENERAL ANTES DE ESCRIBIRLO.
            //
            // MISMO MOTIVO que el campo (el fix C2-fix): el vendor transiciona a
            // SHADER_READ_ONLY_OPTIMAL la imagen que se bindea como sampler, y ahora el atlas de
            // sombra TAMBIÉN se bindea (el terreno lo lee) => sin esta transicion, el `imageStore` del
            // compute se DESCARTARIA en silencio => la sombra se congelaria en el primer frame (el
            // sintoma: "no se ve ninguna sombra", sin ningun error).
            VulkanImage.transitionLayout(stack, cb, shadowAtlas, 0,
                    shadowAtlas.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            // [DELTA] P8 (2026-10-21): EL LIMPIE Y LA PROYECCION, LOS DOS EN EL MISMO COMPUTE
            // (`field_shadow`, con el modo en el push constant).
            //
            // POR QUE NO `vkCmdClearColorImage`: con el clear nativo (y sus transiciones de layout)
            // la GPU muria en el PRIMER frame (VK_ERROR_DEVICE_LOST). El aislaje lo tiene: con el
            // compute apagado (pero el clear vivo) => sigue crasheando => el culpable es el clear, no
            // el compute. Ademas, el clear nativo exige el usage TRANSFER_DST y es una API con
            // transiciones que aqui no hacen falta. El clear DENTRO del compute es un dispatch
            // trivial (131.072 texeles) y no depende de nada de la API.
            SHADOW_PUSH.clear();
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSx());
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSy());
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSz());
            SHADOW_PUSH.putInt(range());
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putFloat(EntityShadowSources.STRENGTH);
            SHADOW_PUSH.putInt(STRICT_OCCLUSION ? 1 : 0);
            SHADOW_PUSH.putInt(0);       // mode 0 = limpiar
            SHADOW_PUSH.putInt(SHADOW_LATTICE);
            SHADOW_PUSH.putInt(SHADOW_ATLAS_W);
            SHADOW_PUSH.putInt(SHADOW_ATLAS_H);
            SHADOW_PUSH.putInt(0);
            // [DELTA] LUMINA PERF (2026-12-02): CUANTOS TILES HAY QUE BORRAR. 0 = ninguno, -1 = la
            // lista no cabe (se barre el atlas entero como antes). El bloque son 16 palabras y la
            // declaracion del shader tiene que decir lo mismo (los tres o ninguno). (o_-)
            int nSlots = EntityShadowSources.slotCount();
            SHADOW_PUSH.putInt(nSlots);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.flip();

            shadowPipeline.bind(cb);
            shadowPipeline.pushConstants(cb, SHADOW_PUSH);
            shadowPipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(shadowAtlas.getImageView()),
                    new ComputePipeline.BufferResource(EntityShadowSources.buffer().getId(), 0,
                            VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(SectionEmitters.buffer().getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(VoxelOccupancyBuffer.buffer().getId(), 0,
                            VK_WHOLE_SIZE));
            // 1) EL LIMPIE: [DELTA] P8-bis (2026-10-21): el atlas es de 1.048.576 texeles (1 byte por
            // BLOQUE) => 16.384 workgroups de 64 hilos.
            // [DELTA] P8-ter (2026-10-21): EL DISPATCH ES 2D (x = columnas, y = filas). Con el
            // lattice 4 el atlas es de 67 MB (67 millones de texeles) => en 1D serian 1.048.576
            // workgroups, y el limite de `maxComputeWorkGroupCount[0]` es 65535 (el minimo que
            // garantiza la spec) => en 1D podria fallar en un driver. En 2D son 128x128 = 16.384.
            // [DELTA] LUMINA PERF (2026-12-02): UN GRUPO POR TILE DE LA LISTA, no el atlas entero.
            // Con cinco entidades son ~135 tiles (27 secciones por entidad, dos frames) de 4.096
            // texeles = 0,55 M en vez de 33 M. Si la lista no cabe, se barre todo como antes. (x_x)
            if (nSlots > 0) {
                shadowPipeline.dispatch(cb, nSlots, 1, 1);
            } else {
                shadowPipeline.dispatch(cb, SHADOW_ATLAS_W / 64, SHADOW_ATLAS_H / 64, 1);
            }

            int n = EntityShadowSources.count();
            // [DELTA] P8-bis (2026-10-21): LA PROYECCION SOLO SI HAY ENTIDADES, PERO LA
            // TRANSICION FINAL (abajo) HACE FALTA SIEMPRE.
            //
            // POR QUE: el `VulkanImage.transitionImageLayout` DEL VENDOR **NO CONOCE
            // VK_IMAGE_LAYOUT_GENERAL** (su switch no tiene ese caso => "Unexpected value:1" =>
            // CRASH al primer dibujo). O sea: una imagen que se bindea como sampler NO puede
            // quedarse en GENERAL. Y el compute la deja en GENERAL (para poder escribir) => hay que
            // devolverla a SHADER_READ_ONLY_OPTIMAL ANTES de que el vendor la bindee.
            // (medido el 2026-10-21: con el flag de la sombra OFF el `return` temprano dejaba el
            // atlas en GENERAL => el cliente CRASHEABA al primer frame del terreno => la corrida
            // del A/B no sacaba ninguna captura.)
            if (EntityShadowSources.ENABLED && n > 0) {
            // La barrera de la subida de las entidades (transfer) al compute (shader read). Y LA DE
            // LOS EMISORES Y LA OCUPACION: este compute los lee y su barrera no puede depender de
            // que el horneado o el far tier hayan corrido este frame (pueden no correr).
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(3, stack);
            fillBarrier(inBarrier.get(0), EntityShadowSources.buffer().getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(inBarrier.get(1), SectionEmitters.buffer().getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(inBarrier.get(2), VoxelOccupancyBuffer.buffer().getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            // 2) LA PROYECCION: 64 entidades = 1 workgroup de 64 hilos. El push se reescribe entero
            // (es mas claro que parchearlo: el modo va en el mismo bloque).
            SHADOW_PUSH.clear();
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSx());
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSy());
            SHADOW_PUSH.putInt(VoxelOccupancyBuffer.originSz());
            SHADOW_PUSH.putInt(range());
            SHADOW_PUSH.putInt(n);
            SHADOW_PUSH.putFloat(EntityShadowSources.STRENGTH);
            SHADOW_PUSH.putInt(STRICT_OCCLUSION ? 1 : 0);
            SHADOW_PUSH.putInt(1);       // mode 1 = proyectar
            SHADOW_PUSH.putInt(SHADOW_LATTICE);
            SHADOW_PUSH.putInt(SHADOW_ATLAS_W);
            SHADOW_PUSH.putInt(SHADOW_ATLAS_H);
            SHADOW_PUSH.putInt(0);
            // el bloque son 16 palabras: la proyeccion no usa la lista de tiles, pero el push tiene el
            // mismo tamano o `pushConstants` manda 4 bytes de menos y el shader lee corrido. (o_-)
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.putInt(0);
            SHADOW_PUSH.flip();
            shadowPipeline.pushConstants(cb, SHADOW_PUSH);
            shadowPipeline.dispatch(cb, 1, 1, 1);
            shadowRuns++;
            // [DELTA] P8 (2026-10-21): TELEMETRIA (cada 60 frames). Sin esto no se puede distinguir
            // "el compute no corrio" de "corrio pero no escribio nada" (medido el 2026-10-21: la sombra
            // del mob no se veía y no habia ni un numero que dijera por que).
            if (shadowRuns % 60 == 1) {
                Initializer.LOGGER.info("[EntityShadow] entidades={} cajas={} (ultimo frame) -> se "
                        + "proyectan {} silueta(s) [ultima pos={}] tilesABorrar={} ({})",
                        EntityShadowSources.count(), EntityShadowSources.cubes(), n,
                        EntityShadowSources.lastPos(), EntityShadowSources.slotCount(),
                        EntityShadowSources.slotCount() < 0 ? "no cabe: atlas entero"
                                : "de " + (SHADOW_TILES_ROW * SHADOW_TILES_ROW));
            }
            }   // fin del "si hay entidades"
            // [DELTA] P8-bis (2026-10-21): LA BARRERA Y EL LAYOUT DE LA SOMBRA. El compute la
            // escribe (GENERAL) y el VERTEX del terreno la lee (SHADER_READ_ONLY_OPTIMAL) => el ciclo
            // de layouts es el mismo que el del campo (que lo escribe el bake y lo lee el splat).
            //
            // **ESTA TRANSICION HACE FALTA SIEMPRE** (no solo cuando hay entidades): el vendor NO
            // puede transicionar DESDE GENERAL ("Unexpected value:1" => CRASH), y el compute deja la
            // imagen en GENERAL => si se queda ahi, el primer dibujo del terreno revienta.
            VulkanImage.transitionLayout(stack, cb, shadowAtlas, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la sombra de las entidades", t);
        }
    }

    /**
     * [DELTA] P1 LUMINA-P (2026-11-17, noche 12): CONSTRUIR L1 DESDE EL COMPOSITO.
     *
     * <p>Se llama DESPUES del difuminado, para que la piramide reduzca lo que de verdad se ve (con la
     * penumbra ya aplicada) y no el composito a medias. Un workgroup por seccion del anillo
     * ({@link #SLOTS} = 256), y cada uno baja 4096 muestras a 512.</p>
     *
     * <p>LAS DOS BARRERAS SON NECESARIAS Y POR MOTIVOS DISTINTOS: la del composito convierte el
     * `imageStore` del blur en lectura legitima (sin ella, la reduccion puede leer el frame anterior:
     * el sintoma seria una piramide un frame atrasada, invisible en P1 porque nadie la lee, y un bug
     * dificil de encontrar en P2); la de L1 la deja en GENERAL, que es el layout en el que un compute
     * puede escribirla. Con `currentLayout` como origen no se inventa un layout inicial.</p>
     */
    private static void reducirPiramide(VkCommandBuffer cb) {
        if (reducePipeline == null || piramideL1 == null || composite == null) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // L0 -> L1 -> L2 -> L3. Cada nivel SE LEE del anterior en el mismo comando, asi que cada
            // paso necesita su barrera de escritura a lectura (`unNivel` la pone en los dos extremos).
            unNivel(cb, stack, composite, piramideL1, LATTICE, PIRAMIDE_L1_DIM);
            unNivel(cb, stack, piramideL1, piramideL2, PIRAMIDE_L1_DIM, PIRAMIDE_L2_DIM);
            unNivel(cb, stack, piramideL2, piramideL3, PIRAMIDE_L2_DIM, PIRAMIDE_L3_DIM);
            reducciones++;
        }
    }

    /**
     * [DELTA] P2 LUMINA-P (2026-11-17): UN nivel de la piramide. El kernel es el mismo para los tres
     * ({@code field_reduce.csh}); lo unico que cambia son `srcDim`/`dstDim` del push constant.
     *
     * <p>LAS DOS BARRERAS: el destino puede venir de una escritura anterior del frame (layout GENERAL,
     * visible solo para escritura) y el origen es lo que acaba de escribir el paso previo. Sin la del
     * origen, L2 leeria L1 a medias: el sintoma seria una piramide que va un nivel por detras y una
     * luz gruesa ligeramente apagada, facil de confundir con "la reduccion pierde energia". (o_-)</p>
     */
    private static void unNivel(VkCommandBuffer cb, MemoryStack stack, VulkanImage src, VulkanImage dst,
                                int srcDim, int dstDim) {
        VulkanImage.transitionLayout(stack, cb, src, 0,
                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        VulkanImage.transitionLayout(stack, cb, dst, 0,
                dst.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

        REDUCE_PUSH.clear();
        REDUCE_PUSH.putInt(srcDim);
        REDUCE_PUSH.putInt(dstDim);
        REDUCE_PUSH.putInt(TILES_PER_ROW);
        REDUCE_PUSH.putInt(0);
        REDUCE_PUSH.flip();

        reducePipeline.bind(cb);
        reducePipeline.pushConstants(cb, REDUCE_PUSH);
        reducePipeline.bindResources(cb,
                new ComputePipeline.StorageImageResource(src.getImageView()),
                new ComputePipeline.StorageImageResource(dst.getImageView()));
        reducePipeline.dispatch(cb, SLOTS, 1, 1);
    }

    /** Telemetria de P1: los tamanos, UNA vez, para que el log diga que se construyo y cuanto ocupa. */
    private static void trazaPiramideUnaVez() {
        if (piramideTraza) {
            return;
        }
        piramideTraza = true;
        Initializer.LOGGER.info("[piramide] L1 {}x{} ({} KB) + L2 {}x{} ({} KB) + L3 {}x{} ({} KB);"
                        + " L0 {}x{} => {} KB/anillo, {} KB totales",
                PIRAMIDE_L1_W, PIRAMIDE_L1_H, (PIRAMIDE_L1_W * PIRAMIDE_L1_H * 4L) / 1024L,
                PIRAMIDE_L2_W, PIRAMIDE_L2_H, (PIRAMIDE_L2_W * PIRAMIDE_L2_H * 4L) / 1024L,
                PIRAMIDE_L3_W, PIRAMIDE_L3_H, (PIRAMIDE_L3_W * PIRAMIDE_L3_H * 4L) / 1024L,
                ATLAS_W, ATLAS_H,
                (PIRAMIDE_L1_W * PIRAMIDE_L1_H + PIRAMIDE_L2_W * PIRAMIDE_L2_H
                        + PIRAMIDE_L3_W * PIRAMIDE_L3_H) * 4L / 1024L,
                (ATLAS_W * ATLAS_H + PIRAMIDE_L1_W * PIRAMIDE_L1_H + PIRAMIDE_L2_W * PIRAMIDE_L2_H
                        + PIRAMIDE_L3_W * PIRAMIDE_L3_H) * 4L / 1024L);
    }

    /**
     * [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL INTERRUPTOR EN CALIENTE DE LA GI.**
     *
     * <p>Cambia el flag, lo propaga a la config (para que `rebote=` del log diga la verdad) y
     * <b>despierta el campo</b> los 24 frames siguientes: si no, el composito esta dormido
     * (`SLEEP_ENABLED`) y el cambio no se veria hasta el proximo movimiento de la camara. El splat
     * recompone el composito ENTERO cada vez que corre (no acumula), asi que apagar la GI la quita del
     * todo en el primer frame; encenderla la va llenando durante la ventana.</p>
     *
     * <p><b>NO se escribe el archivo del jugador</b> a proposito: es un interruptor de MEDICION (y
     * escribir el archivo desde el juego es exactamente la landmine 129 -el archivo manda y envenena
     * la corrida siguiente-). El log lo dice: `(en caliente, solo en memoria)`.</p>
     */
    public static void setBounce(boolean on) {
        // [DELTA] LUMINA PERF (2026-12-02): ANTES DE ENCENDER NADA, PREPARAR LO QUE EL MODO BARATO NO
        // TIENE: el array de color del albedo (1 byte -> 4) y la imagen de la GI (1x1 -> atlas). Los dos
        // se crean AQUI y no en el primer frame para que el productor no escriba en un sitio que aun no
        // existe. (x_x)
        if (on) {
            SectionAlbedo.activarColor();
            asegurarGiCompleta();
            asegurarAlbedoColorCompleta();
        }
        BOUNCE_FINE_ENABLED = on;
        GI_ENABLED = on;
        // La MISMA perilla: encender el rebote es encender la GI (el rebote de un bloque es su primera
        // iteracion). El archivo se actualiza en memoria para que la telemetria no mienta.
        team.visceral.organellium.glue.config.LuminaConfig.setBounce(on);
        giFramesRestantes = Math.max(giFramesRestantes, GI_FRAMES);
        despiertoFrames = Math.max(despiertoFrames, GI_FRAMES);
        if (!on) {
            // APAGAR TIENE QUE BORRAR LO ESCRITO: el splat SUMA `giField` todos los frames, asi que
            // sin vaciar la imagen la GI de antes seguiria ahi (es un buffer, no un registro).
            giLimpiar = true;
        }
        Initializer.LOGGER.info("[LUMINA] GI en caliente: bounce={} salto={} "
                + "(solo en memoria: el archivo del jugador no se toca)", on, SALTO_ENABLED);
    }

    /**
     * [DELTA] LUMINA 2.0 (2026-11-18): **LA MAGNITUD DE LA GI EN CALIENTE** (`/organellium lumina escala N`).
     *
     * <p>Despierta el campo (como los otros interruptores) porque el composito se recompone desde
     * `giImage`: sin despertarlo, el cambio no se veria hasta mover la camara.</p>
     */
    public static void setEscala(int pct) {
        GI_ESCALA_PCT = Math.max(0, Math.min(255, pct));
        giFramesRestantes = Math.max(giFramesRestantes, GI_FRAMES);
        despiertoFrames = Math.max(despiertoFrames, GI_FRAMES);
        Initializer.LOGGER.info("[LUMINA] escala de la GI en caliente: {} % (el equilibrio fisico de una "
                + "sala de piedra es 100 = 1,79x la luz directa)", GI_ESCALA_PCT);
    }

    /**
     * El PESO del salto de 4 bloques en el transporte de la GI (255 = 1,00). 128 = un tercio del flujo
     * va por la via larga: con 255 (mitad y mitad) la sala perdia un 10 % de luz porque medio salto esta
     * bloqueado por el pilar. ESPEJO de wLejos en field_gi.csh y de GiTest.SALTO_PESO.
     */
    public static final int SALTO_PESO_255 = 128;

    /**
     * [DELTA] P6-quater (2026-11-18): el salto de 4 bloques, en caliente (para medirlo solo).
     *
     * <p>[DELTA] 2026-11-18 (noche): es un TERMINO MAS de la media de la difusion, no una inyeccion con
     * tope. Como inyeccion, su punto fijo sumaba ~0,18 al volumen y el color se iba a blanco con
     * cualquier escala (+132 % de luma y croma 0,028, medido en `sala`). (o_-)</p>
     */
    public static void setSalto(boolean on) {
        SALTO_ENABLED = on;
        giFramesRestantes = Math.max(giFramesRestantes, GI_FRAMES);
        despiertoFrames = Math.max(despiertoFrames, GI_FRAMES);
        Initializer.LOGGER.info("[LUMINA] salto de 4 bloques en caliente: {} (gi={})", on, GI_ENABLED);
    }

    /**
     * [DELTA] LUMINA 2.0 P6-bis (2026-11-18): **UNA ITERACION DE LA DIFUSION (la GI que viaja).**
     *
     * <p>Lee el COMPUESTO del frame anterior (que ya lleva la GI de antes) y escribe `giImage`, que el
     * splat suma en el mismo frame. La luz indirecta avanza un bloque por frame; `giFramesRestantes`
     * mantiene el campo despierto los 24 frames siguientes a un cambio para que la difusion termine
     * (si no, el composito se durmiria a la primera y la GI se quedaria a medio camino).</p>
     *
     * <p>NO necesita dos buffers: lo que hace de "anterior" es el COMPUESTO (lo escribe el splat
     * DESPUES de esta dispatch) y lo que hace de "actual" es `giImage`. El orden dentro del command
     * buffer es el que hace el ping-pong, con su barrera explicita.</p>
     */
    private static void gi(VkCommandBuffer cb) {
        // [DELTA] P6-quater: con `giLimpiar` el kernel corre con K = 0 y deja `giImage` a CERO (es la
        // forma de apagar la GI en caliente sin otro pipeline: el mismo kernel, k = 0).
        boolean limpiar = giLimpiar;
        if ((!GI_ENABLED && !limpiar) || giPipeline == null || composite == null || giImage == null
                || albedoImage == null || image == null || bakedMaskBuffer == null) {
            return;
        }
        if (VoxelOccupancyBuffer.originSx() == Integer.MIN_VALUE) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-02): si la GI se encendio en caliente, la imagen todavia puede
        // ser la de 1x1 (el ahorro del modo apagado). Sin esto, el kernel escribe fuera y no se ve.
        if (GI_ENABLED) {
            asegurarGiCompleta();
        }
        try (MemoryStack stack = stackPush()) {
            // El COMPUESTO se LEE aqui (el splat lo reescribira despues: verde -> rojo del frame
            // anterior al nuevo). Barrier pura de GENERAL a GENERAL con el acceso cambiado.
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    composite.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            // La GI se escribe: lo que dejo el frame anterior se lee (barrier de lectura a escritura).
            VulkanImage.transitionLayout(stack, cb, giImage, 0,
                    giImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            // El ALBEDO y el HORNEADO los escribe otro pase (la subida y el horneado): se leen.
            VulkanImage.transitionLayout(stack, cb, albedoImage, 0,
                    albedoImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            GI_PUSH.clear();
            GI_PUSH.putInt(VoxelOccupancyBuffer.originSx());
            GI_PUSH.putInt(VoxelOccupancyBuffer.originSy());
            GI_PUSH.putInt(VoxelOccupancyBuffer.originSz());
            GI_PUSH.putInt(limpiar ? 0 : PaseLuz.REBOTE_FINO_K);   // ESPEJO del push del splat
            // [DELTA] P6-quater (2026-11-18): EL SALTO DE 4 BLOQUES (255 = 1,00) y su tope.
            // Con el salto apagado el kernel queda EXACTAMENTE como el de P6-bis (el mismo camino que
            // se midio), que es lo que hace que la perilla sea un A/B de verdad.
            GI_PUSH.putInt((!limpiar && SALTO_ENABLED) ? SALTO_PESO_255 : 0);
            // LA MAGNITUD (0 = apagada). En el modo "limpiar" va a 0 por construccion: el kernel deja
            // `giImage` a cero y el splat no aporta nada.
            GI_PUSH.putInt(limpiar ? 0 : Math.max(0, Math.min(255, GI_ESCALA_PCT * 255 / 100)));
            GI_PUSH.flip();
            giPipeline.bind(cb);
            giPipeline.pushConstants(cb, GI_PUSH);
            giPipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(composite.getImageView()),
                    new ComputePipeline.StorageImageResource(image.getImageView()),
                    // [DELTA] MEMORIA (2026-12-10): el COLOR del albedo (RGBA8), no la marca.
                    new ComputePipeline.StorageImageResource(albedoColorImage.getImageView()),
                    new ComputePipeline.StorageImageResource(giImage.getImageView()),
                    new ComputePipeline.BufferResource(bakedMaskBuffer.getId(), 0, VK_WHOLE_SIZE));
            giPipeline.dispatch(cb, BOX_X, BOX_Y, BOX_Z);
            // Y se deja lista para que el SPLAT la lea (escritura -> lectura).
            VulkanImage.transitionLayout(stack, cb, giImage, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            gis++;
            giLimpiar = false;
        } catch (Throwable t) {
            Initializer.LOGGER.error("[OrganelliumField] fallo la difusion de la GI", t);
        }
    }

    private static void splat(VkCommandBuffer cb, int sourceCount) {
        // [DELTA] LUMINA PERF (2026-12-21): las salidas tempranas dejan el contador a CERO: si no,
        // un valor viejo > 0 se lee como "el composito cambio" (y el atlas de esquinas no se
        // refresca nunca). (o_-)
        splatBits = 0;
        if (composite == null) {
            return;
        }
        // [DELTA] P2 (2026-10-20): SIN CAJA NO HAY SPLAT. Si la grilla todavia no tiene origen (el
        // MIN_VALUE del arranque), la seccion de MUNDO seria basura => el anillo llevaria el splat a
        // una seccion equivocada y CORRUPTRIA el atlas (el sintoma: "la luz aparece corrida" en una
        // zona que no es de la fuente).
        if (VoxelOccupancyBuffer.originSx() == Integer.MIN_VALUE) {
            return;
        }
        if (sourceCount <= 0 && lastSplatSources <= 0 && !OrganelliumFarField.ENABLED && !GI_ENABLED
                && !giLimpiar) {
            // No hay luz dinamica, el frame anterior tampoco, y el far tier esta apagado: B ya es A (el
            // horneado escribe los dos) => no hay nada que hacer.
            return;
        }
        lastSplatSources = sourceCount;
        // [DELTA] LUMINA PERF (2026-12-01) **LA SALIDA POR MASCARA VACIA VA ANTES DE LAS BARRERAS.**
        //
        // MEDIDO con el reloj de tarjeta: este pase cuesta 2,5-3 ms SIEMPRE, con mascara vacia
        // (`splatSecciones=0/8000`) y con mascara llena. Y el despacho por lista no lo movio. La
        // razon es que las dos transiciones de layout del atlas (131 MB) se hacian ANTES de mirar la
        // mascara: `transitionLayout` con el mismo layout emite la barrera de memoria igual. O sea
        // que el coste no era el compute: era el TRAMITE de la imagen, pagado en todos los frames.
        // Aqui se mira la mascara antes de tocar nada. (x_x)
        splatBits = 0;
        for (int m : SPLAT_MASK) {
            splatBits += Integer.bitCount(m);
        }
        splatTrabajo += splatBits; // [DELTA] 2026-12-16: el trabajo acumulado, para el A/B (o_-)
        if (splatBits == 0) {
            splatsVacios++;
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-01) **UNA IMAGEN NULA NO LLEGA AL `bindResources`.**
        //
        // MEDIDO: `bounceImage()` en null llego al bind y el `NullPointerException` NO se queda en
        // "no se ve el rebote": rompe el command buffer a medio grabar y el envio devuelve
        // `VK_ERROR_DEVICE_LOST` (cliente muerto a los 6 s, con un frame de 869 ms). Aqui se corta el
        // pase: sin las seis imagenes no hay nada que componer, y el vertex entrega vanilla. (x_x)
        if (image == null || composite == null || albedoImage == null || giImage == null
                || OrganelliumFarField.gatherImage() == null || OrganelliumFarField.bounceImage() == null) {
            splatsSinImagen++;
            return;
        }
        // [DELTA] LUMINA 2.0 P6-bis (2026-11-18): LA DIFUSION, ANTES DEL SPLAT (que la suma).
        // [DELTA] LUMINA PERF (2026-12-02): y UNA barrera para que la imagen de la GI nunca llegue al
        // bind en UNDEFINED (con la GI apagada es de 1x1 y no la escribe nadie, pero se bindea igual).
        if (!giLayoutListo) {
            try (MemoryStack stack = stackPush()) {
                VulkanImage.transitionLayout(stack, cb, giImage, 0,
                        giImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            }
            giLayoutListo = true;
        }
        gi(cb);
        // [DELTA] LUMINA PERF (2026-12-02): LA MASCARA AL BUFFER, ANTES DEL COMPUTE (binding 10).
        // El blur la reusa: corre despues de esto en el mismo command buffer y la barrera de la subida
        // (TRANSFER -> COMPUTE) ya la deja visible para los dos.
        subirMascaraSucia(cb);
        try (MemoryStack stack = stackPush()) {
            // [DELTA] 2026-10-19: LA BARRERA ENTRE EL HORNEADO Y EL SPLAT. El horneado escribe A (y B)
            // y el splat LEE A: sin la barrera, el splat puede leer A a medias => la luz dinamica sale
            // de otro sitio (el sintoma seria "la luz de la mano parpadea" al caminar).
            // `transitionLayout` con el MISMO layout emite la barrera de memoria igual (en Vulkan,
            // oldLayout == newLayout es una barrera pura) => no hace falta un VkImageMemoryBarrier a mano.
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            // El COMPOSITO lo escribe este compute => a GENERAL (el fragment lo lee como sampler).
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    composite.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

            // Las fuentes dinamicas se suben por TRANSFERENCIA (vkCmdCopyBuffer) y este compute las LEE.
            StorageBuffer dynBuffer = DynLightSplatSources.buffer();
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
            fillBarrier(inBarrier.get(0), dynBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            // [DELTA] S5-V (2026-11-23): la validez tambien la sube TRANSFER y la lee este compute. Sin
            // esta barrera, un frame sin bakes leeria la mascara del frame anterior. (o_-)
            fillBarrier(inBarrier.get(1), ValidezSlots.buffer().getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            SPLAT_PUSH.clear();
            SPLAT_PUSH.putInt(VoxelOccupancyBuffer.originSx());
            SPLAT_PUSH.putInt(VoxelOccupancyBuffer.originSy());
            SPLAT_PUSH.putInt(VoxelOccupancyBuffer.originSz());
            SPLAT_PUSH.putInt(sourceCount);
            // [DELTA] P3 (2026-10-20): el peso de la luz TRANSPORTADA (el far tier). Con 0, el far tier
            // no aporta (kill-switch real).
            SPLAT_PUSH.putFloat(OrganelliumFarField.K_FAR);
            // [DELTA] P7.4 (2026-10-20): el peso del REBOTE en la composicion (float). 1.0 = tal cual
            // (el rebote ya trae su propia atenuacion por salto, que es el knob del compute).
            // [DELTA] P8 (2026-10-21): sale de una PROPIEDAD (el A/B del rebote: 0 = sin rebote).
            SPLAT_PUSH.putFloat(OrganelliumFarField.BOUNCE_SCALE);
            // [DELTA] P7 (2026-10-20): el flag de oclusion ESTRICTA (pad1). Ver `STRICT_OCCLUSION`.
            SPLAT_PUSH.putInt(STRICT_OCCLUSION ? 1 : 0);
            // [DELTA] F15 (2026-11-17, noche 9): EL PESO DEL REBOTE FINO (pad2, en punto fijo 0..255).
            // ESPEJO de `PaseLuz.REBOTE_FINO_K` (64 = 0,25). 0 = apagado (la clave del jugador es
            // `organellium.lumina.bounce`, ver `LuminaConfig`).
            // [DELTA] P6-bis (2026-11-18): CON LA GI ENCENDIDA, EL REBOTE DE UN BLOQUE VA A CERO: es su
            // PRIMERA iteracion. Dejarlos a la vez cuenta el primer rebote dos veces.
            SPLAT_PUSH.putInt((BOUNCE_FINE_ENABLED && !GI_ENABLED) ? PaseLuz.REBOTE_FINO_K : 0);
            // [DELTA] LUMINA PERF (2026-12-02): LA GI ESTA ENCENDIDA (0/1). Con la GI apagada la
            // imagen es de 1x1 y el shader NO la lee: fuera de la imagen, `imageLoad` devuelve un
            // valor INDEFINIDO (no necesariamente 0), y ese valor entraria en la composicion como luz
            // inventada. La puerta barata es no leer. (x_x)
            SPLAT_PUSH.putInt(GI_ENABLED ? 1 : 0);
            // [DELTA] LUMINA PERF (2026-12-02): LA MASCARA YA NO VIAJA EN EL PUSH. Va en
            // `dirtyMaskBuffer` (binding 10), que sube `subirMascaraSucia` unas lineas mas arriba.
            // Aqui solo se cuenta para la telemetria (el conteo bueno ya se hizo antes de las
            // barreras, que es donde se decide si hay algo que hacer).
            SPLAT_PUSH.flip();
            // [DELTA] P2-fix (2026-10-20): EL PIPELINE TIENE QUE BINDearSE (si no, el dispatch corre
            // con el pipeline que quedara bindeado antes, con el descriptor set de otro => crash).
            splatPipeline.bind(cb);
            splatPipeline.pushConstants(cb, SPLAT_PUSH);

            splatPipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(image.getImageView()),
                    new ComputePipeline.StorageImageResource(composite.getImageView()),
                    new ComputePipeline.BufferResource(dynBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(VoxelOccupancyBuffer.buffer().getId(), 0,
                            VK_WHOLE_SIZE),
                    // [DELTA] P5: el far tier (el GATHER del paper: la luz transportada).
                    new ComputePipeline.StorageImageResource(OrganelliumFarField.gatherImage().getImageView()),
                    // [DELTA] P4-fix: la mascara de tiles validos (binding 5 del shader).
                    new ComputePipeline.BufferResource(bakedMaskBuffer.getId(), 0, VK_WHOLE_SIZE),
                    // [DELTA] P7.4 (2026-10-20): EL REBOTE (binding 6 del shader).
                    new ComputePipeline.StorageImageResource(OrganelliumFarField.bounceImage().getImageView()),
                    // [DELTA] F15 (2026-11-17, noche 9): EL ALBEDO (binding 7 del shader): el color de
                    // superficie de cada bloque, para el rebote fino.
                    new ComputePipeline.StorageImageResource(albedoImage.getImageView()),
                    // [DELTA] P6-bis (2026-11-18): LA GI (binding 8 del shader), la difusion del
                    // frame anterior. Se suma como el rebote: es la MISMA luz, la que reboto.
                    new ComputePipeline.StorageImageResource(giImage.getImageView()),
                    // [DELTA] S5-V (2026-11-23): LA VALIDEZ (binding 9). Si la rejilla de una seccion
                    // no se ha barrido, su oclusion es OPACA en vez de "aire". (⌒‿⌒)
                    new ComputePipeline.BufferResource(ValidezSlots.buffer().getId(), 0, VK_WHOLE_SIZE),
                    // [DELTA] LUMINA PERF (2026-12-02): LA MASCARA DE TILES SUCIOS (binding 10), la
                    // que antes viajaba en el push constant. (^_^)
                    new ComputePipeline.BufferResource(dirtyMaskBuffer.getId(), 0, VK_WHOLE_SIZE),
                    // [DELTA] MEMORIA (2026-12-10): EL ALBEDO DE COLOR (binding 11) para el rebote
                    // fino. De 1x1 si la GI/rebote esta apagado: el rebote ni se ejecuta.
                    new ComputePipeline.StorageImageResource(albedoColorImage.getImageView()));
            // [DELTA] P8-bis (2026-10-21): el atlas de sombra (binding 7) YA NO se bindea aqui: la
            // sombra la aplica el VERTEX del terreno (a resolucion de bloque), no el splat.
            // Un workgroup por seccion de la caja: el compute deduce la seccion de MUNDO del
            // `gl_WorkGroupID` + la origen de la caja.
            splatPipeline.dispatch(cb, BOX_X, BOX_Y, BOX_Z);
            splats++;
            // [DELTA] (2026-11-14) B acaba de reescribirse ENTERA => es pristina: el difuminado de este
            // frame puede leerla sin acumular suavizado (ver lur).
            blurFresh = true;
        }
    }

    /**
     * EL DIFUMINADO DEL COMPOSITO: dos pasadas separables (horizontal y vertical) sobre las 256 tiles.
     *
     * <p><b>POR QUE EN EL SITIO</b>: el splat reescribe B ENTERA cada frame (B = A + la dinamica +
     * el far + el rebote), asi que despues de el B es <b>pristina</b> y se puede difuminar sin que el
     * suavizado se ACUMULE de un frame a otro (que es el fallo clasico: difuminar la salida difuminada
     * de ayer acaba en papilla). Si el splat no corrio, no se difumina: B no cambio y su valor ya es
     * el que toca. (o_O)</p>
     *
     * <p><b>EL ALFA NO SE TOCA</b> (es la COBERTURA del near tier, una marca 0/255): el shader copia
     * el del centro. Y la ESCALERA por profundidad (las filas de abajo del atlas) tampoco se toca: es
     * otra rejilla. (o_-)</p>
     */
    private static void blur(VkCommandBuffer cb) {
        if (!BLUR_ENABLED || !blurFresh || composite == null || blurImage == null
                || blurPipeline == null || dirtyListBuffer == null || listaSuciosCount <= 0) {
            return;
        }
        blurFresh = false;                 // se consume: si el splat no corre, no se vuelve a difuminar
        try (MemoryStack stack = stackPush()) {
            // B la acaba de ESCRIBIR el splat => barrera escritura -> lectura (mismo layout: barrera
            // pura de memoria, ver la nota del splat).
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            // El temporal: a GENERAL (la primera vez desde UNDEFINED).
            VulkanImage.transitionLayout(stack, cb, blurImage, 0,
                    blurImage.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

            blurPipeline.bind(cb);

            // [DELTA] MEMORIA (2026-12-10): POR OLAS de BLUR_FRANJA_TILES tiles. El temporal indexa
            // por posicion EN LA LISTA (no por slot del atlas), asi que solo tiene que caber una
            // ola (4 MiB). El kernel y el trabajo por tile son LOS DE SIEMPRE: el resultado es
            // bit-exacto al de difuminar el atlas entero. En regimen hay una sola ola. (o_-)
            for (int base = 0; base < listaSuciosCount; base += BLUR_FRANJA_TILES) {
                int n = Math.min(BLUR_FRANJA_TILES, listaSuciosCount - base);

                // ---- pasada 1: B -> T (horizontal, dentro de cada fila de 16)
                // El push son TRES parametros (axis, filas, base de la ola); la LISTA de tiles
                // sucios va en el buffer (binding 2) y el DESPACHO solo cubre esos tiles. (o_-)
                BLUR_PUSH.clear();
                BLUR_PUSH.putInt(0);
                BLUR_PUSH.putInt(BLUR_FILAS);
                BLUR_PUSH.putInt(base);
                BLUR_PUSH.flip();
                blurPipeline.pushConstants(cb, BLUR_PUSH);
                blurPipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(composite.getImageView()),
                        new ComputePipeline.StorageImageResource(blurImage.getImageView()),
                        new ComputePipeline.BufferResource(dirtyListBuffer.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(bakedMaskBuffer.getId(), 0, VK_WHOLE_SIZE));
                blurPipeline.dispatch(cb, BLUR_TROZOS_POR_TILE, n, 1);

                // ---- barrera entre las dos pasadas: T escrita -> T leida, y B leida -> B escrita
                VulkanImage.transitionLayout(stack, cb, blurImage, 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                VulkanImage.transitionLayout(stack, cb, composite, 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);

                // ---- pasada 2: T -> B (vertical, dentro de cada tile)
                BLUR_PUSH.clear();
                BLUR_PUSH.putInt(1);
                BLUR_PUSH.putInt(BLUR_FILAS);
                BLUR_PUSH.putInt(base);
                BLUR_PUSH.flip();
                blurPipeline.pushConstants(cb, BLUR_PUSH);
                blurPipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(blurImage.getImageView()),
                        new ComputePipeline.StorageImageResource(composite.getImageView()),
                        new ComputePipeline.BufferResource(dirtyListBuffer.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(bakedMaskBuffer.getId(), 0, VK_WHOLE_SIZE));
                blurPipeline.dispatch(cb, BLUR_TROZOS_POR_TILE, n, 1);

                // ---- barrera para la ola siguiente: B escrita -> B leida, T leida -> T escrita
                VulkanImage.transitionLayout(stack, cb, composite, 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                VulkanImage.transitionLayout(stack, cb, blurImage, 0,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }

            // [DELTA] P1 LUMINA-P (2026-11-17, noche 12): LA PIRAMIDE, DESPUES DEL BLUR.
            //
            // POR QUE AL FINAL: la piramide tiene que reducir lo que de verdad se ve -con la penumbra
            // ya aplicada-, no el composito a medias. Y por que es OPCIONAL: en P1 nadie lee L1, asi
            // que con la clave apagada el frame es exactamente el de antes (y eso es lo que permite
            // medir el coste con y sin ella en la misma sesion).
            //
            // OJO (esto costo una corrida): esta llamada NO existia cuando se midio la primera vez, y
            // los dos brazos del A/B salieron identicos porque ninguno construia la piramide. Si se
            // anade un pase nuevo, la linea de log de su telemetria es la prueba de que corre. (x_x)
            if (team.visceral.organellium.glue.config.LuminaConfig.piramideEnabled()) {
                reducirPiramide(cb);
                trazaPiramideUnaVez();
            }
            // B se queda en GENERAL: lo publica `publishToShaders` al final del frame.
        }
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): marca las ESQUINAS dependientes de un tile del composito.
     *
     * <p>El tile de esquinas C lee las muestras de los tiles {C-1, C} en cada eje (el promedio 2x2x2
     * en la frontera de la caja clampa al propio tile). O sea que un tile que cambia ensucia C = S y
     * C = S+1 en cada eje (8 tiles, los que existan dentro de la caja). (o_-)</p>
     */
    private static void marcarEsquinasDeSlot(int slot) {
        if (!ESQUINAS || esquinas == null || slot < 0 || slot >= SLOTS) {
            return;
        }
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        int oxm = Math.floorMod(ox, BOX_X);
        int oym = Math.floorMod(oy, BOX_Y);
        int ozm = Math.floorMod(oz, BOX_Z);
        int sx = slot % BOX_X;
        int t = slot / BOX_X;
        int sz = t % BOX_Z;
        int sy = t / BOX_Z;
        int bx = Math.floorMod(sx - oxm, BOX_X);
        int by = Math.floorMod(sy - oym, BOX_Y);
        int bz = Math.floorMod(sz - ozm, BOX_Z);
        synchronized (DIRTY_LOCK) {
            for (int ex = 0; ex <= 1; ex++) {
                int nx = bx + ex;
                if (nx >= BOX_X) {
                    continue;
                }
                for (int ey = 0; ey <= 1; ey++) {
                    int ny = by + ey;
                    if (ny >= BOX_Y) {
                        continue;
                    }
                    for (int ez = 0; ez <= 1; ez++) {
                        int nz = bz + ez;
                        if (nz >= BOX_Z) {
                            continue;
                        }
                        int s2 = VoxelOccupancyBuffer.ringSlot(ox + nx, oy + ny, oz + nz);
                        ESQUINAS_SUCIAS[s2 >>> 5] |= 1 << (s2 & 31);
                    }
                }
            }
        }
        esquinasUltimoCambio = esquinasEpoch;
        esquinasFrescas = false;
        TAPS_BUF.putFloat(8, 0.0f);
    }

    /** Marca las esquinas de todos los tiles de la mascara del splat (densa => todas). (o_-) */
    private static void marcarEsquinasDeMascara() {
        if (!ESQUINAS || esquinas == null) {
            return;
        }
        int bitsTot = 0;
        for (int m : SPLAT_MASK) {
            bitsTot += Integer.bitCount(m);
        }
        if (bitsTot * 8 >= SLOTS) {
            synchronized (DIRTY_LOCK) {
                java.util.Arrays.fill(ESQUINAS_SUCIAS, -1);
                int resto = SLOTS & 31;
                if (resto != 0) {
                    ESQUINAS_SUCIAS[MASK_INTS - 1] = (1 << resto) - 1;
                }
            }
            esquinasUltimoCambio = esquinasEpoch;
            esquinasFrescas = false;
            TAPS_BUF.putFloat(8, 0.0f);
            return;
        }
        for (int w = 0; w < MASK_INTS; w++) {
            int bits = SPLAT_MASK[w];
            while (bits != 0) {
                int b = Integer.numberOfTrailingZeros(bits);
                bits &= bits - 1;
                marcarEsquinasDeSlot((w << 5) + b);
            }
        }
    }

    private static boolean hayEsquinasSucias() {
        for (int m : ESQUINAS_SUCIAS) {
            if (m != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): recalcula hasta {@link #CORNER_BUDGET} tiles de esquinas.
     * Corre en el command buffer del frame, DESPUES del splat/blur y ANTES de publicar. (o_-)
     */
    private static void procesarEsquinas(VkCommandBuffer cb) {
        if (cornerPipeline == null || cornerListBuffer == null || composite == null || esquinas == null) {
            return;
        }
        CORNER_LIST_STAGING.clear();
        int n = 0;
        synchronized (DIRTY_LOCK) {
            for (int w = 0; w < MASK_INTS && n < CORNER_BUDGET; w++) {
                int bits = ESQUINAS_SUCIAS[w];
                while (bits != 0 && n < CORNER_BUDGET) {
                    int b = Integer.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    int slot = (w << 5) + b;
                    if (slot >= SLOTS) {
                        continue;
                    }
                    CORNER_LIST_STAGING.putInt(slot);
                    ESQUINAS_SUCIAS[w] &= ~(1 << b);
                    n++;
                }
            }
        }
        if (n == 0) {
            return;
        }
        CORNER_LIST_STAGING.flip();
        cornerListBuffer.reset();
        cornerListBuffer.recordCopyCmd(CORNER_LIST_STAGING);
        try (MemoryStack stack = stackPush()) {
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(inBarrier.get(0), cornerListBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);
            // El composito: lo lee este compute (y ya no lo escribe nadie este frame). (o_-)
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    composite.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            VulkanImage.transitionLayout(stack, cb, esquinas, 0,
                    esquinas.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        }
        CORNER_PUSH.clear();
        CORNER_PUSH.putInt(VoxelOccupancyBuffer.originSx());
        CORNER_PUSH.putInt(VoxelOccupancyBuffer.originSy());
        CORNER_PUSH.putInt(VoxelOccupancyBuffer.originSz());
        CORNER_PUSH.putInt(0);
        CORNER_PUSH.flip();
        cornerPipeline.bind(cb);
        cornerPipeline.pushConstants(cb, CORNER_PUSH);
        cornerPipeline.bindResources(cb,
                new ComputePipeline.StorageImageResource(composite.getImageView()),
                new ComputePipeline.StorageImageResource(esquinas.getImageView()),
                new ComputePipeline.BufferResource(cornerListBuffer.getId(), 0, VK_WHOLE_SIZE));
        cornerPipeline.dispatch(cb, CORNER_TROZOS_POR_TILE, n, 1);
        esquinasTiles += n;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): decide si se procesa el atlas de esquinas y publica su
     * estado en `u_OrgTaps.z`. Solo se recalcula cuando no hubo cambios en este frame ni en el
     * anterior (lo que marca `soltar` puede necesitar el bind a CERO del flush). (o_-)
     */
    private static void actualizarEsquinas(VkCommandBuffer cb) {
        if (!ESQUINAS || esquinas == null || cornerPipeline == null) {
            TAPS_BUF.putFloat(8, 0.0f);
            return;
        }
        boolean reciente = (esquinasUltimoCambio == esquinasEpoch)
                || (esquinasUltimoCambio == esquinasEpoch - 1);
        if (!reciente && hayEsquinasSucias()) {
            procesarEsquinas(cb);
            reciente = (esquinasUltimoCambio == esquinasEpoch)
                    || (esquinasUltimoCambio == esquinasEpoch - 1);
        }
        esquinasFrescas = !reciente && !hayEsquinasSucias();
        TAPS_BUF.putFloat(8, esquinasFrescas ? 1.0f : 0.0f);
        VTextureSelector.bindOwnedTexture(SLOT_ESQUINAS, esquinas);
        if (esquinasFrescas) {
            esquinasFramesListos++;
            if (!esquinasTraza) {
                esquinasTraza = true;
                Initializer.LOGGER.info("[esquinas] atlas de ESQUINAS fresco: el vertex del terreno lee"
                        + " 1 texel por vertice (tiles={} framesListos={})", esquinasTiles,
                        esquinasFramesListos);
            }
        }
    }

    /**
     * Deja la imagen en el layout que el FRAGMENT espera ({@code SHADER_READ_ONLY_OPTIMAL}) y con la
     * escritura del horneado visible. La llama el feed por frame DESPUES de la sonda.
     *
     * <p>Se hace aca y no dentro de {@link #bake} porque entre los dos corre la sonda del campo, que es
     * otro COMPUTE que la lee como storage image (y eso exige GENERAL).
     *
     * <p>[DELTA] P2 (2026-10-20): lo que se deja listo es el COMPOSITO (B), que es lo que lee el
     * vertex. El campo horneado (A) se queda en GENERAL (lo leen la sonda y el splat).
     */
    public static void publishToShaders(VkCommandBuffer cb) {
        if (!ENABLED || cb == null || image == null || composite == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-21): el atlas de ESQUINAS se publica como el composito (lo
        // lee el VERTEX del terreno). Va ANTES del corte de "ya esta en solo lectura" del composito:
        // el pase de esquinas lo dejo en GENERAL y la salida temprana se lo saltaria. (o_-)
        if (esquinas != null
                && esquinas.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            try (MemoryStack stack = stackPush()) {
                VulkanImage.transitionLayout(stack, cb, esquinas, 0,
                        esquinas.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_READ_BIT);
            }
        }
        // [DELTA] LUMINA PERF (2026-12-01) **SI YA ESTA EN "SOLO LECTURA", NO SE TOCA.**
        //
        // MEDIDO: con el campo encendido el frame de GPU es 7,50-7,66 ms; apagado, 1,82-1,85. La suma
        // de los cinco tramos del tick del campo es 0,07 ms, y apagar el MUESTREO del vertice no mueve
        // la aguja (7,17-8,24). O sea que los ~5,6 ms estan FUERA del tick, en algo que solo existe con
        // el campo encendido.
        //
        // Este era el candidato: `VulkanImage.transitionLayout` NO compara layouts (`barrier.oldLayout(
        // image.currentLayout)` y emite `vkCmdPipelineBarrier` igual), asi que esto movia el compuesto
        // -131 MB- a SHADER_READ_ONLY EN TODOS LOS FRAMES, aunque ya estuviera ahi. En un frame donde
        // nada escribio el compuesto (la mascara vacia, la cola a cero) el layout ya es el bueno y la
        // barrera solo puede costar: no hay ninguna escritura de la que dependa el vertex.
        //
        // Es seguro: `bake` y `splat` dejan el compuesto en GENERAL cuando escriben, asi que si esta en
        // SHADER_READ_ONLY es que nadie escribio y no hay dependencia que poner. (x_x)
        if (composite.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            transicionesEvitadas++;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // [DELTA] P2 (2026-10-20): lo que lee el vertex es el COMPOSITO (B). El campo horneado (A)
            // NO se transiciona: se queda en GENERAL, que es lo que necesitan la sonda y el splat
            // (los dos son computes que la leen como storage image).
            VulkanImage.transitionLayout(stack, cb, composite, 0,
                    composite.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
            transicionesHechas++;
        }
    }

    /** Frames en que el compuesto ya estaba en solo-lectura y NO se emitio la barrera. (o_-) */
    public static long transicionesEvitadas() {
        return transicionesEvitadas;
    }

    /** Frames en que si hubo que transicionar (alguien escribio el compuesto). (o_-) */
    public static long transicionesHechas() {
        return transicionesHechas;
    }

    private static long transicionesEvitadas;
    private static long transicionesHechas;

    /** Estructura de barrera de buffer: misma forma que usa el vendor en LodCulling.fillBufferBarrier. */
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

    /**
     * [DELTA] (2026-11-14) EL MARCH DE OCLUSION, EN ENTEROS, DEVOLVIENDO LA TRANSMITANCIA (0..255).
     * ESPEJO EXACTO de {@code orgTransmitencia255} del include {@code organellium_occlusion.glsl}.
     *
     * <p>EL ALGORITMO VIVE EN {@link VoxelOcclusion} (que es lo que el test ejercita con una rejilla
     * de mentira); aqui solo se le pasa la grilla real. El ESPEJO EN GLSL es el include: los dos
     * tienen que decir EXACTAMENTE lo mismo. Si divergen, la sonda `[FieldProbe]` da DESAJUSTES que
     * no son de transporte.</p>
     *
     * <p>Con floats la sonda compararia con TOLERANCIA, y una tolerancia esconde el bug que hay que
     * encontrar (leccion #3 de L1). Con enteros es exacto.</p>
     *
     * <p>Los extremos NO se muestrean: arranca a 1 bloque del origen y termina a 1 del destino, asi un
     * bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).</p>
     *
     * <p>[DELTA] F0 (2026-10-19): las coordenadas son BLOQUES DE MUNDO (no relativos a la caja): el
     * `opacidadRel` que consulta es el espejo del compute y trabaja en mundo.</p>
     *
     * <p>[DELTA] 2026-11-14: antes devolvia un booleano; ahora ATENUA por celda cruzada (una losa
     * deja pasar la mitad, una capa de nieve casi todo). La pregunta binaria, cuando se necesita, es
     * `transmitencia(...) == 0`.</p>
     */
    private static int transmitencia(int ax, int ay, int az, int bx, int by, int bz) {
        return VoxelOcclusion.transmitencia(GRID, ax, ay, az, bx, by, bz, STRICT_OCCLUSION);
    }

    /**
     * [DELTA] LUMINA 2.0 P3 (2026-11-18): LA OCLUSION DEL ESPEJO, POR EL MISMO CAMINO QUE LA GPU.
     *
     * <p>Con {@link #PENUMBRA_ENABLED} el horneado usa el cono de cinco rayos, asi que la referencia
     * de CPU tiene que usarlo TAMBIEN. Si el espejo se quedara con la linea central, `[FieldProbe]`
     * daria DESAJUSTE en cada muestra con silueta y el aviso se volveria ruido de fondo (que es
     * exactamente lo que costo la noche del empaquetado del alfa).</p>
     */
    private static int transmitenciaOclusion(int ax, int ay, int az, int bx, int by, int bz, int u1) {
        boolean extendido = (u1 & (1 << SectionEmitters.MARCA_EXTENDIDO)) != 0;
        boolean cono = PENUMBRA_MODO >= 2 || (PENUMBRA_MODO == 1 && extendido);
        if (cono) {
            return VoxelOcclusion.transmitenciaCono(GRID, ax, ay, az, bx, by, bz, STRICT_OCCLUSION);
        }
        return VoxelOcclusion.transmitencia(GRID, ax, ay, az, bx, by, bz, STRICT_OCCLUSION);
    }

    /** La grilla real como predicado de opacidad (el mismo que usa el include compartido). */
    private static final VoxelOcclusion.Opacidad GRID = VoxelOccupancyBuffer::opacidadRel;

    /**
     * LA REFERENCIA DE CPU del horneado: la MISMA formula que {@code field_bake.csh}, en enteros.
     *
     * <p>El checksum no agrupa igual que el shader (el shader suma de a 64 texeles por grupo y despues
     * se suman los grupos), y esta bien: la suma en {@code uint} es conmutativa y asociativa modulo
     * 2^32, asi que el resultado es el mismo numero. Lo que NO se puede cambiar es la aritmetica.
     *
     * <p>[DELTA] F0 (2026-10-19): se recorre la caja por SECCION DE MUNDO (no por posicion en la caja)
     * y los emisores se leen por el ANILLO (`VoxelOccupancyBuffer.ringSlot`): el mismo slot para la
     * misma seccion de mundo, exactamente como hace el compute.
     */
    public static long[] referenceChecksum() {
        int range = range();
        int nb = halo();
        // [DELTA] P1 (2026-10-20): `den` ya no existe (el falloff es lineal: el de vanilla).
        int sum32 = 0;
        long bits = 0L;
        long nonZero = 0L;
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return new long[]{0L, 0L, 0L};
        }
        for (int by = 0; by < BOX_Y; by++) {
            for (int bz = 0; bz < BOX_Z; bz++) {
                for (int bx = 0; bx < BOX_X; bx++) {
                    // La seccion de MUNDO que se hornea (el atlas guarda, en su slot del anillo, la luz
                    // de EXACTAMENTE esta seccion).
                    int sx = ox + bx;
                    int sy = oy + by;
                    int sz = oz + bz;
                    for (int s = 0; s < SAMPLES_PER_SECTION; s++) {
                        // [DELTA] (2026-11-14) el decode sigue las constantes (lattice 16 = 1 por bloque).
                        int lx = s & LATTICE_MASK;
                        int lz = (s >> LATTICE_LOG) & LATTICE_MASK;
                        int ly = (s >> (2 * LATTICE_LOG)) & LATTICE_MASK;
                        // TODO EN MUNDO (el compute tambien): la muestra es un bloque del mundo.
                        int blkX = sx * 16 + lx * SAMPLE_STEP;
                        int blkY = sy * 16 + ly * SAMPLE_STEP;
                        int blkZ = sz * 16 + lz * SAMPLE_STEP;

                        // ESPEJO EXACTO de field_bake.csh: los (2nb+1)^3 vecinos, el mismo falloff
                        // entero, la intensidad = MAXIMO y el color = EL DE LA FUENTE QUE MAS APORTA
                        // (antes era el promedio pesado; se cambio el 18-11 porque tres fuentes de
                        // colores distintos promediadas dan GRIS y el color se perdia en el horneado).
                        // Cualquier diferencia aca no es "un poco distinta": es un DESAJUSTE, y la
                        // sonda lo reporta como fallo.
                        long sumW = 0L;
                        long sumR = 0L;
                        long sumG = 0L;
                        long sumB = 0L;
                        long maxW = 0L;
                        // EL COLOR de la fuente que mas aporta (espejo del `colMax` del kernel).
                        long colMax = 0L;
                        // [DELTA] P8 (2026-10-21): LA COBERTURA DEL NEAR TIER (el alfa del atlas).
                        // ESPEJO EXACTO de `field_bake.csh`: se marca cuando hay un emisor dentro del
                        // alcance de la muestra y ANTES del test de oclusion (un emisor tapado por
                        // un muro sigue contando: el near tier manda ahi => el muro tapa).
                        long covered = 0L;
        // [DELTA] LUMINA 2.0 P1 (2026-11-18): EL NIVEL SIN OCLUSION, espejo de `maxNivel` del kernel.
        long maxNivel = 0L;
                        for (int dy = -nb; dy <= nb; dy++) {
                            for (int dz = -nb; dz <= nb; dz++) {
                                for (int dx = -nb; dx <= nb; dx++) {
                                    int nsx = sx + dx;
                                    int nsy = sy + dy;
                                    int nsz = sz + dz;
                                    // La seccion vecina tiene que estar DENTRO de la caja: fuera no hay
                                    // dato (el compute hace lo mismo).
                                    if (nsx < ox || nsx >= ox + BOX_X || nsy < oy || nsy >= oy + BOX_Y
                                            || nsz < oz || nsz >= oz + BOX_Z) {
                                        continue;
                                    }
                                    int nslot = VoxelOccupancyBuffer.ringSlot(nsx, nsy, nsz);
                                    int count = Math.min(SectionEmitters.count(nslot),
                                            SectionEmitters.MAX_PER_SECTION);
                                    for (int e = 0; e < count; e++) {
                                        int u0 = SectionEmitters.packed(nslot, 1 + e * 2);
                                        int u1 = SectionEmitters.packed(nslot, 2 + e * 2);
                                        int ex = nsx * 16 + (u0 & 15);
                                        int ey = nsy * 16 + ((u0 >> 4) & 15);
                                        int ez = nsz * 16 + ((u0 >> 8) & 15);
                                        int level = (u0 >> 12) & 15;
                                        // [DELTA] P1 (2026-10-20): EL ALCANCE ES EL NIVEL (el de
                                        // vanilla) y el tope `range` solo recorta. ESPEJO EXACTO de
                                        // `field_bake.csh`: si divergen, la sonda [FieldProbe] da
                                        // DESAJUSTES y el transporte parece roto cuando lo que esta
                                        // mal es el espejo.
                                        int reach = Math.min(level, range);
                                        if (reach <= 0) {
                                            continue;
                                        }
                                        // [DELTA] P1-fix (2026-10-20): LA DISTANCIA ES CHEBYSHEV
                                        // (el maximo de los ejes), NO Manhattan. ESPEJO EXACTO de
                                        // [DELTA] (2026-11-17, noche) **L1, EL DIAMANTE DE VANILLA.**
                                        //
                                        // Aqui estaba Chebyshev con un comentario que afirmaba "en vanilla
                                        // la luz es un cubo". Es FALSO: el motor de luz de Minecraft
                                        // propaga a los 6 vecinos de cara, un paso = un nivel => la
                                        // iso-superficie es un OCTAEDRO (en un suelo llano, un diamante
                                        // |dx|+|dy|+|dz|). Con Chebyshev la luz llegaba 14 bloques en
                                        // diagonal cuando vanilla llega 7, y el charco salia CUADRADO con
                                        // esquinas de 90 grados: el "parche" medido en el arnes. ESPEJO
                                        // EXACTO de `field_bake.csh`.
                                        // [DELTA] (2026-11-17, noche 5) **EUCLIDIANA, NO L1: EL CHARCO
                                        // ES UN CIRCULO** (ver `field_bake.csh`). La raiz entera (floor)
                                        // mantiene la paridad byte a byte con el kernel: `sqrt` de un
                                        // entero <= 588 es exacto en double y en el float del shader.
                                        // [DELTA] S5-P1 (2026-11-23): LA DISTANCIA DEL MEDIO ES AL VOLUMEN.
                                        // ESPEJO EXACTO de la rama `extendido` de `field_bake.csh`: el AABB
                                        // viaja en la parte alta de `u0` (6 bits min + 6 bits max, coords
                                        // 0..3 dentro de la celda) y se mide la distancia del punto a la
                                        // CAJA (0 dentro). Si el espejo se quedara con el punto, `[FieldProbe]`
                                        // daria DESAJUSTE en todo lago de lava. (⌒‿⌒)
                                        boolean extendido = (u1 & (1 << SectionEmitters.MARCA_EXTENDIDO)) != 0;
                                        int dist;
                                        if (extendido) {
                                            int aabb = (u0 >>> SectionEmitters.AABB_SHIFT) & 0xFFF;
                                            int b4x = ex & ~3;
                                            int b4y = ey & ~3;
                                            int b4z = ez & ~3;
                                            int minX = b4x + (aabb & 3);
                                            int minY = b4y + ((aabb >> 2) & 3);
                                            int minZ = b4z + ((aabb >> 4) & 3);
                                            int maxX = b4x + ((aabb >> 6) & 3);
                                            int maxY = b4y + ((aabb >> 8) & 3);
                                            int maxZ = b4z + ((aabb >> 10) & 3);
                                            int ddx = Math.max(Math.max(minX - blkX, blkX - maxX), 0);
                                            int ddy = Math.max(Math.max(minY - blkY, blkY - maxY), 0);
                                            int ddz = Math.max(Math.max(minZ - blkZ, blkZ - maxZ), 0);
                                            int d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                            dist = (int) Math.sqrt(d2);
                                        } else {
                                            int ddx = blkX - ex;
                                            int ddy = blkY - ey;
                                            int ddz = blkZ - ez;
                                            int d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                            dist = (int) Math.sqrt(d2);
                                        }
                                        if (dist >= reach) {
                                            continue;
                                        }
                                        // [DELTA] P8 (2026-10-21): la cobertura (el alfa) se marca
                                        // aqui y ANTES de la oclusion. ESPEJO de `field_bake.csh`.
                                        covered = 1L;
                                        // [DELTA] LUMINA 2.0 P1: el nivel se toma ANTES de la
                                        // transmitancia: es el "sin sombra", igual que en
                                        // `field_bake.csh` (o_-)
                                        maxNivel = Math.max(maxNivel, reach - dist);
                                        // [DELTA] P1 (2026-10-20): LA CURVA DE VANILLA: el nivel baja 1
                                        // por bloque.
                                        //
                                        // [DELTA] (2026-11-17) **Y EL NIVEL NO ES EL BRILLO**: vanilla
                                        // convierte nivel -> brillo con `notGamma(x) = x/(4-3x)`
                                        // (`LightTexture`); la rampa lineal hacia el charco casi 3x mas
                                        // grande. ESPEJO EXACTO de `field_bake.csh`.
                                        //
                                        // [DELTA] (2026-11-17, noche 4) **Y EL DENOMINADOR ES 15, NO
                                        // `reach`.** La fuente de vanilla dice
                                        // `f = nivel/15; f1 = f/(4-3f)` => la tabla es de 15 niveles. Con
                                        // `4*reach` el charco salia ~15 % mas brillante que vanilla (medido
                                        // en el arnes: a 5 bloques de una antorcha estabamos 0,109 MAS
                                        // OSCUROS que vanilla... y aun asi el denominador estaba mal: los
                                        // dos errores -la curva y la ganancia `f7` del lightmap- se comian
                                        // entre si en el borde y no en el centro). 60 = 4*15.
                                        int w = reach - dist;
                                        long den = 60L - 3L * w;          // w <= 15 => den >= 15
                                        if (den == 0L) {
                                            continue;
                                        }
                                        long i255 = (long) w * 255L / den;
                                        if (i255 == 0L) {
                                            continue;
                                        }
                                        // [DELTA] C1b: ESPEJO del `occluded` del shader. Mismo walk por
                                        // ejes, mismos enteros, mismos extremos NO muestreados.
                                        // OJO: `occluded` y `solidRel` trabajan en BLOQUES DE MUNDO.
                                        // [DELTA] 2026-10-19 (noche): EL MARCH VA DEL EMISOR A LA
                                        // MUESTRA (espejo del compute). El DDA por ejes NO es
                                        // simetrico: desde la muestra (dentro de un bloque solido) la
                                        // primera celda es la del propio bloque => el bloque se tapa a
                                        // si mismo => el suelo nunca se ilumina. Desde el emisor la
                                        // celda es de aire => la superficie recibe la luz.
                                        // [DELTA] (2026-11-14) LA TRANSMITANCIA ENTRA EN LA CUENTA. ESPEJO EXACTO de
                                        // `field_bake.csh`: `i255 = i255 * t / 255` en ENTEROS (la
                                        // sonda compara checksums exactos, no tolerancias). Con un
                                        // medio bloque cruzado la luz llega atenuada; con un cubo
                                        // lleno, a cero. (o_O)
                                        // [DELTA] LUMINA 2.0 P3: el mismo camino que la GPU (cono o
                                        // linea central, segun el flag). ESPEJO de `field_bake.csh`.
                                        int tr = transmitenciaOclusion(ex, ey, ez, blkX, blkY, blkZ, u1);
                                        if (tr == 0) {
                                            continue;
                                        }
                                        i255 = i255 * tr / 255L;
                                        if (i255 == 0L) {
                                            continue;
                                        }
                                        sumW += i255;
                                        if (i255 > maxW) {
                                            maxW = i255;
                                            colMax = u1;
                                        }
                                    }
                                }
                            }
                        }

                        int r = 0;
                        int g = 0;
                        int b = 0;
                        if (sumW > 0) {
                            r = (int) ((maxW * (colMax & 255L)) / 255L);
                            g = (int) ((maxW * ((colMax >> 8) & 255L)) / 255L);
                            b = (int) ((maxW * ((colMax >> 16) & 255L)) / 255L);
                        }
                        // [DELTA] P8 (2026-10-21): EL ALFA ENTRA EN EL CHECKSUM (la cobertura del
                        // near tier). La sonda (GPU) empaqueta `t.r | (t.g << 8) | (t.b << 16) |
                        // (t.a << 24)` => si aca no se mete el alfa, los dos lados dejan de coincidir
                        // y la sonda reporta DESAJUSTES que no son de transporte.
                        //
                        // [DELTA] (2026-11-17, noche 8) **Y EL ALFA ES UN BYTE LLENO (255), NO UN 1.**
                        // Ver {@link #empaquetaMuestra}: aqui estaba `covered << 24`, que pone 0x01 en
                        // el byte alto mientras la GPU escribe `covered * 255u` (0xFF). La sonda dio
                        // DESAJUSTE en TODAS las corridas desde P8 por esa diferencia de escala.
                        int packed = empaquetaMuestra(r, g, b, (int) maxNivel);
                        sum32 += packed;
                        bits += Integer.bitCount(packed);
                        if (packed != 0) {
                            nonZero++;
                        }
                    }
                }
            }
        }
        return new long[]{Integer.toUnsignedLong(sum32), bits, nonZero};
    }

    /**
     * [DELTA] (2026-11-17, noche 8) EL EMPAQUETADO DE UNA MUESTRA DEL ESPEJO, EN UN SOLO SITIO.
     *
     * <p><b>EL BUG QUE ESTO CIERRA (medido en {@code [FieldProbe]})</b>: la GPU escribe el alfa del
     * texel como {@code covered * 255u}, o sea el BYTE vale 0xFF; el espejo empaquetaba
     * {@code covered << 24}, o sea el byte valiendo 0x01. La sonda compara los dos empaquetados y
     * llevaba <b>desde P8 (2026-10-21) dando DESAJUSTE en todas las corridas</b> — no porque el campo
     * estuviera mal, sino porque comparaba 255 contra 1.</p>
     *
     * <p>La aritmetica del primer DESAJUSTE lo cierra al digito: con 250 muestras cubiertas y 42.112
     * de suma de COLOR (identica en los dos lados), la GPU sumaba
     * {@code 250*(255<<24) mod 2^32 + 42112 = 100.705.408} y la CPU
     * {@code 250*(1<<24) + 42112 = 4.194.346.112}. Los dos numeros del log, exactos.</p>
     *
     * <p><b>POR QUE UN DESAJUSTE PERMANENTE ES PEOR QUE NO TENER SONDA</b>: se aprende a ignorarlo, y
     * el dia que el transporte se rompe de verdad el aviso es indistinguible del ruido de fondo. Por
     * eso el empaquetado vive aqui, en un metodo puro, con puerta propia
     * ({@code FieldProbeEmpaquetadoTest}): el contrato con el shader queda fijado por los dos lados.
     * (x_x)</p>
     */
    static int empaquetaMuestra(int r, int g, int b, int maxNivel) {
        // [DELTA] LUMINA PERF (2026-12-03): EL ALFA VUELVE A SER LA COBERTURA (255 si la muestra se
        // horneo), no el nivel. Espejo de `uvec4(r, g, b, 255u)` del kernel. El nivel ya va en el
        // RGB y la autoridad del campo depende de "hay dato", no de "cuanta luz hay": con el alfa =
        // nivel, una muestra horneada a oscuras entregaba el mando a vanilla (la malla, lenta).
        // Ver `FieldProbeEmpaquetadoTest`. (o_-)
        int a = maxNivel >= 0 ? 255 : 0;
        return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | (a << 24);
    }

    /** Grupos del dispatch de la sonda: un `uint` por cada uno de los 3 valores. */
    public static int probeGroups() {
        return (TEXELS + WORKGROUP - 1) / WORKGROUP;
    }

    /**
     * [DELTA] P6 (2026-10-20): CUANTAS SECCIONES DE LA CAJA TIENEN EL DATO DE OTRA SECCION.
     *
     * <p>Es el numero que hace falta para distinguir "el near tier no tiene los datos del mundo" de
     * "el near tier los tiene y aun asi no se ve". Con el anillo (el scroll), los datos se conservan
     * para las secciones que siguen dentro; las que entran se refrescan por el sello. Si este numero
     * no baja a 0, la luz que se ve es de secciones que ya no estan ahi.
     */
    private static int staleSections() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return -1;
        }
        return SectionEmitters.staleInBox(ox, VoxelOccupancyBuffer.originSy(),
                VoxelOccupancyBuffer.originSz());
    }

    /** [DELTA] T2-A: `servidas horneadas hit` en una frase (G12). (o_-) */
    static String cacheResumen() {
        OrganelliumFieldCache.traceOnce();
        // [DELTA] (2026-11-19, T2-A): `guardadas` y `rechazadas` van AQUI y no solo en la linea del
        // primer tick, donde valen cero por construccion (el mundo acaba de abrir). MEDIDO: la
        // telemetria periodica decia `servidas=190` mientras el unico sitio con `guardadas=` decia
        // `guardadas=0` y parecia que el cache no escribia nada (si escribia: 5 ficheros en disco).
        return "servidas=" + cachedTotal + " horneadas=" + bakesTotal + " hit="
                + OrganelliumFieldCache.hit(bakesTotal)
                + " guardadas=" + OrganelliumFieldCache.savedTotal()
                + " rechazadas=" + OrganelliumFieldCache.rejectedTotal()
                // [DELTA] P2b-1: los intentos que no se pudieron decidir. Sin este numero, "el cache no
                // acierta" y "la clave no se pudo calcular" son la misma foto (L131). (o_-)
                + " indecidibles=" + OrganelliumFieldCache.indecidiblesTotal()
                // [DELTA] S5-A2: el desglose de "por que no se sirvio" y "por que es indecidible",
                // en la MISMA linea que se lee (si va en `stats()`, se imprime una vez y no se ve). (x_x)
                + " sinEntrada=" + OrganelliumFieldCache.sinEntradaTotal()
                + " fueraRango=" + OrganelliumFieldCache.fueraRangoTotal()
                + " corrupto=" + OrganelliumFieldCache.corruptoTotal()
                + " " + OrganelliumFieldCache.motivoIndecidible()
                // [DELTA] S5-A4c: cuantas secciones de la caja NO tienen hash apuntado (0 = la clave
                // se puede calcular en toda la caja). Es lo que impide servir del cache, medido. (o_-)
                + " sinDato=" + VoxelOccupancyBuffer.sinDatoFresco()
                // [DELTA] P2b-2: las secciones que se cancelaron del anillo de guardado (su tile pudo
                // cambiar antes de leerlo). Si sube mucho, el anillo no esta sirviendo de nada. (o_-)
                + " sinGuardar=" + cacheDescartadas;
    }

    /**
     * [DELTA] F0 (2026-11-24): el tile del atlas de ese slot esta horneado. Es para
     * {@link EstadoSeccion} (la puerta unica); el consumidor de fuera pregunta por el estado, no
     * por el bit. (o_-)
     */
    static boolean horneada(int slot) {
        return slot >= 0 && slot < VoxelOccupancyBuffer.SLOTS && BAKED[slot];
    }

    public static String stats() {        return "campo: atlas=" + ATLAS_W + "x" + ATLAS_H + " muestras=" + TOTAL_SAMPLES
                + " bytes=" + BYTES + " alcance=" + range() + " halo=" + halo()
                + " horneados=" + bakes + " seccionesHorneadas=" + bakesTotal
                + " pendientes=" + queueCount + " framesSinSucios=" + bakesSkippedFrames
                + " imagen=" + (image != null) + " layout=" + layoutReady
                // [DELTA] P3-fix: los tiles del anillo con dato valido (la mascara del far tier).
                + " tilesValidos=" + tilesValidos()
                // [DELTA] S5-V (2026-11-23): la autoridad de los slots (ocupacion y emisores). Un
                // `ocupacion` bajo con `tilesValidos` alto es el sintoma del slot reciclado. (o_-)
                + " " + ValidezSlots.stats()
                // [DELTA] F0 (2026-11-24): EL MOTIVO del "no". Si `sinGrilla`/`sinEmisores` no bajan
                // a 0 con la caja quieta, el tile negro tiene nombre y apellido — deja de ser una
                // teoria. (o_-)
                + " " + EstadoSeccion.stats()
                // [DELTA] S5-C1: la rafaga que queda de la capa que entro (0 = la cola va al techo
                // estable). (o_-)
                + " rafaga=" + rafagaRestante
                // [DELTA] S5-D2: los cambios de luz que esperan a que la camara gire (0 = no hay
                // nada detras, o el diferido esta apagado). (o_-)
                + " diferidas=" + deferredCount
                // [DELTA] P2 (2026-10-20): LA LUZ DINAMICA (el splat). `splats` = quantos splats
                // corrieron; `fuentesDinamicas` = cuantas havia en el ultimo (0 = la luz
                // dinamica esta apagada y el composito ES el campo horneado).
                + " splats=" + splats + " fuentesDinamicas=" + lastSplatSources
                // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES. `shadowRuns` = quantas veces
                // se proyectaron las siluetas; `entidadesSombra` = cuantas entidades havia en el
                // ultimo frame (0 = no hay mobs cerca, o el flag esta OFF).
                + " sombraRuns=" + shadowRuns + " entidadesSombra=" + EntityShadowSources.count()
                + " cajasSombra=" + EntityShadowSources.cubes()
                // [DELTA] 2026-10-19: LA LATENCIA. `cambiosInstantaneos` = cambios de bloque
                // aplicados sin esperar al barrido; `latencia` = frames entre el cambio y su
                // horneado (0 = en el mismo frame); `enElMismoFrame` = cuantos de esos salieron a 0.
                + " cambiosInstantaneos=" + changesInstant
                + " latencia=" + changeLatencyFrames + " enElMismoFrame=" + latencySameFrame
                + "/" + latencySamples
                // El conteo de emisores va ACA y no en otra traza: sin el, un mundo sin antorchas cerca
                // da texelesNoCero=0 y la sonda compara CERO CONTRA CERO => un gate trivialmente
                // verdadero, que es peor que no tener gate. (o_o)
                + " | " + SectionEmitters.stats()
                // [DELTA] P6 (2026-10-20): EL ESTADO ACTUAL de los emisores (no el acumulado). Son los
                // numeros que dicen si el near tier TIENE materia prima: sin emisores, el campo esta
                // necesariamente negro (y con el, no hay luz de bloques, ni sombras de bloques, ni color).
                // `seccionesViejas` = las secciones de la caja cuyo dato es de otra seccion (el anillo
                // todavia no las ha refrescado): si no baja a 0, el near tier va con datos viejos.
                + " | emisoresAhora=" + SectionEmitters.totalInBox()
                + " seccionesConEmisores=" + SectionEmitters.sectionsWithEmittersInBox()
                + " seccionesViejas=" + staleSections()
                // [DELTA] P3 (2026-10-20): el far tier (el grafo de celdas con la propagacion).
                + " | " + OrganelliumFarField.stats()
                  + " | " + OrganelliumFieldCache.stats()
                  + " | " + ResidenciaAtlas.statsActual();
    }
}
