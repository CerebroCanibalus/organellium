// [DELTA] Organellium (2026-11-01) EL SISTEMA DE PROFUNDIDAD: el depth es un SISTEMA (con un
// dueno y una REGLA), no un campo suelto del framebuffer.
//
// POR QUE (el General, 01-11): "toca hacer que el depth sea su propio sistema del cual tragan el
// MSAA, el fog y demas sistemas, eso es mas correcto y ademas sirve para optimizar mejor el
// calculo de profundidad".
//
// EL PROBLEMA QUE RESUELVE (MEDIDO 01-11, el bug del General: "el fog no se aplica igual a los
// bloques que al resto del rendering"): con MSAA, el resolve del depth lo hace VULKAN con
// VK_RESOLVE_MODE_AVERAGE_BIT => la profundidad publicada es el PROMEDIO de 8 muestras => en un
// pixel donde el bloque ocupa 1 de 8, la profundidad vale ~7/8 de fondo => la niebla cree que ese
// pixel esta en la lejania => LA NIEBLA NO LLEGA A LOS BLOQUES (si a las nubes, que ya estan
// lejos). O sea: el depth no era "un dato", era "el promedio de un dato" y cada consumidor
// heredaba ese promedio sin saberlo. Peor: cada consumidor hacia su propia copia (la niebla se
// copiaba la profundidad; el AA se copiaba la suya) => N copias de la misma cosa.
//
// EL CONTRATO:
//   - el MUNDO escribe en `multisample()` (la imagen Nx) cuando hay MSAA, o en `publicada()` si no;
//   - el SISTEMA publica UNA profundidad (la 1x) y TODOS los consumidores la leen de aqui;
//   - el SISTEMA sabe la REGLA con la que se publico (`exacta()`) y la DICE en el log: con una
//     muestra por pixel la profundidad es exacta; con MSAA el promedio de Vulkan NO lo es.
//
// LO QUE NO SE HACE TODAVIA (v2, docs/plans/profundidad.md): el resolve EXACTO propio (min sobre
// las muestras, con un pase nuestro) en vez del promedio de Vulkan. Con el MSAA fuera de los
// tests (AA medio = FXAA) el problema no aparece, pero el sistema queda con UN dueno para
// optimizarlo: la profundidad a media resolucion para la niebla, la piramide min/max para el
// culling, y el resolve del color sin tocar el del depth. (o_o)

package net.vulkanmod.vulkan.depth;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;

/**
 * [DELTA] Organellium (2026-11-01) El dueno de la profundidad de UN framebuffer.
 *
 * <p>El framebuffer NO tiene campos de profundidad: las tiene ESTE sistema, que las crea, las
 * publica y sabe con que regla se publicaron. Los consumidores (la niebla, el AA, el Hi-Z)
 * piden la profundidad aqui; nadie la copia por su cuenta.</p>
 */
public final class SistemaProfundidad {

    /** El framebuffer dueno (para el log y para el resize). */
    private final Framebuffer framebuffer;

    /**
     * [DELTA] La profundidad PUBLICADA (una muestra por pixel): la que leen TODOS los
     * consumidores. Sin MSAA es la que escribe el mundo (cero copias); con MSAA es el resolve.
     */
    private VulkanImage publicada;

    /** [DELTA] La profundidad MULTISAMPLE (Nx): la que escribe el mundo cuando hay MSAA. */
    private VulkanImage multisample;

    /** [DELTA] Las muestras del mundo (1 = sin MSAA). */
    private int muestras = 1;

    /** [DELTA] La regla se dice UNA vez (no cada frame). */
    private boolean logueado;

    public SistemaProfundidad(Framebuffer framebuffer) {
        this.framebuffer = framebuffer;
    }

    // ------------------------------------------------------------------ CREACION (el dueno)

    /**
     * [DELTA] Crea la profundidad PUBLICADA (la 1x). La crea el sistema, no el framebuffer:
     * la imagen es del sistema (el framebuffer solo la pide).
     */
    public void crearPublicada(int formato, int ancho, int alto, boolean filtroLineal) {
        this.publicada = VulkanImage.createDepthImage(formato, ancho, alto,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                filtroLineal, true);
        this.muestras = 1;
        this.logueado = false;
    }

    /**
     * [DELTA] Crea la profundidad MULTISAMPLE (la Nx). OJO: la regla de publicacion con MSAA es
     * el PROMEDIO de Vulkan (no exacta) => el sistema lo dice en el log.
     */
    public void crearMultisample(int formato, int ancho, int alto, int muestras,
                                 int uso, boolean clamp, boolean filtroLineal) {
        this.muestras = Math.max(1, muestras);
        if (this.muestras <= 1) {
            this.multisample = null;
            return;
        }
        this.multisample = VulkanImage.createDepthImage(formato, ancho, alto, uso,
                this.muestras, filtroLineal, clamp);
        this.logueado = false;
    }

    /** [DELTA] Adopta una profundidad ya creada (el camino del builder: el swapchain). */
    public void adoptarPublicada(VulkanImage imagen) {
        this.publicada = imagen;
        this.logueado = false;
    }

    // ------------------------------------------------------------------ PUBLICACION

    /** [DELTA] La profundidad que leen los consumidores (la 1x). */
    public VulkanImage publicada() {
        return this.publicada;
    }

    /** [DELTA] La profundidad que escribe el mundo con MSAA (la Nx; null sin MSAA). */
    public VulkanImage multisample() {
        return this.multisample;
    }

    /** [DELTA] Las muestras del mundo (1 = sin MSAA). */
    public int muestras() {
        return this.muestras;
    }

    /**
     * [DELTA] ¿La profundidad publicada es EXACTA (una muestra por pixel)?
     *
     * <p>Con MSAA el resolve de Vulkan es el PROMEDIO =&gt; NO es exacta (y la niebla con ella
     * tampoco: el bug del 01-11). Sin MSAA si lo es.</p>
     */
    public boolean exacta() {
        return this.muestras <= 1;
    }

    /**
     * [DELTA] La REGLA con la que se publico, en texto (para el log y para los avisos).
     */
    public String regla() {
        return exacta()
                ? "exacta (1 muestra/pixel)"
                : "PROMEDIO de Vulkan (VK_RESOLVE_MODE_AVERAGE, " + muestras + " muestras) - NO exacta";
    }

    /**
     * [DELTA] Dice la regla UNA vez por framebuffer (si no, cada frame seria ruido).
     */
    public void loguearRegla() {
        if (this.logueado) {
            return;
        }
        this.logueado = true;
        Initializer.LOGGER.info("[profundidad] publicada={} muestras={} regla={}",
                this.publicada != null ? this.publicada.width + "x" + this.publicada.height : "null",
                this.muestras, regla());
    }

    // ------------------------------------------------------------------ TRANSICIONES

    /**
     * [DELTA] Deja la profundidad PUBLICA en SHADER_READ_ONLY_OPTIMAL (la que quieren los
     * consumidores que la samplean en sitio: la niebla del escalon 1b).
     */
    public void prepararLectura(VkCommandBuffer commandBuffer, MemoryStack stack) {
        if (this.publicada == null) {
            return;
        }
        this.publicada.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }

    /**
     * [DELTA] Devuelve la profundidad PUBLICA al layout de escritura (el resolve del MSAA
     * escribe ahi y el mundo la vuelve a usar).
     */
    public void prepararEscritura(VkCommandBuffer commandBuffer, MemoryStack stack) {
        if (this.publicada == null) {
            return;
        }
        this.publicada.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
    }

    // ------------------------------------------------------------------ VIDA

    /** [DELTA] Libera la profundidad publicada (el resize del framebuffer). */
    public void liberarPublicada() {
        if (this.publicada != null) {
            this.publicada.free();
            this.publicada = null;
        }
        this.logueado = false;
    }

    /** [DELTA] Libera la profundidad multisample (el cambio de nivel de AA). */
    public void liberarMultisample() {
        if (this.multisample != null) {
            this.multisample.free();
            this.multisample = null;
        }
        this.muestras = 1;
        this.logueado = false;
    }
}
