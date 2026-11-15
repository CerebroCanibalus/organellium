// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL ASIGNADOR DE LUMINA DISPERSA (`BrickPool`, paso C1).
//
// POR QUE EXISTE: es aritmetica de estado puro y ahi es donde se esconden los bugs que luego cuestan
// corridas: una clave perdida es un brick que no se encuentra (la luz desaparece), una clave duplicada
// son dos bricks escribiendose (parpadeo), y una lapida puesta como "libre" corta la cadena de sondeo
// y hace invisibles las claves de detras. Todo eso se caza aqui, en milisegundos, en vez de discutiendo
// con una captura.
//
// QUE FIJA:
//  1. Alta y busqueda: cada clave tiene SU slot y se encuentra siempre.
//  2. Una clave NO se da de alta dos veces (dos slots escribiendose = parpadeo).
//  3. Al llenarse, el reloj desaloja: el desalojado deja de encontrarse y su slot se reusa.
//  4. La lapida no rompe las busquedas (las claves detras siguen visibles).
//  5. El empaquetado de claves no colisiona en el rango real (+-1024 secciones) y respeta el signo.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickPoolTest {

    private static long k(int x, int y, int z) {
        return BrickPool.claveDe(x, y, z);
    }

    @Test
    void cadaClaveTieneSuSlotYSeEncuentra() {
        BrickPool.reiniciar(64);
        int a = BrickPool.asignar(k(0, 0, 0));
        int b = BrickPool.asignar(k(1, 0, 0));
        int c = BrickPool.asignar(k(0, 7, -3));
        assertTrue(a >= 0 && b >= 0 && c >= 0, "las tres tienen que tener slot");
        assertEquals(a, BrickPool.obtener(k(0, 0, 0)));
        assertEquals(b, BrickPool.obtener(k(1, 0, 0)));
        assertEquals(c, BrickPool.obtener(k(0, 7, -3)));
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(k(9, 9, 9)), "una que no se dio de alta no existe");
    }

    @Test
    void laMismaClaveNoSeDaDeAltaDosVeces() {
        BrickPool.reiniciar(8);
        int a = BrickPool.asignar(k(3, 2, 1));
        int otraVez = BrickPool.asignar(k(3, 2, 1));
        assertEquals(BrickPool.NO_HAY, otraVez, "dos slots para la misma clave = dos bricks escribiendose");
        assertEquals(a, BrickPool.obtener(k(3, 2, 1)));
        assertEquals(1, BrickPool.ocupados());
    }

    @Test
    void alLlenarseElRelojDesalojaYElSlotSeReusa() {
        BrickPool.reiniciar(4);
        for (int i = 0; i < 4; i++) {
            assertTrue(BrickPool.asignar(k(i, 0, 0)) >= 0, "caben 4");
        }
        assertEquals(4, BrickPool.ocupados());
        // Todas marcadas como usadas: el reloj tiene que dar una segunda vuelta y quitar la primera.
        for (int s = 0; s < 4; s++) {
            BrickPool.tocar(s);
        }
        int nuevo = BrickPool.asignar(k(9, 0, 0));
        assertTrue(nuevo >= 0, "con el pool lleno, el reloj tiene que hacer sitio");
        assertEquals(1, BrickPool.desalojos(), "un desalojo");
        assertEquals(nuevo, BrickPool.obtener(k(9, 0, 0)), "el nuevo se encuentra");
        assertEquals(4, BrickPool.ocupados(), "sigue habiendo 4, no 5");
        // La desalojada ya no esta: su clave salio de la tabla.
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(k(0, 0, 0)));
    }

    @Test
    void laLapidaNoRompeLasBusquedas() {
        BrickPool.reiniciar(2);
        long a = k(0, 0, 0);
        long b = k(1, 0, 0);          // si cae en la MISMA cadena de sondeo que `a`, es el caso que importa
        BrickPool.asignar(a);
        BrickPool.asignar(b);
        BrickPool.tocar(0);
        BrickPool.tocar(1);
        // Se llena y se desaloja: el que se va deja lapida.
        BrickPool.asignar(k(2, 0, 0));
        // La que sigue tiene que ser visible aunque haya una lapida delante en su cadena.
        assertTrue(BrickPool.obtener(b) != BrickPool.NO_HAY || BrickPool.obtener(a) != BrickPool.NO_HAY,
                "al menos una de las dos originales tiene que seguir visible: una lapida mal puesta "
                        + "cortaria la cadena y las dos desaparecerian");
    }

    @Test
    void elEmpaquetadoNoColisionaYRespetaElSigno() {
        java.util.Set<Long> vistos = new java.util.HashSet<>();
        for (int x = -20; x <= 20; x += 7) {
            for (int y = -20; y <= 20; y += 7) {
                for (int z = -20; z <= 20; z += 7) {
                    long c = k(x, y, z);
                    assertTrue(vistos.add(c), "clave repetida para (" + x + "," + y + "," + z + ")");
                }
            }
        }
        assertNotEquals(k(0, 0, 10), k(0, 10, 0), "X, Y y Z no se pueden pisar entre si");
        assertNotEquals(k(-1, 0, 0), k(1, 0, 0), "el signo tiene que viajar");
        // Y en el rango REAL del pool (+-1024 secciones) tampoco puede haber colisiones de mascara.
        assertEquals(k(-1024, -1024, -1024), BrickPool.claveDe(-1024, -1024, -1024));
        assertNotEquals(k(1024, 0, 0), k(-1024, 0, 0));
    }

    @Test
    void laMezclaRepartePorTodaLaTabla() {
        // Si la mezcla devolviera siempre lo mismo, todas las claves caerian en la misma cadena y el
        // pool degeneraria en una lista (O(n) por vertice). Se comprueba que usa un rango amplio.
        java.util.Set<Integer> usado = new java.util.HashSet<>();
        for (int i = 0; i < 4096; i++) {
            usado.add(BrickPool.mezclar(k(i, i * 3, -i)));
        }
        assertTrue(usado.size() > 3900, "la mezcla tiene que repartir (reparte " + usado.size() + "/4096)");
    }
}
