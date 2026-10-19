// [DELTA] L1 (2026-10-19): readInto(...) -- lectura CPU de un buffer, para poder VERIFICAR que la GPU
// leyo lo que se subio. Sin esto, "el buffer existe" y "el buffer tiene los datos correctos" se ven
// igual en el log. (^_^)
package net.vulkanmod.vulkan.memory;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

public class StorageBuffer extends Buffer {

    public StorageBuffer(int size, MemoryType type) {
        super(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, type);
        this.createBuffer(size);
    }

    public void recordCopyCmd(ByteBuffer byteBuffer) {
        int size = byteBuffer.remaining();

        if (size > this.bufferSize - this.usedBytes) {
            resizeBuffer(this.usedBytes + size);
        }

        this.type.copyToBuffer(this, size, byteBuffer);

        offset = usedBytes;
        usedBytes += size;
    }

    /**
     * [DELTA] L1 (2026-10-19): copia el contenido del buffer a {@code dst} (lectura CPU).
     *
     * <p>Se apoya en {@code MemoryType.copyFromBuffer}, que existe desde siempre pero era
     * package-private: esta clase esta en el MISMO paquete, asi que lo expone sin tocar el vendor mas
     * que con este metodo. Solo tiene sentido en memorias mapeables (HOST_MEM).
     *
     * <p>Es lo que permite VERIFICAR que la GPU leyo: sin lectura no hay comparacion, y sin
     * comparacion "llego" y "no llego" se ven igual.
     */
    public void readInto(ByteBuffer dst, int bytes) {
        this.type.copyFromBuffer(this, bytes, dst);
    }

    private void resizeBuffer(int minSize) {
        MemoryManager.getInstance().addToFreeable(this);
        int newSize = Math.max(minSize, this.bufferSize + (this.bufferSize >> 1));
        this.createBuffer(newSize);
        this.usedBytes = 0;
    }
}
