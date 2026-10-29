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
        this.sectionTable = new SectionTable(origin.x >> 4, origin.z >> 4, sectionsY, minHeight >> 4,
                net.vulkanmod.render.vertex.TerrainRenderType.VALUES.length);
    }

    public void updateFrustum(VFrustum frustum) {
        //TODO: maybe move to an aux class
        int frustumResult = frustum.cubeInFrustum(this.position.x(), this.position.y(), this.position.z(),
                this.position.x() + (8 << 4) , this.position.y() + (8 << 4), this.position.z() + (8 << 4));

        //Inner cubes
        if (frustumResult == FrustumIntersection.INTERSECT) {
            int width = 8 << 4;
            int l = width >> 1;

            for(int x1 = 0; x1 < 2; x1++) {
                float xMin = this.position.x() + (x1 * l);
                float xMax = xMin + l;
                for(int y1 = 0; y1 < 2; y1++) {
                    float yMin = this.position.y() + (y1 * l);
                    float yMax = yMin + l;
                    for (int z1 = 0; z1 < 2; z1++) {
                        float zMin = this.position.z() + (z1 * l);
                        float zMax = zMin + l;

                        frustumResult = frustum.cubeInFrustum(xMin, yMin, zMin,
                                xMax , yMax, zMax);

                        int beginIdx = (x1 << 5) + (y1 << 4) + (z1 << 3);
                        if (frustumResult == FrustumIntersection.INTERSECT) {
                            int l2 = width >> 2;
                            for (int x2 = 0; x2 < 2; x2++) {
                                float xMin2 = xMin + x2 * l2;
                                float xMax2 = xMin2 + l2;
                                for (int y2 = 0; y2 < 2; y2++) {
                                    float yMin2 = yMin + y2 * l2;
                                    float yMax2 = yMin2 + l2;
                                    for (int z2 = 0; z2 < 2; z2++) {
                                        float zMin2 = zMin + z2 * l2;
                                        float zMax2 = zMin2 + l2;

                                        frustumResult = frustum.cubeInFrustum(xMin2, yMin2, zMin2,
                                                xMax2, yMax2, zMax2);

                                        int idx = beginIdx + (x2 << 2) + (y2 << 1) + z2;

                                        this.frustumBuffer[idx] = (byte) frustumResult;
                                    }

                                }
                            }
                        }
                        else {
                            int end = beginIdx + 8;

                            for(int i = beginIdx; i < end; ++i) {
                                this.frustumBuffer[i] = (byte) frustumResult;
                            }
                        }

                    }
                }
            }
        } else {
            Arrays.fill(frustumBuffer, (byte) frustumResult);
        }

    }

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
