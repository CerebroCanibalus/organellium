// [DELTA] (2026-10-29) - Module: neoforge
//
// SONDA DE SALIDAS DE MONSTER ROOM: que condicion mata cada llamada.
//
// POR QUE EXISTE: se escribio un arreglo de la validacion (perdonar el suelo bajo la abertura) que
// corrio correctamente y **no movio el ok%**. O sea: el diagnostico de QUE condicion falla era
// equivocado, y se supo despues. Esta sonda es la que habia que haber hecho primero.
//
// Vive FUERA del mixin a proposito: un campo `static` no privado dentro de un mixin es un
// `InvalidMixinException` en el boot (landmine 18, comprobado a golpes el 29/10). (x_x)
package team.visceral.organellium.worldgen;

import java.util.concurrent.atomic.AtomicLong;

public final class MonsterRoomSonda {

    /** Intentos validados. */
    public static final AtomicLong LLAMADAS = new AtomicLong();

    /** Celdas del perimetro a y=0 que son AIRE (acumulado, no por llamada). */
    public static final AtomicLong CELDAS_CUEVA = new AtomicLong();

    /** Llamadas con al menos una celda de aire en el perimetro a y=0. */
    public static final AtomicLong CON_CUEVA = new AtomicLong();

    /** Salidas por `j2` fuera de [1,5]: sin abertura o con demasiadas. */
    public static final AtomicLong SIN_ABERTURA = new AtomicLong();

    /** Salidas por suelo roto donde NO entra la cueva. */
    public static final AtomicLong SIN_SUELO = new AtomicLong();

    /** Salidas por techo roto. */
    public static final AtomicLong SIN_TECHO = new AtomicLong();

    /** Salas construidas. */
    public static final AtomicLong EXITOS = new AtomicLong();

    private MonsterRoomSonda() {
    }

    /** Reparto de salidas en una linea. (o_-) */
    public static String resumen() {
        return "monsterRoom llamadas=" + LLAMADAS.get()
                + " conCueva=" + CON_CUEVA.get()
                + " celdasCueva=" + CELDAS_CUEVA.get()
                + " sinAbertura=" + SIN_ABERTURA.get()
                + " sinSuelo=" + SIN_SUELO.get()
                + " sinTecho=" + SIN_TECHO.get()
                + " exitos=" + EXITOS.get();
    }

    /** Solo para tests. (x_x) */
    public static void reiniciar() {
        LLAMADAS.set(0L);
        CELDAS_CUEVA.set(0L);
        CON_CUEVA.set(0L);
        SIN_ABERTURA.set(0L);
        SIN_SUELO.set(0L);
        SIN_TECHO.set(0L);
        EXITOS.set(0L);
    }
}
