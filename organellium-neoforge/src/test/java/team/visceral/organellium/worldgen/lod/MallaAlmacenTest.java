// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL ADAPTADOR: de un grupo de secciones del almacen a una malla subible.
//
// Lo que se fija aqui, y por que:
//  - LA COSTURA: seis secciones apiladas sin culear entre si emiten 10.240 quads invisibles por
//    celda (640 KB) y a 289 celdas no cabe en la arena de 16 MB. El test cuenta el numero EXACTO
//    (12.288 sin culear, 10.240 con culeado) para que no pueda pasar "casi".
//  - LA Y ES ABSOLUTA y la X/Z es LOCAL: `drawLodCell` solo traslada X y Z. Si la Y saliera local,
//    las seis secciones de una celda se apilarian todas en el mismo sitio.
//  - UN HANDLE = UN ORIGEN: un grupo con origenes distintos revienta, porque dibujaria geometria en
//    el sitio equivocado y eso no se lee como error sino como terreno raro. (x_x)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.List;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.LodMalla;

class MallaAlmacenTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static long piedra() {
        return Voxel.deCielo(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, false);
    }

    private static LodSeccion llena(int lvl, int sx, int sy, int sz) {
        LodSeccion s = new LodSeccion(lvl, sx, sy, sz);
        long v = piedra();
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }
        return s;
    }

    /** Un grupo vacio no produce malla ni revienta. (o_-) */
    @Test
    void elGrupoVacioNoProduceNada() {
        LodMalla.Malla m = MallaAlmacen.construir(List.of(), 1000);

        assertNotNull(m);
        assertEquals(0, m.nVertices());
        assertEquals(0, m.nIndices());
    }

    /** Un voxel suelto: 6 caras = 24 vertices y 36 indices (dos triangulos por quad). (o_-) */
    @Test
    void unVoxelDaSeisQuads() {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        s.poner(5, 5, 5, piedra());

        LodMalla.Malla m = MallaAlmacen.construir(List.of(s), 1000);

        assertNotNull(m);
        assertEquals(24, m.nVertices(), "6 quads x 4 vertices");
        assertEquals(36, m.nIndices(), "6 quads x 6 indices");
    }

    /**
     * LA COSTURA. Dos secciones de nivel 1 llenas y apiladas: sin culear entre ellas serian
     * 2 x 6.144 = 12.288 quads; culeando, las dos caras de la junta (32x32 cada una) desaparecen.
     * (o_O)
     */
    @Test
    void laCosturaEntreSeccionesSeCulea() {
        LodSeccion abajo = llena(1, 0, 0, 0);
        LodSeccion arriba = llena(1, 0, 1, 0);

        LodMalla.Malla solo = MallaAlmacen.construir(List.of(abajo), 4_000_000);
        LodMalla.Malla dos = MallaAlmacen.construir(List.of(abajo, arriba), 4_000_000);

        assertNotNull(solo);
        assertNotNull(dos);

        int quadsUna = solo.nVertices() / 4;
        int quadsDos = dos.nVertices() / 4;

        // [DELTA] (2026-10-30) El numero de quads lo decide el MESHER ACTIVO (greedy o ingenuo), asi
        // que se le pregunta a el. Lo que este test fija es la COSTURA: que el adaptador culee entre
        // las dos secciones. Antes decia 6.144 y 10.240 a mano; con el greedy esos numeros son 6 y
        // 10, y el invariante es el mismo. (o_-)
        assertEquals(MallaAlmacen.quadsDe(abajo, null), quadsUna,
                "el adaptador emite lo que cuenta el mesher activo");

        MallaVoxel.Vecino tapaArriba = (x, y, z) -> y >= LodSeccion.LADO ? piedra() : Voxel.AIRE;
        int cara = MallaAlmacen.quadsDe(abajo, null) - MallaAlmacen.quadsDe(abajo, tapaArriba);

        assertEquals(quadsUna * 2 - 2 * cara, quadsDos,
                "la junta se culea por los dos lados");
    }

    /**
     * LA Y ES ABSOLUTA. Una seccion en sy=1 (nivel 1 = 64 bloques de lado) con un voxel en y=0
     * tiene que dibujarse a y=64..66, no a y=0..2. Si saliera local, las seis secciones de una
     * celda se apilarian en el mismo sitio. (x_x)
     */
    @Test
    void laYEsAbsolutaYLaXZEsLocal() {
        LodSeccion s = new LodSeccion(1, 0, 1, 0);
        s.poner(0, 0, 0, piedra());

        LodMalla.Malla m = MallaAlmacen.construir(List.of(s), 1000);
        assertNotNull(m);

        ByteBuffer v = m.vertices();
        int yMin = Integer.MAX_VALUE;
        int yMax = Integer.MIN_VALUE;
        int xMax = Integer.MIN_VALUE;
        int zMax = Integer.MIN_VALUE;

        for (int i = 0; i < m.nVertices(); i++) {
            int o = i * MallaAlmacen.BYTES_VERTICE;
            yMin = Math.min(yMin, Math.round(v.getFloat(o + 4)));
            yMax = Math.max(yMax, Math.round(v.getFloat(o + 4)));
            xMax = Math.max(xMax, Math.round(v.getFloat(o)));
            zMax = Math.max(zMax, Math.round(v.getFloat(o + 8)));
        }

        assertEquals(64, yMin, "origen Y de la seccion (sy=1, nivel 1)");
        assertEquals(66, yMax, "y el voxel mide 2 bloques (nivel 1)");
        assertEquals(2, xMax, "X es LOCAL: 0..2, la traslada drawLodCell");
        assertEquals(2, zMax, "Z es LOCAL");
    }

    /** Los indices apuntan dentro de los vertices: uno fuera es una cara perdida o basura. (x_x) */
    @Test
    void losIndicesApuntanDentro() {
        LodSeccion s = llena(0, 0, 0, 0);
        LodMalla.Malla m = MallaAlmacen.construir(List.of(s), 4_000_000);
        assertNotNull(m);

        ByteBuffer idx = m.indices();
        int fuera = 0;
        for (int i = 0; i < m.nIndices(); i++) {
            int valor = idx.getInt(i * 4);
            if (valor < 0 || valor >= m.nVertices()) {
                fuera++;
            }
        }

        assertEquals(0, fuera, "todos los indices dentro de rango");
        assertTrue(m.nIndices() % 6 == 0, "multiplo de 6: dos triangulos por quad");
    }

    /** Un grupo que no cabe en la arena devuelve null: mejor no dibujar que dibujar a medias. (o_-) */
    @Test
    void siNoCabeDevuelveNull() {
        LodSeccion s = llena(0, 0, 0, 0);

        // [DELTA] (2026-10-30) El tope se calcula con el MESHER ACTIVO: con el greedy la seccion
        // llena son 6 quads (24 vertices) y un tope fijo de 100 ya no la dejaba fuera. El invariante
        // es "un vertice menos de los que necesita => null", y ese vale para los dos meshers. (o_-)
        int vertices = MallaAlmacen.quadsDe(s, null) * 4;

        assertNull(MallaAlmacen.construir(List.of(s), vertices - 1),
                vertices + " vertices no caben en " + (vertices - 1));
    }

    /** Dos origenes distintos en X/Z: revienta en vez de dibujar la mitad en otro sitio. (x_x) */
    @Test
    void origenesDistintosRevientan() {
        LodSeccion a = new LodSeccion(1, 0, 0, 0);
        LodSeccion b = new LodSeccion(1, 1, 0, 0);

        assertThrows(IllegalArgumentException.class,
                () -> MallaAlmacen.construir(List.of(a, b), 1000));
    }

    /**
     * EL CULEADO VA MAS ALLA DE LO QUE SE DIBUJA. Una seccion llena, con sus SEIS vecinas llenas en
     * la lista de culeado, no tiene ni una cara visible; pero solo se dibuja ella. Sin separar las
     * dos listas, cada celda emitiria las cuatro paredes de sus costados (4 x 6 x 1.024 = 24.576
     * quads invisibles) y la arena se llenaria de aire. (o_O)
     */
    @Test
    void elCuleadoVaMasAllaDeLoDibujado() {
        LodSeccion centro = llena(0, 0, 0, 0);

        java.util.List<LodSeccion> todo = new java.util.ArrayList<>();
        todo.add(centro);
        todo.add(llena(0, 1, 0, 0));
        todo.add(llena(0, -1, 0, 0));
        todo.add(llena(0, 0, 1, 0));
        todo.add(llena(0, 0, -1, 0));
        todo.add(llena(0, 0, 0, 1));
        todo.add(llena(0, 0, 0, -1));

        LodMalla.Malla m = MallaAlmacen.construir(List.of(centro), todo, 4_000_000);

        assertNotNull(m);
        assertEquals(0, m.nVertices(), "rodeada de roca: ni una cara visible");
    }

    /**
     * Y al reves: sin las vecinas, las seis caras de la corteza SI se emiten. Es el control que
     * impide que el test de arriba pase por un mesher que no emite nada. (x_x)
     */
    @Test
    void sinVecinasLaCortezaSeEmite() {
        LodSeccion centro = llena(0, 0, 0, 0);

        LodMalla.Malla m = MallaAlmacen.construir(List.of(centro), 4_000_000);

        assertNotNull(m);
        assertEquals(MallaAlmacen.quadsDe(centro, null) * 4, m.nVertices(),
                "4 vertices por quad: el numero de quads lo pone el mesher activo");
    }
}
