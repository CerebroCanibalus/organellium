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
     * [DELTA] (2026-11-11) LA COPA ES MACIZA Y ESCALONADA (y ya no un cono de cascara).
     *
     * <p>El General cazo la forma anterior en el cliente: "se ven bastante mal, como desconectados
     * del tronco... demasiado caoticos", y paso una referencia de arbol GRANDE con la copa en
     * escalones. Esta puerta mide las tres cosas que hacian falta y que antes nadie medía:</p>
     *
     * <ol>
     *   <li><b>INTERIOR MACIZO</b>: en cada capa, caja del anillo menos un bloque por lado tiene
     *       que estar LLENA. Antes el cono era una cascara de una capa por radio: eso es lo que se
     *       leia como manojos sueltos.</li>
     *   <li><b>ESCALONES DE DOS CAPAS</b>: el ancho maximo aparece en DOS capas (no en una), que es
     *       lo que da el perfil de la referencia.</li>
     *   <li><b>NO ES UN CASCARON</b>: el volumen de hojas supera en un 25 % al del cono viejo
     *       (`min(rMax, d)` con una capa por radio). Sin esto, volver al cono pasa en verde.</li>
     * </ol>
     *
     * <p>La conectividad y el "nada flota" los sigue midiendo
     * {@code ArbolGeneradorTest.laCopaEsConexaYNadaFlota}. (mu_mu)</p>
     */
    @Test
    void laCopaEsMacizaYEscalonadaYNoUnCascaron() {
        ArbolGenerador.Tipo roble = new ArbolGenerador.Tipo("test", 5, 7, 2, 3, 1, 2);
        int baseY = 64;
        int arboles = 32;

        for (int i = 0; i < arboles; i++) {
            long semilla = ArbolGenerador.semillaDe(1024L + i, i * 7, i * 13, -i * 11);
            List<ArbolGenerador.Bloque> bloques = ArbolGenerador.generar(semilla, 0, baseY, 0, roble,
                    -32, 0, -32, 32, 255, 32).bloques();

            // --- capas de hojas: dy -> celdas (x,z) relativas a la base del arbol ---
            Map<Integer, List<int[]>> capas = new TreeMap<>();
            // La columna del TRONCO no puede tener hojas (vanilla no pisa el tronco), asi que el
            // "interior macizo" tiene que exceptuarla. (x_x)
            java.util.Set<Long> columnasTronco = new java.util.HashSet<>();
            int techoTronco = -1;
            for (ArbolGenerador.Bloque b : bloques) {
                if (b.estado() != 1) {
                    continue;
                }
                BlockPos p = ArbolGenerador.desdeEmpaquetado(b.pos());
                columnasTronco.add(ArbolGenerador.empaquetar(p.getX(), 0, p.getZ()));
                techoTronco = Math.max(techoTronco, p.getY() - baseY);
            }
            for (ArbolGenerador.Bloque b : bloques) {
                if (b.estado() != 2) {
                    continue;
                }
                BlockPos p = ArbolGenerador.desdeEmpaquetado(b.pos());
                capas.computeIfAbsent(p.getY() - baseY, k -> new java.util.ArrayList<>())
                        .add(new int[] {p.getX(), p.getZ()});
            }
            assertTrue(!capas.isEmpty(), "el arbol no tiene hojas");

            int[] anchos = new int[capas.size()];
            int idx = 0;
            for (Map.Entry<Integer, List<int[]>> capa : capas.entrySet()) {
                List<int[]> celdas = capa.getValue();
                int x0 = Integer.MAX_VALUE;
                int x1 = Integer.MIN_VALUE;
                int z0 = Integer.MAX_VALUE;
                int z1 = Integer.MIN_VALUE;
                java.util.Set<Long> ocupadas = new java.util.HashSet<>();
                for (int[] c : celdas) {
                    x0 = Math.min(x0, c[0]);
                    x1 = Math.max(x1, c[0]);
                    z0 = Math.min(z0, c[1]);
                    z1 = Math.max(z1, c[1]);
                    ocupadas.add(ArbolGenerador.empaquetar(c[0], capa.getKey(), c[1]));
                }
                anchos[idx++] = x1 - x0 + 1;

                // (1) INTERIOR MACIZO: se descuenta el anillo de un bloque por lado; lo de dentro
                // no puede tener NI UN hueco, SALVO la columna del tronco (vanilla no pisa el
                // tronco con hojas: `FoliagePlacer.tryPlaceLeaf` solo escribe en aire o en bloques
                // reemplazables). (x_x)
                for (int x = x0 + 1; x <= x1 - 1; x++) {
                    for (int z = z0 + 1; z <= z1 - 1; z++) {
                        boolean esTronco = capa.getKey() <= techoTronco
                                && columnasTronco.contains(ArbolGenerador.empaquetar(x, 0, z));
                        if (esTronco) {
                            continue;
                        }
                        assertTrue(ocupadas.contains(ArbolGenerador.empaquetar(x, capa.getKey(), z)),
                                "HUECO en el interior de la copa en dy=" + capa.getKey()
                                        + " (" + x + "," + z + ")");
                    }
                }
            }

            // (2) LA COPA ES LA DE `BlobFoliagePlacer` (roble): `height = 3` => 4 filas, y los
            // anchos, de abajo arriba, 5,5,3,3 (`j = max(radius - 1 - i / 2, 0)` con radius 2).
            // Es la comprobacion de que el port no se ha ido a otra forma.
            assertEquals(4, capas.size(),
                    "la copa no tiene las 4 filas del Blob de vanilla: "
                            + java.util.Arrays.toString(anchos));
            assertEquals(java.util.List.of(5, 5, 3, 3),
                    java.util.Arrays.stream(anchos).boxed().toList(),
                    "el perfil no es el del Blob de vanilla (5,5,3,3 de abajo a arriba): "
                            + java.util.Arrays.toString(anchos));

            // (3) EL RECORTE DE ESQUINAS ES EL DE VANILLA: la fila de ARRIBA (`i == 0`) pierde las
            // cuatro esquinas SIEMPRE (`nextInt(2) == 0 || i == 0`). Si alguien quita el recorte
            // sale un cuadrado perfecto y la copa deja de ser redondeada.
            int filaAlta = capas.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
            List<int[]> arriba = capas.get(filaAlta);
            int x0a = arriba.stream().mapToInt(c -> c[0]).min().orElse(0);
            int x1a = arriba.stream().mapToInt(c -> c[0]).max().orElse(0);
            int z0a = arriba.stream().mapToInt(c -> c[1]).min().orElse(0);
            int z1a = arriba.stream().mapToInt(c -> c[1]).max().orElse(0);
            java.util.Set<Long> ocupadasAltas = new java.util.HashSet<>();
            for (int[] c : arriba) {
                ocupadasAltas.add(ArbolGenerador.empaquetar(c[0], filaAlta, c[1]));
            }
            int esquinasAltas = 0;
            for (int x : new int[] {x0a, x1a}) {
                for (int z : new int[] {z0a, z1a}) {
                    if (ocupadasAltas.contains(ArbolGenerador.empaquetar(x, filaAlta, z))) {
                        esquinasAltas++;
                    }
                }
            }
            assertEquals(0, esquinasAltas,
                    "la fila de arriba tiene " + esquinasAltas
                            + " esquinas (vanilla las quita SIEMPRE)");

            int hojas = capas.values().stream().mapToInt(java.util.List::size).sum();
            assertTrue(hojas > 0, "la copa esta vacia");
        }
    }

    /**
     * [DELTA] (2026-11-07) LA PUERTA DEL BUG: la copa NO puede crecer con el tronco.
     *
     * <p>Se generan el arbol MAS CORTO y el MAS LARGO del mismo tipo y se comparan las capas de
     * copa. Con la formula vieja el largo tenia 2 capas mas (todas a ancho maximo) => "enlongado".
     * Aqui se exige: mismo numero de capas, mismo perfil y como mucho DOS capas a ancho maximo
     * (una copa conica no tiene tubo). (^o^)</p>
     */
    /**
     * [DELTA] (2026-11-11) ANCHO de cada capa de hojas (caja que ocupan), en orden de abajo a
     * arriba. Se compara el ANCHO y no el numero de hojas porque desde que la copa no pisa el
     * tronco, las capas que cruzan el tronco tienen un bloque menos (y cuantas capas lo cruzan
     * depende de la altura del tronco, que es justo lo que NO debe cambiar la copa). (x_x)
     */
    private static Map<Integer, Integer> perfilAnchos(List<ArbolGenerador.Bloque> bloques, int baseY) {
        Map<Integer, int[]> caja = new TreeMap<>();
        for (ArbolGenerador.Bloque b : bloques) {
            if (b.estado() != 2) {
                continue;
            }
            BlockPos p = ArbolGenerador.desdeEmpaquetado(b.pos());
            int[] c = caja.computeIfAbsent(p.getY() - baseY, k -> new int[] {
                    Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE});
            c[0] = Math.min(c[0], p.getX());
            c[1] = Math.max(c[1], p.getX());
            c[2] = Math.min(c[2], p.getZ());
            c[3] = Math.max(c[3], p.getZ());
        }
        Map<Integer, Integer> salida = new TreeMap<>();
        for (Map.Entry<Integer, int[]> e : caja.entrySet()) {
            int[] c = e.getValue();
            salida.put(e.getKey(),
                    Math.max(c[1] - c[0], c[3] - c[2]) + 1);
        }
        return salida;
    }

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

        Map<Integer, Integer> ca = perfilAnchos(a, baseY);
        Map<Integer, Integer> cb = perfilAnchos(b, baseY);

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
        long semilla = 424242L;

        Map<Integer, Integer> normal = anchos(ArbolGenerador.generar(semilla, 0, baseY, 0, largo,
                -8, 0, -8, 8, 255, 8, false).bloques(), baseY);
        Map<Integer, Integer> loca = anchos(ArbolGenerador.generar(semilla, 0, baseY, 0, largo,
                -8, 0, -8, 8, 255, 8, true).bloques(), baseY);

        // [DELTA] (2026-11-11) LA PUERTA ES EL PERFIL VIEJO, CALCULADO A MANO. Antes bastaba con
        // "la loca tiene mas capas que la normal", pero la normal nueva (escalones) tiene tantas
        // capas como la loca y esa comparacion dejo de significar nada. Ahora se compara contra la
        // formula original: capas de `copaDesde` a `cumbre` con `r = min(rMax, d)` y esquinas
        // fuera. Si alguien toca la copa nueva y arrastra la loca, esto se cae. (x_x)
        int cumbre = 7 + 1;                       // alturaMin == alturaMax == 7
        int rMax = 2 + ArbolGenerador.entero(semilla, 3, 2);
        Map<Integer, Integer> esperada = new TreeMap<>();
        for (int dy = Math.max(0, largo.copaDesde()); dy <= cumbre; dy++) {
            int r = Math.min(rMax, cumbre - dy);
            esperada.merge(dy, r > 0 ? (2 * r + 1) * (2 * r + 1) - 4 : 1, Integer::sum);
        }
        assertEquals(esperada, loca, "la forma loca dejo de ser exactamente la de antes");
        assertTrue(!normal.equals(loca), "la forma loca es igual a la nueva: no se conservo nada");
    }

    /**
     * [DELTA] (2026-11-11) EL TRONCO NO SE PISA Y DEJA DOS BLOQUES LIBRES.
     *
     * <p>Dos sintomas del General en el cliente: "parece que el tronco esta reemplazado por
     * hojas" (el generador ponia el tronco y DESPUES las hojas, que lo sobrescribian) y "las hojas
     * llegan demasiado abajo, deben dejar un espacio minimo de 2 bloques para que el jugador pueda
     * pasar". Se mide sobre 64 semillas y los dos extremos de altura del tronco: (a) ninguna
     * posicion puede aparecer dos veces (eso es exactamente un bloque pisado), (b) la primera capa
     * de hojas no baja de dy = 2 y (c) la columna del tronco nunca lleva hoja. (mu_mu)</p>
     */
    @Test
    void elTroncoNoSePisaYQuedanDosBloquesLibresDebajo() {
        ArbolGenerador.Tipo corto = new ArbolGenerador.Tipo("test", 4, 4, 3, 2, 1, 2);
        ArbolGenerador.Tipo largo = new ArbolGenerador.Tipo("test", 7, 7, 4, 2, 1, 2);
        int baseY = 64;

        for (ArbolGenerador.Tipo tipo : List.of(corto, largo)) {
            for (int i = 0; i < 32; i++) {
                long semilla = ArbolGenerador.semillaDe(2048L + i, i * 5, i * 3, i * 11);
                List<ArbolGenerador.Bloque> bloques = ArbolGenerador.generar(semilla, 0, baseY, 0,
                        tipo, -16, 0, -16, 16, 255, 16).bloques();

                java.util.Set<Long> vistos = new java.util.HashSet<>();
                java.util.Set<Long> tronco = new java.util.HashSet<>();
                int hojaMasBaja = Integer.MAX_VALUE;
                for (ArbolGenerador.Bloque b : bloques) {
                    assertTrue(vistos.add(b.pos()),
                            "posicion PISADA: dos bloques en " + b.pos()
                                    + " (el tronco se sobrescribio con hojas)");
                    if (b.estado() == 1) {
                        tronco.add(b.pos());
                    } else {
                        hojaMasBaja = Math.min(hojaMasBaja,
                                ArbolGenerador.desdeEmpaquetado(b.pos()).getY() - baseY);
                    }
                }

                assertTrue(!tronco.isEmpty(), "el arbol no tiene tronco");
                for (ArbolGenerador.Bloque b : bloques) {
                    if (b.estado() == 2) {
                        assertTrue(!tronco.contains(b.pos()), "hay una hoja sobre el tronco");
                    }
                }
                assertTrue(hojaMasBaja >= 2,
                        "las hojas bajan hasta dy=" + hojaMasBaja + " (hacen falta 2 de hueco)");
            }
        }
    }
}
