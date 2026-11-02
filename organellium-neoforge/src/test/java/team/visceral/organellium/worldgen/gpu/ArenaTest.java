// [DELTA] (2026-11-01) - Module: neoforge
//
// EL GATE DE LA ARENA DEL LOD.
//
// POR QUE EXISTE: estas constantes vivian en `LodMallaTest` y se van con el mesher de ALTURAS. El
// numero no es cosmetico: MEDIDO 31-10, con 16 MB el anillo entero del LOD costaba el 172 % de la
// arena y el 75 % del LOD se quedaba SIN DIBUJAR. Y hay una trampa de unidades que ya costo una
// tarde: el vertice INTERNO son 20 B, NO 16 (landmine 64).
//
// EL CONTRATO CON `CalderaBridge`: el numero sale de la MISMA propiedad que lee el puente
// (`organellium.lod.arena.mb`), asi que las dos copias no se pueden separar sin que este test lo
// diga. Si alguien cambia una y no la otra, aqui se ve.
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ArenaTest {

    /** [DELTA] (2026-11-01) La capacidad se publica para poder decidir el radio sin adivinar. (o_-) */
    @Test
    void laCapacidadDeLaArenaEsLaQueDiceElCalculo() {
        int mb = Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 64));

        assertEquals(mb * 1024 * 1024 / Arena.BYTES_VERTICE_INTERNO, Arena.VERTICES,
                "los MB de la arena / los B del vertice interno");
        assertEquals(3_355_443, Arena.VERTICES, "64 MB / 20 B por vertice interno");
        assertEquals(838_860, Arena.VERTICES / 4, "celdas si todas fueran solo techo");
    }

    /** [DELTA] (2026-11-01) El vertice interno son 20 B, no 16 (landmine 64). (x_x) */
    @Test
    void elVerticeInternoNoEsElDeLaMalla() {
        assertEquals(20, Arena.BYTES_VERTICE_INTERNO, "EXTERNAL_LOD: USHORT x4 + UBYTE x4");
        assertEquals(16, Malla.BYTES_VERTICE, "la malla plana que se sube son 16 B");
    }

    /** [DELTA] (2026-11-01) El texturizado son 24 B internos y 40 B en la malla. (o_-) */
    @Test
    void elTexturizadoTieneSusDosTamanos() {
        assertEquals(24, Arena.BYTES_VERTICE_INTERNO_TEX);
        assertEquals(40, Malla.BYTES_VERTICE_TEXTURIZADO);
    }
}
