// [DELTA] MEMORIA (2026-12-10) - LOS SUMIDEROS DEL CLIENTE: VRAM DEL VENDOR Y ATLAS DE LUMINA.
//
// POR QUE EN EL CLIENTE Y NO EN EL NUCLEO: el medidor (`memoria/MedidorMemoria`) tiene que poder
// correr en el servidor dedicado, que no tiene Vulkan ni `MemoryManager`. Aqui se enchufan las
// lecturas que solo existen con device: se registran UNA vez, al arrancar el renderer, y desde
// entonces el medidor las lee como cualquier otro gauge. Un sumidero que revienta devuelve -1 y el
// informe lo escribe `?`: nunca tumba el juego. (o_-)
//
// ASCII puro.
package team.visceral.organellium.render;

import net.vulkanmod.vulkan.memory.MemoryManager;

import team.visceral.organellium.memoria.Dominio;
import team.visceral.organellium.memoria.MedidorMemoria;
import team.visceral.organellium.memoria.RegistroMemoria;
import team.visceral.organellium.memoria.TipoMemoria;
import team.visceral.organellium.render.lighting.OrganelliumField;

/**
 * [DELTA] MEMORIA (2026-12-10) Enchufa al medidor lo que solo existe en el cliente. (o_-)
 */
public final class MemoriaGpu {

    private MemoriaGpu() {
    }

    /**
     * Se llama UNA vez, despues de crear el renderer Vulkan. Registrar dos veces duplicaria los
     * sumideros en el informe, asi que el caller garantiza la unicidad (onModSetup corre una vez).
     */
    public static void registrar() {
        MedidorMemoria.registrarGpu(
                // Los buffers Y las imagenes: el contador del vendor solo ve los buffers (x_x)
                () -> MemoryManager.getAllocatedDeviceMemoryBytes()
                        + MemoryManager.getAllocatedImageMemoryBytes(),
                MemoryManager::getAllocatedNativeMemoryBytes,
                MemoryManager::vmaUsoBytes,
                MemoryManager::vmaPresupuestoBytes);

        RegistroMemoria.registrar("lumina.campo", TipoMemoria.GPU, Dominio.LUMINA,
                OrganelliumField::bytesGpuCampo);
        RegistroMemoria.registrar("lumina.sombra", TipoMemoria.GPU, Dominio.LUMINA,
                OrganelliumField::bytesGpuSombra);
        RegistroMemoria.registrar("lumina.heap", TipoMemoria.NONHEAP, Dominio.LUMINA,
                OrganelliumField::bytesHeap);

        net.vulkanmod.Initializer.LOGGER.info(
                "[ram] medidor enganchado: gpu del vendor + {} sumideros de LUMINA", 3);
    }
}
