package net.vulkanmod.render.chunk;

import net.minecraft.core.BlockPos;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.buffer.SectionTable;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.render.chunk.TableSsb;

import java.nio.ByteBuffer;
import net.vulkanmod.render.chunk.frustum.VFrustum;
import net.vulkanmod.render.chunk.util.StaticQueue;
import org.joml.FrustumIntersection;
import org.joml.Vector3i;

import java.util.Arrays;

public class ChunkArea {
    public final int index;
    final Vector3i position;
    final byte[] frustumBuffer = new byte[64];
    int sectionsContained = 0;

    DrawBuffers drawBuffers;

    public boolean fadePending;

    // [DELTA] LUMINA PERF (2026-12-21): instante del ultimo fade arrancado en esta area. El pase de
    // fade solo se graba para areas con algun fade vivo (evita 20 dispatches vacios por frame).
    // Se escribe en `RenderSection.markFadeStart` (hilo de render). (o_-)
    private long ultimoFadeNanos = System.nanoTime() - RenderSection.FADE_DURATION_NANOS;

    public void markFade(long now) {
        this.ultimoFadeNanos = now;
    }

    /** true si alguna seccion de esta area empezo a desvanecerse hace menos de la duracion del fade. (o_-) */
    public boolean tieneFade(long now) {
        return now - this.ultimoFadeNanos < RenderSection.FADE_DURATION_NANOS;
    }

    //Help JIT optimisations by hardcoding the queue size to the max possible ChunkArea limit
    public final StaticQueue<RenderSection> sectionQueue = new StaticQueue<>(512);

    // [DELTA] (2026-10-29) F3/F4: la tabla de secciones del area. Un bloque contiguo de 32 B por
    // (seccion x tipo) que es lo que la GPU leera para dibujar sin que la CPU escriba por frame.
    // El slot es funcion pura de la posicion, asi que no hay asignador. (^-^)
    private final SectionTable sectionTable;

    // [DELTA] (2026-10-29) F4: la tabla, en VRAM. Se asigna SOLO si alguien la pide: hoy nadie, y
    // por eso hoy no cuesta ni un byte. (o_o)
    private StorageBuffer sectionTableBuffer;
    private int sectionTableUploads;

    /**
     * [DELTA] (2026-10-29) Slot de una seccion en la tabla de ESTA area. Las coordenadas se hacen
     * relativas al origen ACTUAL (`position` cambia cuando la camara reposiciona el area), que es lo
     * que el gametest cazo: con el origen del constructor, secciones reales se quedaban sin slot. (o_o)
     */
    public int slotOf(int sectionX, int sectionY, int sectionZ) {
        return this.sectionTable.slotOfRelative(
                sectionX - (this.position.x >> 4),
                sectionY - (this.position.y >> 4),
                sectionZ - (this.position.z >> 4));
    }
    public SectionTable sectionTable() {
        return this.sectionTable;
    }

    public ChunkArea(int i, Vector3i origin, int minHeight, int sectionsY) {
        this.index = i;
        this.position = origin;
        this.drawBuffers = new DrawBuffers(i, origin, minHeight);
        // [DELTA] (2026-10-29) F4-B: el dibujo necesita SU tabla, y la tabla es del area. (o_o)
        this.drawBuffers.setChunkArea(this);
        // [DELTA] LUMINA PERF (2026-12-21): un area son 8x8x8 SECCIONES. La tabla pedia `sectionsY`
        // (24, el alto del MUNDO) y 2/3 de sus slots quedaban muertos: el slot valido siempre tiene
        // relY 0..7 (getChunkArea asigna por AreaY=(y-minHeight)>>7). Con 8 la tabla pasa de 1536 a
        // 512 slots (80 KB/area) => la tabla global de la fase G1-bis cabe 3x mejor. (o_-)
        this.sectionTable = new SectionTable(origin.x >> 4, origin.z >> 4,
                1 << ChunkAreaManager.AREA_SH_Y, minHeight >> 4,
                net.vulkanmod.render.vertex.TerrainRenderType.VALUES.length);
    }

    // [DELTA] CULLING 2.0 F1 (2026-12-20): `updateFrustum` duplicado de FrustumOctree BORRADO (T14). (o_-)

    public byte getFrustumIndex(BlockPos pos) {
        return getFrustumIndex(pos.getX(), pos.getY(), pos.getZ());
    }

    public byte getFrustumIndex(int x, int y, int z) {
        int dx = x - this.position.x;
        int dy = y - this.position.y;
        int dz = z - this.position.z;

        int i = ((dx >> 1) & 0b100_000)
                + ((dy >> 2) & 0b10_000)
                + ((dz >> 3) & 0b1_000);

        int xSub = (dx >> 3) & 0b100;
        int ySub = (dy >> 4) & 0b10;
        int zSub = (dz >> 5) & 0b1;

        return (byte) (i + xSub + ySub + zSub);
    }

    public byte inFrustum(byte i) {
        return this.frustumBuffer[i];
    }

    public byte[] getFrustumBuffer() {
        return this.frustumBuffer;
    }

    // [DELTA] (2026-10-29) La tabla es off-heap: hay que devolverla junto con los buffers. (o_o)
    public void releaseTable() {
        this.sectionTable.free();

        if (this.sectionTableBuffer != null) {
            this.sectionTableBuffer.freeBuffer();
            this.sectionTableBuffer = null;
        }
    }

    /**
     * [DELTA] (2026-10-29) Pide la tabla EN VRAM (y la sube). Se llama desde quien va a LEERLA: el
     * cull de computo de F4. La asignacion es perezosa a proposito — sin consumidor no se reserva
     * nada, asi que la bandera apagada cuesta exactamente cero. (o_o)
     */
    public StorageBuffer sectionTableGpu() {
        if (this.sectionTableBuffer == null) {
            this.sectionTableBuffer = new StorageBuffer(this.sectionTable.bytes(), MemoryTypes.HOST_MEM);
        }

        uploadSectionTable();

        return this.sectionTableBuffer;
    }

    /** Sube la tabla si cambio. SIN SSBO pedido es un no-op: no asigna. (o_o) */
    public boolean uploadSectionTable() {
        if (this.sectionTableBuffer == null || !this.sectionTable.isDirty()) {
            return false;
        }

        int bytes = this.sectionTable.bytes();

        this.sectionTableBuffer.writeAt0(this.sectionTable.pointer(), bytes);
        this.sectionTable.clearDirty();
        this.sectionTableUploads++;

        TableSsb.recordUpload(bytes);

        if (TableSsb.shouldVerify()) {
            this.verifySectionTableGpu(bytes);
        }

        return true;
    }

    /**
     * [DELTA] (2026-10-29) LECTURA DE VUELTA: se relee lo que se acaba de escribir y se compara byte
     * a byte con la tabla de RAM. Es lo unico que distingue "el buffer existe" de "el buffer tiene
     * los datos", y es la clase de fallo que en este proyecto ya costo un mundo entero (una seccion
     * escribiendo el registro de otra). (x_x)
     */
    private void verifySectionTableGpu(int bytes) {
        ByteBuffer back = MemoryUtil.memAlloc(bytes);

        try {
            this.sectionTableBuffer.readInto(back, bytes);
            ByteBuffer cpu = MemoryUtil.memByteBuffer(this.sectionTable.pointer(), bytes);

            for (int i = 0; i < bytes; i++) {
                if (back.get(i) != cpu.get(i)) {
                    TableSsb.recordMismatch(i, bytes);

                    return;
                }
            }

            TableSsb.recordVerified(bytes);
        } finally {
            MemoryUtil.memFree(back);
        }
    }

    public DrawBuffers getDrawBuffers() {
        return this.drawBuffers;
    }

    public void resetQueue() {
        this.sectionQueue.clear();
    }

    public void setPosition(int x, int y, int z) {
        this.position.set(x, y, z);
    }

    public Vector3i getPosition() {
        return this.position;
    }

    public void addSection() {
        this.sectionsContained++;
    }

    public void removeSection() {
        this.sectionsContained--;

        if (this.sectionsContained == 0) {
            this.releaseBuffers();
        }
    }

    public void releaseBuffers() {
        this.drawBuffers.releaseBuffers();
    }
}
