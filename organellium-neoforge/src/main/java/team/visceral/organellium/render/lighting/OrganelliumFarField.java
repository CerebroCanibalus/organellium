// [DELTA] P3 (2026-10-20): EL FAR TIER - el grafo de celdas con propagacion (el "cluster" del paper).
// [DELTA] P5 (2026-10-20): REESCRITO COMO "GATHER" (el algoritmo del paper, ver el shader).
// Ver docs/plans/luz-diseno-final-2026-10-20.md (P3, P5) y
// docs/plans/luz-paper-gap-2026-10-20.md (lo que nos falta del paper).
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

/**
 * EL FAR TIER: una segunda volumen de luz, COARSO (celdas de 8x8x8 bloques), que TRANSPORTA la luz
 * por el mundo.
 *
 * <p><b>Como funciona (P5, el algoritmo del paper)</b>: cada celda hace un <b>gather</b> de los
 * emisores de las 27 secciones vecinas: por cada emisor a mas de 15 bloques (el radio del near tier)
 * se suma su radiancia con el <b>form factor</b> del paper (1/d^2) y <b>solo si la luz llega
 * (el march de visibilidad)</b>. El resultado es la luz transportada (con color) de esa celda.
 *
 * <p><b>Por que NO es una difusion</b>: la version anterior era una difusion de Jacobi sobre el
 * grafo de 6 vecinos. Con att=0.94 el factor por paso era 6*0,94 = 5,6 =&gt; DIVERGIA =&gt; todo el
 * volumen se saturaba =&gt; el "velo gris" que seguia al jugador y las cuevas sin oscuridad. El
 * paper no itera: hace un gather (estable por construccion).
 *
 * <p><b>Lo que esta version ya NO hace</b> (y por que): no lee el atlas del near tier (asi que no
 * arrastra los "tiles viejos" del anillo =&gt; no hay fugas ni luces incompletas por culpa del near
 * tier), no necesita la mascara de tiles validos, no tiene apertura por caras (usa visibilidad), no
 * necesita ping-pong ni reset, y no difunde (el blur del paper es un filtro sobre el campo, y se
 * puede anadir aparte).
 */
public final class OrganelliumFarField {

    /**
     * Kill-switch del far tier (default **OFF** desde el 01-12: ver {@link #PEDIDO}).
     *
     * <p>[DELTA] LUMINA (2026-10-21): con el motor LUMINA OFF, el far tier esta OFF (el juego va
     * a la luz de vanilla).</p>
     *
     * <p>[DELTA] LUMINA (2026-12-01) **LA MAQUINARIA CORRE AUNQUE EL JUGADOR LO APAGUE.** El
     * interruptor del jugador es {@link #PEDIDO}, y el apagon REAL es {@code K_FAR = 0} (el splat
     * no lee ni el gather ni el rebote). Aqui se quedo `ENABLED` con el motor: apagar el far tier NO
     * puede borrar sus imagenes, porque el SPLAT las bindea SIEMPRE (descriptor fijo, landmine 224).
     * MEDIDO el 01-12: con `organellium.light.far=false` el bind de `gatherImage()` era null =>
     * `NullPointerException` en CADA frame (3.844 en 4 minutos), el splat no corria NUNCA
     * (`splats=0`) y con el se morian la luz dinamica del jugador y la de las entidades. Un
     * interruptor que rompe otra cosa no es un interruptor. (x_x)</p>
     */
    public static final boolean ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.engineEnabled();

    /**
     * [DELTA] LUMINA (2026-12-01): **LO QUE PIDE EL JUGADOR.** Default OFF por decision del
     * General: con la cola apagada la luz se ve y se degrada MUCHO mejor (su veredicto del 01-12,
     * con la cola encendida y apagada delante). La cola es el resplandor de hasta 2x el nivel de
     * cada emisor (28-30 bloques para una antorcha) en celdas de 8: con miles de emisores se lee
     * como velo y como charcos cuadrados. Lo que se PIERDE al apagarla: no hay luz propia fuera de
     * la caja (+-128 bloques). Se puede volver a encender con `organellium.light.far=true`. (o_-)
     */
    public static final boolean PEDIDO =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.light.far", false);

    /**
     * [DELTA] P7 (2026-10-20): LA ESCALA GLOBAL DEL FAR TIER. Default 1.0.
     *
     * <p>ANTES era 60 (el "gain" del form factor 1/d^2, con el que se compensaba a ojo el hecho de que
     * el far tier vivia en otra escala que el near tier). AHORA las dos capas usan LA MISMA ley
     * ({@code orgEmitterWeight}: la curva de vanilla y despues la cola colgada de ella) y en las MISMAS
     * unidades => la escala la da la ley, no un numero a ojo. Este knob queda como el multiplicador
     * global (0 = el far tier no aporta; 1 = tal cual) para el A/B.
     * <p>[DELTA] S4-decies (2026-11-21): hasta hoy "las MISMAS unidades" era FALSO: la rama 1 devolvia
     * `nivel/level` (rampa lineal) mientras el horneado escribe `curva(nivel/15)`, y la cola estaba
     * normalizada contra la rampa => en el borde del pozo la luz SUBIA 4-8x. Ver
     * {@code organellium_atlas.glsl} y la puerta `SinEscaleraTest`.</p>
     * <p>[DELTA] S4-sexies (2026-11-21): el DEFAULT pasa de 1,0 a **4,0**. MEDIDO: la ley fisica a 95
     * bloques de una lava nivel 15 vale 0,0018 (0,45/255) => con 1,0 la luz lejana es INVISIBLE por
     * construccion. Se probaron 16 y 48 y el General lo tumbo con la foto delante: el campo de un
     * laguito inundaba 100 bloques ("eso no tiene sentido"). Con 4 el resplandor se ve hasta ~50-60
     * bloques y muere donde debe; el knob sigue siendo el multiplicador global para el A/B.</p>
     */
    public static final float GAIN = PEDIDO
            ? team.visceral.organellium.glue.config.OrganelliumFlags
                    .getFloat("organellium.light.far.gain", 4.0f)
            : 0.0f;

    /**
     * [DELTA] S5-P1c (2026-11-22) **EL EXPONENTE DE LA COLA (`alfa`).**
     *
     * <p>La cola del far tier decae como `(nivel-1)/d` elevado a `alfa`, colgada del ultimo bloque del
     * pozo. `alfa = 2,0` es la ley fisica del suelo (`1/d^2`) y es el DEFAULT: si nadie toca el flag,
     * el campo no cambia un pixel. `alfa = 1,0` es la dispersion (a 2*nivel conserva el 50 %, a 4*nivel
     * el 25 %): es la perilla que alarga el degradado de verdad, y se elige con foto, no con opinion.
     * Viaja al kernel en el push (`alfaFP`, centesimas) y sale en el log: un knob sin el valor efectivo
     * no es un knob (landmine 131). (x_x)</p>
     */
    public static final float ALFA = Math.max(1.0f, Math.min(2.0f,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getFloat("organellium.light.far.alfa", 2.0f)));

    /**
     * El alcance maximo del gather (en bloques): a mas de esto, la luz no llega.
     *
     * <p>[DELTA] S4-sexies (2026-11-21): el DEFAULT pasa de 32 a **48**. Es un FILTRO: lo que decide si
     * el emisor se MIRA es `BUSQUEDA`, y los dos van juntos (48 bloques = 3 secciones). Se probo 112 y
     * 64: el campo de un laguito inundaba el encuadre, y con un INCENDIO (cientos de emisores) el halo
     * de la cola se pegaba en todo el bosque. Con 48 el resplandor muere donde la ley dice que debe.</p>
     */
    public static final int REACH = Math.max(16, Math.min(160,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.light.far.reach", 48)));

    /**
     * [DELTA] S4-ter (2026-11-20) **EL RADIO DE BUSQUEDA, EN SECCIONES.** Este valor YA VIAJA AL
     * KERNEL (push `busqueda`, S4-ter-bis 2026-11-21); antes se quedaba en el log y el shader usaba
     * un 4 cableado (landmine 175).
     *
     * <p>El kernel recorria `-2..2` (125 secciones = +-32 bloques). MEDIDO: con la cola borrada, la
     * lava a 86 bloques daba R-B = 0,0000 aunque `reach` valiera 128 - el emisor **ni se miraba**.
     * `reach` filtra despues; el alcance lo decide ESTE bucle.</p>
     *
     * <p>4 = +-64 bloques. Coste: 9^3 = 729 secciones por celda en vez de 125 (5,8x), pero la mayoria
     * son un `continue` por caja y el gather solo corre al anclar o cuando cambia el mundo. Se puede
     * bajar por flag para el A/B; lo que NO se puede es dejar de decir el valor en el log.</p>
     *
     * <p>[DELTA] S4-sexies (2026-11-21): el DEFAULT se QUEDA en **4** (=-+64 bloques). Se probo 7
     * (+-112) para llegar a 100 bloques: el emisor se veia, pero con la ganancia necesaria para que se
     * notara el campo de un laguito inundaba la escena. Con 4 el resplandor cubre lo que la ley
     * justifica y la cache de disco (seccion 9 del plan) seguira sirviendo el gather sin recomputarlo.</p>
     */
    public static final int BUSQUEDA = Math.max(2, Math.min(8,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.light.far.busqueda", 3)));

    /**
     * [DELTA] S4-nonies (2026-11-21) **EL ALCANCE DE UN EMISOR ES EL DOBLE DE SU NIVEL.**
     *
     * <p>MEDIDO por el General jugando: una antorcha de redstone (nivel 7) y una de alma (nivel 10)
     * dejaban un halo grande y plano alrededor, mas brillante que el propio bloque. La cola se normaliza
     * por el nivel (`(1/level)*((level-1)/d)^2`), asi que un emisor DEBIL tiene una cola relativamente
     * mas larga. Con este factor, la luz de un emisor no se evalua mas alla de `level * 2` bloques
     * (7 -> 14, 15 -> 30). ESPEJO: `FAR_ALCANCE_FACTOR` en `field_far.csh`; puerta:
     * `SinEscaleraTest.elAlcanceDelFarEsElDobleDelNivel`. (x_x)</p>
     */
    public static final float ALCANCE_FACTOR = 2.0f;

    /**
     * [DELTA] S4-septies (2026-11-21) **LA CADENCIA DEL GATHER, EN MILISEGUNDOS.**
     *
     * <p>POR QUE: el General lo reporto jugando -"cuando prendes muchas cosas en fuego hay un lag
     * brutal"-. Cada bloque de fuego que aparece o se apaga es un cambio de mundo, y el gather se pedia
     * otra vez: con cientos de emisores son millones de visitas de seccion POR FRAME. El gather es un
     * TRANSPORTE (no hace falta a 60 Hz): 200 ms = 5/s, y los cambios se acumulan. 0 = sin freno (el
     * A/B y la puerta de paridad). Log: `cadencia=200ms`.</p>
     */
    public static final int CADENCIA_MS = Math.max(0, Math.min(2000,
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getInt("organellium.light.far.cadencia.ms", 200)));

    /**
     * [DELTA] P7 (2026-10-20): EL PESO DEL FAR TIER en la composicion. Default 1.0.
     *
     * <p>Antes era 0.45 porque el far tier era un termino ADITIVO con su propia escala. Ahora el
     * composito toma el MAXIMO de las dos capas (una sola luz) y este valor es la escala global de la
     * capa del far tier (0 = apagado; 1 = tal cual).
     *
     * <p>[DELTA] LUMINA (2026-12-01): **ESTE ES EL APAGADO REAL.** Con {@link #PEDIDO} en false vale
     * 0 y el splat ni lee el gather ni el rebote (`if (pc.kFar > 0.0)`), asi que la maquinaria puede
     * seguir viva (sus imagenes son el binding fijo del splat) sin aportar un solo texel. (o_-)</p>
     */
    public static final float K_FAR = PEDIDO            ? Float.parseFloat(System.getProperty("organellium.light.far.weight", "1.0"))
            : 0.0f;

    /**
     * [DELTA] P8 (2026-10-21): el A/B de la autoridad del near tier. Default TRUE (el fix activo):
     * el far tier solo habla donde el near tier calla (la luz no atraviesa los muros). Con
     * `-Dorganellium.light.far.exclusive=false` se restaura el comportamiento viejo (el far compite
     * con el near por el maximo => la luz puede atravesar los muros).
     */
    public static final boolean EXCLUSIVE = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.light.far.exclusive", true);

    /**
     * [DELTA] P8 (2026-10-21): EL PESO DEL REBOTE EN LA COMPOSICION (no el de salto, que es
     * {@link #BOUNCE_WEIGHT}). Default 1.0. 0 = sin rebote (la luz que dobla una esquina
     * desaparece y el muro tapa siempre) => es el A/B del rebote.
     *
     * <p>[DELTA] LUMINA (2026-12-01): con la cola apagada tambien vale 0. El rebote del far tier se
     * SUMA en el splat fuera del `if (pc.kFar > 0.0)`, asi que apagar solo `K_FAR` dejaria su termino
     * vivo (leyendo un atlas que ya nadie escribe). (x_x)</p>
     */
    public static final float BOUNCE_SCALE = PEDIDO
            ? team.visceral.organellium.glue.config.OrganelliumFlags
                    .getFloat("organellium.light.far.bounceScale", 1.0f)
            : 0.0f;

    /** El radio del NEAR TIER (el del emisor): a partir de aqui, el gather actua. Se actualiza con
     *  `OrganelliumField.range()` (el tope real del near tier) en cada gather. */
    public static int NEAR_REACH = 15;

    /** El atlas: 128 x 64 texeles = 8192 celdas (32 x 8 x 32). [DELTA] S4: la caja es 16x4x16. */
    public static final int ATLAS_W = 128;
    public static final int ATLAS_H = 64;
    /** Celdas de la rejilla (ESPEJO de `organellium_far.glsl`: FAR_CELLS). */
    public static final int CELLS = ATLAS_W * ATLAS_H;
    /** Workgroups de 64 hilos que cubren las celdas. */
    private static final int WORKGROUPS = CELLS / 64;

    /**
     * [DELTA] (2026-11-14) CUANTOS FRAMES SE DEJA CORRIENDO EL REBOTE DESPUES DE UN CAMBIO.
     *
     * <p><b>POR QUE UN TOPE Y NO "SIEMPRE"</b>: el rebote es un ping-pong de Jacobi que acumula un
     * salto por frame ("la luz recorre una celda mas"). Pasados unos frames el delta es menor que el
     * byte y seguir iterando es pagar GPU para escribir el MISMO valor... y ademas impedia que el
     * composito durmiera: `splat` + `blur` corren sobre la caja ENTERA (1,05 M muestras cada uno) por
     * frame, y con el far tier encendido el early-out del splat nunca disparaba. MEDIDO en el log:
     * con el jugador quieto el campo re-horneaba ~28 secciones/s (el 0,02 % del trabajo) y el 99,9 %
     * restante era el splat + el blur repitiendo lo mismo a 310 fps.</p>
     *
     * <p>24 frames = 8 bloques por frame x 24 = 192 bloques de propagacion, muy por encima del
     * alcance util de la cola (el near tier ya cubre 15). El A/B es
     * {@code -Dorganellium.light.far.bounceSettle=N} (0 = sin rebote, que es el brazo de siempre).</p>
     */
    public static final int BOUNCE_SETTLE = team.visceral.organellium.glue.config.OrganelliumFlags
            .getInt("organellium.light.far.bounceSettle", 24);

    /** Frames de rebote que quedan por correr (0 = asentado). (o_-) */
    private static int bounceRestantes;

    /**
     * [DELTA] (2026-11-15) EL FRENO DEL REARME: 250 ms entre rearranques del rebote.
     *
     * <p><b>EL BUG QUE ARREGLA</b> (medido en la sesion real del General, cueva con 746-1023 emisores):
     * `reboteRestante=23` en las <b>69 lineas</b> de telemetria de la sesion, y `splats=13192` contra
     * `dormidos=6064`. El rebote se rearmaba con CADA cambio de bloque u ocupacion (`worldVersion++` =>
     * `updateSource`, ~10 cambios/s con el jugador andando), y cada rearme son 24 frames => el rebote
     * corria practicamente SIEMPRE, `estable()` nunca era true, el composito no dormia nunca y la
     * mascara del splat no servia de nada (256/256). O sea: con el jugador quieto dormia, y en cuanto
     * se movia entre luces el motor volvia al trabajo constante de antes de la optimizacion.</p>
     *
     * <p><b>LA REGLA</b>: el GATHER si se recalcula siempre (la luz cambio de verdad); lo que se frena
     * es el REARME del rebote. El rebote no converge mas despacio por esto: converge una vez y se queda
     * quieto hasta el proximo cambio "de verdad"? no: hasta que pasen 250 ms y haya otro cambio. El
     * precio es que un cambio de geometria puede tardar hasta 250 ms en propagarse por el rebote; el
     * beneficio es que entre cambios el motor duerme, que es lo que se paga en fps.</p>
     */
    private static final long REARME_MIN_MS = 250L;
    private static long ultimoRearmeMs;


    /**
     * El rebote se asento: nada de la luz lejana va a cambiar este frame. Es la senal que deja dormir
     * al composito (ver `OrganelliumField.tick`). (o_-)
     */
    public static boolean estable() {
        return bounceRestantes <= 0;
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): EL REBOTE DEL MUNDO ANTERIOR NO SE HEREDA.
     *
     * <p>La luz transportada de una celda es un ACUMULADO de 24 frames (el rebote es un ping-pong de
     * imagenes). Al cambiar de mundo, si no se rearma, el composito sigue sumando durante 24 frames la
     * luz lejana del mundo anterior -que ya no corresponde a nada-. Se rearma SIN el freno de
     * {@code REARME_MIN_MS}: un cambio de mundo no es "un cambio de bloque", es el caso que el freno no
     * tenia que frenar. (o_-)</p>
     */
    public static void reiniciarMundo() {
        ultimoRearmeMs = 0L;
        bounceRestantes = BOUNCE_SETTLE;
    }

    /** Cuantos frames de rebote quedan (telemetria). (o_-) */
    public static int restantes() {
        return bounceRestantes;
    }

    // [DELTA] S4-ter-bis (2026-11-21): de 8 a 9 palabras. El kernel del GATHER necesita `busqueda`;
    // el del REBOTE sigue mandando 8 (su struct no la usa) porque `flip()` deja el limite en 32 B.
    // [DELTA] S5-P1c: 10 palabras (9 + el exponente de la cola). El rebote del far tier NO cambia
    // (su push sigue siendo el suyo): solo el gather necesita `alfaFP`.
    private static final int PUSH_SIZE = 10 * Integer.BYTES;
    private static final ByteBuffer PUSH = ByteBuffer.allocateDirect(PUSH_SIZE).order(ByteOrder.nativeOrder());

    private static VulkanImage gather;
    private static ComputePipeline pipeline;
    private static boolean failed;

    private static long sourceRuns;

    private OrganelliumFarField() {
    }

    /** La luz TRANSPORTADA de cada celda (la que se suma al near tier). */
    public static VulkanImage gatherImage() {
        return gather;
    }

    // ============================================================================================
    // [DELTA] P7.4 (2026-10-20): EL REBOTE (la luz que dobla una esquina).
    //
    // QUE ES: un SEGUNDO compute (field_bounce.csh) que junta, en cada celda, la luz que llega desde
    // sus 26 vecinas (la directa de la vecina MAS el rebote de la vecina del frame anterior) =>
    // (a) la luz que dobla una esquina (la visibilidad del march es lo que decide si pasa), y (b) el
    // color: la celda fuente aporta su RGB, asi que la luz que llega sigue siendo del color de la
    // fuente.
    //
    // EL PING-PONG: dos imagenes (bounceA y bounceB); este frame lee una y escribe la otra, y se
    // intercambian. Sin eso, leer y escribir la misma imagen en un dispatch es una carrera.
    //
    // POR QUE UN SALTO POR FRAME: el rebote de 2, 3 y 4 saltos sale GRATIS (cada frame se acumula un
    // salto mas), y el retardo del far tier es justo lo que el General acepto ("el retardo del far
    // tier es aceptable").
    // ============================================================================================

    /**
     * La atenuacion por salto y por CARA. Con 6 caras, el total por salto es 6*weight.
     *
     * <p>[DELTA] (2026-11-14) <b>0,043, ERA 0,01 CON 26 VECINAS.</b> El rebote paso de 26 vecinas con
     * un march de visibilidad por vecina a **6 caras con apertura** (ver la cabecera de
     * `field_bounce.csh`): 53.000 marches por frame menos. Lo que hay que conservar es el TOTAL por
     * salto (el estado estacionario del ping-pong), que era `26 * 0,01 = 0,26` =&gt; con 6 caras,
     * `0,26 / 6 = 0,043`. Con el valor viejo el rebote se veria 4 veces mas flojo, y ese es
     * exactamente el tipo de "optimizacion" que se lee como una regresion visual. (o_O)</p>
     */
    public static final float BOUNCE_WEIGHT =
            Float.parseFloat(System.getProperty("organellium.light.far.bounce", "0.043"));

    private static VulkanImage bounceA;
    private static VulkanImage bounceB;
    /** true = este frame se escribe en bounceA (y se lee de bounceB). */
    private static boolean bounceToA = true;
    private static ComputePipeline bouncePipeline;
    private static long bounceRuns;

    /** El rebote ACTUAL (el que se suma en el composito). */
    public static VulkanImage bounceImage() {
        return bounceToA ? bounceA : bounceB;
    }

    private static boolean ensureBounceImages() {
        if (bounceA != null) {
            return true;
        }
        try {
            bounceA = newImage();
            bounceB = newImage();
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudo crear el atlas del rebote", t);
            return false;
        }
    }

    private static boolean ensureBouncePipeline() {
        if (bouncePipeline != null) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            // 3 imagenes (la directa, el rebote previo, el rebote de este frame) + la grilla.
            bouncePipeline = new ComputePipeline("basic/field_bounce/field_bounce",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                            VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    8 * Integer.BYTES);
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudo crear el pipeline del rebote", t);
            return false;
        }
    }

    /**
     * [DELTA] P7.4: EL REBOTE de este frame (corre TODOS los frames: es lo que acumula los saltos).
     */
    public static void updateBounce(VkCommandBuffer cb) {
        if (!ENABLED || cb == null || !ensureImages() || !ensureBounceImages() || !ensureBouncePipeline()) {
            return;
        }
        // [DELTA] (2026-11-14) ASENTADO: no se itera mas (el delta ya es menor que un byte) y el
        // composito puede dormir. Se rearma cuando el gather se recalcula (ver `updateSource`).
        if (bounceRestantes <= 0) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VulkanImage prev = bounceToA ? bounceB : bounceA;
            VulkanImage cur = bounceToA ? bounceA : bounceB;
            VulkanImage.transitionLayout(stack, cb, prev, 0, prev.getCurrentLayout(),
                    VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            VulkanImage.transitionLayout(stack, cb, cur, 0, cur.getCurrentLayout(),
                    VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            PUSH.clear();
            PUSH.putInt(VoxelOccupancyBuffer.originSx());
            PUSH.putInt(VoxelOccupancyBuffer.originSy());
            PUSH.putInt(VoxelOccupancyBuffer.originSz());
            PUSH.putFloat(BOUNCE_WEIGHT);
            PUSH.putInt(0);
            PUSH.putInt(0);
            PUSH.putInt(0);
            PUSH.flip();
            // La barrera de la GRILLA (la sube el tick de la grilla por TRANSFERENCIA y este compute la
            // lee => sin la barrera, la GPU lee ceros y no hay rebote).
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            inBarrier.get(0).sType$Default();
            inBarrier.get(0).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).buffer(VoxelOccupancyBuffer.buffer().getId());
            inBarrier.get(0).offset(0L);
            inBarrier.get(0).size(VK_WHOLE_SIZE);
            inBarrier.get(0).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            inBarrier.get(0).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            bouncePipeline.bind(cb);
            bouncePipeline.pushConstants(cb, PUSH);
            bouncePipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(gather.getImageView()),
                    new ComputePipeline.StorageImageResource(prev.getImageView()),
                    new ComputePipeline.StorageImageResource(cur.getImageView()),
                    new ComputePipeline.BufferResource(VoxelOccupancyBuffer.buffer().getId(), 0,
                            VK_WHOLE_SIZE));
            // [DELTA] S4: 8192 celdas = 128 workgroups de 64 hilos.
            bouncePipeline.dispatch(cb, WORKGROUPS, 1, 1);
            // [DELTA] S4-ter (2026-11-20): la misma barrera que el gather, por la misma razon: el
            // splat lee `cur` con `imageLoad` (binding 6) y sin SHADER_WRITE -> SHADER_READ el valor
            // que ve es el de antes. `cur` es la imagen que acaba de escribir este dispatch.
            VulkanImage.transitionLayout(stack, cb, cur, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            bounceToA = !bounceToA;
            bounceRuns++;
            bounceRestantes--;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] fallo el rebote", t);
        }
    }

    public static boolean ready() {
        return gather != null;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-01) **LAS IMAGENES DEL FAR TIER SE CREAN AUNQUE SUS PASES NO
     * CORRAN.**
     *
     * <p>MEDIDO Y SUFRIDO (`sinEsquinas`, sesion de 30 s que se corto a los 6): el brazo con el campo
     * encendido moria con `NullPointerException` en `OrganelliumField.splat` linea 6009
     * ({@code bounceImage().getImageView()}) y detras un {@code VK_ERROR_DEVICE_LOST}, con un frame de
     * 869 ms. La causa era el arreglo de rendimiento que apago {@code updateBounce} cuando la cola no
     * aporta: `bounceA`/`bounceB` solo se creaban DENTRO de ese pase, asi que el splat -que las
     * ENLAZA aunque no sumen nada- recibia null, y enlazar null rompe el command buffer que despues se
     * envia: el resultado no es "no se ve el rebote", es el cliente muerto.</p>
     *
     * <p>Es la MISMA forma de la landmine 264 (un interruptor que apaga lo que otra pieza bindea), y
     * esta vez la escribi yo una hora despues de citarla. Por eso la preparacion va APARTE del pase:
     * esto se llama siempre desde el tick y el splat comprueba el resultado antes de enlazar.</p>
     *
     * @return true si las dos imagenes existen ya.
     */
    public static boolean prepararImagenes() {
        return ensureImages() & ensureBounceImages();
    }

    private static boolean ensureImages() {
        if (gather != null) {
            return true;
        }
        try {
            gather = newImage();
            Initializer.LOGGER.info("[OrganelliumFarField] far tier (gather) listo: {} celdas (32x8x32), "
                            + "atlas {}x{}, gain={} reach={} near={} k_far={}",
                    ATLAS_W * ATLAS_H, ATLAS_W, ATLAS_H, GAIN, REACH, NEAR_REACH, K_FAR);
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudo crear el atlas del far tier", t);
            return false;
        }
    }

    private static VulkanImage newImage() {
        // UNORM (no UINT): el far tier trabaja en floats (el form factor es fraccionario).
        // El filtro lineal esta DESACTIVADO: el atlas haria sangrar entre celdas (que son zonas del
        // mundo distintas).
        return VulkanImage.builder(ATLAS_W, ATLAS_H)
                .setFormat(VK_FORMAT_R8G8B8A8_UNORM)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            // [DELTA] P5: 3 bindings (la salida, la grilla de ocupacion y los emisores). Antes eran
            // 9 (la fuente, la apertura, el ping-pong de la luz, el near tier, ...) => menos
            // superficie donde un binding se pueda desincronizar.
            pipeline = new ComputePipeline("basic/field_far/field_far",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    PUSH_SIZE);
            return true;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] no se pudo crear el pipeline del far tier", t);
            return false;
        }
    }

    /**
     * EL GATHER: la luz transportada de cada celda.
     *
     * @param changed si el near tier cambio (o la caja se movio): si no cambio, no hay que rehacerlo.
     */
    public static void updateSource(VkCommandBuffer cb, boolean changed) {
        if (!ENABLED || cb == null || !ensureImages() || !ensurePipeline()) {
            return;
        }
        if (!changed) {
            return;
        }
        // [DELTA] (2026-11-14) EL GATHER CAMBIO => se rearma el rebote (vuelve a propagar unos frames).
        // [DELTA] (2026-11-15) CON FRENO: sin el, el rebote se rearmaba con cada cambio de bloque y no
        // se asentaba NUNCA (medido: `reboteRestante=23` en 69 lineas seguidas y el composito sin
        // dormir). Ver `REARME_MIN_MS`.
        long ahora = System.currentTimeMillis();
        if (ahora - ultimoRearmeMs >= REARME_MIN_MS) {
            bounceRestantes = BOUNCE_SETTLE;
            ultimoRearmeMs = ahora;
        }
        try (MemoryStack stack = stackPush()) {
            VulkanImage.transitionLayout(stack, cb, gather, 0,
                    gather.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            PUSH.clear();
            PUSH.putInt(VoxelOccupancyBuffer.originSx());
            PUSH.putInt(VoxelOccupancyBuffer.originSy());
            PUSH.putInt(VoxelOccupancyBuffer.originSz());
            PUSH.putFloat(GAIN);
            PUSH.putInt(REACH);
            // [DELTA] P8 (2026-10-21): el alcance REAL del near tier (el tope, no el 15 fijo) => la
            // marca de autoridad coincide con el alcance real del near tier (no pisar donde el near
            // calla por el tope del A/B).
            int nearReach = OrganelliumField.range();
            NEAR_REACH = nearReach;
            PUSH.putInt(nearReach);
            // [DELTA] P7 (2026-10-20): el flag de oclusion ESTRICTA (pad0). Ver
            // `OrganelliumField.STRICT_OCCLUSION`.
            PUSH.putInt(OrganelliumField.STRICT_OCCLUSION ? 1 : 0);
            // [DELTA] P8 (2026-10-21): el flag de exclusividad (pad1). 1 = el fix activo (el far
            // tier solo habla donde el near tier calla); 0 = comportamiento viejo.
            PUSH.putInt(EXCLUSIVE ? 1 : 0);
            // [DELTA] S4-ter-bis (2026-11-21): EL RADIO DE BUSQUEDA, POR FIN EN EL PUSH.
            // El kernel lo tenia cableado a 4 y este valor solo salia en el log (landmine 175): el
            // numero creible estaba en la telemetria y el bucle miraba otra cosa. 2..8 secciones.
            PUSH.putInt(BUSQUEDA);
            // [DELTA] S5-P1c: el exponente de la cola, en centesimas (200 = 2,0). (o_-)
            PUSH.putInt(Math.round(ALFA * 100.0f));
            PUSH.flip();

            // La barrera de la GRILLA y de los EMISORES (los sube el tick de la grilla por
            // TRANSFERENCIA y este compute los lee => sin la barrera, la GPU lee ceros).
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
            inBarrier.get(0).sType$Default();
            inBarrier.get(0).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(0).buffer(VoxelOccupancyBuffer.buffer().getId());
            inBarrier.get(0).offset(0L);
            inBarrier.get(0).size(VK_WHOLE_SIZE);
            inBarrier.get(0).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            inBarrier.get(0).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            inBarrier.get(1).sType$Default();
            inBarrier.get(1).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(1).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            inBarrier.get(1).buffer(SectionEmitters.buffer().getId());
            inBarrier.get(1).offset(0L);
            inBarrier.get(1).size(VK_WHOLE_SIZE);
            inBarrier.get(1).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            inBarrier.get(1).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            pipeline.bind(cb);
            pipeline.pushConstants(cb, PUSH);
            pipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(gather.getImageView()),
                    new ComputePipeline.BufferResource(VoxelOccupancyBuffer.buffer().getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(SectionEmitters.buffer().getId(), 0, VK_WHOLE_SIZE));
            // [DELTA] S4: 8192 celdas = 128 workgroups de 64 hilos.
            pipeline.dispatch(cb, WORKGROUPS, 1, 1);
            // [DELTA] S4-ter (2026-11-20) **LA BARRERA QUE FALTABA ENTRE EL GATHER Y EL SPLAT.**
            //
            // MEDIDO (5 corridas): el gather corria 1.322 veces, el log decia `gathers=1322`, y el
            // compuesto NO CAMBIABA ni con `gain=16` ni con `gain=1000` ni con el alfabeto del
            // instrumento en el kernel. La causa: el gather hace `imageStore` sobre `gather` y el
            // splat lo lee con `imageLoad` en OTRO pipeline, y entre los dos dispatches NO habia
            // barrera de memoria. En Vulkan eso no da error: el `imageLoad` puede ejecutarse antes
            // de que las escrituras sean visibles => el splat lee SIEMPRE el valor de antes (0).
            //
            // Es la misma familia que la landmine 133 (compute -> shader sin ciclo de layout), pero
            // en compute -> compute: el layout ya era GENERAL en los dos, lo que faltaba era la
            // VISIBILIDAD (srcAccess SHADER_WRITE -> dstAccess SHADER_READ). (x_x)
            VulkanImage.transitionLayout(stack, cb, gather, 0,
                    VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            sourceRuns++;
        } catch (Throwable t) {
            failed = true;
            Initializer.LOGGER.error("[OrganelliumFarField] fallo el gather del far tier", t);
        }
    }

    /** La telemetria (el "info" del comando del General). */
    public static String stats() {
        // [DELTA] S4-sexies-ter (2026-11-21): la ganancia deja de ser plana => el log tiene que decir
        // DONDE entra (landmine 131: sin el valor efectivo en el log, "no cambia nada" y "el knob no
        // llego" son la misma foto). (o_-)
        return "farTier: gather celdas=" + (ATLAS_W * ATLAS_H) + " gain=" + GAIN
                // [DELTA] LUMINA (2026-12-01): `pedido` es el interruptor del jugador. Sin el,
                // `gain=0 k_far=0` no dice si es una eleccion o un flag que no llego. (o_-)
                + " pedido=" + PEDIDO
                + " rampa=" + NEAR_REACH + "->" + Math.round(NEAR_REACH * 2.5f) + " reach=" + REACH
                + " busqueda=" + BUSQUEDA + " alfa=" + String.format(java.util.Locale.ROOT, "%.2f", ALFA)
                + " cadencia=" + CADENCIA_MS + "ms"
                + " alcance=" + ALCANCE_FACTOR + "x"
                + " near=" + NEAR_REACH + " k_far=" + K_FAR + " exclusive=" + EXCLUSIVE
                + " gathers=" + sourceRuns + " listo=" + ready();
    }
}
