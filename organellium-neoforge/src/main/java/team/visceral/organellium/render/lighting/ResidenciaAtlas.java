// [DELTA] S1 del plan `atlas-disperso.md` (2026-12-15): LA RESIDENCIA REAL DEL ATLAS.
//
// QUE HACE: traduce los reclamos logicos (ContratoPaginas) a binds de las DOS imagenes
// dispersas del campo (A = horneado, B = compuesto) y lleva el pool de paginas fisicas.
//
// POR QUE NO HACEN FALTA SEMAFOROS: los binds se envian con vkQueueBindSparse a la MISMA cola
// que dibuja ANTES de que el command buffer del frame se someta, asi que la cola los ejecuta
// antes de cualquier dispatch del frame. Una pagina que vuelve a CERO se procesa al FINAL del
// frame, y solo si no se ha vuelto a reclamar (si se reclamara, el ultimo bind seria el privado).
//
// LO QUE NO SE HACE (declarado): no se limpian las paginas privadas nuevas. El horneado
// escribe el tile ENTERO y los otros 7 tiles que comparten la pagina estan sin reclamar (su
// mascara dice "no valido": nadie los lee). Si la puerta visual ve basura, se anade la
// limpieza por copia desde la pagina cero. (o_-)
package team.visceral.organellium.render.lighting;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.texture.ImagenDispersa;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Residencia dispersa de los atlas A/B: reclamos, pool de paginas y binds.
 *
 * <p>Un solo objeto por campo; los reclamos llegan del hilo de render.</p>
 */
public final class ResidenciaAtlas {

    private final ImagenDispersa a;
    private final ImagenDispersa b;
    private final ContratoPaginas contrato;
    /** Por pagina virtual: indice de pagina fisica en A / en B (-1 = atada a la pagina cero). */
    private final int[] poolA;
    private final int[] poolB;
    /** Paginas que quedaron sin reclamante y esperan a que el frame cierre para volver a cero. */
    private final IntArrayList aCero = new IntArrayList();
    /** Paginas reclamadas en este frame: no se devuelven a cero hasta el siguiente. */
    private final boolean[] reclamadaAhora;

    private static ResidenciaAtlas actual;

    /** Bytes que el pool devolvio al driver (telemetria: el residente los descuenta solo). (o_-) */
    private long liberadoBytes;

    private ResidenciaAtlas(ImagenDispersa a, ImagenDispersa b, ContratoPaginas contrato) {
        this.a = a;
        this.b = b;
        this.contrato = contrato;
        this.poolA = new int[contrato.total()];
        this.poolB = new int[contrato.total()];
        java.util.Arrays.fill(poolA, -1);
        java.util.Arrays.fill(poolB, -1);
        this.reclamadaAhora = new boolean[contrato.total()];
    }

    /**
     * Crea la residencia si las DOS imagenes del atlas salieron dispersas, y las ata enteras a
     * la pagina cero. Devuelve null si el atlas es normal (el camino de siempre).
     */
    public static ResidenciaAtlas crear(VulkanImage a, VulkanImage b) {
        if (a == null || b == null || a.dispersa() == null || b.dispersa() == null) {
            return null;
        }
        ContratoPaginas contrato = new ContratoPaginas(OrganelliumField.SLOTS,
                OrganelliumField.TILES_PER_ROW, OrganelliumField.TILE_W, OrganelliumField.TILE_H,
                a.dispersa().granularidadX(), a.dispersa().granularidadY());
        ResidenciaAtlas r = new ResidenciaAtlas(a.dispersa(), b.dispersa(), contrato);
        r.a.atarTodoCero();
        r.b.atarTodoCero();
        actual = r;
        long virtualMb = (long) contrato.total() * a.dispersa().bytesPagina() * 2 / 1048576;
        Initializer.LOGGER.info("[atlas] S1 residencia: {} paginas virtuales de {}x{} ({} B) atadas a cero"
                        + " ({} MB virtuales en A+B, {} B residentes)",
                contrato.total(), a.dispersa().granularidadX(), a.dispersa().granularidadY(),
                a.dispersa().bytesPagina(), virtualMb, r.residenteBytes());
        return r;
    }

    /** La residencia viva (null si el atlas es normal). */
    public static ResidenciaAtlas actual() {
        return actual;
    }

    /**
     * El slot va a ser escrito: asegura pagina privada (y la ata) antes del dispatch.
     *
     * <p>{@code cb} se acepta para la limpieza futura; hoy no se limpia (ver la cabecera).</p>
     */
    public void reclamar(int slot, VkCommandBuffer cb) {
        int n = contrato.reclamar(slot);
        for (int i = 0; i < n; i++) {
            int id = contrato.cambiada(i);
            reclamadaAhora[id] = true;
            if (poolA[id] >= 0) {
                continue;
            }
            int ia = a.tomarPagina();
            int ib = b.tomarPagina();
            if (ia < 0 || ib < 0) {
                if (ia >= 0) {
                    a.devolverPagina(ia);
                }
                if (ib >= 0) {
                    b.devolverPagina(ib);
                }
                // Pool agotado: el tile se queda leyendo la pagina cero. Degradacion declarada
                // (perderia su luz), nunca corrupcion.
                continue;
            }
            poolA[id] = ia;
            poolB[id] = ib;
            int px = contrato.columna(id);
            int py = contrato.fila(id);
            a.atarPrivada(px, py, ia);
            b.atarPrivada(px, py, ib);
        }
    }

    /** El slot dejo de ser valido (cambio de dueno del anillo): suelta cuando toque. */
    public void soltar(int slot) {
        int n = contrato.soltar(slot);
        for (int i = 0; i < n; i++) {
            int id = contrato.cambiada(i);
            if (poolA[id] >= 0) {
                aCero.add(id);
            }
        }
    }

    /** Cierra el frame: devuelve a cero las paginas que ya nadie reclama y envia los binds. */
    public void flush() {
        for (int i = 0; i < aCero.size(); i++) {
            int id = aCero.getInt(i);
            if (contrato.esPrivada(id) || poolA[id] < 0 || reclamadaAhora[id]) {
                continue;               // sigue en uso (o se re-clamo): no se toca
            }
            int px = contrato.columna(id);
            int py = contrato.fila(id);
            a.atarCero(px, py);
            b.atarCero(px, py);
            a.devolverPagina(poolA[id]);
            b.devolverPagina(poolB[id]);
            poolA[id] = -1;
            poolB[id] = -1;
        }
        aCero.clear();
        java.util.Arrays.fill(reclamadaAhora, false);
        a.enviar();
        b.enviar();
        // [DELTA] S1-quater (2026-12-15): si el pool se vacio, la memoria vuelve al driver y el
        // residente publicado baja de verdad (antes era el maximo alcanzado para siempre).
        liberadoBytes += a.compactar() + b.compactar();
    }

    /** Residente de verdad de las dos imagenes (pagina cero + paginas privadas). */
    public long residenteBytes() {
        return a.residenteBytes() + b.residenteBytes();
    }

    /** Telemetria: privadas de total y MB residentes de MB virtuales. */
    public String stats() {
        long virtual = (long) contrato.total() * a.bytesPagina() * 2;   // A y B
        return String.format(java.util.Locale.ROOT,
                "disperso: privadas=%d/%d reclamadas=%d residente=%.2fMB de %.0fMB liberado=%.1fMB",
                contrato.privadas(), contrato.total(), contrato.slotsReclamados(),
                residenteBytes() / 1048576.0, virtual / 1048576.0, liberadoBytes / 1048576.0);
    }

    /** La telemetria de la residencia viva, o "apagado" si el atlas es normal. */
    public static String statsActual() {
        ResidenciaAtlas r = actual;
        return r == null ? "disperso=off" : r.stats();
    }
}
