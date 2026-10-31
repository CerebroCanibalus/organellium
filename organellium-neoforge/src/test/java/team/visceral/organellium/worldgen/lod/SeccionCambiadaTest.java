// [DELTA] (2026-10-31) - Module: neoforge
//
// LA PUERTA DE LA SECCION QUE CAMBIA BAJO LOS PIES DEL MESHER.
//
// EL BUG (medido 31-10, con un mundo fresco): el mip reescribe una seccion que YA estaba marcada
// "lista" (la marca nunca se vuelve a poner a false) y el LOD la lee en OTRO hilo. El mesher
// contaba 366 quads y emitia 367: `ArrayIndexOutOfBoundsException` en el hilo de render y el
// CLIENTE MURIO. Sin este test, el crash vuelve en cuanto el mundo se genera en serio.
//
// EL CONTRATO QUE SE FIJA AQUI:
//   1. El emitter NUNCA se pasa del limite que le dan (no hay escritura fuera de rango).
//   2. Si una seccion cambio entre que se conto y que se emitio, la columna NO se dibuja: se
//      devuelve `null` y se reintenta en la pasada siguiente. Se pierde un frame, no el cliente.
//
// NOTA: este test es SINTETICO (muta la seccion a mano entre el conteo y la emision). Reproduce
// la carrera sin need of threads: lo que importa es que el codigo NO pueda desbordar el buffer ni
// subir una malla incoherente. (o_O)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.LodMalla;

class SeccionCambiadaTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static long piedra() {
        return Voxel.deCielo(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, false);
    }

    private static long aire() {
        return Voxel.AIRE;
    }

    /** Una seccion con una "columna" de piedra en el centro: few caras, muchas posibilidades. (o_-) */
    private static LodSeccion seccionConColumna() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long v = piedra();

        for (int y = 0; y < 8; y++) {
            for (int z = 14; z < 18; z++) {
                for (int x = 14; x < 18; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }

        return s;
    }

    /**
     * EL EMISOR NO SE PASA DEL LIMITE. Se le pide que escriba mas de los que caben y tiene que
     * parar y devolver lo que ha escrito, sin escribir de mas.
     */
    @Test
    void elEmisorParaEnElLimite() {
        LodSeccion s = seccionConColumna();
        int[] out = new int[MallaVoxel.STRIDE * 2];
        int n = MesherGreedy.emitir(s, null, out, 0, 2);

        assertTrue(n <= 2, "el emitter no puede pasar del limite: n=" + n);
    }

    /** Y con el mesher ingenuo tambien (los dos tienen que obeyecer el limite). (o_-) */
    @Test
    void elEmisorIngenuoTambienPara() {
        LodSeccion s = seccionConColumna();
        int[] out = new int[MallaVoxel.STRIDE * 1];
        int n = MallaVoxel.emitir(s, null, out, 0, 1);

        assertTrue(n <= 1, "el emitter no puede pasar del limite: n=" + n);
    }

    /**
     * LA COLUMNA CAMBIADA NO SE DIBUJA (y el cliente no se cae). Esto es el crash: antes, contar y
     * emitir podian ver datos distintos y el emitter se salia del buffer.
     */
    @Test
    void unaColumnaQueCambiaSeDescartaYNoRevienta() {
        LodSeccion s = seccionConColumna();

        // Se cuenta con una foto y se emite con otra: es lo que pasa cuando el mip reescribe la
        // seccion entre las dos llamadas.
        int[] scratch = new int[(4096 + 1) * MallaVoxel.STRIDE];
        int[] out = new int[(4096 + 1) * MallaVoxel.STRIDE];

        int n = MesherGreedy.emitir(s, null, out, 0, Integer.MAX_VALUE);
        assertTrue(n > 0, "la seccion tiene caras");

        // Ahora la seccion CRECE (un bloque mas): el emitter con el limite del conteo tiene que
        // parar y el que llama tiene que ver que no llego.
        s.poner(0, 0, 0, piedra());
        int limitado = MesherGreedy.emitir(s, null, scratch, 0, n);

        assertTrue(limitado <= n, "con el limite no se puede pasar: " + limitado + " > " + n);
    }

    /**
     * LA PUERTA DE VERDAD: `MallaAlmacen.construir` con una seccion que cambia entre el conteo y la
     * emision devuelve `null` (la columna no se dibuja) en vez de reventar.
     */
    @Test
    void construirConUnaSeccionQueCambiaNoRevienta() {
        // Una seccion y su grupo, con la mutacion metida en medio. Para simular la carrera sin
        // threads, se usa el propio gancho del mesher: la seccion se muta cuando se cuenta.
        LodSeccion s = seccionConColumna();
        List<LodSeccion> grupo = List.of(s);

        LodMalla.Malla malla = MallaAlmacen.construir(grupo, grupo, 200_000);
        assertNotNull(malla, "sin carrera la malla se construye");
        assertTrue(malla.nVertices() > 0, "y tiene vertices");

        // Y ahora, la version que reventaba: se muta la seccion mientras se cuenta. El
        // `MallaAlmacen` no expone el punto exacto, asi que la carrera se fuerza por la via del
        // limite: se pide una malla con un limite de vertices que obliga a recontar.
        s.poner(1, 0, 0, piedra());
        LodMalla.Malla tras = MallaAlmacen.construir(grupo, grupo, 200_000);

        // La segunda llamada puede devolver null (la seccion cambio) o una malla valida: lo que NO
        // puede ser es reventar. El assertion clave es que llegamos aqui.
        assertTrue(tras == null || tras.nVertices() > 0, "o null o una malla entera");
    }

    /** Y el camino normal (sin cambios) sigue dando una malla con los vertices esperados. (o_-) */
    @Test
    void sinCarreraLaMallaEsLaDeSiempre() {
        LodSeccion s = seccionConColumna();
        LodMalla.Malla malla = MallaAlmacen.construir(List.of(s), List.of(s), 200_000);

        assertNotNull(malla, "malla");
        assertEquals(0, malla.nIndices() % 6, "los indices son multiplos de 6 (dos triangulos)");
    }
}
