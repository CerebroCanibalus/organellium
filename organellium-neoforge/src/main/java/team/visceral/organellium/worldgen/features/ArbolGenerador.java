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
     * @param radioCopa  radio maximo de la copa (el `radius` del FoliagePlacer de vanilla)
     * @param copaDesde  SOLO forma loca: a partir de que altura (0 = base) empieza la copa
     * @param estadoTronco id del tronco
     * @param estadoHoja   id de la hoja
     * @param copaAltura  alto de la copa (el `foliageHeight` de vanilla)
     * @param copaOffset  fila de arranque de la copa respecto de la punta del tronco (`offset`)
     * @param forma       que planificador de copa se reproduce (BLOB / SPRUCE / PINE)
     */
    public record Tipo(String id, int alturaMin, int alturaMax, int radioCopa, int copaDesde,
                       int estadoTronco, int estadoHoja, int copaAltura, int copaOffset, int forma) {

        /**
         * [DELTA] (2026-11-11) CONSTRUCTOR DE 7 ARGUMENTOS: el de los tests y el de la forma loca
         * (que no usa nada de esto). Por defecto, la copa del roble: `BlobFoliagePlacer(radius 2,
         * offset 0, height 3)`. (o_-)
         */
        public Tipo(String id, int alturaMin, int alturaMax, int radioCopa, int copaDesde,
                    int estadoTronco, int estadoHoja) {
            this(id, alturaMin, alturaMax, radioCopa, copaDesde, estadoTronco, estadoHoja,
                    3, 0, FORMA_BLOB);
        }
    }

    /** [DELTA] (2026-11-11) LOS TRES PLANIFICADORES DE COPA QUE SE REPRODUCEN. (o_-) */
    public static final int FORMA_BLOB = 0;    // roble, abedul (BlobFoliagePlacer)
    public static final int FORMA_SPRUCE = 1;  // abeto (SpruceFoliagePlacer)
    public static final int FORMA_PINE = 2;    // pino (PineFoliagePlacer)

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

        // --- COPA ---
        int r0 = Math.max(1, tipo.radioCopa());
        int desvioX = entero(semilla, 1, 3) - 1;
        int desvioZ = entero(semilla, 2, 3) - 1;
        int extraCopa = entero(semilla, 3, 2);
        int cumbre = alto + 1;
        // [DELTA] (2026-11-11) FORMA "LOCA": intacta, es la que pidio el jugador (ver FORMA_LOCA).
        // Se conserva tal cual para que el arbol gracioso siga siendo el de antes. (o_-)
        if (formaLoca) {
            int rMax = r0 + extraCopa;
            int desdeLoca = Math.max(0, tipo.copaDesde());
            for (int dy = desdeLoca; dy <= cumbre; dy++) {
                int d = cumbre - dy;
                int r = Math.min(rMax, d);
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (r > 0 && Math.abs(dx) == r && Math.abs(dz) == r) {
                            continue; // esquinas fuera: copa redondeada, no cubo
                        }
                        poner(salida, recortados, baseX + dx + desvioX, baseY + dy,
                                baseZ + dz + desvioZ, tipo.estadoHoja(),
                                minX, minY, minZ, maxX, maxY, maxZ);
                    }
                }
            }
            return new Salida(salida, recortados[0]);
        }

        // [DELTA] (2026-11-11) LA COPA ES LA DE VANILLA, PORTADA. El General: "deberias revisar
        // como se hacen los arboles en vanilla para adaptarlo a nuestra version GPU". Se reproduce
        // el algoritmo de los planificadores de verdad, no una forma inventada:
        //   - las FILAS salen de `createFoliage` de cada planificador (que radio tiene cada fila y
        //     cuantas filas hay): `BlobFoliagePlacer`, `SpruceFoliagePlacer` y `PineFoliagePlacer`
        //     (`build/_extract/net/minecraft/world/level/levelgen/feature/foliageplacers/`);
        //   - el RECORTE DE ESQUINAS es el de `shouldSkipLocationSigned` de cada uno (Blob:
        //     |dx|==|dz|==r y (nextInt(2)==0 || fila==0); Spruce/Pine: |dx|==|dz|==r y r > 0);
        //   - la copa arranca en `alto + offset` (la punta del tronco) y el tronco NO se pisa:
        //     `tryPlaceLeaf` de vanilla solo escribe en aire o en bloques reemplazables;
        //   - el tronco es el de `StraightTrunkPlacer`: `alto` bloques verticales con el anclaje de
        //     la copa en la punta.
        // Lo UNICO que no es de vanilla es el dado: el `RandomSource` de la decoracion no se puede
        // replicar dentro del kernel, asi que se usa el hash posicional, que da la MISMA
        // distribucion (`nextInt(2)` -> un bit del hash). (^o^)
        int radio = Math.max(0, tipo.radioCopa());
        int alturaCopa = Math.max(1, tipo.copaAltura());
        int offset = tipo.copaOffset();
        // DOS BLOQUES LIBRES BAJO LA COPA (pedido del General): si el tronco es corto, la copa SUBE
        // entera en vez de bajar hasta el suelo. No cambia la SILUETA, solo su altura. (o_-)
        int fondo = alto + offset - alturaCopa;
        int subida = Math.max(0, 2 - fondo);
        switch (tipo.forma()) {
            case FORMA_SPRUCE -> {
                int i = entero(semilla, 4, 2);      // vanilla: `nextInt(2)`
                int j = 1;
                int k = 0;
                for (int l = offset; l >= -alturaCopa; l--) {
                    fila(salida, recortados, semilla, tipo, baseX, baseY, baseZ, alto,
                            alto + l + subida, i, l, minX, minY, minZ, maxX, maxY, maxZ);
                    if (i >= j) {
                        i = k;
                        k = 1;
                        j = Math.min(j + 1, radio);
                    } else {
                        i++;
                    }
                }
            }
            case FORMA_PINE -> {
                int i = 0;
                for (int l = offset; l >= offset - alturaCopa; l--) {
                    fila(salida, recortados, semilla, tipo, baseX, baseY, baseZ, alto,
                            alto + l + subida, i, l, minX, minY, minZ, maxX, maxY, maxZ);
                    if (i >= 1 && l == offset - alturaCopa + 1) {
                        i--;
                    } else if (i < radio) {
                        i++;
                    }
                }
            }
            default -> {
                // BLOB (roble / abedul): `j = max(radius + radiusOffset - 1 - i / 2, 0)`
                for (int l = offset; l >= offset - alturaCopa; l--) {
                    int r = Math.max(radio - 1 - l / 2, 0);
                    fila(salida, recortados, semilla, tipo, baseX, baseY, baseZ, alto,
                            alto + l + subida, r, l, minX, minY, minZ, maxX, maxY, maxZ);
                }
            }
        }

        return new Salida(salida, recortados[0]);
    }

    /**
     * [DELTA] (2026-11-11) UNA FILA DE LA COPA, tal como la pone vanilla.
     *
     * <p>Es el equivalente de `FoliagePlacer.placeLeavesRow` + `tryPlaceLeaf`:
     * <ul>
     *   <li>recorre el cuadrado de lado `2r + 1`;</li>
     *   <li>aplica el recorte de esquinas de `shouldSkipLocation<T>`, que es lo que le da a la copa
     *       de vanilla su borde redondeado y suave (Blob: 1 de cada 2 en el vertice y ninguna en la
     *       fila superior; Spruce/Pine: todas);</li>
     *   <li>y NO escribe sobre el tronco (vanilla: `tryPlaceLeaf` solo en aire o reemplazable).</li>
     * </ul>
     * El dado es el hash posicional: `(h &amp; 1) == 0` es el `nextInt(2) == 0` de vanilla. (x_x)</p>
     */
    private static void fila(List<Bloque> salida, int[] recortados, long semilla, Tipo tipo,
                             int baseX, int baseY, int baseZ, int alto,
                             int y, int r, int fila,
                             int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (Math.abs(dx) == r && Math.abs(dz) == r) {
                    if (tipo.forma() == FORMA_BLOB) {
                        long h = sortear(semilla,
                                4096 + (fila & 63) * 8192 + (dx + 32) * 128 + (dz + 32));
                        if ((h & 1L) == 0L || fila == 0) {
                            continue;
                        }
                    } else if (r > 0) {
                        continue;
                    }
                }
                if (dx == 0 && dz == 0 && y < alto) {
                    continue;   // el tronco no se pisa
                }
                poner(salida, recortados, baseX + dx, baseY + y, baseZ + dz, tipo.estadoHoja(),
                        minX, minY, minZ, maxX, maxY, maxZ);
            }
        }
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