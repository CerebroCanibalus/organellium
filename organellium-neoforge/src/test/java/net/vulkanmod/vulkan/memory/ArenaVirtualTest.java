// [DELTA] TAMIZ ARENA (2026-12-26) - Module: neoforge
package net.vulkanmod.vulkan.memory;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Contrato de {@link SparseBuffer#virtualDeseado}: tope virtual de un buffer disperso.
 *
 * <p>El caso que importa: los buffers compartidos del terreno nacen chicos (SOLID 8 MB,
 * CUTOUT_MIPPED 32 MB) y con `inicial*8` se quedaban en 64/256 MB; a vista 12 CUTOUT_MIPPED pedia
 * 304 MB, `asegurarBytes` lanzaba, `MesherGpu` se DESACTIVABA y las secciones volvian a CPU.
 * Por eso `DrawBuffers` pide min 1024 MB virtual (virtual no ata memoria). (o_-)</p>
 */
class ArenaVirtualTest {

    private static final long MB = 1024L * 1024L;
    /** maxStorageBufferRange de la GTX 1060: uint32 con signo -1 = 4294967295. (o_o) */
    private static final long MAX_RANGO_4G = 4294967295L;

    @ParameterizedTest(name = "inicial={0}MB min={1}MB => {2}MB")
    @CsvSource({
            "32, 1024, 1024",   // CUTOUT_MIPPED compartido: antes 256 MB -> fallaba a vista 12
            "8, 1024, 1024",    // SOLID/CUTOUT/TRANSLUCENT compartidos
            "2, 1024, 1024",    // SHARED_INDEX (con STORAGE)
            "0, 0, 64",         // indice local (256 KB): minimo de siempre
            "16, 0, 128",       // 16*8 = 128 MB, por debajo del tope
            "192, 0, 1024",     // MERMA: 192*8 = 1536 -> tope 1024
            "256, 0, 1024"      // 256*8 = 2048 -> tope 1024
    })
    void topeVirtual(long inicialMb, long minMb, long esperadoMb) {
        assertEquals(esperadoMb * MB,
                SparseBuffer.virtualDeseado((int) (inicialMb * MB), minMb * MB, MAX_RANGO_4G));
    }

    @ParameterizedTest(name = "storage capeado a {0} B => {1} MB")
    @CsvSource({
            "268435456, 256",   // maxStorageBufferRange 256 MB manda sobre el minimo pedido
            "134217728, 128"
    })
    void storageCapeaElMinimo(long maxRango, long esperadoMb) {
        assertEquals(esperadoMb * MB,
                SparseBuffer.virtualDeseado((int) (32 * MB), 1024 * MB, maxRango));
    }
}
