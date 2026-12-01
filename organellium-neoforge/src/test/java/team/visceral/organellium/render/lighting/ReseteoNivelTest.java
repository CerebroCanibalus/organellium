// [DELTA] LUMINA 2.0 (2026-11-18) - puerta de L2-P10b-2: EL CAMBIO DE DIMENSION NO SE HEREDA.
//
// G16 ("al cambiar de mundo/dimension, el motor no usa NADA del anterior") y G19 ("el reset se
// verifica con contadores, no con una corazonada").
//
// EL BUG LATENTE QUE ESTA PUERTA CUBRE: todas las claves del motor son COORDENADAS. El sello de una
// seccion del anillo es `sectionStamp(sx,sy,sz)`, la clave de un brick son las coordenadas del bloque,
// la cache de ocupacion va por seccion... y NINGUNA lleva el mundo. Asi que la seccion (0,0,0) del
// Nether heredaba el sello (y la luz horneada, y las sombras) de la (0,0,0) del Overworld. Eso no es
// "un poco peor que vanilla": es luz y sombra donde el mundo nuevo tiene otra cosa.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReseteoNivelTest {

    /**
     * **EL DETECTOR AVISA UNA VEZ POR CAMBIO, Y NO EN CADA FRAME.**
     *
     * <p>La identidad del `Level` manda (un mundo nuevo es un objeto nuevo) y el nombre de la
     * dimension desempata. Lo que se fija aqui es el contrato de UN SOLO DUENO: dos llamadas en el
     * mismo frame no pueden pagar dos reseteos (dos lecturas de disco y dos marcados de 256
     * secciones). (o_-)</p>
     */
    @Test
    void elDetectorAvisaUnaVezPorCambioYNoEnCadaFrame() {
        Object overworld = new Object();
        Object nether = new Object();

        assertTrue(ReseteoNivel.cambio(overworld, "minecraft:overworld"), "el primero siempre avisa");
        assertFalse(ReseteoNivel.cambio(overworld, "minecraft:overworld"),
                "el SEGUNDO que pregunta en el mismo frame NO puede volver a resetear");
        assertFalse(ReseteoNivel.cambio(overworld, "minecraft:overworld"));

        assertTrue(ReseteoNivel.cambio(nether, "minecraft:nether"), "otro Level => otro mundo");
        assertFalse(ReseteoNivel.cambio(nether, "minecraft:nether"));

        // Y volver atras tambien es un cambio (el jugador puede volver al Overworld y es un `Level`
        // nuevo, no el de antes: la identidad ya no coincide).
        assertTrue(ReseteoNivel.cambio(overworld, "minecraft:overworld"),
                "volver al Overworld es otro mundo otra vez");
    }

    /**
     * **EL SEPARADOR DE LA DIMENSION TAMBIEN CUENTA, aunque el `Level` sea el mismo objeto.**
     *
     * <p>No deberia pasar en el cliente (cada dimension trae su `ClientLevel`), pero el detector no
     * puede depender de esa suposicion: si alguna vez un `Level` se reutilizara para otra dimension,
     * el nombre es la segunda llave. Un detector que solo mira la identidad heredaria el mundo. (o_-)</p>
     */
    @Test
    void laDimensionDesempataAunqueElNivelSeaElMismoObjeto() {
        // Estado inicial limpio para este test: se fuerza un "mundo" distinto del que deje otro test.
        ReseteoNivel.cambio(new Object(), "minecraft:the_end");
        Object mismo = new Object();
        assertTrue(ReseteoNivel.cambio(mismo, "minecraft:overworld"));
        assertTrue(ReseteoNivel.cambio(mismo, "minecraft:the_end"),
                "mismo objeto, otra dimension => hay que resetear igual");
    }

    /**
     * **EL SELLO IMPOSIBLE NO ES ALCANZABLE.** {@link SectionEmitters#SELLO_INVALIDO} solo sirve si
     * {@code sectionStamp} no lo puede producir: si alguien cambia el empaquetado a 64 bits, el
     * centinela se vuelve alcanzable y la invalidacion deja de invalidar... en silencio.
     */
    @Test
    void elSelloImposibleNoEsAlcanzablePorNingunaSeccion() {
        int[] valores = {0, 1, -1, 2, -2, 7, -7, 255, -255, 4096, -4096,
                0x1FFFFF, -0x1FFFFF, 0x100000, -0x100000, 1234567, -1234567};
        for (int x : valores) {
            for (int y : valores) {
                for (int z : valores) {
                    assertNotEquals(SectionEmitters.SELLO_INVALIDO,
                            SectionEmitters.sectionStamp(x, y, z),
                            "sectionStamp(" + x + "," + y + "," + z + ") produjo el centinela");
                }
            }
        }
    }

    /**
     * **DESPUES DEL RESET, EL MUNDO ANTERIOR NO SE PUEDE LEER: EL DATO ES CERO Y NINGUNA SECCION ESTA
     * "AL DIA".**
     *
     * <p>Las dos mitades importan y son distintas: {@code totalInBox() == 0} dice que la GPU va a leer
     * "sin emisores" (no los del Overworld), y {@code staleInBox == SLOTS} dice que el barrido va a
     * releer las 256 <b>incluida la (0,0,0)</b>, que es la que antes se colaba por tener el mismo
     * numero. Si el centinela no se aplicara, ese numero seria 0 (nada viejo) y el Nether arrancaria
     * con la luz del otro mundo. (x_x)</p>
     */
    @Test
    void despuesDelResetElMundoAnteriorNoSePuedeLeer() {
        SectionEmitters.reiniciarMundo();
        VoxelOccupancyBuffer.reiniciarMundo();
        OrganelliumField.reiniciarMundo();
        TransientLightSources.reiniciarMundo();

        assertEquals(0, SectionEmitters.totalInBox(),
                "el staging de emisores tiene que quedar a CERO (la GPU no puede leer el mundo anterior)");
        assertEquals(SectionEmitters.SECTIONS, SectionEmitters.staleInBox(0, 0, 0),
                "NINGUNA seccion esta al dia, ni siquiera la (0,0,0): su sello es el mismo en cualquier"
                        + " mundo y es justo el que se colaba");
        assertEquals(SectionEmitters.SECTIONS, SectionEmitters.staleInBox(-37, 5, 91),
                "y lo mismo en cualquier otra esquina de la caja");

        assertEquals(Integer.MIN_VALUE, VoxelOccupancyBuffer.originSx(),
                "la caja se OLVIDA: su origen es una seccion de mundo");
        long[] sumas = VoxelOccupancyBuffer.checksum();
        assertEquals(0L, sumas[0], "la grilla subida a la GPU queda a cero (sin geometria fantasma)");
        assertEquals(0L, sumas[1], "ni un solo bit solido del mundo anterior");

        // [DELTA] P2b-2: `readback` es ahora `enVuelo/ring` (el anillo de buffers), asi que el numero
        // del ring depende del renderer (en un test, 3). Lo que la puerta exige es lo de siempre: CERO
        // en vuelo. (o_-)
        String reset = OrganelliumField.resumenReset();
        // [DELTA] S4 (2026-11-20): el denominador sale de SLOTS, no del literal 256. Con la caja a
        // 16x4x16 son 1.024 y el test se rompia por el numero, no por el defecto (el defecto es que
        // haya tiles VIEJOS). Un test que fija el tamano de la caja es un test que hay que editar
        // cada vez que la caja cambie; derivarlo mide lo que de verdad importa. (o_-)
        assertTrue(reset.startsWith(
                        "tiles=0/" + VoxelOccupancyBuffer.SLOTS
                                + " pendientes=0 cacheEnVuelo=0 guardados=0 readback=0/"),
                "el campo no puede quedarse con tiles validos ni con cache EN VUELO (un readback de"
                        + " antes del cambio escribiria tiles del Overworld en la carpeta del Nether);"
                        + " resumen=" + reset);

        TransientLightSources.explosion(0, 64, 0, 4.0f);
        assertTrue(TransientLightSources.count() > 0, "la explosion entra");
        TransientLightSources.reiniciarMundo();
        assertEquals(0, TransientLightSources.count(),
                "una TNT del otro mundo no puede iluminar este");
    }
}
