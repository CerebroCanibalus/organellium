// [DELTA] (2026-10-28) - Module: neoforge
//
// A1 DEL PLAN: ORAUCLO CPU DEL GENERADOR DE ARBOLES NUEVO.
//
// NO es un port de `TreeFeature`. Es un generador PROPIO, con tres garantias y ninguna promesa de
// parecerse bit a bit a Mojang (criterio L11-L12: determinismo y contratos, no identidad).
//
//   (1) DETERMINISMO: `(semilla, posicion, tipo)` -> siempre los mismos bloques. El PRNG es un hash
//       posicional sin estado, asi que no hay orden de consumo que preservar ni stream que compartir.
//   (2) FRONTERAS: el generador recibe un margen y no lo pasa. Si una copa se sale, se recorta y se
//       CUENTA (`recortados`), nunca se escribe fuera.
//   (3) FORMA: tronco de pie y copa conexa. Se comprueba en el test, no se supone.
//
// POR QUE IDs Y NO `BlockState`: el destino es un kernel. Un `BlockState` no cabe en VRAM; un id si.
// El mapeo id -> estado lo hace quien aplica (el resolutor). Asi el mismo oraculo y el mismo kernel
// hablan el mismo idioma desde el primer dia.
//
// Este oraculo ES la puerta: el kernel tendra que dar `difs=0` contra el, igual que
// `EstructurasLcg.kernelCoincideConElOraculoCpu` (n=1024, CPU=28, GPU=28). Contra vanilla NO se
// compara, porque no se esta replicando vanilla. (^o^)
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.List;

public final class ArbolGenerador {

    /** Un bloque generado: posicion empaquetada y id de estado. (mu_mu) */
    public record Bloque(long pos, int estado) {
    }

    /**
     * Parametros de UN tipo de arbol. Nada de placeres recursivos: forma y numeros.
     *
     * @param alturaMin  altura minima del tronco (incluye el bloque base)
     * @param alturaMax  altura maxima del tronco
     * @param radioCopa  radio maximo de la copa
     * @param copaDesde  a partir de que altura (0 = base) empieza la copa
     * @param estadoTronco id del tronco
     * @param estadoHoja   id de la hoja
     */
    public record Tipo(String id, int alturaMin, int alturaMax, int radioCopa, int copaDesde,
                       int estadoTronco, int estadoHoja) {
    }

    /** Resultado: bloques + lo que se recorto por frontera (deuda visible, no silenciosa). (o_-) */
    public record Salida(List<Bloque> bloques, int recortados) {
    }

    /**
     * [DELTA] (2026-11-07) LA FORMA "LOCA" ({@code organellium.arboles.forma.loca}, APAGADA).
     *
     * <p><b>QUE ES</b>: la forma ANTERIOR del arbol, la que estiraba la copa con el tronco. Un
     * jugador la pidio como opcion porque le hacia gracia, asi que se conserva detras de un
     * interruptor (menu Worldgen, solo con LENIN; tambien {@code -D...=true}).</p>
     *
     * <p><b>EL DEFECTO QUE ARREGLA EL DEFAULT</b>: la copa nacia en {@code copaDesde}, que se
     * calcula con {@code alturaMin} (el tronco MAS CORTO posible), pero el tronco real puede medir
     * hasta {@code alturaMax}. Resultado: cada bloque extra de tronco alargaba la copa UNA capa, y
     * como el radio se satura en {@code rMax}, las capas extra salian a ancho MAXIMO => un tubo de
     * hojas con un pincho de 1 bloque encima. Medido con los numeros reales de un roble (tronco
     * 5..7, radio 2): el arbol de 7 llevaba 6 capas de copa, 4 de ellas a ancho 21, contra las 4
     * capas (21, 21, 5, 1) que da la copa anclada al tronco. Eso es "el arbol enlongado con puntas
     * raras".</p>
     *
     * <p>OJO: los dos caminos (este oraculo y {@code arboles.cl}) tienen que dar lo MISMO, o la
     * puerta {@code difs=0} se rompe. El kernel recibe el modo en {@code params[17]}. (x_x)</p>
     */
    public static final boolean FORMA_LOCA = team.visceral.organellium.glue.config
            .OrganelliumFlags.getBoolean("organellium.arboles.forma.loca", false);

    private ArbolGenerador() {
    }

    // ------------------------------------------------------------------
    // PRNG: splitmix64 posicional. Sin estado, sin orden, una sola entrada.
    // ------------------------------------------------------------------

    /** Mezcla un estado en un long. Determinista y barato: la version GPU es identica. (o_O) */
    public static long mezclar(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Semilla de UN arbol: (semilla del chunk, indice de feature, posicion). Posicional. (o_-) */
    public static long semillaDe(long semillaChunk, int indice, int x, int z) {
        long s = mezclar(semillaChunk ^ (0x2545F4914F6CDD1DL * (indice + 1L)));
        return mezclar(s ^ (0x27D4EB2F165667C5L * x) ^ (0x165667B19E3779F9L * z));
    }

    /** El siguiente long de un arbol: cada uso lleva su propio indice, asi no hay orden. (o_-) */
    public static long sortear(long semilla, int i) {
        return mezclar(semilla + 0x9E3779B97F4A7C15L * (i + 1L));
    }

    /** Entero en [0, n). (o_O) */
    public static int entero(long semilla, int i, int n) {
        return n <= 0 ? 0 : (int) Math.floorMod(sortear(semilla, i) >>> 1, (long) n);
    }

    // ------------------------------------------------------------------
    // Generacion
    // ------------------------------------------------------------------

    /**
     * Genera UN arbol.
     *
     * @param semilla  la de `semillaDe(...)`
     * @param baseX    x del bloque base (el de abajo del tronco)
     * @param baseY    y del bloque base
     * @param baseZ    z del bloque base
     * @param tipo     parametros
     * @param minX..maxZ  margen permitido (frontera de la celda); fuera de ahi se recorta
     */
    public static Salida generar(long semilla, int baseX, int baseY, int baseZ, Tipo tipo,
                                 int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return generar(semilla, baseX, baseY, baseZ, tipo,
                minX, minY, minZ, maxX, maxY, maxZ, FORMA_LOCA);
    }

    /**
     * [DELTA] (2026-11-07) La generacion con el modo de forma EXPLICITO. Existe para que las
     * puertas puedan medir las DOS formas sin tocar un {@code static final} global (landmine 92:
     * un test que fija estaticos globales envenena el JVM). El camino de produccion es el de
     * arriba, que lee {@link #FORMA_LOCA}. (^o^)
     */
    static Salida generar(long semilla, int baseX, int baseY, int baseZ, Tipo tipo,
                          int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                          boolean formaLoca) {
        List<Bloque> salida = new ArrayList<>(64);
        int[] recortados = {0};

        int alto = tipo.alturaMin()
                + entero(semilla, 0, Math.max(1, tipo.alturaMax() - tipo.alturaMin() + 1));

        // --- TRONCO: de pie, del bloque base hacia arriba ---
        for (int dy = 0; dy < alto; dy++) {
            poner(salida, recortados, baseX, baseY + dy, baseZ, tipo.estadoTronco(),
                    minX, minY, minZ, maxX, maxY, maxZ);
        }

        // --- COPA: capas que se estrechan. Regla PROPIA (no la de vanilla): radio = R - (dy - desde)/2
        int r0 = Math.max(1, tipo.radioCopa());
        // VARIACION SIN ROMPER LA CONECTIVIDAD: la copa se descentra 1 bloque como mucho. Con
        // |desvio| <= r0 la columna del tronco sigue dentro de la copa, asi que nada queda flotando
        // y no hace falta poda (que en un kernel no tiene sitio). (o_-)
        int desvioX = entero(semilla, 1, 3) - 1;
        int desvioZ = entero(semilla, 2, 3) - 1;
        int extraCopa = entero(semilla, 3, 2);
        int rMax = r0 + extraCopa;
        // [DELTA] (2026-11-01) EL VERTICE VA UN BLOQUE POR ENCIMA DEL TRONCO (vanilla) y el radio
        // CRECE hacia abajo: 0 -> 1 -> 2 -> rMax. Antes la capa mas ancha caia en la punta del tronco
        // y no habia NADA encima => copas cortadas a cuchillo ("arboles sin puntas"). (x_x)
        int cumbre = alto + 1;
        // [DELTA] (2026-11-07) LA COPA SE ANCLA AL TRONCO REAL: `cumbre` sale de `alto`, asi que la
        // copa ocupa SIEMPRE las mismas `rMax + 1` capas y el tronco crece por DEBAJO de ella. La
        // formula vieja (`copaDesde`, calculado con `alturaMin`) estiraba la copa con cada bloque
        // extra de tronco y la convertia en un tubo con pincho (ver FORMA_LOCA). (^o^)
        int desde = formaLoca
                ? Math.max(0, tipo.copaDesde())
                : Math.max(1, cumbre - (rMax + 1));
        // [DELTA] (2026-11-07) RUIDO: sin esto la copa es una PIRAMIDE PERFECTA (el General: "se
        // ven muy predecibles, como de piramide; en vanilla son caoticas"). Dos cosas:
        //   (1) UNA capa (elegida por semilla, ni la punta ni la de abajo) ENCOGE un bloque: la
        //       silueta deja de ser un cono liso. UNA y no "1 de cada 3": con 1/3 habia arboles a
        //       los que les faltaba el 70 % de la copa (medido), y eso no es natural, es un
        //       esqueleto.
        //   (2) El anillo exterior se deshilacha (ver abajo).
        // Las dos se indexan por `d` (la capa contada desde el VERTICE) y no por `dy`, para que la
        // copa dependa SOLO de (semilla, rMax) y no de la altura del tronco: si dependiera de `dy`,
        // el mismo arbol con tronco mas largo tendria otra copa y la puerta
        // `laCopaNoSeEstiraConElTronco` se rompe. (x_x)
        int capas = rMax + 2;
        int encogida = formaLoca ? -1 : 2 + entero(semilla, 5, Math.max(1, capas - 3));
        for (int dy = desde; dy <= cumbre; dy++) {
            int d = cumbre - dy;                 // 0 en el vertice
            int r = Math.min(rMax, d);
            // Solo de `r >= 2` hacia abajo: si encogiera la punta (r=1 -> 0) quedaria un CUELLO de
            // 1x1 entre la copa y el vertice (se vio en el volcado ASCII). (x_x)
            if (!formaLoca && d == encogida && r >= 2) {
                r--;
            }
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    // esquinas fuera: copa redondeada, no cubo
                    if (r > 0 && Math.abs(dx) == r && Math.abs(dz) == r) {
                        continue;
                    }
                    // (2) EL BORDE SE DESHILACHA: 1 de cada 3 bloques del ANILLO exterior no se
                    // pone (1 de cada 4 con r=1: ahi el anillo son 4 bloques y con 1/3 se quedaba
                    // en un par de hojas sueltas). El CUADRADO INTERIOR (|dx|,|dz| <= r-1) queda
                    // SIEMPRE entero, y cada bloque del anillo tiene vecino hacia dentro => nada
                    // flota y la copa sigue conexa (`laCopaEsConexaYNadaFlota`). (o_-)
                    if (!formaLoca && r > 0
                            && (Math.abs(dx) == r || Math.abs(dz) == r)
                            && (sortear(semilla,
                                    256 + (d & 63) * 1024 + (dx + 8) * 32 + (dz + 8)) >>> 1)
                                    % (r == 1 ? 4 : 3) == 0) {
                        continue;
                    }

                    poner(salida, recortados, baseX + dx + desvioX, baseY + dy, baseZ + dz + desvioZ, tipo.estadoHoja(),
                            minX, minY, minZ, maxX, maxY, maxZ);
                }
            }
        }

        return new Salida(salida, recortados[0]);
    }

    /**
     * PODA DE HOJAS HUERFANAS (determinista, sin orden).
     *
     * <p>El test la exigio: la regla de "1 hueco de cada 8" puede eliminar el unico vecino de una hoja
     * y dejarla FLOTANDO. Se poda hasta punto fijo: una hoja sin ningun vecino en el conjunto sale.
     * Converge en 2-3 pasadas porque cada una solo puede quitar, nunca anadir. (x_x)</p>
     */
    private static List<Bloque> podarHuerfanas(List<Bloque> original) {
        List<Bloque> actual = original;
        for (int pasada = 0; pasada < 8; pasada++) {
            java.util.HashSet<Long> posiciones = new java.util.HashSet<>(actual.size() * 2);
            for (Bloque b : actual) {
                posiciones.add(b.pos());
            }
            List<Bloque> siguientes = new ArrayList<>(actual.size());
            boolean quite = false;
            for (Bloque b : actual) {
                if (!tieneVecino(b.pos(), posiciones)) {
                    quite = true;
                    continue;
                }
                siguientes.add(b);
            }
            actual = siguientes;
            if (!quite) {
                break;
            }
        }
        return actual;
    }

    private static boolean tieneVecino(long pos, java.util.Set<Long> posiciones) {
        int x = desX(pos);
        int y = desY(pos);
        int z = desZ(pos);
        return posiciones.contains(empaquetar(x + 1, y, z))
                || posiciones.contains(empaquetar(x - 1, y, z))
                || posiciones.contains(empaquetar(x, y + 1, z))
                || posiciones.contains(empaquetar(x, y - 1, z))
                || posiciones.contains(empaquetar(x, y, z + 1))
                || posiciones.contains(empaquetar(x, y, z - 1));
    }

    /** Anade si cabe; si no cabe, cuenta. Silencioso NUNCA: `recortados` es la deuda visible. (x_x) */
    private static void poner(List<Bloque> salida, int[] recortados,
                              int x, int y, int z, int estado,
                              int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
            recortados[0]++;
            return;
        }
        salida.add(new Bloque(empaquetar(x, y, z), estado));
    }

    /**
     * Empaquetado: se DELEGA en `BlockPos.asLong`, que ya maneja Y NEGATIVA (12 bits con extension de
     * signo). Inventar el layout aqui obligo a corregirlo una vez: `y & 0xFFF` sin signo rompe todo
     * el mundo por debajo de y=0. (x_x)
     */
    public static long empaquetar(int x, int y, int z) {
        return net.minecraft.core.BlockPos.asLong(x, y, z);
    }

    /** Desempaqueta a BlockPos (delegando en BlockPos, que maneja Y negativa). (o_-) */
    public static net.minecraft.core.BlockPos desdeEmpaquetado(long p) {
        return net.minecraft.core.BlockPos.of(p);
    }

    public static int desX(long p) {
        return net.minecraft.core.BlockPos.getX(p);
    }

    public static int desY(long p) {
        return net.minecraft.core.BlockPos.getY(p);
    }

    public static int desZ(long p) {
        return net.minecraft.core.BlockPos.getZ(p);
    }
}