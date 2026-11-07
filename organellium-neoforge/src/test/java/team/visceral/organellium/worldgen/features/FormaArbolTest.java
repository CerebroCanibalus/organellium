// [DELTA] (2026-10-29) - Module: neoforge
//
// LA FORMA DEL ARBOL, MEDIDA. Una captura mostro copas como un disco flotando sobre un tronco pelado.
// La primera version de esta puerta lo ataco al REVES: exigio que la copa se ENSANCHARA hacia arriba
// (`ancho` no decreciente al subir) y eso bendijo un sombrero plano sin punta. El General lo cazo en
// pregen ("las puntas de los arboles parecen estar desaparecidas").
//
// [DELTA] (2026-11-01) LO QUE AHORA SE EXIGE, que es lo que hace vanilla:
//   (1) hay hojas POR ENCIMA del ultimo bloque de tronco (el vertice), y
//   (2) la copa se AFILA hacia arriba (el ancho no CRECE al subir), y
//   (3) la capa mas alta es ESTRICTAMENTE mas estrecha que la mas ancha.
// Un sombrero plano falla (1) y (3); un disco invertido falla (2). Sin capturas y sin servidor. (^o^)
//
// [DELTA] (2026-11-07) Y (4) LA COPA NO SE ESTIRA CON EL TRONCO. El bug que reporto el General en
// LENIN ("arboles muy enlongados hacia arriba y con puntas raras"): la copa nacia en `copaDesde`,
// calculado con `alturaMin`, asi que cada bloque extra de tronco anadia una capa de copa a ancho
// MAXIMO => tubo + pincho. Ahora la copa se ancla al tronco REAL (`cumbre - (rMax + 1)`). El test
// compara el arbol CORTO y el LARGO: la copa tiene que medir lo mismo. (x_x)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class FormaArbolTest {

    /** Ancho de copa por altura relativa a la base. ORDENADO por dy (TreeMap): el perfil se compara
     *  capa a capa y un HashMap daria un orden arbitrario. (o_-) */
    private static Map<Integer, Integer> anchos(List<ArbolGenerador.Bloque> bloques, int baseY) {
        Map<Integer, Integer> porAltura = new TreeMap<>();
        for (ArbolGenerador.Bloque b : bloques) {
            if (b.estado() != 2) {
                continue; // solo hojas
            }
            BlockPos p = ArbolGenerador.desdeEmpaquetado(b.pos());
            porAltura.merge(p.getY() - baseY, 1, Integer::sum);
        }
        return porAltura;
    }

    /** Altura relativa del bloque de tronco mas alto. (o_-) */
    private static int techoDelTronco(List<ArbolGenerador.Bloque> bloques, int baseY) {
        int max = -1;
        for (ArbolGenerador.Bloque b : bloques) {
            if (b.estado() != 1) {
                continue;
            }
            max = Math.max(max, ArbolGenerador.desdeEmpaquetado(b.pos()).getY() - baseY);
        }
        return max;
    }

    @Test
    void laCopaSeAfilaHaciaArribaYTerminaEnUnVerticeSobreElTronco() {
        // Parametros REALES de un roble (sonda `[arboles] forma`): 5..7 de tronco, radio 2, copa desde 3.
        ArbolGenerador.Tipo tipo = new ArbolGenerador.Tipo("test", 5, 7, 2, 3, 1, 2);
        int baseY = 64;
        ArbolGenerador.Salida salida = ArbolGenerador.generar(987654321L, 0, baseY, 0, tipo,
                -8, 0, -8, 8, 255, 8);
        Map<Integer, Integer> porAltura = anchos(salida.bloques(), baseY);
        int techo = techoDelTronco(salida.bloques(), baseY);

        assertTrue(!porAltura.isEmpty(), "el arbol no tiene hojas");

        int min = porAltura.keySet().stream().mapToInt(Integer::intValue).min().orElse(0);
        int max = porAltura.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);

        StringBuilder forma = new StringBuilder("\ncapa: hojas  (techo del tronco en ")
                .append(techo).append(")\n");
        for (int dy = min; dy <= max; dy++) {
            forma.append(String.format("  %2d: %s%n", dy, porAltura.getOrDefault(dy, 0)));
        }

        // (1) EL VERTICE: tiene que haber hojas por ENCIMA del ultimo tronco. Sin esto la copa esta
        // cortada a cuchillo a la altura del tronco, que es exactamente el bug reportado.
        assertTrue(max > techo,
                "no hay NADA de copa por encima del tronco (max=" + max + " techo=" + techo + ")"
                        + forma);

        // (2) SE AFILA HACIA ARRIBA: el ancho no puede CRECER al subir. El sombrero plano (la capa
        // mas ancha en la punta) lo rompe; el disco invertido tambien.
        int anterior = -1;
        for (int dy = min; dy <= max; dy++) {
            int ancho = porAltura.getOrDefault(dy, 0);
            assertTrue(anterior < 0 || ancho <= anterior,
                    "la copa se ENSANCHA hacia arriba en dy=" + dy + " (" + anterior + " -> " + ancho
                            + ")" + forma);
            anterior = ancho;
        }

        // (3) La capa mas alta es ESTRICTAMENTE mas estrecha que la mas ancha: con (2) basta pedir
        // que no sean iguales, y eso descarta el cilindro de radio constante.
        int masAncha = porAltura.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        assertTrue(porAltura.getOrDefault(max, 0) < masAncha,
                "la capa mas alta es tan ancha como la mas ancha" + forma);
    }

    /**
     * [DELTA] (2026-11-07) LA PUERTA DEL BUG: la copa NO puede crecer con el tronco.
     *
     * <p>Se generan el arbol MAS CORTO y el MAS LARGO del mismo tipo y se comparan las capas de
     * copa. Con la formula vieja el largo tenia 2 capas mas (todas a ancho maximo) => "enlongado".
     * Aqui se exige: mismo numero de capas, mismo perfil y como mucho DOS capas a ancho maximo
     * (una copa conica no tiene tubo). (^o^)</p>
     */
    @Test
    void laCopaNoSeEstiraConElTronco() {
        // Roble: tronco 5..7 (alturaMin..alturaMax), radio 2. `copaDesde` es el de la formula vieja.
        ArbolGenerador.Tipo corto = new ArbolGenerador.Tipo("test", 5, 5, 2, 3, 1, 2);
        ArbolGenerador.Tipo largo = new ArbolGenerador.Tipo("test", 7, 7, 2, 3, 1, 2);
        int baseY = 64;

        List<ArbolGenerador.Bloque> a = ArbolGenerador.generar(424242L, 0, baseY, 0, corto,
                -8, 0, -8, 8, 255, 8).bloques();
        List<ArbolGenerador.Bloque> b = ArbolGenerador.generar(424242L, 0, baseY, 0, largo,
                -8, 0, -8, 8, 255, 8).bloques();

        Map<Integer, Integer> ca = anchos(a, baseY);
        Map<Integer, Integer> cb = anchos(b, baseY);

        assertTrue(ca.size() == cb.size(),
                "la copa del arbol largo tiene otra altura: corto=" + ca.size() + " largo=" + cb.size()
                        + "\n" + ca + "\n" + cb);
        // OJO: `TreeMap.Values.equals` no compara por valor (es la vista, no una lista) => se copia
        // a ArrayList, que si compara elemento a elemento. (x_x)
        assertEquals(new java.util.ArrayList<>(ca.values()), new java.util.ArrayList<>(cb.values()),
                "el PERFIL de la copa cambia con la altura del tronco\n" + ca + "\n" + cb);

        int masAncha = cb.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        long aTope = cb.values().stream().filter(v -> v == masAncha).count();
        assertTrue(aTope <= 2, "la copa tiene " + aTope + " capas a ancho maximo (tubo) " + cb);
    }

    /**
     * [DELTA] (2026-11-07) LA FORMA "LOCA" SE CONSERVA: es la que el jugador pidio guardar.
     *
     * <p>Con {@code formaLoca=true} el arbol largo SI tiene que estirar la copa (es el defecto
     * original). Si esta puerta se pone roja, la opcion graciosa dejo de ser la de antes. (mu_mu)</p>
     */
    @Test
    void laFormaLocaConservaElArbolEstirado() {
        ArbolGenerador.Tipo largo = new ArbolGenerador.Tipo("test", 7, 7, 2, 3, 1, 2);
        int baseY = 64;

        Map<Integer, Integer> normal = anchos(ArbolGenerador.generar(424242L, 0, baseY, 0, largo,
                -8, 0, -8, 8, 255, 8, false).bloques(), baseY);
        Map<Integer, Integer> loca = anchos(ArbolGenerador.generar(424242L, 0, baseY, 0, largo,
                -8, 0, -8, 8, 255, 8, true).bloques(), baseY);

        assertTrue(loca.size() > normal.size(),
                "la forma loca ya no estira la copa: normal=" + normal.size() + " loca=" + loca.size()
                        + "\n" + normal + "\n" + loca);
    }
}
