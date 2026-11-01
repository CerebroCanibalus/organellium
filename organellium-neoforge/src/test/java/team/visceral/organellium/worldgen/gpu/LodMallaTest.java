// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE L2: LA GEOMETRIA. Es donde viven los bugs que no dan error: un indice mal, un faldon
// invertido o un vertice fuera del rango del quantize se ven como terreno que parpadea o como un
// agujero, y atribuirlo despues cuesta horas. Aqui se fijan los numeros exactos.
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LodMallaTest {

    private static final int LUZ = 0xF0;

    private static LodProductor.Rejilla rejilla(int nX, int nZ, int paso, LodProductor.Celda... c) {
        return new LodProductor.Rejilla(0, 0, paso, nX, nZ, c);
    }

    private static LodProductor.Celda celda(int techo, int agua) {
        return new LodProductor.Celda(techo, techo, agua);
    }

    /**
     * Terreno LLANO de 2x2: ninguna celda ve a un vecino mas bajo, pero las cuatro dan al borde de
     * la rejilla. 4 vertices de techo por celda + 4 por cada uno de los 8 lados de borde.
     */
    @Test
    void llanoSoloPagaTechoYElBorde() {
        var r = rejilla(2, 2, 16, celda(64, -1), celda(64, -1), celda(64, -1), celda(64, -1));

        long[] c = LodMalla.contar(r);

        assertEquals(48, c[0], "4 celdas x 4 + 8 lados de borde x 4");
        assertEquals(72, c[1], "4 celdas x 6 + 8 lados x 6");
    }

        /**
     * [DELTA] (2026-10-30) UN ESCALON ENTRE DOS CELDAS QUE EXISTEN SI PAGA PARED (modo BLOQUE).
     *
     * <p>El contrato anterior decia lo contrario porque `SUAVE` era el defecto: con las esquinas
     * suavizadas la superficie era continua y la pared quedaba como una franja oscura expuesta. Con
     * `BLOQUE` (ahora el defecto, porque es lo que hace que el LOD parezca Minecraft) la pared ES el
     * escalon: sin ella el escalon deja un hueco lateral, que es exactamente el bug de las placas
     * flotantes. Solo paga la celda ALTA, no las dos. `SUAVE` sigue como opcion, pero la bandera es
     * `static final` y no se puede cambiar dentro de un test; aqui se fija el camino por defecto. (o_-)</p>
     */
    @Test
    void unEscalonEntreCeldasSiPagaPared() {
        var r = rejilla(2, 1, 16, celda(64, -1), celda(70, -1));

        long[] c = LodMalla.contar(r);

        // 2 techos + 7 lados: A paga -x,-z,+z; B paga +x,-z,+z y la cara compartida que mira a A.
        assertEquals(36, c[0], "2 celdas x 4 + 7 lados x 4");
        assertEquals(54, c[1], "2 celdas x 6 + 7 lados x 6");
    }

    /** Una celda inundada anade su lamina de agua: 4 vertices y 2 triangulos mas. */
    @Test
    void elAguaAnadeSuLamina() {
        var r = rejilla(1, 1, 16, celda(50, 63));

        long[] c = LodMalla.contar(r);

        assertEquals(24, c[0], "4 techo + 4 lados de borde x 4 + 4 de agua");
        assertEquals(36, c[1], "6 + 24 + 6");
    }

    /** Agua por debajo del techo no se dibuja: no hay lamina flotante dentro del terreno. */
    @Test
    void elAguaPorDebajoDelTechoNoDibuja() {
        var r = rejilla(1, 1, 16, celda(70, 63));

        long[] c = LodMalla.contar(r);

        assertEquals(20, c[0], "4 techo + 4 lados de borde x 4, sin agua");
    }

    /** Una celda vacia no aporta nada: ni vertices ni indices. */
    @Test
    void laCeldaVaciaNoAportaNada() {
        var r = rejilla(2, 1, 16, celda(64, -1), LodProductor.Celda.VACIA);

        long[] c = LodMalla.contar(r);

        assertEquals(20, c[0], "solo la primera celda, con sus 4 lados de borde");
    }

    /**
     * Si no cabe en la arena se devuelve null en vez de escribir a medias. Un buffer corto en
     * silencio es un trozo de mundo que desaparece sin error.
     */
    @Test
    void siNoCabeDevuelveNull() {
        var r = rejilla(2, 2, 16, celda(64, -1), celda(64, -1), celda(64, -1), celda(64, -1));

        assertNull(LodMalla.construir(r, 47, 63), "necesita 48 vertices");
        assertNotNull(LodMalla.construir(r, 48, 63));
    }

    /** Los indices no se salen del rango de vertices: es lo primero que comprueba `uploadMesh`. */
    @Test
    void losIndicesApuntanDentroDelBuffer() {
        var r = rejilla(2, 2, 16, celda(64, -1), celda(65, -1), celda(66, -1), celda(67, -1));

        var m = LodMalla.construir(r, 10_000, 63);

        assertNotNull(m);
        assertEquals(0, m.nIndices() % 3, "multiplo de 3 o no son triangulos");

        for (int i = 0; i < m.nIndices(); i++) {
            int idx = m.indices().getInt(i * 4);
            assertTrue(idx >= 0 && idx < m.nVertices(), "indice " + idx + " fuera de 0.." + m.nVertices());
        }
    }

    /** Las posiciones van RELATIVAS a la base de la rejilla y dentro del rango del quantize. */
    @Test
    void lasPosicionesCabenEnElRangoDelQuantize() {
        var r = new LodProductor.Rejilla(4096, 4096, 64, 2, 2,
                new LodProductor.Celda[]{celda(-64, -1), celda(320, -1), celda(0, -1), celda(70, -1)});

        var m = LodMalla.construir(r, 10_000, 63);

        assertNotNull(m);

        for (int i = 0; i < m.nVertices(); i++) {
            float x = m.vertices().getFloat(i * 16);
            float y = m.vertices().getFloat(i * 16 + 4);
            float z = m.vertices().getFloat(i * 16 + 8);

            assertTrue(x >= 0 && x <= 65535, "x=" + x);
            assertTrue(z >= 0 && z <= 65535, "z=" + z);
            // quantizeY suma 2048 y recorta a 0..65535 => el rango real de Y es -2048..63487.
            assertTrue(y >= -2048 && y <= 63487, "y=" + y);
        }
    }

    /** El color provisional distingue agua, arena, hierba, piedra y nieve. */
    @Test
    void elColorProvisionalDistingueAguaArenaHierbaPiedraYNieve() {
        int luz = LUZ << 24;

        assertEquals(luz | 0x3F76E4, LodMalla.colorDe(50, 63, 63), "agua");
        assertEquals(luz | 0xDBCE9E, LodMalla.colorDe(63, -1, 63), "arena (bajo el nivel del mar + 2)");
        assertEquals(luz | 0x6A9B3A, LodMalla.colorDe(70, -1, 63), "hierba");
        assertEquals(luz | 0x7F7F7F, LodMalla.colorDe(100, -1, 63), "piedra");
        assertEquals(luz | 0xE8E8E8, LodMalla.colorDe(150, -1, 63), "nieve");
    }

    /** La capacidad de la arena se publica para poder decidir el radio sin adivinar. */
    @Test
    void laCapacidadDeLaArenaEsLaQueDiceElCalculo() {
        // [DELTA] (2026-10-31) LA ARENA SON 64 MB (eran 16): MEDIDO 31-10, con 16 MB el anillo
        // entero del LOD costaba el 172 % de la arena y el 75 % del LOD se quedaba SIN DIBUJAR.
        // OJO: el vertice INTERNO son 20 B (no 16), asi que 64 MB son 3.355.443 vertices (landmine
        // 64). Y el numero sale de la MISMA propiedad que lee `CalderaBridge`, asi que las dos
        // copias no se pueden separar sin que este test lo diga. (o_O)
        int mb = Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 64));

        assertEquals(mb * 1024 * 1024 / LodMalla.BYTES_VERTICE_INTERNO, LodMalla.ARENA_VERTICES,
                "los MB de la arena / los B del vertice interno");
        assertEquals(3_355_443, LodMalla.ARENA_VERTICES, "64 MB / 20 B por vertice interno");
        assertEquals(838_860, LodMalla.ARENA_VERTICES / 4, "celdas si todas fueran solo techo");
    }
}
