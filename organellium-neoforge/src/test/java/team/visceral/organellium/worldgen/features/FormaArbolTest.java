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
//
// [DELTA] (2026-11-07, segunda vuelta) Y (5) LA COPA TIENE RUIDO. El General: "se ven muy
// predecibles, como de piramide; en vanilla son caoticas". El perfil era `min(rMax, d)` exacto:
// un cono liso. Ahora 1 de cada 3 capas encoge y 1 de cada 3 bloques del anillo exterior no se
// pone. Con eso el perfil YA NO es monotono capa a capa (y no debe serlo: eso es lo natural), asi
// que la puerta pide la ENVOLVENTE (el maximo abajo) y una RUGOSIDAD minima, no la monotonia. (o_-)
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

        // (2) SE AFILA HACIA ARRIBA, EN ENVOLVENTE: con ruido el perfil ya NO es monotono capa a
        // capa (y no debe serlo: la monotonia exacta era la piramide). Lo que no puede pasar es que
        // la copa tenga su capa MAS ANCHA en la mitad de ARRIBA (sombrero plano / disco invertido).
        int masAncha = porAltura.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        int mitad = (min + max) / 2;
        boolean maximoAbajo = false;
        for (int dy = min; dy <= mitad; dy++) {
            if (porAltura.getOrDefault(dy, 0) == masAncha) {
                maximoAbajo = true;
            }
        }
        assertTrue(maximoAbajo, "la capa mas ancha de la copa esta ARRIBA (sombrero)" + forma);

        // (3) La capa mas alta es ESTRICTAMENTE mas estrecha que la mas ancha: eso descarta el
        // cilindro de radio constante.
        assertTrue(porAltura.getOrDefault(max, 0) < masAncha,
                "la capa mas alta es tan ancha como la mas ancha" + forma);
    }

    /**
     * [DELTA] (2026-11-07, segunda vuelta) LA COPA NO ES UNA PIRAMIDE PERFECTA.
     *
     * <p>El General: "se ven muy predecibles, como de piramide; en vanilla son caoticas". Se mide
     * contra el CONO EXACTO que salia antes (`min(rMax, d)` con las esquinas fuera) sobre 64
     * semillas: tiene que faltar una fraccion REAL de bloques (ruido) y no puede faltar tanto como
     * para dejar la copa rala. Sin esta puerta, volver al cono liso pasa en verde. (mu_mu)</p>
     */
    @Test
    void laCopaTieneRuidoYNoEsUnaPiramidePerfecta() {
        ArbolGenerador.Tipo roble = new ArbolGenerador.Tipo("test", 5, 7, 2, 3, 1, 2);
        int baseY = 64;
        int arboles = 64;
        double faltaMedia = 0;
        int identicosAlCono = 0;

        for (int i = 0; i < arboles; i++) {
            long semilla = ArbolGenerador.semillaDe(1024L + i, i * 7, i * 13, -i * 11);
            Map<Integer, Integer> copa = anchos(ArbolGenerador.generar(semilla, 0, baseY, 0, roble,
                    -32, 0, -32, 32, 255, 32).bloques(), baseY);

            // El cono PERFECTO de este arbol: rMax sale del mismo sorteo que usa el generador.
            int rMax = 2 + ArbolGenerador.entero(semilla, 3, 2);
            int capas = rMax + 2;
            int cono = 0;
            for (int d = 0; d < capas; d++) {
                int r = Math.min(rMax, d);
                cono += r > 0 ? (2 * r + 1) * (2 * r + 1) - 4 : 1;
            }
            int hojas = copa.values().stream().mapToInt(Integer::intValue).sum();
            if (hojas == cono) {
                identicosAlCono++;
            }
            faltaMedia += 1.0 - (double) hojas / cono;
        }

        double falta = faltaMedia / arboles;
        assertTrue(falta > 0.10,
                "la copa es el cono liso: solo falta " + String.format("%.1f %%", falta * 100));
        assertTrue(falta < 0.60,
                "la copa esta demasiado rala: falta " + String.format("%.1f %%", falta * 100));
        assertTrue(identicosAlCono < arboles / 4,
                identicosAlCono + " de " + arboles + " arboles son el cono perfecto");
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
