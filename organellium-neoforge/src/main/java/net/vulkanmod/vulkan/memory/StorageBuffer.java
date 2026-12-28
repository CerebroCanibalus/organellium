// [DELTA] L1 (2026-10-19): readInto(...) -- lectura CPU de un buffer, para poder VERIFICAR que la GPU
// leyo lo que se subio. Sin esto, "el buffer existe" y "el buffer tiene los datos correctos" se ven
// igual en el log. (^_^)
package net.vulkanmod.vulkan.memory;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

public class StorageBuffer extends Buffer {

    public StorageBuffer(int size, MemoryType type) {
        super(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, type);
        this.createBuffer(size);
    }

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): un storage que tambien se copia por la GPU
     * (`vkCmdCopyBuffer` exige TRANSFER_SRC/TRANSFER_DST y `vkCmdFillBuffer` exige TRANSFER_DST).
     * Sin esas banderas las copias son uso invalido del buffer. (x_x)
     */
    public StorageBuffer(int size, MemoryType type, int extraUsage) {
        super(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | extraUsage, type);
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

    /**
     * [DELTA] (2026-10-31): VISTA del buffer mapeado, para leer lo que escribio la GPU.
     *
     * <p>{@code readInto} no sirve para eso: {@code MemoryType.copyFromBuffer} copia en el sentido
     * contrario (del ByteBuffer AL buffer), asi que el nombre enganya y la lectura sale con los
     * datos de antes. Aqui se devuelve la memoria mapeada tal cual y el llamante la lee en el sitio.
     * Solo tiene sentido en memorias mapeables ({@code HOST_MEM}). (o_O)</p>
     *
     * <p>OJO: llamar {@code asFloatBuffer()} dos veces sobre esto da DOS buffers distintos (y el
     * segundo no ve lo que se escribio en el primero): la vista se guarda UNA vez. (x_x)</p>
     */
    public ByteBuffer view() {
        return this.data.getByteBuffer(0, this.bufferSize);
    }

    /**
     * [DELTA] (2026-10-29) Escritura EN EL SITIO (offset 0) que NO avanza {@code usedBytes}.
     *
     * <p>{@code recordCopyCmd} es un APPEND: sirve para listas que se construyen por frame y se
     * vacian con {@code reset()}. La tabla de un area es lo contrario — estado persistente que se
     * reescribe entero cuando cambia — y con append la memoria del buffer creceria sin fin (una
     * reserva nueva por cada cambio de registro). Aqui se reescribe el mismo sitio las veces que
     * haga falta. (o_o)</p>
     */
    public void writeAt0(long srcAddress, int bytes) {
        if (bytes > this.bufferSize) {
            throw new IllegalArgumentException(
                    "writeAt0: " + bytes + " B no caben en " + this.bufferSize + " B");
        }

        // Copia directa puntero -> memoria mapeada: el origen (la SectionTable) ya vive off-heap,
        // asi que no hace falta pasar por un ByteBuffer intermedio ni reservar nada. (o_o)
        ByteBuffer dst = this.data.getByteBuffer(0, this.bufferSize);
        MemoryUtil.memCopy(srcAddress, MemoryUtil.memAddress(dst), bytes);
        this.usedBytes = bytes;
    }

    /**
     * [DELTA] (2026-10-29) RESERVA un trozo que va a escribir la GPU, sin subir nada.
     *
     * <p>{@code recordCopyCmd} sirve para datos que vienen de la CPU. La lista de comandos del cull de
     * F4-B la escribe el compute, asi que la CPU solo necesita APARTAR el hueco y quedarse con su
     * offset. Devuelve -1 si no cabe (nunca se redimensiona a media lista: las regiones ya reservadas
     * en el frame apuntarian a un buffer liberado). (o_o)</p>
     */
    public long reserve(int bytes) {
        if (bytes <= 0 || this.usedBytes + bytes > this.bufferSize) {
            return -1L;
        }

        long reserved = this.usedBytes;
        this.usedBytes += bytes;

        return reserved;
    }

    /**
     * [DELTA] (2026-10-29) Escribe un int en un offset del buffer mapeado.
     *
     * <p>Hace falta para los CONTADORES del cull de F4-B: el contador tiene que empezar en cero en cada
     * uso, y ponerlo desde la CPU evita un {@code vkCmdFillBuffer} (que exige {@code TRANSFER_DST}, una
     * capacidad que un buffer de storage no siempre pide). El llamante tiene que emitir la barrera
     * HOST_WRITE -&gt; SHADER, que es lo que hace visible la escritura a la GPU. (o_o)</p>
     */
    public void putInt(int offset, int value) {
        if (offset < 0 || offset + 4 > this.bufferSize) {
            throw new IllegalArgumentException(
                    "putInt: offset " + offset + " fuera de " + this.bufferSize + " B");
        }

        MemoryUtil.memPutInt(MemoryUtil.memAddress(this.data.getByteBuffer(0, this.bufferSize)) + offset, value);
    }

    /**
     * [DELTA] (2026-10-29) Pone a cero una region del buffer mapeado.
     *
     * <p>Red de seguridad del cull de F4-B: la lista de comandos la escribe la GPU. Si el contador
     * dijera mas de lo que el kernel llego a escribir, un comando viejo con un {@code indexCount}
     * basura se dibujaria y eso es una lectura fuera de rango en el vertex/index buffer, o sea un
     * cuelgue de GPU. Con la region a cero, un comando "de mas" no dibuja nada. (x_x)</p>
     */
    public void memSet0(long offset, int bytes) {
        if (offset < 0 || offset + bytes > this.bufferSize) {
            throw new IllegalArgumentException(
                    "memSet0: " + bytes + " B en " + offset + " no caben en " + this.bufferSize);
        }

        MemoryUtil.memSet(MemoryUtil.memAddress(this.data.getByteBuffer(0, this.bufferSize)) + offset, 0, bytes);
    }

    private void resizeBuffer(int minSize) {
        MemoryManager.getInstance().addToFreeable(this);
        int newSize = Math.max(minSize, this.bufferSize + (this.bufferSize >> 1));
        this.createBuffer(newSize);
        this.usedBytes = 0;
    }
}
