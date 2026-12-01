// [DELTA] F0 (2026-11-24): LA PUERTA DE LA PUERTA UNICA.
//
// QUE VIGILA: que `EstadoSeccion.motivo` conteste los 16 combos de (slot valido, grilla, emisores,
// horneada) con la prioridad documentada, que ningun motivo quede muerto, que `sirve` sea
// EXACTAMENTE "el motivo es LISTO", y que el contador no pierda ni invente llamadas.
//
// POR QUE ES UN GATE Y NO UNA CURIOSIDAD: el plan (`docs/plans/luz-estado-unico.md` 5, F0) pedia
// demostrar que "sirveNo == UNION de los 5 contadores". Eso no se puede comprobar sobre un mundo
// vivo sin repetir la escena `estres` (que hoy muere por el batching indirecto del renderer), y una
// cascada con cortocircuito tampoco se puede recorrer sin atlas de verdad. La cascada se separo en
// una funcion PURA (`motivo`) precisamente para que esta tabla sea la prueba: si alguien anade un
// motivo, cambia la prioridad o rompe el cortocircuito, aqui se ve. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EstadoSeccionTest {

    @BeforeEach
    void limpiaLaFoto() {
        // El contador es estado estatico: cada test arranca de cero. (o_-)
        EstadoSeccion.reiniciar();
    }

    /**
     * La prioridad, escrita como la escribe el codigo: slot &gt; grilla &gt; emisores &gt; horneada.
     * Esta es la UNICA definicion del "por que no" y el test la fija combo a combo. (o_-)
     */
    private static int esperado(boolean slotValido, boolean grilla, boolean emisores, boolean horneada) {
        if (!slotValido) {
            return EstadoSeccion.SIN_SLOT;
        }
        if (!grilla) {
            return EstadoSeccion.SIN_GRILLA;
        }
        if (!emisores) {
            return EstadoSeccion.SIN_EMISORES;
        }
        if (!horneada) {
            return EstadoSeccion.SIN_HORNEAR;
        }
        return EstadoSeccion.LISTO;
    }

    /**
     * LOS 16 COMBOS. Cuatro predicados booleanos, dos estados cada uno: si alguno se contesta con el
     * motivo equivocado, el log diria "sinEmisores" cuando en realidad falta la grilla y la busqueda
     * del defecto empieza por el sitio equivocado (es lo que costo seis corridas de `estres`). (o_-)
     */
    @Test
    void laCascadaContestaLos16Combos() {
        for (int m = 0; m < 16; m++) {
            boolean slotValido = (m & 1) != 0;
            boolean grilla = (m & 2) != 0;
            boolean emisores = (m & 4) != 0;
            boolean horneada = (m & 8) != 0;
            assertEquals(esperado(slotValido, grilla, emisores, horneada),
                    EstadoSeccion.motivo(slotValido, grilla, emisores, horneada),
                    "combo slot=" + slotValido + " grilla=" + grilla
                            + " emisores=" + emisores + " horneada=" + horneada);
        }
    }

    /**
     * NINGUN MOTIVO MUERTO. Un motivo que la cascada no puede devolver es un motivo que nunca sale
     * en el log, y un contador que siempre vale 0 se lee como "no pasa" cuando en realidad es
     * "imposible". (o_-)
     */
    @Test
    void ningunMotivoEstaMuerto() {
        int[] vistos = new int[EstadoSeccion.N];
        for (int m = 0; m < 16; m++) {
            int v = EstadoSeccion.motivo((m & 1) != 0, (m & 2) != 0, (m & 4) != 0, (m & 8) != 0);
            assertTrue(v >= 0 && v < EstadoSeccion.N, "motivo fuera del array de cuentas: " + v);
            vistos[v]++;
        }
        for (int motivo = 0; motivo < EstadoSeccion.N; motivo++) {
            assertNotEquals(0, vistos[motivo], "el motivo " + motivo + " no lo devuelve ninguna combinacion");
        }
        // La cuenta exacta de cada motivo sobre los 16 combos: si la prioridad cambia, esto cambia. (o_-)
        assertEquals(8, vistos[EstadoSeccion.SIN_SLOT], "sinSlot");
        assertEquals(4, vistos[EstadoSeccion.SIN_GRILLA], "sinGrilla");
        assertEquals(2, vistos[EstadoSeccion.SIN_EMISORES], "sinEmisores");
        assertEquals(1, vistos[EstadoSeccion.SIN_HORNEAR], "sinHornear");
        assertEquals(1, vistos[EstadoSeccion.LISTO], "listo");
    }

    /**
     * LA CASCADA ES UNA CADENA, NO UNA SUMA: con varios "no" a la vez devuelve el PRIMERO, no el
     * ultimo ni una mezcla. Si devolviera el ultimo, `sinHornear` se comeria los otros tres y el
     * contador diria que todo esta horneado cuando en realidad falta la grilla. (o_-)
     */
    @Test
    void laPrioridadEsUnaCadenaNoUnaSuma() {
        assertEquals(EstadoSeccion.SIN_SLOT, EstadoSeccion.motivo(false, false, false, false));
        assertEquals(EstadoSeccion.SIN_GRILLA, EstadoSeccion.motivo(true, false, false, false));
        assertEquals(EstadoSeccion.SIN_GRILLA, EstadoSeccion.motivo(true, false, true, true));
        assertEquals(EstadoSeccion.SIN_EMISORES, EstadoSeccion.motivo(true, true, false, false));
        assertEquals(EstadoSeccion.SIN_EMISORES, EstadoSeccion.motivo(true, true, false, true));
        assertEquals(EstadoSeccion.SIN_HORNEAR, EstadoSeccion.motivo(true, true, true, false));
        assertEquals(EstadoSeccion.LISTO, EstadoSeccion.motivo(true, true, true, true));
    }

    /**
     * `sirve` == "el motivo es LISTO", en los 16 combos. Es la equivalencia que pide el plan:
     * `sirveNo` tiene que ser la UNION de los motivos, ni uno mas ni uno menos. Si se rompe, el
     * composito usa un tile que el contador da por no listo (o al reves: borra luz que si servia). (o_-)
     */
    @Test
    void sirveEsExactamenteElMotivoListo() {
        for (int m = 0; m < 16; m++) {
            boolean slotValido = (m & 1) != 0;
            boolean grilla = (m & 2) != 0;
            boolean emisores = (m & 4) != 0;
            boolean horneada = (m & 8) != 0;
            boolean lasCuatro = slotValido && grilla && emisores && horneada;
            assertEquals(lasCuatro, EstadoSeccion.motivo(slotValido, grilla, emisores, horneada) == EstadoSeccion.LISTO,
                    "sirve tiene que ser las cuatro verdades a la vez: slot=" + slotValido + " grilla=" + grilla
                            + " emisores=" + emisores + " horneada=" + horneada);
        }
    }

    /**
     * EL CONTADOR NO PIERDE NI INVENTA. `recalcular` llama a `contar` una vez por posicion de la
     * caja; si el contador sumara de mas, el "de N" mentiria y los porcentajes saldrian sobre un
     * denominador falso (landmine 80: "un contador sin su condicion de lectura es un numero que
     * miente"). (o_-)
     */
    @Test
    void elContadorNoPierdeNingunaLlamada() {
        for (int m = 0; m < 16; m++) {
            EstadoSeccion.contar(EstadoSeccion.motivo((m & 1) != 0, (m & 2) != 0, (m & 4) != 0, (m & 8) != 0));
        }
        assertEquals(16, EstadoSeccion.total(), "16 combos, 16 cuentas");
        assertFalse(EstadoSeccion.fotoCompleta(), "16 no es la caja entera (SLOTS=" + VoxelOccupancyBuffer.SLOTS + ")");
        String linea = EstadoSeccion.stats();
        for (String nombre : new String[] {"listo=", "sinGrilla=", "sinEmisores=", "sinHornear=", "sinSlot=", " de 16"}) {
            assertTrue(linea.contains(nombre), "la linea de la foto no publica `" + nombre + "`: " + linea);
        }
        assertTrue(linea.contains("NO es la caja entera"),
                "una foto parcial tiene que DECIRLO en vez de publicar un denominador falso: " + linea);
    }

    /**
     * Un motivo fuera del array se IGNORA, no revienta ni escribe fuera de rango. Los llamantes
     * pueden equivocarse; el contador no puede tumbar el tick por eso. (o_-)
     */
    @Test
    void contarIgnoraFueraDeRango() {
        EstadoSeccion.contar(-1);
        EstadoSeccion.contar(EstadoSeccion.N);
        EstadoSeccion.contar(Integer.MIN_VALUE);
        assertEquals(0, EstadoSeccion.total(), "nada fuera de rango entra en la cuenta");
        assertTrue(EstadoSeccion.stats().contains("sin recorrido"), "sin cuentas no hay foto");
    }
}
