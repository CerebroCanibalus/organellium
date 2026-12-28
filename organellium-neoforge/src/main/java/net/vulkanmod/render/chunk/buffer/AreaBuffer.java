package net.vulkanmod.render.chunk.buffer;

import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.util.Util;
import net.vulkanmod.vulkan.memory.*;
import org.apache.logging.log4j.Logger;

import java.nio.ByteBuffer;

public class AreaBuffer {
    private static final boolean DEBUG = false;

    // [DELTA] (2026-10-29) Sonda de C (asignador): reallocaciones y bytes copiados por hacerlo.
    private static final java.util.concurrent.atomic.LongAdder REALLOCATIONS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder REALLOC_BYTES =
            new java.util.concurrent.atomic.LongAdder();
    private static volatile long REALLOC_MAX;
    private static final Logger LOGGER = Initializer.LOGGER;

    /** Consumo del instrumento: reallocaciones desde la ultima lectura. (o_o) */
    public static long drainReallocations() {
        return REALLOCATIONS.sumThenReset();
    }

    public static long drainReallocBytes() {
        return REALLOC_BYTES.sumThenReset();
    }

    public static long peakReallocBytes() {
        return REALLOC_MAX;
    }

    private static final MemoryType MEMORY_TYPE = MemoryTypes.GPU_MEM;

    private final int usage;
    private final int elementSize;

    /** [DELTA] (2026-10-29) G3: uso EXTRA del VkBuffer (0 = el de siempre). Se guarda porque la
     * reallocacion crea un buffer nuevo y tiene que nacer con la misma bandera. (o_o) */
    private final int extraUsage;

    private final Int2ReferenceOpenHashMap<Segment> usedSegments = new Int2ReferenceOpenHashMap<>();

    Segment first, last;

    private Buffer buffer;

    // [DELTA] TAMIZ T3 (2026-12-25): arena de paginas dispersas (null = VkBuffer normal). (o_-)
    private final SparseBuffer sparseBuffer;

    int size, used = 0;
    int segments = 0;

    public AreaBuffer(Usage usage, int elementCount, int elementSize) {
        this(usage, elementCount, elementSize, 0);
    }

    /**
     * [DELTA] (2026-10-29) G3: el area del translucido necesita STORAGE en su vertex buffer (de ahi
     * lee el kernel las posiciones) y en su index buffer (ahi escribe el orden). El resto de areas se
     * queda como estaba: {@code extraUsage} vale 0 y el uso declarado no cambia. OJO: la bandera
     * tambien tiene que llegar a la REALLOCACION, que crea un buffer nuevo (allocateBuffer). (x_x)
     */
    public AreaBuffer(Usage usage, int elementCount, int elementSize, int extraUsage) {
        this(usage, elementCount, elementSize, extraUsage, 0);
    }

    /**
     * [DELTA] TAMIZ ARENA (2026-12-26): `virtualMinMb` fija un minimo de capacidad virtual del
     * buffer disperso (0 = el tope de siempre). (o_-)
     */
    public AreaBuffer(Usage usage, int elementCount, int elementSize, int extraUsage,
            int virtualMinMb) {
        this.usage = usage.usage;
        this.elementSize = elementSize;
        this.extraUsage = extraUsage;

        this.size = elementCount * elementSize;
        // [DELTA] TAMIZ T3 (2026-12-25): si el driver y el flag lo permiten, el espacio virtual
        // es un VkBuffer disperso y crecer sera atar paginas de 1 MB sin copiar. (o_-)
        final int usageFlags = this.usage == Usage.VERTEX.usage
                ? org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | this.extraUsage
                : org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT | this.extraUsage;
        this.sparseBuffer = SparseBuffer.crear(this.size, usageFlags, this.extraUsage,
                (long) virtualMinMb * 1024L * 1024L);
        this.buffer = this.sparseBuffer != null ? this.sparseBuffer : this.allocateBuffer();

        Segment s = new Segment(0, this.size);

        segments++;
        last = first = s;
    }

    private Buffer allocateBuffer() {
        Buffer buffer;
        if (this.usage == Usage.VERTEX.usage) {
            buffer = new VertexBuffer(this.size, MEMORY_TYPE, this.extraUsage);
        } else {
            buffer = new IndexBuffer(this.size, MEMORY_TYPE, IndexBuffer.IndexType.SHORT, this.extraUsage);
        }
        return buffer;
    }

    public Segment upload(ByteBuffer byteBuffer, int oldOffset, DrawBuffers.DrawParameters drawParameters) {

        if (oldOffset != -1) {

            MemoryManager.getInstance().addToFreeSegment(this, oldOffset);
        }

        int size = byteBuffer.remaining();

        if (DEBUG && size % elementSize != 0)
            throw new RuntimeException("Unaligned buffer");

        Segment segment = findSegment(size);

        if (segment.size - size > 0) {
            Segment s1 = new Segment(segment.offset + size, segment.size - size);
            segments++;

            if (segment.next != null) {
                s1.bindNext(segment.next);
            } else
                this.last = s1;

            segment.bindNext(s1);

            segment.size = size;
        }

        segment.free = false;
        this.usedSegments.put(segment.offset, segment);

        segment.drawParameters = drawParameters;

        Buffer dst = this.buffer;

        // [DELTA] (2026-10-28) Cauce-V C2: con el carril de subida el memcpy lo hace un worker y
        // el ByteBuffer pasa a su poder (lo libera el). Sin bandera, camino de siempre. (^_^)
        if (UploadManager.INSTANCE.deferring()) {
            UploadManager.INSTANCE.deferUpload(dst.getId(), segment.offset, size, byteBuffer);
        } else {
            UploadManager.INSTANCE.recordUpload(dst, segment.offset, size, byteBuffer);
        }

        this.used += size;

        return segment;
    }

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): aparta un segmento del arena SIN subir nada (la
     * geometria la escribe la GPU y se copia con `vkCmdCopyBuffer` desde el buffer de salida del
     * mesher). Mismo contrato de free-list/best-fit que `upload`; el llamante fija los campos de
     * su `DrawParameters`. (o_-)
     */
    public Segment reservarSinSubir(int size, DrawBuffers.DrawParameters drawParameters) {
        if (DEBUG && size % elementSize != 0) {
            throw new RuntimeException("Unaligned buffer");
        }
        Segment segment = findSegment(size);
        if (segment.size - size > 0) {
            Segment s1 = new Segment(segment.offset + size, segment.size - size);
            segments++;
            if (segment.next != null) {
                s1.bindNext(segment.next);
            } else {
                this.last = s1;
            }
            segment.bindNext(s1);
            segment.size = size;
        }
        segment.free = false;
        this.usedSegments.put(segment.offset, segment);
        segment.drawParameters = drawParameters;
        this.used += size;
        return segment;
    }

    public Segment findSegment(int size) {
        Segment segment = null;

        Segment segment1 = this.first;
        while (segment1 != null) {
            if (segment1.isFree() && segment1.size >= size) {
                if (segment == null || segment1.size < segment.size)
                    segment = segment1;
            }

            segment1 = segment1.next;
        }

        if (segment == null || segment.size < size) {
            return this.reallocate(size);
        }

        return segment;
    }

    public Segment reallocate(int uploadSize) {
        int oldSize = this.size;

        if (this.sparseBuffer != null) {
            return this.reallocateSparse(uploadSize, oldSize);
        }

        // [DELTA] (2026-10-29) Sonda de C: cada reallocacion COPIA el buffer entero (copyBuffer mas
        // abajo), asi que su coste escala con la CAPACIDAD y no con lo editado. Antes de reescribir
        // el asignador hay que saber si esto pasa en regimen o solo al cargar. (o_O)
        REALLOCATIONS.increment();
        REALLOC_BYTES.add(oldSize);

        if (oldSize > REALLOC_MAX) {
            REALLOC_MAX = oldSize;
        }

        int minIncrement;
        if (this.usage == Usage.INDEX.usage) {
            minIncrement = Math.min(this.size, 2097152);
        } else {
            minIncrement = Math.min(this.size >> 2, 4194304);
        }
        minIncrement = Math.max(minIncrement, 65536);
        minIncrement = Util.align(minIncrement, this.elementSize);

        int increment = Math.max(minIncrement, uploadSize << 1);

        // [DELTA] (2026-10-29) F3-lite: DOBLAR en vez de crecer a tirones.
        // Medido con [arena]: el asignador reallocaba 7-14 veces por segundo y cada reallocacion
        // copia el buffer ENTERO (copyBuffer), o sea 31-46 MB/s de churn con un pico de 11,9 MB.
        // Con crecimiento geometrico la cuenta de copias pasa de lineal a logaritmica y el regimen
        // se queda en cero sin tocar el modelo de slots (que es F3 completo, campana aparte). (^-^)
        int doubled = oldSize;

        if (doubled > increment) {
            increment = doubled;
        }

        if (increment < uploadSize)
            throw new RuntimeException(String.format("Size increment %d < %d (Upload size)", increment, uploadSize));

        int newSize = oldSize + increment;

        this.size = newSize;
        Buffer dst = this.allocateBuffer();

        UploadManager.INSTANCE.copyBuffer(this.buffer, dst);

        this.buffer.freeBuffer();
        this.buffer = dst;

        if (last.isFree()) {
            last.size += increment;
        }
        else {
            int offset = last.offset + last.size;
            Segment segment = new Segment(offset, newSize - offset);
            segments++;

            last.bindNext(segment);

            last = segment;
        }

        if (DEBUG)
            checkSegments();

        return last;
    }

    /**
     * [DELTA] TAMIZ T3 (2026-12-25): crecer en la arena dispersa = atar paginas nuevas y ampliar el
     * ultimo segmento libre; NO se crea otro VkBuffer ni se copia nada (`[arena] realloc` = 0). (o_-)
     */
    private Segment reallocateSparse(int uploadSize, int oldSize) {
        int minIncrement;
        if (this.usage == Usage.INDEX.usage) {
            minIncrement = Math.min(this.size, 2097152);
        } else {
            minIncrement = Math.min(this.size >> 2, 4194304);
        }
        minIncrement = Math.max(minIncrement, 65536);
        minIncrement = Util.align(minIncrement, this.elementSize);

        int increment = Math.max(minIncrement, uploadSize << 1);
        increment = Math.max(increment, this.size >> 2);
        increment = Util.align(increment, SparseBuffer.PAGE_BYTES);
        increment = Util.align(increment, this.elementSize);
        if (increment < uploadSize) {
            throw new RuntimeException(String.format("Size increment %d < %d (Upload size)",
                    increment, uploadSize));
        }
        int newSize = oldSize + increment;
        if (newSize < oldSize) {
            throw new IllegalStateException("arena sparse: desbordo el tamano logico");
        }
        this.sparseBuffer.asegurarBytes(newSize, true);
        this.size = newSize;
        if (last.isFree()) {
            last.size += increment;
        } else {
            int offset = last.offset + last.size;
            Segment segment = new Segment(offset, newSize - offset);
            segments++;
            last.bindNext(segment);
            last = segment;
        }
        if (DEBUG) {
            checkSegments();
        }
        return last;
    }

    void moveUsedSegments(Buffer dst) {
        int srcOffset, dstOffset, uploadSize;
        int usedCount = 0;

        dstOffset = 0;
        int currOffset = dstOffset;

        Segment segment = this.first;
        Segment prevUsed = null;

        srcOffset = -1;
        uploadSize = 0;

        while (segment != null) {
            if (!segment.isFree()) {
                usedCount++;

                if (segment.offset != srcOffset + uploadSize) {

                    if (srcOffset == -1) {
                        dstOffset = 0;
                        this.first = segment;
                        segment.prev = null;
                    } else {
                        UploadManager.INSTANCE.copyBuffer(this.buffer, srcOffset, dst, dstOffset, uploadSize);

                        dstOffset += uploadSize;
                    }

                    srcOffset = segment.offset;
                    uploadSize = segment.size;

                } else {
                    uploadSize += segment.size;
                }

                this.usedSegments.remove(segment.offset);
                segment.offset = currOffset;
                currOffset += segment.size;
                updateDrawParams(segment);
                this.usedSegments.put(segment.offset, segment);

                if (prevUsed != null) {
                    prevUsed.bindNext(segment);
                }

                prevUsed = segment;
            }

            segment = segment.next;
        }

        if (uploadSize > 0) {
            UploadManager.INSTANCE.copyBuffer(this.buffer, srcOffset, dst, dstOffset, uploadSize);
        }

        if (prevUsed != null) {
            prevUsed.next = null;
            this.last = prevUsed;

            this.segments = usedCount;
        }
    }

    public void setSegmentFree(int offset) {
        Segment segment = usedSegments.remove(offset * elementSize);

        if (segment == null)
            return;

        this.used -= segment.size;

        segment.free = true;
        segment.drawParameters = null;

        Segment next = segment.next;
        if (next != null && next.isFree()) {
            mergeSegments(segment, next);
        }

        Segment prev = segment.prev;
        if (prev != null && prev.isFree()) {
            mergeSegments(prev, segment);
        }
    }

    private void mergeSegments(Segment segment, Segment next) {
        segment.size += next.size;

        if (next.next != null) {
            next.next.prev = segment;
        } else {
            this.last = segment;
        }

        segment.next = next.next;
        this.segments--;
    }

    private void updateDrawParams(Segment segment) {
        DrawBuffers.DrawParameters params = segment.drawParameters;

        int elementOffset = segment.offset / elementSize;
        if (this.usage == Usage.VERTEX.usage) {
            params.vertexOffset = elementOffset;
        } else {
            params.firstIndex = elementOffset;
        }
    }

    public long getId() {
        return this.buffer.getId();
    }

    public void freeBuffer() {
        this.buffer.freeBuffer();
    }

    public int fragmentation() {
        return (size - used) - (last.isFree() ? last.size : 0);
    }

    public void checkSegments() {
        Segment segment = first;
        Segment prev = null;
        int i = 0;
        int usedSegments = 0;

        if (segment.offset != 0)
            LOGGER.error(String.format("expected first offset 0 but got %d", segment.offset));

        while (segment != null) {
            if (i >= this.segments) {
                LOGGER.error("Count is greater than segments");
                break;
            }

            if (segment.prev != prev) {
                LOGGER.error(String.format("expected previous segment not matching (segment %d)", i));
            }

            if (!segment.isFree()) {
                usedSegments++;
            }

            if (segment.offset % elementSize != 0) {
                LOGGER.error(String.format("offset %d misaligned (segment %d)", segment.offset, i));
            }

            Segment next = segment.next;

            if (next != null) {
                int offset = segment.offset + segment.size;
                if (offset != next.offset)
                    LOGGER.error(String.format("expected offset %d but got %d (segment %d)", offset, next.offset, i));

                if (next.prev != segment)
                    LOGGER.error(String.format("segment pointer not correct (segment %d)", i));

            } else {
                if (segment != this.last)
                    LOGGER.error(String.format("segment has no next pointer and it's not last (segment %d)", i));
                else {
                    int segmentEnd = segment.offset + segment.size;
                    if (segment.offset + segment.size != this.size)
                        LOGGER.error(String.format("last segment end (%d) does not match buffer size (%d)", segmentEnd, this.size));

                    if (segment.offset != this.used)
                        LOGGER.error(String.format("last segment offset (%d) does not match buffer used size (%d)", segmentEnd, this.size));
                }

            }

            prev = segment;
            segment = next;
            i++;
        }

        if (i != this.segments)
            LOGGER.error("Count do not match segments");

        if (usedSegments != this.usedSegments.size())
            LOGGER.error("Counted used segment do not match used segments map size");
    }

    public int getSize() {
        return size;
    }

    public int getUsed() {
        return used;
    }

    public static class Segment {
        int offset, size;
        boolean free = true;
        DrawBuffers.DrawParameters drawParameters;

        Segment next, prev;

        private Segment(int offset, int size) {
            this.offset = offset;
            this.size = size;
        }

        public int getOffset() {
            return offset;
        }

        public int getSize() {
            return size;
        }

        public boolean isFree() {
            return free;
        }

        public void setFree(boolean free) {
            this.free = free;
        }

        public void bindNext(Segment s) {
            this.next = s;
            s.prev = this;
        }

    }

    public enum Usage {
        VERTEX(0),
        INDEX(1);

        final int usage;

        Usage(int i) {
            usage = i;
        }
    }

}
