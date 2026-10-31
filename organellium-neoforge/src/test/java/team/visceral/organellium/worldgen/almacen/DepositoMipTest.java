// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL MIP EN EL DEPOSITO: una celda entra a nivel 0, sale a nivel 1.
//
// POR QUE: MEDIDO 30-10 con el paseador a radio 8, el almacen escribio 144 celdas y desalojo 1936
// secciones. A nivel 0 una celda son 12,58 MB y el presupuesto (256 MB) da 21: el paseador y el
// presupuesto se pelean y ninguno sirve. El nivel 0 es un BUFFER DE PASO; lo que se guarda es el
// mip, 8x mas pequeno por nivel. Con nivel 1 el presupuesto pasa de 21 celdas a ~170, que es el
// radio que el LOD necesita. (o_O)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.lod.LodSeccion;

class DepositoMipTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /**
     * Una celda del kombinat: 64x64 bloques y 384 de alto (el mundo entero), empezando en (0,-64,0).
     * Es lo que produce el coral de verdad, no una seccion suelta. (o_-)
     */
    private static OrganelliumCoralEscritura.Cuadro celda() {
        return celda(0, 0, 192);
    }

    /** La misma celda en otra posicion: 64x64 bloques, terreno hasta y=127. (o_-) */
    private static OrganelliumCoralEscritura.Cuadro celda(int startX, int startZ) {
        return celda(startX, startZ, 192);
    }

    /**
     * Una celda con el terreno hasta la capa local {@code capas} (0 = y=-64).
     *
     * <p>El parametro es lo que permite reproducir el bug de la superficie: con el terreno acabando
     * a media altura, la seccion de nivel 0 de arriba es TODO AIRE y no se crea. (x_x)</p>
     */
    private static OrganelliumCoralEscritura.Cuadro celda(int startX, int startZ, int capas) {
        OrganelliumCoralEscritura.Paleta paleta = new OrganelliumCoralEscritura.Paleta();
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());

        int bx = 64;
        int by = 384;
        int bz = 64;
        byte[] ids = new byte[bx * by * bz];
        for (int y = 0; y < capas && y < by; y++) {
            for (int z = 0; z < bz; z++) {
                for (int x = 0; x < bx; x++) {
                    ids[x + bx * (y + by * z)] = (byte) piedra;
                }
            }
        }
        return new OrganelliumCoralEscritura.Cuadro(startX, -64, startZ, bx, by, bz, paleta, ids);
    }

    private static void esperar(long objetivo) throws InterruptedException {
        long limite = System.nanoTime() + 20_000_000_000L;
        while (Deposito.escritas() < objetivo && System.nanoTime() < limite) {
            Thread.sleep(5L);
        }
    }

    /**
     * La celda entra a nivel 0 y SALE a nivel 1: el nivel 0 se suelta entero. (o_O)
     */
    @Test
    void elNivel0SeSueltaCuandoSuPadreExiste() throws InterruptedException {
        long antes = Deposito.escritas();

        Deposito.publicar(celda());
        esperar(antes + 1);

        assertEquals(antes + 1, Deposito.escritas(), "el hilo no volco la celda");
        assertEquals(0, Deposito.fallos(), "el volcado no debe fallar");

        Almacen a = Deposito.ver();
        assertNotNull(a, "el almacen debe existir");

        // Nivel 1: 64x64 bloques de lado = UNA seccion por franja de 64 de alto; la roca esta en la
        // mitad de abajo del mundo (y=-64..127), asi que las franjas -1 y 0 tienen bloque.
        assertNotNull(a.siExiste(1, 0, -1, 0), "el padre de la franja de abajo existe");

        // Y el nivel 0 de esa misma zona ya no esta: se solto al construir el padre.
        assertNull(a.siExiste(0, 0, -2, 0), "el nivel 0 se tira cuando el padre esta");
        assertNull(a.siExiste(0, 0, -1, 0), "tambien la de arriba");
    }

    /** Y el padre no esta vacio: tiene la roca de sus hijos. (o_-) */
    @Test
    void elPadreLlevaElTerrenoDeSusHijos() throws InterruptedException {
        long antes = Deposito.escritas();
        Deposito.publicar(celda());
        esperar(antes + 1);

        Almacen a = Deposito.ver();
        LodSeccion padre = a.siExiste(1, 0, -1, 0);
        assertNotNull(padre, "el padre existe");

        // El padre de la franja py=-1 cubre y=-64..-1, que es TODO roca en este cuadro: la seccion
        // entera. Si el mip se hubiera saltado hijos o desplazado, aqui faltaria terreno. (o_-)
        assertEquals(LodSeccion.VOLUMEN, padre.noAire(),
                "la franja de abajo (y=-64..-1) es roca entera");
    }

    /**
     * EL NIVEL 2 EXISTE CUANDO HAY 2x2 CELDAS. Un nivel 2 es de 128 bloques de lado: en planta son
     * 2x2 celdas y en Y dos franjas de nivel 1. Sin el no se puede dibujar lejos (la arena son
     * 16 MB y a nivel 1 solo caben ~20 columnas). (o_O)
     */
    @Test
    void elNivel2ApareceConCuatroCeldas() throws InterruptedException {
        long antes = Deposito.escritas();

        Deposito.publicar(celda(0, 0));
        Deposito.publicar(celda(64, 0));
        Deposito.publicar(celda(0, 64));
        Deposito.publicar(celda(64, 64));
        esperar(antes + 4);

        assertEquals(antes + 4, Deposito.escritas(), "el hilo no volco las cuatro celdas");

        Almacen a = Deposito.ver();
        assertNotNull(a, "el almacen debe existir");

        LodSeccion n2 = a.siExiste(2, 0, 0, 0);

        assertNotNull(n2, "con 2x2 celdas tiene que existir el nivel 2 de la banda y=0..127");
        assertTrue(n2.listo(), "y marcado listo: sus ocho hijos de nivel 1 estan");
        assertEquals(LodSeccion.VOLUMEN, n2.noAire(),
                "y=0..127 es todo roca en estas celdas, entera");
    }

    /**
     * EL BUG DE LA SUPERFICIE: el terreno acaba a media altura y la seccion de nivel 0 de arriba es
     * TODO AIRE, asi que no se crea.
     *
     * <p>Si el mip exige "los ocho hijos", el padre que cubre la superficie NUNCA se construye y el
     * LOD pierde la tapa del terreno en esa celda: se ve el interior en sombra, que es un agujero
     * negro a lo lejos. MEDIDO 30-10 en el juego: `mips=280` para 128 celdas = 2,19 por celda,
     * cuando una celda con terreno deberia dar 2-3. Ausente tiene que significar AIRE. (x_x)</p>
     */
    @Test
    void elTerrenoQueAcabaAMediaAlturaConservaSuSeccionDeArriba() throws InterruptedException {
        long antes = Deposito.escritas();

        // Terreno de y=-64 a y=80 (144 capas): la seccion de nivel 0 de y=96..127 es todo aire.
        // [DELTA] CELDA PROPIA (128,128): el Deposito es un SINGLETON y los tests anteriores ya
        // escribieron la celda (0,0) con roca hasta y=127 => reescribirla deja bloques viejos y el
        // test mediria otra cosa. (x_x)
        Deposito.publicar(celda(128, 128, 144));
        esperar(antes + 1);

        Almacen a = Deposito.ver();
        assertNotNull(a);

        LodSeccion arriba = a.siExiste(1, 2, 1, 2);

        assertNotNull(arriba, "la franja y=64..127 tiene que existir aunque su mitad de arriba sea aire");
        assertTrue(arriba.listo(), "y estar terminada");

        // Roca de y=64 a y=80 = 16 bloques de los 64 de la franja = un cuarto del volumen.
        assertEquals(LodSeccion.VOLUMEN / 4, arriba.noAire(),
                "solo la parte baja de la franja tiene terreno");
    }
}
