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

    /**
     * @param sesiones la sesion del coral de cada celda (el mundo la tiene: es el dueno del
     *                 esqueleto y de la medula)
     */
    public CorazonGpuDueno(Function<CorazonCeldas.Celda, OrganelliumCoral.Session> sesiones) {
        this.sesiones = sesiones;
    }

    @Override
    public boolean tiene(CorazonCeldas.Celda celda) {
        OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
        if (sesion == null) {
            return false;
        }
        // [DELTA] (2026-10-23) CONSULTA PURA, y SIN RETENER LA MEDULA.
        // Antes `tiene()` llamaba a `medula()`: eso copiaba 5 x 14.161 doubles a float y guardaba
        // el campo de 6,3 MB por celda en un mapa. Con el pipeline residente el campo NO vuelve a
        // la CPU: lo unico que hay que saber aqui es si el esqueleto esta (5 `containsKey`).
        // El ENSAMBLADO ocurre UNA vez, en `cuadro()`, cuando el Corazon entrega. (^o^)
        return sesion.esqueletoListo();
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
        // [DELTA] (2026-10-23) Solo se PIDE (fire-and-forget): `medula()` ademas hacia el readback
        // de 6,3 MB que el camino residente ya no necesita.
        if (!sesion.esqueletoListo()) {
            sesion.empaquetarEsqueleto();
        }
    }

    /**
     * [DELTA] (2026-10-23) EL PIPELINE DE DOS CELDAS: la sembrada espera cosecha mientras el latido
     * trabaja en la siguiente. Alterna los juegos de buffers A/B (probados por `ConstruccionDobleTest`).
     *
     * <p>[DELTA] (2026-10-26) <b>DOS SLOTS, no uno.</b> El comentario viejo decia que el straddle
     * (cosechar la anterior mientras se siembra la nueva) volveria "cuando el async llegue". Pues
     * aqui esta: con UN slot, `sembrar(N+1)` PISABA el `EnVuelo` de N y la anterior se perdia. Con
     * dos slots, `cosechar` busca por coordenadas (ya lo hacia) y la N sigue viva mientras la N+1
     * se enciende. Los buffers A/B ya alternan, asi que la construccion tambien aguanta dos.
     */
    private final OrganelliumCoralCuadro.EnVuelo[] enVuelo =
            new OrganelliumCoralCuadro.EnVuelo[2];
    private int siguienteSlot;
    private boolean slotB;

    /**
     * [DELTA] (2026-10-23) SEMBRAR la celda: medula + corona + monda + tablero, y la deja en vuelo.
     *
     * @return {@code false} si no hay esqueleto (la CPU no espera: se pide y se sigue)
     */
    public boolean sembrar(CorazonCeldas.Celda celda, OrganelliumCoralCuadro.Ajustes a) {
        // [DELTA] (2026-10-30, G0) La siembra: medula + corona + monda + tablero + envio. Es la
        // mitad GPU de la celda y la que el latido paga antes de cosechar. (o_-)
        long g0 = G0.t0();
        try {
            OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
            if (sesion == null) {
                return false;
            }
            this.slotB = !this.slotB;
            OrganelliumCoralCuadro.EnVuelo e =
                    OrganelliumCoralCuadro.sembrarResidente(sesion, a, this.slotB);
            if (e == null) {
                return false;
            }
            this.enVuelo[this.siguienteSlot] = e;
            this.siguienteSlot = (this.siguienteSlot + 1) & 1;
            return true;
        } finally {
            G0.marcar("sembrar", g0);
        }
    }

    /**
     * [DELTA] (2026-10-23) COSECHAR la celda sembrada. Devuelve {@code null} si la que se pide no es
     * ninguna de las sembradas: NUNCA se devuelve el cuadro de otra celda (ese es el fallo tipico
     * del pipeline y el que vigila `SecuenciaTest`).
     */
    public OrganelliumCoralEscritura.Cuadro cosechar(CorazonCeldas.Celda celda) {
        // [DELTA] (2026-10-30, G0) La cosecha ENTERA (tablas + rinon + reglas + despacho + la
        // espera del evento de empaquetado). Contiene a `cosecharEncolar` y a `empaquetar`, que la
        // parten en CPU/despacho y espera de GPU. (o_-)
        long g0 = G0.t0();
        try {
            OrganelliumCoralCuadro.Pendiente p = cosecharEncolar(celda);
            return p == null ? null : p.cuadro();
        } finally {
            G0.marcar("cosechar", g0);
        }
    }

    /**
     * [DELTA] (2026-10-26) <b>COSECHAR SIN ESPERAR</b>: hace el trabajo de CPU y encola el de GPU,
     * pero **no espera** a que la GPU termine. Devuelve un {@link OrganelliumCoralCuadro.Pendiente}
     * que se completa cuando convenga (con el pipeline, en la ronda siguiente, cuando la espera ya
     * esta cumplida).
     *
     * <p>POR QUE: `cosechar` era el punto donde el productor pagaba TODA la espera de la celda
     * (cola in-order + lecturas bloqueantes). Medido: +9,2 % solo por sacar al worker de ahi; el
     * productor seguia esperando y `parallelism` se quedo en 1,14.
     */
    public OrganelliumCoralCuadro.Pendiente cosecharEncolar(CorazonCeldas.Celda celda) {
        for (int i = 0; i < this.enVuelo.length; i++) {
            OrganelliumCoralCuadro.EnVuelo e = this.enVuelo[i];
            if (e == null) {
                continue;
            }
            OrganelliumCoral.Cell c = e.celda();
            if (c.startX() != celda.minBlockX() || c.startZ() != celda.minBlockZ()) {
                continue;
            }
            this.enVuelo[i] = null;
            return OrganelliumCoralCuadro.faseCosecharEncolar(e);
        }
        return null;
    }

    /** [DELTA] (2026-10-26) Hay una celda sembrada esperando cosecha (para el straddle). */
    public boolean hayEnVuelo() {
        return this.enVuelo[0] != null || this.enVuelo[1] != null;
    }

    /** [DELTA] El cuadro de una celda ya servida (con el pipeline residente, o {@code null}). */
    public OrganelliumCoralEscritura.Cuadro cuadro(CorazonCeldas.Celda celda,
                                                   net.minecraft.world.level.StructureManager sm,
                                                   OrganelliumCoralCuadro.Ajustes ajustes) {
        OrganelliumCoral.Session sesion = this.sesiones.apply(celda);
        if (sesion == null) {
            return null;
        }
        // [DELTA] (2026-10-22) SIN BARBA por celda (ver OrganelliumCoralCuadro.producir): la barba
        // es POR CHUNK; pedirla para los 16 con el region de uno fuerza a generar los vecinos.
        return OrganelliumCoralCuadro.producirResidente(sesion, ajustes);
    }

    /** [DELTA] Olvida una celda (cuando su chunk ya se entrego y no hay que retener nada). */
    public void olvidar(CorazonCeldas.Celda celda) {
        // Con el pipeline residente no se retiene NADA por celda (el campo vive en la VRAM): se
        // conserva el metodo para no romper el contrato del Corazon. (⌒‿⌒)
    }

    public int enMemoria() {
        return 0;
    }
}
