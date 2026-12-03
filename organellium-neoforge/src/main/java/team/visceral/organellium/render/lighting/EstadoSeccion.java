// [DELTA] F0 (2026-11-24)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] F0 (2026-11-24) **UNA SOLA PUERTA PARA LA PREGUNTA "ESTA SECCION SIRVE?", Y UN CONTADOR
 * POR CADA MOTIVO DEL "NO".**
 *
 * <p><b>POR QUE.</b> Hoy la misma pregunta la contestan cinco predicados con nombre
 * ({@code VoxelOccupancyBuffer.slotAlDia}, {@code slotConDato}, {@code SectionEmitters.slotAlDia},
 * {@code OrganelliumField.vecindadLista}, {@code BAKED}) y cada consumidor elige los suyos. Eso
 * permite que dos consumidores discrepen sin que nadie lo note, y sobre todo: cuando un tile sale
 * NEGRO no hay forma de saber POR QUE. La escena {@code estres} se cerro a ciegas seis corridas
 * por eso (plan {@code docs/plans/luz-estado-unico.md} 0).</p>
 *
 * <p><b>QUE HACE.</b> Un unico {@link #estado} que devuelve el motivo, y {@link #contar} que lo
 * apunta. Los contadores se reinician en cada {@link ValidezSlots#recalcular} (el recorrido de las
 * 8.000 posiciones de la caja), asi que {@link #stats} es la FOTO del ultimo movimiento de la caja:
 * de las 8.000, cuantas estan listas y cuantas no, y por que.</p>
 *
 * <p><b>QUE NO HACE (todavia).</b> No unifica el ALMACEN: cada verdad sigue en su clase. Eso es
 * F1, y este contador es su linea de base: si F1 no baja {@code sinGrilla}/{@code sinEmisores} a 0
 * con la caja quieta, F1 no ha arreglado nada. (x_x)</p>
 */
public final class EstadoSeccion {

    /** La seccion tiene grilla, emisores y tile: el composito puede usarla. (o_-) */
    public static final int LISTO = 0;
    /** El anillo no le dio slot (fuera de la caja o anillo sin anclar). (o_-) */
    public static final int SIN_SLOT = 1;
    /** La grilla de ocupacion no esta leida, o se leyo sin chunk. (o_-) */
    public static final int SIN_GRILLA = 2;
    /** El registro de emisores no esta leido, o se leyo sin chunk. (o_-) */
    public static final int SIN_EMISORES = 3;
    /** Tiene dato pero su tile del atlas no esta horneado: el composito lo BORRA. (o_-) */
    public static final int SIN_HORNEAR = 4;
    /** Cuantos motivos hay (el tamano del array de cuentas). (o_-) */
    public static final int N = 5;

    private static final long[] CUENTA = new long[N];

    private EstadoSeccion() {
    }

    /**
     * El motivo por el que la seccion sirve o no. Se pregunta SIEMPRE por (slot, seccion): el slot
     * solo no vale, porque el anillo lo RECICLA (landmine 169).
     *
     * <p><b>POR QUE LAS TRES PREGUNTAS SE HACEN A LA VEZ.</b> Antes esta cascada cortocircuitaba y
     * por eso no habia forma de recorrerla sin un mundo vivo: para el caso "slot valido, grilla SI,
     * emisores NO" hacia falta un atlas de verdad. Las tres preguntas que quedan
     * ({@link #tieneOcupacion}, {@link #tieneEmisores}, {@code OrganelliumField.horneada}) son
     * LECTURAS PURAS con guarda de rango, asi que evaluarlas las tres cuesta tres lecturas de array
     * y permite que {@link #motivo} —la cascada, ya sin estado— sea la que decide. El valor devuelto
     * es el mismo de antes; lo que cambia es que ahora se puede VERIFICAR (gate
     * {@code EstadoSeccionTest}: los 16 combos). (o_-)
     */
    public static int estado(int slot, int sx, int sy, int sz) {
        return motivo(slot >= 0 && slot < VoxelOccupancyBuffer.SLOTS,
                tieneOcupacion(slot, sx, sy, sz),
                tieneEmisores(slot, sx, sy, sz),
                OrganelliumField.horneada(slot));
    }

    /**
     * LA CASCADA, SIN ESTADO. Prioridad documentada y fija: slot &gt; grilla &gt; emisores &gt;
     * horneada. Es `static` de paquete porque su unico consumidor de prueba es el gate; la puerta de
     * fuera es {@link #estado}. (o_-)
     */
    static int motivo(boolean slotValido, boolean grilla, boolean emisores, boolean horneada) {
        if (!slotValido) {
            return SIN_SLOT;
        }
        if (!grilla) {
            return SIN_GRILLA;
        }
        if (!emisores) {
            return SIN_EMISORES;
        }
        if (!horneada) {
            return SIN_HORNEAR;
        }
        return LISTO;
    }

    /**
     * Sirve para el composito (las tres verdades y el tile). Es EXACTAMENTE "el motivo es LISTO", y
     * el gate lo comprueba en los 16 combos: si alguien anade un motivo y olvida esta equivalencia,
     * el contador diria "listo" mientras el composito borra el tile. (o_-)
     */
    public static boolean sirve(int slot, int sx, int sy, int sz) {
        return estado(slot, sx, sy, sz) == LISTO;
    }

    /**
     * La grilla de ocupacion de esa seccion es de ESA seccion y tiene dato. Distingue "no lo se" de
     * "es aire": un "no lo se" NO deja pasar luz (landmine 209). (o_-)
     */
    public static boolean tieneOcupacion(int slot, int sx, int sy, int sz) {
        return slot >= 0 && slot < VoxelOccupancyBuffer.SLOTS
                && VoxelOccupancyBuffer.slotAlDia(slot, sx, sy, sz)
                && VoxelOccupancyBuffer.slotConDato(slot);
    }

    /** El registro de emisores de esa seccion es de ESA seccion. (o_-) */
    public static boolean tieneEmisores(int slot, int sx, int sy, int sz) {
        return slot >= 0 && slot < VoxelOccupancyBuffer.SLOTS
                && SectionEmitters.slotAlDia(slot, sx, sy, sz);
    }

    /**
     * [DELTA] LUMINA (2026-11-30): <b>LA REGLA DE LA CERTIFICACION, EN UNA LINEA Y PROBADA.</b>
     *
     * <p>La GPU solo puede fiarse de la rejilla de un slot si su contenido es del MUNDO. Un slot
     * relleno de ceros porque el chunk no estaba cargado NO es "aire": es "no lo se", y el horneado
     * lo lee como aire (la luz bordea la piedra y sale a la superficie; el reporte del General:
     * "un monton de luces donde no hay fuentes", en superficie). Esta es la unica respuesta a esa
     * pregunta, y vive aqui porque esta clase es la puerta unica del plan
     * ({@code docs/plans/luz-estado-unico.md}, F0). El gate {@code CertificadoOcupacionTest} la fija
     * para que nadie la "optimice" a {@code true}. (o_O)</p>
     */
    public static boolean certificaOcupacion(boolean hayDato) {
        return hayDato;
    }

    /** Apunta un motivo. Lo llama el recorrido de la caja, una vez por posicion. (o_-) */
    public static void contar(int motivo) {
        if (motivo >= 0 && motivo < N) {
            CUENTA[motivo]++;
        }
    }

    /** Nueva foto (al empezar un recorrido de la caja). (o_-) */
    public static void reiniciar() {
        java.util.Arrays.fill(CUENTA, 0L);
        // [DELTA] LUMINA PERF (2026-12-03): LA FOTO LLEVA FECHA.
        //
        // MEDIDO al medir el tiron: el `estado` se calcula SOLO al mover la caja, asi que la linea
        // publicaba `listo=0 sinGrilla=7805` 30 s despues de un `tp`, cuando el campo ya estaba bien.
        // Yo mismo lo lei como "el campo esta muerto". El numero no puede cambiar de semantica sin
        // que la linea lo diga: ahora dice de cuando es. (x_x)
        fotoMs = System.currentTimeMillis();
    }

    /** Cuando se tomo la foto (ms de reloj). 0 = todavia no hay ninguna. (o_-) */
    public static long fotoMs() {
        return fotoMs;
    }

    /** La edad de la foto, en segundos (0 si no hay). (o_-) */
    public static long haceSegundos() {
        return fotoMs == 0L ? 0L : Math.max(0L, (System.currentTimeMillis() - fotoMs) / 1000L);
    }

    private static long fotoMs;

    /** Cuantas posiciones se contaron en la ultima foto. (o_-) */
    public static long total() {
        long t = 0;
        for (long c : CUENTA) {
            t += c;
        }
        return t;
    }

    /**
     * La foto cubre la caja ENTERA. El recorrido de {@link ValidezSlots#recalcular} pasa por las
     * {@link VoxelOccupancyBuffer#SLOTS} posiciones sin salida temprana, asi que esto tiene que ser
     * cierto SIEMPRE; si deja de serlo, el "de N" del log estaba describiendo media caja y cada
     * porcentaje calculado sobre el se leia mal (landmine 80: un contador sin su condicion de
     * lectura es un numero que miente). (o_-)
     */
    public static boolean fotoCompleta() {
        return total() == VoxelOccupancyBuffer.SLOTS;
    }

    /** La foto del ultimo recorrido, en una linea. (o_-) */
    public static String stats() {
        long total = total();
        if (total == 0) {
            return "estado: sin recorrido";
        }
        return "estado: listo=" + CUENTA[LISTO]
                + " sinGrilla=" + CUENTA[SIN_GRILLA]
                + " sinEmisores=" + CUENTA[SIN_EMISORES]
                + " sinHornear=" + CUENTA[SIN_HORNEAR]
                + " sinSlot=" + CUENTA[SIN_SLOT]
                + " de " + total
                // [DELTA] LUMINA PERF (2026-12-03): DE CUANDO ES LA FOTO. Se toma al MOVER la caja, no
                // cada frame; sin la edad, un `listo=0` de hace medio minuto se lee como el presente.
                + " (foto de hace " + haceSegundos() + "s)"
                // [DELTA] F0 (2026-11-24): si la foto NO es la caja entera se DICE, en vez de dejar
                // un porcentaje que se calcula sobre un denominador que nadie comprobo. (o_-)
                + (fotoCompleta() ? ""
                        : " !! NO es la caja entera: se esperaba " + VoxelOccupancyBuffer.SLOTS);
    }
}
