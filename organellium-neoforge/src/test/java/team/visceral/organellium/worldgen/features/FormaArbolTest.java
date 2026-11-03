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
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class FormaArbolTest {

    /** Ancho de copa por altura relativa a la base. (o_-) */
    private static Map<Integer, Integer> anchos(List<ArbolGenerador.Bloque> bloques, int baseY) {
        Map<Integer, Integer> porAltura = new HashMap<>();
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
}
