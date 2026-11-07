// [DELTA] (2026-10-28) - Module: neoforge
//
// A1 del plan `docs/plans/arboles-gpu.md`: las TRES puertas del oraculo CPU del generador nuevo.
//
//   determinismo  -> dos pasadas con la misma semilla dan los MISMOS bloques
//   forma         -> tronco de pie y copa conexa (no hay hojas flotando)
//   fronteras     -> NADA fuera del margen; lo recortado se CUENTA
//
// Contra vanilla NO se compara: el arbol es nuestro por decision de diseno (L11-L12: determinismo y
// contratos, no identidad). La puerta del kernel sera `difs=0` contra ESTE oraculo, como
// `EstructurasLcg.kernelCoincideConElOraculoCpu`. (^o^)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ArbolGeneradorTest {

    private static final ArbolGenerador.Tipo ROBLE =
            new ArbolGenerador.Tipo("roble", 4, 6, 2, 3, 100, 200);

    @Test
    void dosPasadasDanLosMismosBloques() {
        long semilla = ArbolGenerador.semillaDe(1024L, 7, 13, -5);
        ArbolGenerador.Salida a = ArbolGenerador.generar(semilla, 13, 64, -5, ROBLE,
                -64, -64, -64, 64, 319, 64);
        ArbolGenerador.Salida b = ArbolGenerador.generar(semilla, 13, 64, -5, ROBLE,
                -64, -64, -64, 64, 319, 64);
        assertEquals(a.bloques().size(), b.bloques().size(), "tamano");
        for (int i = 0; i < a.bloques().size(); i++) {
            assertEquals(a.bloques().get(i), b.bloques().get(i), "bloque " + i);
        }
    }

    @Test
    void semillasDistintasDanArbolesDistintos() {
        long s1 = ArbolGenerador.semillaDe(1024L, 7, 13, -5);
        long s2 = ArbolGenerador.semillaDe(1024L, 8, 13, -5);
        ArbolGenerador.Salida a = ArbolGenerador.generar(s1, 0, 64, 0, ROBLE, -64, -64, -64, 64, 319, 64);
        ArbolGenerador.Salida b = ArbolGenerador.generar(s2, 0, 64, 0, ROBLE, -64, -64, -64, 64, 319, 64);
        assertTrue(!a.bloques().equals(b.bloques()), "dos indices de feature no pueden dar el mismo arbol");
    }

    @Test
    void elTroncoEstaDePieYSobreLaBase() {
        long semilla = ArbolGenerador.semillaDe(99L, 0, 5, 5);
        ArbolGenerador.Salida s = ArbolGenerador.generar(semilla, 5, 60, 5, ROBLE, -64, -64, -64, 64, 319, 64);
        Set<Long> tronco = new HashSet<>();
        for (ArbolGenerador.Bloque b : s.bloques()) {
            if (b.estado() == ROBLE.estadoTronco()) {
                tronco.add(b.pos());
            }
        }
        // el bloque base SIEMPRE es tronco, y el tronco es continuo de base hacia arriba
        assertTrue(tronco.contains(ArbolGenerador.empaquetar(5, 60, 5)), "el bloque base debe ser tronco");
        int alto = 0;
        while (tronco.contains(ArbolGenerador.empaquetar(5, 60 + alto, 5))) {
            alto++;
        }
        assertTrue(alto >= ROBLE.alturaMin(), "tronco demasiado corto: " + alto);
        assertTrue(alto <= ROBLE.alturaMax(), "tronco demasiado alto: " + alto);
    }

    @Test
    void laCopaEsConexaYNadaFlota() {
        long semilla = ArbolGenerador.semillaDe(7L, 1, 0, 0);
        ArbolGenerador.Salida s = ArbolGenerador.generar(semilla, 0, 64, 0, ROBLE, -64, -64, -64, 64, 319, 64);
        Set<Long> todo = new HashSet<>();
        for (ArbolGenerador.Bloque b : s.bloques()) {
            todo.add(b.pos());
        }
        // toda hoja tiene al menos un vecino en el conjunto (tronco o hoja): nada flota
        int huerfanas = 0;
        for (ArbolGenerador.Bloque b : s.bloques()) {
            if (b.estado() != ROBLE.estadoHoja()) {
                continue;
            }
            int x = ArbolGenerador.desX(b.pos());
            int y = ArbolGenerador.desY(b.pos());
            int z = ArbolGenerador.desZ(b.pos());
            boolean vecino = todo.contains(ArbolGenerador.empaquetar(x + 1, y, z))
                    || todo.contains(ArbolGenerador.empaquetar(x - 1, y, z))
                    || todo.contains(ArbolGenerador.empaquetar(x, y + 1, z))
                    || todo.contains(ArbolGenerador.empaquetar(x, y - 1, z))
                    || todo.contains(ArbolGenerador.empaquetar(x, y, z + 1))
                    || todo.contains(ArbolGenerador.empaquetar(x, y, z - 1));
            if (!vecino) {
                huerfanas++;
            }
        }
        assertEquals(0, huerfanas, "hojas flotando");
    }

    @Test
    void nadaSeSaleDelMargenYLoRecortadoSeCuenta() {
        long semilla = ArbolGenerador.semillaDe(3L, 2, 0, 0);
        // margen MINIMO: solo la columna del tronco y 2 de alto => la copa tiene que recortarse
        ArbolGenerador.Salida s = ArbolGenerador.generar(semilla, 0, 64, 0, ROBLE, 0, 64, 0, 0, 66, 0);
        for (ArbolGenerador.Bloque b : s.bloques()) {
            int x = ArbolGenerador.desX(b.pos());
            int y = ArbolGenerador.desY(b.pos());
            int z = ArbolGenerador.desZ(b.pos());
            assertTrue(x == 0 && z == 0, "se salio en X/Z");
            assertTrue(y >= 64 && y <= 66, "se salio en Y");
        }
        assertTrue(s.recortados() > 0, "el recorte tiene que contarse, no ser silencioso");
    }

    @Test
    void elPrngEsPosicionalYNoTieneEstado() {
        // mismo indice -> mismo valor, siempre, sin importar el orden de las llamadas
        long s = ArbolGenerador.semillaDe(1L, 0, 0, 0);
        long a = ArbolGenerador.sortear(s, 5);
        long b = ArbolGenerador.sortear(s, 9);
        long a2 = ArbolGenerador.sortear(s, 5);
        assertEquals(a, a2, "el PRNG no puede depender del orden");
        assertTrue(a != b, "indices distintos deben dar valores distintos");
    }

    @Test
    void diezMilArbolesSinUnaSolaViolacionDeForma() {
        ArbolGenerador.Tipo[] tipos = {
                new ArbolGenerador.Tipo("roble", 4, 6, 2, 3, 100, 200),
                new ArbolGenerador.Tipo("abedul", 5, 7, 2, 3, 101, 201),
                new ArbolGenerador.Tipo("pino", 7, 11, 1, 4, 102, 202),
        };
        int violaciones = 0;
        long bloques = 0;
        for (int i = 0; i < 10_000; i++) {
            ArbolGenerador.Tipo tipo = tipos[i % tipos.length];
            long semilla = ArbolGenerador.semillaDe(1024L + i, i * 7, i * 13, -i * 11);
            ArbolGenerador.Salida s = ArbolGenerador.generar(semilla, i * 13, 64, -i * 11, tipo,
                    -400000, 0, -400000, 400000, 319, 400000);
            bloques += s.bloques().size();
            // tronco de pie sobre la base
            boolean baseTronco = false;
            int alto = 0;
            for (ArbolGenerador.Bloque b : s.bloques()) {
                if (b.estado() != tipo.estadoTronco()) {
                    continue;
                }
                if (b.pos() == ArbolGenerador.empaquetar(i * 13, 64, -i * 11)) {
                    baseTronco = true;
                }
                alto++;
            }
            if (!baseTronco || alto < tipo.alturaMin() || alto > tipo.alturaMax()) {
                violaciones++;
                if (violaciones <= 3) {
                    System.out.println("[arboles] violacion tipo=" + tipo.id() + " base=" + baseTronco
                            + " alto=" + alto + " rango=" + tipo.alturaMin() + ".." + tipo.alturaMax());
                }
            }
            // nada fuera del margen (ya se comprueba arriba con el margen ancho: aqui, que el
            // recorte no se dispare en un margen realista)
            if (s.recortados() != 0) {
                violaciones++;
                if (violaciones <= 3) {
                    System.out.println("[arboles] recorte tipo=" + tipo.id() + " recortados=" + s.recortados());
                }
            }
        }
        System.out.println("[arboles] 10000 arboles bloques=" + bloques + " violaciones=" + violaciones);
        assertEquals(0, violaciones, "violaciones de forma en 10.000 arboles");
        // [DELTA] (2026-11-07) El umbral baja de 500k a 400k: el ruido de la copa (una capa que
        // encoge + borde deshilachado) quita ~3 % de bloques (medido: 481.601 con el ruido).
        // La puerta NO fija el volumen exacto: tiene que cazar un generador SIN copa (tronco y
        // nada mas = ~50k). 400k = ~40 bloques por arbol, que solo se alcanza con copa. (o_-)
        assertTrue(bloques > 400_000, "el generador tiene que producir volumen: " + bloques);
    }
}