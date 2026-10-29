// [DELTA] (2026-10-29) - Module: neoforge
//
// LA FORMA DEL ARBOL, MEDIDA. Una captura mostro copas como un disco flotando sobre un tronco pelado:
// el radio DECRECIA hacia arriba. Esto lo convierte en una puerta: el ancho de la copa en la parte
// alta tiene que ser >= el de la parte baja. Sin capturas y sin servidor. (^o^)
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

    @Test
    void laCopaSeEnsanchaHaciaArribaYNoAlReves() {
        // Parametros REALES de un roble (sonda `[arboles] forma`): 5..7 de tronco, radio 2, copa desde 3.
        ArbolGenerador.Tipo tipo = new ArbolGenerador.Tipo("test", 5, 7, 2, 3, 1, 2);
        int baseY = 64;
        ArbolGenerador.Salida salida = ArbolGenerador.generar(987654321L, 0, baseY, 0, tipo,
                -8, 0, -8, 8, 255, 8);
        Map<Integer, Integer> porAltura = anchos(salida.bloques(), baseY);

        assertTrue(!porAltura.isEmpty(), "el arbol no tiene hojas");

        int min = porAltura.keySet().stream().mapToInt(Integer::intValue).min().orElse(0);
        int max = porAltura.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);

        StringBuilder forma = new StringBuilder("\ncapa: hojas\n");
        for (int dy = min; dy <= max; dy++) {
            forma.append(String.format("  %2d: %s%n", dy, porAltura.getOrDefault(dy, 0)));
        }

        // La puerta es la MONOTONIA: el ancho no puede DECRECER al subir. Es exactamente "copa no
        // invertida", y el codigo viejo (radio decreciente hacia arriba) la rompe en la primera capa.
        int anterior = -1;
        for (int dy = min; dy <= max; dy++) {
            int ancho = porAltura.getOrDefault(dy, 0);
            assertTrue(anterior < 0 || ancho >= anterior,
                    "la copa se afila hacia arriba en dy=" + dy + " (" + anterior + " -> " + ancho + ")"
                            + forma);
            anterior = ancho;
        }
        assertTrue(porAltura.getOrDefault(max, 0) > porAltura.getOrDefault(min, 0),
                "la capa mas alta no es mas ancha que la mas baja" + forma);
    }
}
