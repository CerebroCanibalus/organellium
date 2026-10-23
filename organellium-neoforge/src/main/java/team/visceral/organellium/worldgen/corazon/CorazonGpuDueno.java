// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralCuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * [DELTA] EL DUENO DE VERDAD: el coral detras del {@link Corazon}.
 *
 * <p>QUE HACE: traduce "el Corazon pide una celda" a "el productor pide el esqueleto" y "el Corazon
 * la entrega" a "se ensambla el cuadro". <b>NUNCA espera</b>: si la celda no esta, se pide y se
 * devuelve {@code false} (el Corazon la deja pendiente y sigue con otra).
 *
 * <p>LA MEDULA SE GUARDA: pedirla es un pase de kernel (y el esqueleto es lo caro) =&gt; una vez
 * servida se queda para el ensamblado. El esqueleto lo produce
 * {@code OrganelliumGpuRegionProducer} en background (fire-and-forget).
 */
public final class CorazonGpuDueno implements Corazon.Dueno {

    private final Function<CorazonCeldas.Celda, OrganelliumCoral.Session> sesiones;
    /** [DELTA] (2026-10-22) CONCURRENTE: el latido entrega mientras otros hilos consultan. */
    private final Map<CorazonCeldas.Celda, float[]> medulas =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * @param sesiones la sesion del coral de cada celda (el mundo la tiene: es el dueno del
     *                 esqueleto y de la medula)
     */
    public CorazonGpuDueno(Function<CorazonCeldas.Celda, OrganelliumCoral.Session> sesiones) {
        this.sesiones = sesiones;
    }

    @Override
    public boolean tiene(CorazonCeldas.Celda celda) {
        if (this.medulas.containsKey(celda)) {
            return true;
        }
        OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
        if (sesion == null) {
            return false;
        }
        // [DELTA] (2026-10-23) CONSULTA PURA. Antes llamaba a `medula()`, que (a) copia 5 x 14.161
        // doubles y (b) PIDE el esqueleto si falta. El latido llama a esto por CADA pendiente y
        // CADA ronda => tormenta O(n^2) medida: `sin_lattice=1.135.729`, `drops=840.842`,
        // `servidas=57`. Ahora: 5 `containsKey` y, SOLO si estan todos, se ENSAMBLA una vez.
        if (!sesion.esqueletoListo()) {
            return false;
        }
        float[] medula = sesion.medula();      // aqui ya no pide: los 5 estan
        if (medula == null) {
            return false;
        }
        this.medulas.put(celda, medula);
        return true;
    }

    @Override
    public void pedir(CorazonCeldas.Celda celda) {
        // [DELTA] (2026-10-22) EL PEDIDO SE HACE AQUI, NO "AL CREAR LA SESION".
        // El comentario viejo decia que crear la sesion pide el esqueleto: es FALSO. La sesion
        // solo compila la plantilla; quien pide el lattice es `medula()` (serveLattice + request).
        // Consecuencia medible: `latido[pEDIDAS=220-351 tomas=1-2]` y `lattice=5` de UNA celda
        // => el Corazon pedia celdas que nunca llegaban al productor. (o_O)
        OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
        if (sesion == null) {
            return;
        }
        sesion.medula();   // fire-and-forget: si falta, PIDE; si esta, no hace nada
    }

    /** [DELTA] La medula ya servida de una celda (o {@code null} si aun no esta). */
    public float[] medula(CorazonCeldas.Celda celda) {
        return this.medulas.get(celda);
    }

    /**
     * [DELTA] El cuadro de una celda ya servida: el encadenado completo (corona, monda, riñon,
     * base y reglas). Devuelve {@code null} si la medula no esta (nunca espera).
     */
    public OrganelliumCoralEscritura.Cuadro cuadro(CorazonCeldas.Celda celda,
                                                   net.minecraft.world.level.StructureManager sm,
                                                   OrganelliumCoralCuadro.Ajustes ajustes) {
        float[] medula = this.medulas.get(celda);
        if (medula == null) {
            return null;
        }
        OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
        if (sesion == null) {
            return null;
        }
        // [DELTA] (2026-10-22) SIN BARBA por celda (ver OrganelliumCoralCuadro.producir): la barba
        // es POR CHUNK; pedirla para los 16 con el region de uno fuerza a generar los vecinos.
        return OrganelliumCoralCuadro.ensamblar(sesion.cell(), medula, null, ajustes);
    }

    /** [DELTA] Olvida una celda (cuando su chunk ya se entrego y no hay que retener la medula). */
    public void olvidar(CorazonCeldas.Celda celda) {
        this.medulas.remove(celda);
    }

    public int enMemoria() {
        return this.medulas.size();
    }
}
