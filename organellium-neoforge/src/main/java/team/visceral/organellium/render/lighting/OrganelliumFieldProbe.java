// [DELTA] C1 (2026-10-19): LA VERIFICACION del campo -- lee la textura horneada y la compara contra
// la referencia de CPU. Ver docs/plans/luz-vigente.md (C1).
//
// POR QUE ESTA CLASE ES COPIA DELIBERADA DE VoxelOccupancyProbe Y NO UNA ABSTRACCION COMPARTIDA:
// los dos ciclos se van a separar (este va a leer SOLO cuando el campo cambie, y el de la grilla
// corre por frame), y una abstraccion con dos consumidores que evolucionan distinto es peor que dos
// copias de 100 lineas. Se copia lo que ya funciono: el ciclo de frames, la aritmetica de 32 bits y
// la traza del primer tick.
//
// LO QUE ESTA CLASE VERIFICA, EXACTAMENTE: que los bytes escritos por `field_bake.csh` llegaron a la
// textura y que su valor coincide con la formula de CPU. NO verifica el muestreo desde el terreno
// (eso es C2) ni la oclusion (C1b). Una verificacion que promete mas de lo que mide es peor que
// ninguna, porque se cita como prueba. (o_o)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

public final class OrganelliumFieldProbe {

    /** Sonda: default OFF. Es una comprobacion, no una feature de produccion. */
    public static final boolean PROBE = Boolean.getBoolean("organellium.light.field.probe");

    private static final int VALUES_PER_GROUP = 3;
    /** [DELTA] (2026-11-14) se DERIVA del atlas: con lattice 16 son 16.384 grupos (196 KB), no 4.096. */
    private static final int RESULT_BYTES_MAX = OrganelliumField.probeGroups() * VALUES_PER_GROUP * Integer.BYTES;

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;
    private static StorageBuffer result;
    private static int resultBytes;

    private static ByteBuffer readback;

    /**
     * Frames que faltan para leer. Contador y no el indice de frame: MEDIDO en L1 que
     * {@code Renderer.getCurrentFrame() == dispatchFrame} NO vuelve al mismo valor, y el sintoma era
     * que la sonda disparaba, no habia excepcion y el readback no ocurria NUNCA.
     */
    private static int framesToReadback = -1;

    /** El checksum esperado del horneado que se disparo (no el de "ahora": el campo cambia). */
    private static long[] expected;
    private static long probes;
    private static long mismatches;
    private static boolean tracedGate;
    private static boolean tracedWaiting;
    /** [DELTA] C3: traza one-shot de "esperando a que el horneado amortizado termine". */
    private static boolean tracedWaitingBake;
    /**
     * [DELTA] (2026-11-17, noche 8) **LA SONDA ESPERA A QUE LA ESCENA ESTE ASENTADA.**
     *
     * <p>POR QUE (medido): el primer disparo de una carga real dio `sum=0 bits=0 nonZero=0` y se
     * logueo como <b>OK</b>, porque la CPU tambien calculaba cero (los emisores todavia no estaban en
     * la caja). Un cero contra cero es un gate VACUO, y ese OK se cita como prueba de que el
     * transporte funciona. Es la misma leccion del `settled()` que ya habia, un nivel mas arriba: no
     * basta con que el dato exista, tiene que estar COMPLETO y QUIETO.</p>
     *
     * <p>Las tres condiciones: (1) el atlas entero horneado (`campoListo()`), (2) el recuento de
     * emisores de la caja IGUAL en dos sondas consecutivas (la escena dejo de moverse) y (3)
     * {@link #EMISORES_QUIETOS} frames de quietud. Si la caja se queda sin emisores para siempre, la
     * sonda lo dice con esas palabras en vez de decir OK. (o_O)</p>
     */
    private static int emisoresVistos = -1;
    private static int frameEmisoresQuietos;
    private static int frames;
    /** Frames de quietud del recuento de emisores antes de comparar. */
    private static final int EMISORES_QUIETOS = 20;
    private static boolean tracedEsperaAsentar;
    /** El ultimo veredicto fue un gate vacuo (la caja sin emisores): no cuenta como OK. */
    private static long vacuas;
    /** El estado de los datos EN EL DISPARO (no en la lectura: el staging cambia entre los dos). */
    private static String dispatchStats;

    private OrganelliumFieldProbe() {
    }

    public static void tick(VkCommandBuffer cb) {
        if (!OrganelliumField.ENABLED || cb == null) {
            return;
        }
        if (!tracedGate) {
            tracedGate = true;
            Initializer.LOGGER.info("[FieldProbe] primer tick: probe={} cb={} recording={} campo={}",
                    PROBE, cb != null, Renderer.isRecording(), OrganelliumField.stats());
        }
        if (!PROBE || !OrganelliumField.ready()) {
            return;
        }
        frames++;
        try {
            if (framesToReadback > 0) {
                framesToReadback--;
                if (framesToReadback == 0) {
                    readback();
                }
            }
            // Solo si no hay una lectura pendiente: disparar cada frame REINICIA el contador y el
            // readback no llega nunca (medido en L1, costo 2 corridas).
            if (framesToReadback <= 0) {
                dispatch(cb);
            }
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[FieldProbe] tick fallo", t);
        }
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        pipeline = new ComputePipeline("basic/field_probe/field_probe",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, 0);
        return true;
    }

    private static void dispatch(VkCommandBuffer cb) {
        if (!ensurePipeline()) {
            return;
        }
        // LA RECOLECCION ES AMORTIZADA (256 slots, ~1 s) Y ESTO TIENE QUE ESPERARLA.
        //
        // MEDIDO (C1c, 1 corrida): disparar antes de que termine compara CERO CONTRA CERO y la sonda
        // dice OK -- un gate trivialmente verdadero, que es peor que no tener gate porque se cita como
        // prueba. Y el log lo tapaba: la linea OK se escribe en el READBACK (3 frames despues) y ahi la
        // recoleccion ya habia avanzado => mostraba "conEmisores=3" junto a "sum=0". El log parecia
        // bien y la comparacion era vacia. (o_O)
        if (!SectionEmitters.settled()) {
            if (!tracedWaiting) {
                tracedWaiting = true;
                Initializer.LOGGER.info("[FieldProbe] esperando a que la recoleccion de emisores de una "
                        + "vuelta completa (si no, la comparacion seria cero contra cero)");
            }
            return;
        }
        // [DELTA] C3 (2026-10-19): Y ESPERAR A QUE EL HORNEADO TERMINE. Con el horneado AMORTIZADO
        // (una seccion por dispatch) el campo puede estar a medio hacer cuando la sonda dispara, y
        // entonces compararia un CPU COMPLETO contra un GPU A MEDIAS => un DESAJUSTE que no es un bug
        // de transporte. Es la misma leccion del gate vacuo, del otro lado: el instrumento tiene que
        // esperar a que el dato este ASENTADO, no solo a que exista.
        if (OrganelliumField.pending() > 0) {
            if (!tracedWaitingBake) {
                tracedWaitingBake = true;
                Initializer.LOGGER.info("[FieldProbe] esperando a que el horneado amortizado termine "
                        + "(pendientes={})", OrganelliumField.pending());
            }
            return;
        }
        // [DELTA] (2026-11-17, noche 8) Y ESPERAR A QUE LA ESCENA ESTE QUIETA (ver `emisoresVistos`).
        //
        // Sin esto el primer disparo de una carga real compara CERO CONTRA CERO y se loguea como OK:
        // el atlas aun no tiene la luz de este mundo y la CPU, que recorre los emisores de la caja,
        // tampoco. Dos condiciones aqui y una tercera (la quietud) abajo.
        //
        // QUE ES "EL ATLAS ENTERO" (`atlasCompleto`, NO `campoListo`): `campoListo` cuenta HORNEADOS
        // (`bakesDesdeMundo >= SLOTS`) y se RESETEA cada vez que la caja se mueve, asi que en una carga
        // real se queda estancado en 217 de 256 y el gate no se abre NUNCA (medido: la sonda no
        // comparo en toda la corrida, o sea el gate no probaba nada). Lo que hace falta saber es que
        // los 256 slots del anillo tengan dato y que ninguno sea de otra seccion.
        if (!OrganelliumField.atlasCompleto()) {
            if (!tracedEsperaAsentar) {
                tracedEsperaAsentar = true;
                Initializer.LOGGER.info("[FieldProbe] esperando a que el atlas este ENTERO antes de"
                        + " comparar (un atlas a medias da un desajuste que no es de transporte)");
            }
            return;
        }
        int emisores = SectionEmitters.totalInBox();
        if (emisores != emisoresVistos) {
            emisoresVistos = emisores;
            frameEmisoresQuietos = frames;
            return;
        }
        if (frames - frameEmisoresQuietos < EMISORES_QUIETOS) {
            return;                       // el recuento cambio hace nada: la escena se esta moviendo
        }
        // Traza del primer emisor empaquetado: la corrida anterior dio "conEmisores=3" y el campo TODO
        // EN CERO, y "el dato no llego" y "llego con otro empaquetado" se ven IDENTICO (cero).
        SectionEmitters.traceFirstEmitter();
        // [DELTA] 2026-10-19 (noche): la traza de TODOS los slots con emisores (con la posicion de
        // mundo): sin esto no se puede decir "la antorcha no se detecto" de "se detecto en otro
        // lado" (y el campo sale VACIO en los dos casos => la misma pantalla).
        SectionEmitters.traceEmittersOnce();
        int groups = OrganelliumField.probeGroups();
        resultBytes = groups * VALUES_PER_GROUP * Integer.BYTES;
        if (result == null || resultBytes > RESULT_BYTES_MAX) {
            result = new StorageBuffer(resultBytes, MemoryTypes.HOST_MEM);
            readback = ByteBuffer.allocateDirect(resultBytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        // El horneado ya dejo la imagen en GENERAL con SHADER_WRITE -> SHADER_READ, asi que el compute
        // puede leerla. La barrera que importa aca es la de la SALIDA: lo que este compute escriba
        // tiene que ser visible a la lectura de la CPU (que es un memcpy del buffer mapeado).
        try (MemoryStack stack = stackPush()) {
            pipeline.bind(cb);
            pipeline.bindResources(cb,
                    new ComputePipeline.StorageImageResource(OrganelliumField.image().getImageView()),
                    new ComputePipeline.BufferResource(result.getId(), 0, VK_WHOLE_SIZE));
            pipeline.dispatch(cb, groups, 1, 1);

            VkBufferMemoryBarrier.Buffer outBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            outBarrier.get(0).sType$Default();
            outBarrier.get(0).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            outBarrier.get(0).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            outBarrier.get(0).buffer(result.getId());
            outBarrier.get(0).offset(0L);
            outBarrier.get(0).size(VK_WHOLE_SIZE);
            outBarrier.get(0).srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
            outBarrier.get(0).dstAccessMask(VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, outBarrier, null);
        }

        framesToReadback = Math.max(1, Renderer.getFramesNum());
        // La referencia se toma ACA: el emisor es fijo en C1, pero el dia que se mueva, comparar
        // contra la de "ahora" daria un desajuste FALSO con el transporte perfecto.
        expected = OrganelliumField.referenceChecksum();
        // Y el ESTADO tambien se toma ACA. Loguearlo en el readback muestra el staging 3 frames
        // despues, que es OTRO estado: asi fue como el log tapo un gate vacio.
        dispatchStats = OrganelliumField.stats();
    }

    private static void readback() {
        result.readInto(readback, resultBytes);
        readback.rewind();
        // La suma de los parciales tambien en 32 bits: el shader escribe un `uint` por grupo (con
        // vuelta) y sumarlos en 64 daria otro numero. Misma aritmetica en los DOS lados o no es una
        // comparacion (leccion #3 de L1).
        int gpuSum32 = 0;
        long gpuBits = 0L;
        long gpuNonZero = 0L;
        int groups = resultBytes / (VALUES_PER_GROUP * Integer.BYTES);
        for (int i = 0; i < groups; i++) {
            gpuSum32 += readback.getInt();
            gpuBits += Integer.toUnsignedLong(readback.getInt());
            gpuNonZero += Integer.toUnsignedLong(readback.getInt());
        }
        long gpuSum = Integer.toUnsignedLong(gpuSum32);
        long[] cpu = expected != null ? expected : OrganelliumField.referenceChecksum();
        // [DELTA] (2026-11-17, noche 8) **EL GATE VACUO SE LLAMA POR SU NOMBRE.**
        //
        // `nonZero == 0` en la referencia significa que NINGUNA muestra de la caja tiene un emisor
        // dentro de su alcance: comparar eso con la GPU es cero contra cero y, hiciera lo que hiciera
        // el transporte, saldria "OK". Ese OK se cito como prueba. Ahora se cuenta aparte y se dice.
        if (cpu[2] == 0L) {
            vacuas++;
            if (vacuas == 1 || vacuas % 600 == 0) {
                Initializer.LOGGER.warn("[FieldProbe] VACUO: la caja no tiene ningun emisor al alcance"
                        + " de ninguna muestra => cero contra cero NO verifica el transporte"
                        + " ({} veces). Emisores en la caja: {}", vacuas,
                        SectionEmitters.totalInBox());
            }
            return;
        }
        probes++;
        if (cpu[0] != gpuSum || cpu[1] != gpuBits || cpu[2] != gpuNonZero) {
            mismatches++;
            if (mismatches == 1 || mismatches % 600 == 0) {
                Initializer.LOGGER.warn("[FieldProbe] DESAJUSTE gpu=(sum={}, bits={}, nonZero={}) "
                                + "cpu=(sum={}, bits={}, nonZero={}) -- el campo NO tiene los valores "
                                + "que dice la referencia",
                        gpuSum, gpuBits, gpuNonZero, cpu[0], cpu[1], cpu[2]);
            }
        } else if (probes == 1 || probes % 600 == 0) {
            Initializer.LOGGER.info("[FieldProbe] OK: la GPU horneo el campo y coincide con la CPU. "
                            + "sum={} bits={} texelesNoCero={} sondas={} {}",
                    gpuSum, gpuBits, gpuNonZero, probes,
                    dispatchStats != null ? dispatchStats : OrganelliumField.stats());
        }
    }

    public static String stats() {
        return "sonda campo: disparos=" + probes + " desajustes=" + mismatches
                + " vacuas=" + vacuas
                + " framesParaLeer=" + framesToReadback + " pipeline=" + (pipeline != null);
    }
}
