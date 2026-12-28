// [DELTA] L1 (2026-10-19): LA VERIFICACION de L1 -- sube la grilla y la hace LEER por un compute.
// [DELTA] 2026-10-19: los cambios de bloque se aplican AQUI (antes de subir la grilla) => la luz
// del muro que se pone o de la antorcha que se coloca se ve en el frame siguiente.
// Ver docs/plans/luz-fases.md.
//
// QUE HACE, EN ORDEN:
//   1) Refresca unos pocos slots de la caja (incremental, round-robin) => la grilla sigue el mundo
//      sin pagar 256 secciones x 4096 bloques en un frame.
//   2) Sube el buffer entero (128 KB de memcpy: ~10 us, contra un frame de 16 ms = 0,06%).
//   3) [solo con el flag de sonda] dispara el compute, y UN CICLO DE FRAMES despues lee el resultado
//      y lo compara contra el checksum de la CPU. Si coinciden, los bytes llegaron INTACTOS.
//
// POR QUE "UN CICLO DE FRAMES DESPUES" Y NO EN EL ACTO: leer inmediatamente despues de disparar lee
// basura -- la GPU todavia no ejecuto. Con N frames en vuelo, cuando el indice de frame vuelve al
// mismo valor el trabajo de ese frame ya termino. Es la sincronizacion mas barata que existe y no
// necesita vkQueueWaitIdle (que frenaria el frame entero).
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

public final class VoxelOccupancyProbe {

    private static final int WORKGROUP = 64;
    private static final int FLOATS_PER_SLOT = 3;
    private static final int RESULT_BYTES = VoxelOccupancyBuffer.SLOTS * FLOATS_PER_SLOT * Integer.BYTES;

    /** Sonda de verificacion: default OFF (es una comprobacion, no una feature de produccion). */
    public static final boolean PROBE = Boolean.getBoolean("organellium.light.occupancy.probe");

    /**
     * [DELTA] L2 (2026-10-19): SOMBRA REAL (march de voxeles). Kill-switch con el patron `?` del
     * proyecto: default TRUE (para poder verla) y `-Dorganellium.light.shadow=false` la apaga.
     *
     * <p>Encendida cuesta 1 texelFetch por bloque de distancia y por fuente con aporte: es el termino
     * mas caro de la luz y por eso tiene interruptor propio. Apagada, el fragment queda EXACTAMENTE
     * como estaba (el guard del shader mira {@code u_OrgGrid.w}).
     */
    public static final boolean SHADOW =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.shadow", "true"));

    /** Slots refrescados por frame. 256/64 = 4 => la caja entera se refresca en ~1 segundo a 60 fps. */
    private static final int SLOTS_PER_FRAME =
            Integer.getInteger("organellium.light.occupancy.slotsPerFrame", 4);

    /**
     * [DELTA] 2026-10-19 (reportado por el General: "formas de bloques raras que fluctuan
     * constantemente"): MUERTE DEL BORDE DE SECCION -- cuantos bloques tiene que entrar el jugador en
     * la seccion nueva antes de mover la caja.
     *
     * <p><b>El bug que arregla, medido en el codigo</b>: el ancla eran las coordenadas del jugador
     * (`SectionPos.blockToSectionCoord(getBlockX())`), asi que pararse cerca de un borde de seccion
     * (x = 15,9 / 16,1) la hacia CAMBIAR DE SECCION con cada paso minimo. Y mover la caja NO es gratis:
     * `OrganelliumField.tick` detecta origen nuevo y marca sucias las secciones afectadas =>
     * <b>decenas de secciones por flip</b> (antes: las 256, a 8 por frame = 0,53 s rehornando). Con el
     * jugador oscilando en el borde, la caja se movia TODOS los frames => el atlas quedaba
     * permanentemente a medio rehornear y cada tile mostraba la luz de la seccion equivocada: eso ES el
     * mosaico que fluctua. Con el ANILLO (F0) el atlas ya no cambia de seccion al mover la caja => el
     * mosaico desaparece aunque la caja se mueva.
     *
     * <p>Con la muerte de 6 bloques, un paso de 1 bloque no puede mover la caja: para cambiar hace falta
     * estar 6 bloques ADENTRO de la seccion nueva (y para volver, 6 adentro de la anterior) => 12 bloques
     * de zona muerta y cero oscilacion. El costo es que la caja queda descentrada hasta 6 bloques, que a
     * +-64 no se nota. (⌒‿⌒)
     */
    private static final int ANCHOR_STICKY_BLOCKS =
            Math.max(0, Math.min(12, Integer.getInteger("organellium.light.box.sticky", 6)));

    /** Ultimas anclas elegidas (por eje): la histeresis necesita saber donde estaba la caja. */
    private static int anchorSx = Integer.MIN_VALUE;
    private static int anchorSy = Integer.MIN_VALUE;
    private static int anchorSz = Integer.MIN_VALUE;

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;
    private static StorageBuffer result;

    private static final ByteBuffer READBACK =
            ByteBuffer.allocateDirect(RESULT_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    /**
     * Frames que faltan para poder leer el resultado.
     *
     * <p>Antes esto era {@code Renderer.getCurrentFrame() == dispatchFrame}, asumiendo que el indice
     * de frame VUELVE al mismo valor (frames en vuelo). Medido: la sonda disparaba, no habia excepcion
     * y el readback NUNCA ocurria => la suposicion era falsa (ese indice no vuelve, o no vuelve como
     * se creia). Un contador no depende de la semantica del indice: despues de {@code getFramesNum()}
     * frames, el frame que disparo ya paso su fence y la escritura de la GPU es visible.
     */
    private static int framesToReadback = -1;

    /** Checksum de lo que se SUBIO en el dispatch pendiente (no el de "ahora": el staging cambia). */
    private static long[] dispatchChecksum;
    private static long probes;
    private static long mismatches;

    /**
     * Traza del PRIMER tick, con el estado de cada gate.
     *
     * <p>Existe por una razon medida: la primera corrida de la sonda no logueo NADA, y "el flag no
     * llego", "el command buffer es null" y "no esta grabando" se ven <b>identico</b> en el log
     * (silencio). Es el mismo error que el proyecto ya pago con la luz en el camino que no se dibuja:
     * sin una linea que diga cual gate corto, no hay diagnostico, solo una ausencia. (o_o)
     */
    private static boolean tracedGate;

    private VoxelOccupancyProbe() {
    }

    /**
     * [DELTA] 2026-10-19: SECCION CON HISTERESIS. Devuelve la seccion natural del bloque SALVO que la
     * caja ya este en una seccion vecina y el jugador todavia no haya entrado {@link #ANCHOR_STICKY_BLOCKS}
     * bloques en la nueva. Ver el comentario del campo: sin esto, pararse en un borde de seccion movia
     * la caja cada frame y el campo quedaba en mosaico.
     *
     * <p>`block >> 4` es division con piso, asi que funciona igual en coordenadas negativas; `block &
     * 15` es la posicion dentro de la seccion (0..15) tambien en negativos, porque el complemento a dos
     * y el AND con 15 dan el resto positivo. (⌒‿⌒)
     *
     * <p>[DELTA] P7-fix (2026-10-20): ESTE METODO YA NO SE USA (la histeresis se aplica al ORIGEN
     * ANCLADO, ver {@link #stickyAnchored}: comparar la seccion del JUGADOR con el origen de la caja
     * no tenia sentido, esas dos cosas difieren en ~4 secciones => la histeresis nunca se aplicaba
     * y la caja oscillaba). Se deja el codigo como referencia de la regla.
     *
     * @param natural seccion que le tocaria al bloque
     * @param block   coordenada de bloque (para saber que tan adentro esta)
     * @param current seccion actual de la caja, o {@link Integer#MIN_VALUE} si aun no hay
     */
    private static int stickySection(int natural, int block, int current) {
        // [DELTA] P6 (2026-10-20): LA CAJA SE ANCLA AL MUNDO (el General: "B es mejor porque el
        // gameplay normal es caminando").
        //
        // QUE CAMBIA: la caja ya no sigue al jugador seccion a seccion => se mueve de un TRAMO (el
        // `BOX_STEP` de secciones) y siempre con el jugador cerca del CENTRO. Dos efectos:
        // 1. La caja se mueve la MITAD de veces => el horneado tiene el doble de tiempo para
        //    seguirle el ritmo (volando a 20 bloques/frame, la caja se movia 20 veces por segundo y
        //    el log llegaba a "mascara de tiles: 0/256" => la luz directa desaparecia).
        // 2. El hueco que deja el anillo (la mascara pone a 0 los tiles sin hornear) queda a >= 48
        //    bloques del jugador => FUERA del alcance del far tier (32) => no se ve.
        //
        // EL TRAMO: `BOX_STEP` secciones. Con 2, la caja se mueve cada 32 bloques de camino.
        if (current == Integer.MIN_VALUE || natural == current || ANCHOR_STICKY_BLOCKS == 0) {
            return natural;
        }
        int delta = natural - current;
        if (delta != 1 && delta != -1) {
            return natural;                       // salto grande (teletransporte): sin histeresis
        }
        int local = block & 15;                   // 0..15 dentro de la seccion nueva
        // Avanzando: exige entrar STICK bloques. Retrocediendo: exige salir del borde del mismo modo
        // (local > 15 - STICK), o volver a cruzar el borde apenas se toca moveria la caja otra vez.
        if (delta > 0 && local < ANCHOR_STICKY_BLOCKS) {
            return current;
        }
        if (delta < 0 && local > 15 - ANCHOR_STICKY_BLOCKS) {
            return current;
        }
        return natural;
    }

    /**
     * [DELTA] P7-fix (2026-10-20): LA HISTERESIS DEL ORIGEN ANCLADO.
     *
     * <p>Es la misma idea que {@link #stickySection} pero sobre el ORIGEN (la caja) y no sobre la
     * seccion del jugador: la caja se mueve solo cuando el jugador va AL MENOS
     * {@link #ANCHOR_STICKY_BLOCKS} bloques adentro de su seccion (hacia el lado del movimiento).
     *
     * <p>POR QUE importa: sin esto, el jugador parado en la frontera entre dos tramos de la caja
     * la hacia oscilar (medido: el origen Y yendo 2 -> 4 -> 2 -> 4 -> 6 -> 4 en 25 s) => cada
     * oscilacion invalidaba 64-128 secciones => el parpadeo de la luz.
     *
     * @param naturalOrg el origen ancla natural (el multiplo de BOX_STEP mas cercano)
     * @param currentOrg el origen actual de la caja
     * @param playerBlock la coordenada de bloque del jugador (para saber cuanto esta adentro)
     */
    static int stickyAnchored(int naturalOrg, int currentOrg, int playerBlock, int boxSize) {
        if (currentOrg == Integer.MIN_VALUE || naturalOrg == currentOrg) {
            return naturalOrg;
        }
        int half = boxSize / 2;
        int playerSec = playerBlock >> 4;
        int delta = naturalOrg - currentOrg;
        if (Math.abs(delta) > BOX_STEP) {
            return naturalOrg;                   // salto grande (teletransporte): sin histeresis
        }
        int local = playerBlock & 15;            // 0..15 dentro de la seccion del jugador
        if (delta > 0 && local < ANCHOR_STICKY_BLOCKS) {
            return currentOrg;                   // todavia no entro lo bastante: no se mueve
        }
        if (delta < 0 && local > 15 - ANCHOR_STICKY_BLOCKS) {
            return currentOrg;
        }
        // [DELTA] P7-fix (2026-10-20): EL JUGADOR NO PUEDE QUEDAR FUERA DE LA CAJA. Con el retraso de
        // la histeresis, el indice del jugador dentro de la caja se corre un tramo => en el eje Y (4
        // secciones, el jugador en el centro = indice 2) el retraso lo sacaba (indice 4 de 0..3) =>
        // la luz del jugador desaparecia. Si el origen nuevo no lo contiene, se queda el viejo.
        int index = playerSec - naturalOrg + half;
        if (index < 0 || index >= boxSize) {
            int indexCur = playerSec - currentOrg + half;
            if (indexCur < 0 || indexCur >= boxSize) {
                return naturalOrg;               // ninguno de los dos lo contiene: el natural
            }
            return currentOrg;
        }
        return naturalOrg;
    }

    /**
     * [DELTA] P6 (2026-10-20): EL TRAMO DE LA CAJA (en secciones). La caja se ancla al mundo en
     * multiplos de este numero => el jugador va por el medio del box y la caja se mueve de un
     * tramo (o sea, la mitad de veces).
     */
    private static final int BOX_STEP =
            Math.max(1, Math.min(4, Integer.getInteger("organellium.light.box.step", 1)));

    /**
     * [DELTA] P6 (2026-10-20): EL ORIGEN ANCLADO DE LA CAJA.
     *
     * <p>QUE ES: la seccion "natural" (la del jugador) se lleva al multiplo de {@link #BOX_STEP} MAS
     * CERCANO, y se le resta el centro del box (lo hace {@code ensureAnchor}) => el jugador queda en
     * el CENTRO +/- 1 seccion de la caja.
     *
     * <p><b>EL BUG QUE ARREGLA (medido el 2026-10-20 en el log de una corrida real)</b>: la version
     * anterior redondeaba HACIA ABAJO desde {@code natural - half}:
     * <pre>
     *   half = boxSize / 2;  return floorDiv(natural - half, STEP) * STEP;
     * </pre>
     * Eso deja el desplazamiento del jugador dentro de la caja en {@code off + half}, con
     * {@code off = natural - base} en {@code 0..STEP-1} => el indice llega a {@code half + STEP - 1} =
     * {@code 8} en una caja de 8 (los indices validos son 0..7) => <b>EL JUGADOR QUEDA FUERA DE LA CAJA
     * LA MITAD DE LAS VECES</b>. Y si el jugador esta fuera de la caja, el campo de irradiancia no lo
     * cubre: su luz (y sus sombras) NO EXISTEN. Ese es el "el near tier no esta corriendo" del General,
     * y no era un problema de la cadena de luz: era la caja mal anclada.
     *
     * <p>EL ARREGLO: se redondea al multiplo MAS CERCANO (no hacia abajo desde el centro), de modo que
     * el desplazamiento del jugador sea {@code -STEP/2..+STEP/2} y su indice dentro de la caja sea
     * {@code half-1..half} => SIEMPRE dentro, y cerca del centro.
     */
    private static int anchoredOrigin(int natural, int boxSize) {
        return anchoredOrigin(natural, boxSize, BOX_STEP);
    }

    /**
     * [DELTA] P7-fix (2026-10-20): EL ORIGEN ANCLADO CON UN TRAMO DADO.
     *
     * <p>EL EJE Y USA TRAMO 1 (no {@link #BOX_STEP}): la caja vertical son 4 secciones y el jugador
     * va en el centro (indice 2 de 0..3) => con un tramo de 2, el retraso de la histeresis lo sacaba
     * de la caja (indice 4) y ademas cada movimiento vertical invalidaba DOS capas (128 secciones).
     * Con tramo 1 la caja vertical se mueve de a una seccion (64) y el jugador nunca sale.
     */
    static int anchoredOrigin(int natural, int boxSize, int step) {
        int half = boxSize / 2;
        int base = Math.floorDiv(natural + step / 2, step) * step;   // el multiplo mas cercano
        int off = natural - base;                                    // -step/2 .. +step/2
        int index = off + half;                                      // el indice del jugador en la caja
        if (index < 0 || index >= boxSize) {
            // (no deberia pasar: con STEP <= 2 y half >= 2 el indice siempre cae dentro) pero si
            // alguien cambia BOX_STEP, esto evita que el jugador quede FUERA (la luz desapareceria).
            return natural;
        }
        return base;
    }

    /**
     * El trabajo por frame: refresco + subida (+ sonda si el flag esta encendido).
     *
     * @param cb command buffer del frame (fuera de render pass: este metodo lo suspende y lo reanuda)
     */
    public static void tick(VkCommandBuffer cb) {
        if (!tracedGate) {
            tracedGate = true;
            Initializer.LOGGER.info("[OccupancyProbe] primer tick: enabled={} probe={} cb={} recording={} "
                            + "nivel={} slotsPerFrame={}",
                    VoxelOccupancy.ENABLED, PROBE, cb != null, Renderer.isRecording(),
                    Minecraft.getInstance().level != null, SLOTS_PER_FRAME);
        }
        if (!VoxelOccupancy.ENABLED || cb == null) {
            return;
        }
        // [DELTA] LUMINA PERF (2026-12-02) **EL INTERRUPTOR DEL CAMPO TAMBIEN APAGA ESTO.**
        //
        // MEDIDO al medir el tiron de entrar al mundo: con `organellium.light.field=false` (y con el
        // motor apagado por archivo) el log seguia publicando `grilla=2.9 emisores=1.9` — 4-5 ms por
        // frame en el arranque y ~1-2 ms en regimen — porque estos dos barridos viven aqui y solo
        // miraban `VoxelOccupancy.ENABLED`, que es OTRO interruptor. O sea que el kill-switch del
        // campo no apagaba la mitad de su coste, y el brazo "OFF" de cualquier A/B seguia pagando
        // LUMINA (landmine 264: un interruptor que no apaga no es un interruptor). Con el campo
        // apagado nadie consume ni la rejilla ni los emisores (el horneado y el splat no corren). (x_x)
        if (!OrganelliumField.ENABLED) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        // [DELTA] LUMINA 2.0 P10b-2 (2026-11-18): EL CAMBIO DE MUNDO, ANTES QUE NADA.
        //
        // Va AQUI (y no en `OrganelliumField.tick`) porque este es el PRIMER punto del frame que toca
        // el estado del mundo: si el reseteo llegara despues de `applyPendingBlockChanges` o del tick
        // de la grilla, la primera pasada del mundo nuevo se pagaria con sellos y colas del anterior.
        // `ReseteoNivel` es el unico dueno: si `LadderEmitters` pregunta mas tarde en el mismo frame,
        // recibe `false` y no se resetea dos veces.
        ReseteoNivel.comprobar(mc.level);
        // [DELTA] 2026-10-19: LOS CAMBIOS DE BLOQUE, AL INSTANTE, y ANTES de subir la grilla.
        //
        // POR QUE AQUI Y NO EN EL HORNEADO: el orden del frame es grilla -> emisores -> horneado. Si
        // el cambio se aplicara en el horneado, la grilla y los emisores se{subirian} con el dato
        // VIEJO y el efecto tardaria un frame mas (y el cambio de una antorcha tardaria el barrido
        // entero: ~1 s). Aqui la seccion nueva (grilla) y sus emisores ya estan en el staging
        // cuando se sube => el horneado de este frame ya los ve.
        //
        // POR QUE NO SE PISA CON EL BARRIDO: el barrido (4 secciones por frame) sigue siendo la red
        // de seguridad para lo que NO pasa por un evento (explosiones, pistones, fluidos) y ahora
        // DETECTA los cambios de verdad (antes comparaba contra una cache que nunca se invalidaba).
        // [DELTA] DISECCION (2026-12-20): el reloj abraza la llamada (no lo que va despues). (o_-)
        long tCambios = MedidorCampo.t();
        OrganelliumField.applyPendingBlockChanges(mc.level);
        MedidorCampo.suma(MedidorCampo.CAMBIOS, tCambios);
        VoxelOccupancy.setViewer(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        Renderer renderer = Renderer.getInstance();
        if (renderer == null || !Renderer.isRecording()) {
            return;
        }

        // La subida (vkCmdCopyBuffer) y el dispatch NO pueden ir dentro de un render pass. Es el mismo
        // patron que usa el vendor en LodCulling.prepare: suspender, hacer, reanudar.
        boolean suspended = renderer.getBoundRenderPass() != null;
        if (suspended) {
            renderer.endRenderPass();
        }
        try {
            // 1) LEER PRIMERO el resultado de un dispatch ANTERIOR (ya paso su fence).
            if (framesToReadback > 0) {
                framesToReadback--;
                if (framesToReadback == 0) {
                    readback();
                }
            }
            // [DELTA] P7-fix (2026-10-20): LA HISTERESIS SE APLICA AL ORIGEN ANCLADO, NO A LA SECCION
            // DEL JUGADOR.
            //
            // EL BUG (medido el 2026-10-20 en el log: "caja movida" con el origen Y yendo 2 -> 4 -> 2
            // -> 4 -> 6 -> 4, o sea OSCILANDO): `stickySection` comparaba la SECCION DEL JUGADOR con
            // el ORIGEN de la caja, y esas dos cosas difieren en ~4 secciones (el jugador esta en el
            // centro de la caja) => `delta` nunca era 1 => la histeresis NUNCA se aplicaba => la caja
            // se movia en cada frontera de seccion del jugador (cada 16 bloques, y en vertical cada
            // 16 bloques de caida) => cada movimiento invalidaba 64-128 secciones => el parpadeo.
            //
            // AHORA: se calcula primero el origen ANCLADO natural (el multiplo de BOX_STEP mas
            // cercano) y la histeresis se aplica a ESE (que es el que realmente se mueve). Con eso
            // la caja se mueve solo cuando el jugador va bien adentro de su seccion.
            int sx = stickyAnchored(anchoredOrigin(SectionPos.blockToSectionCoord(mc.player.getBlockX()),
                    VoxelOccupancyBuffer.BOX_X), anchorSx, mc.player.getBlockX(), VoxelOccupancyBuffer.BOX_X);
            // [DELTA] P6 (2026-10-20): EL EJE Y TAMBIÉN SE ANCLA. Antes seguia al jugador seccion a
            // seccion => en un mundo donde el jugador cae (o en el que se mueve mucho en vertical) la
            // caja se movia cada 2-3 s => 192 secciones sucias por movimiento => el horneado no la
            // alcanzaba => la mascara de tiles se desplomaba (medido: de 178/256 a 26/256) => el campo
            // quedaba negro casi entero. Anclado, la caja se mueve cada 32 bloques de altura.
            int sy = stickyAnchored(anchoredOrigin(SectionPos.blockToSectionCoord(mc.player.getBlockY()),
                    VoxelOccupancyBuffer.BOX_Y, 1), anchorSy, mc.player.getBlockY(), VoxelOccupancyBuffer.BOX_Y);
            int sz = stickyAnchored(anchoredOrigin(SectionPos.blockToSectionCoord(mc.player.getBlockZ()),
                    VoxelOccupancyBuffer.BOX_Z), anchorSz, mc.player.getBlockZ(), VoxelOccupancyBuffer.BOX_Z);
            anchorSx = sx;
            anchorSy = sy;
            anchorSz = sz;
            // [DELTA] LUMINA (2026-12-01): CADA BARRIDO CON SU TIEMPO. El medidor del campo publica
            // estas piezas: sin ellas, "el campo cuesta 70 ms" no dice si son las 4.096 lecturas de
            // paleta de la grilla, el barrido de emisores o la subida. (o_-)
            long tGrilla = MedidorCampo.t();
            VoxelOccupancyBuffer.tick(mc.level, sx, sy, sz, cb, SLOTS_PER_FRAME);
            MedidorCampo.suma(MedidorCampo.GRILLA, tGrilla);
            // [DELTA] C1c (2026-10-19): los EMISORES por seccion, en el MISMO tick y DESPUES: comparten
            // el recorrido por seccion y el origen de la caja lo acaba de fijar `ensureAnchor`. El orden
            // importa -- antes del tick, la caja podria ser la vieja y los emisores quedarian corridos.
            long tEmisores = MedidorCampo.t();
            SectionEmitters.tick(mc.level, VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                    VoxelOccupancyBuffer.originSz(), cb, SLOTS_PER_FRAME);
            MedidorCampo.suma(MedidorCampo.EMISORES, tEmisores);
            // [DELTA] S5-V (2026-11-23): la AUTORIDAD de los dos datos, a la GPU. Va DESPUES de los dos
            // ticks (cada uno marca sus bits al escribir) y ANTES del horneado/bloom del frame, que la
            // leen. Es una copia de 32 KB solo cuando algun bit cambio. (⌒‿⌒)
            long tValidez = MedidorCampo.t();
            ValidezSlots.tick(cb);
            // [DELTA] L2 (2026-10-19): la MISMA grilla, ahora tambien como TEXTURA para el DDA del
            // fragment. No hay conversion: el staging (4 bytes por palabra) ES el contenido de la
            // textura R8G8B8A8_UINT (4 bytes por texel). El SSBO sirve al compute; el fragment del
            // terreno NO puede leer storage buffers (el camino grafico no los declara).
            VoxelOccupancyTexture.upload(VoxelOccupancyBuffer.staging());
            MedidorCampo.suma(MedidorCampo.VALIDEZ, tValidez);
            Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
            VoxelOccupancyTexture.setOrigin(
                    VoxelOccupancyBuffer.originSx() * 16.0,
                    VoxelOccupancyBuffer.originSy() * 16.0,
                    VoxelOccupancyBuffer.originSz() * 16.0,
                    cam.x, cam.y, cam.z, SHADOW);
            // 2) DESPUES disparar -- pero SOLO si no hay una lectura pendiente.
            //
            // MEDIDO (costo 2 corridas): disparar cada frame REINICIA el contador a N, asi que va
            // N-1, N, N-1, N... y NUNCA llega a cero => el readback no ocurre JAMAS. Sintoma: la sonda
            // disparaba, no habia excepcion y no habia ninguna linea. El ciclo correcto es
            // disparo -> N frames -> LECTURA -> disparo de nuevo. (o_O)
            if (PROBE && framesToReadback <= 0) {
                dispatch(cb);
            }
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OccupancyProbe] tick fallo", t);
        } finally {
            if (suspended) {
                renderer.getMainPass().rebindMainTarget();
            }
        }
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        try {
            // [DELTA] LUMINA PERF (2026-12-02): el throw del 8000 se va con el espejo. El shader ya
            // deriva SLOTS del MISMO define que Java (`ORG_CAJA_*`), asi que la discrepancia es
            // imposible por construccion y la sonda funciona con cajas de 16, 20 y 24. (o_-)
            pipeline = new ComputePipeline("basic/occupancy_probe/occupancy_probe",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    0);
            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OccupancyProbe] no se pudo crear el pipeline", t);
            return false;
        }
    }

    private static void dispatch(VkCommandBuffer cb) {
        if (!ensurePipeline()) {
            return;
        }
        if (result == null) {
            result = new StorageBuffer(RESULT_BYTES, net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
        }
        StorageBuffer grid = VoxelOccupancyBuffer.buffer();

        // [DELTA] L1: BARRERA entre la subida (transferencia) y el compute.
        //
        // MEDIDO (costo 1 corrida): sin esta barrera el compute leyo TODO CEROS --
        //   gpu=(sum=0, bits=0, nonZero=0)  cpu=(sum=2102177043282, bits=15552, nonZero=512)
        // o sea: los datos existian, a un memcpy de distancia, y la GPU no los vio. NO es un detalle
        // de rendimiento: una escritura por transferencia NO es visible a un shader hasta que una
        // barrera lo declare. Es requisito de Vulkan, y su ausencia se ve como ceros, no como error.
        try (MemoryStack stack = stackPush()) {
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(barrier.get(0), grid.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, barrier, null);

            pipeline.bind(cb);
            pipeline.bindResources(cb,
                    new ComputePipeline.BufferResource(grid.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(result.getId(), 0, VK_WHOLE_SIZE));
            pipeline.dispatch(cb, VoxelOccupancyBuffer.SLOTS / WORKGROUP, 1, 1);

            // Y la simetrica: lo que el compute ESCRIBIO tiene que ser visible a la LECTURA DE LA CPU
            // (que es un memcpy del buffer mapeado). Sin esto la lectura puede tomar el valor viejo.
            VkBufferMemoryBarrier.Buffer outBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(outBarrier.get(0), result.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, outBarrier, null);
        }
        // Un ciclo COMPLETO de frames: mas es esperar de mas, menos es leer antes de que la GPU escriba.
        framesToReadback = Math.max(1, Renderer.getFramesNum());
        // Y el checksum se toma ACA, no en la lectura: el staging sigue refrescandose cada frame, asi
        // que comparar contra el de "ahora" daria un desajuste FALSO aunque el transporte sea perfecto.
        // Se compara contra lo que se subio, que es lo unico que tiene sentido.
        dispatchChecksum = VoxelOccupancyBuffer.checksum();
    }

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

    /** Compara el checksum de la GPU contra el de la CPU. Es LA verificacion de L1. */
    private static void readback() {
        result.readInto(READBACK, RESULT_BYTES);
        READBACK.rewind();
        // La suma de los parciales tambien en 32 bits: el shader escribe un `uint` por slot (con
        // vuelta) y sumarlos en 64 bits daria otro numero. Misma aritmetica en los DOS lados o no es
        // una comparacion.
        int gpuSum32 = 0;
        long gpuBits = 0L;
        long gpuNonZero = 0L;
        for (int i = 0; i < VoxelOccupancyBuffer.SLOTS; i++) {
            gpuSum32 += READBACK.getInt();
            gpuBits += Integer.toUnsignedLong(READBACK.getInt());
            gpuNonZero += Integer.toUnsignedLong(READBACK.getInt());
        }
        long gpuSum = Integer.toUnsignedLong(gpuSum32);
        long[] cpu = dispatchChecksum != null ? dispatchChecksum : VoxelOccupancyBuffer.checksum();
        probes++;
        boolean ok = cpu[0] == gpuSum && cpu[1] == gpuBits && cpu[2] == gpuNonZero;
        if (!ok) {
            mismatches++;
            // Se loguea el PRIMERO y despues uno cada 600: un desajuste permanente no debe inundar el
            // log, pero tampoco debe poder desaparecer sin que nadie lo vea.
            if (mismatches == 1 || mismatches % 600 == 0) {
                Initializer.LOGGER.warn("[OccupancyProbe] DESAJUSTE gpu=(sum={}, bits={}, nonZero={}) "
                                + "cpu=(sum={}, bits={}, nonZero={}) -- los bytes NO llegaron intactos",
                        gpuSum, gpuBits, gpuNonZero, cpu[0], cpu[1], cpu[2]);
            }
        } else if (probes == 1 || probes % 600 == 0) {
            Initializer.LOGGER.info("[OccupancyProbe] OK: la GPU LEYO la grilla. sum={} bits={} "
                            + "palabrasNoCero={} sondas={} origen=({},{},{}) {}",
                    gpuSum, gpuBits, gpuNonZero, probes,
                    VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                    VoxelOccupancyBuffer.originSz(), VoxelOccupancyBuffer.stats());
        }
    }

    public static String stats() {
        return "sonda grilla: disparos=" + probes + " desajustes=" + mismatches
                + " framesParaLeer=" + framesToReadback + " pipeline=" + (pipeline != null);
    }
}
