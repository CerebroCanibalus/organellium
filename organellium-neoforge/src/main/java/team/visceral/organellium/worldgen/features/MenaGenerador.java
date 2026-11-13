// [DELTA] (2026-11-12) - Module: neoforge
//
// ORACULO de `OreFeature` (ADR-0023, Fase 1 de las menas en GPU).
//
// POR QUE: las menas son el 47 % de FEATURES y FEATURES el 55,8 % del camino serial de un chunk
// (docs/analysis/features-censo-2026-11-12.md). Antes de escribir un kernel hay que tener un
// ORACULO en CPU que de EXACTAMENTE lo mismo que vanilla, y una puerta que lo demuestre.
//
// LO QUE SE PORTA, tal cual, de `net.minecraft.world.level.levelgen.feature.OreFeature`:
//   place  -> los 4 sorteos de la cabecera (nextFloat, nextInt(3) x2), el bucle de `getHeight`
//             (OCEAN_FLOOR_WG) que decide si el filon se intenta siquiera, y las cotas.
//   doPlace-> los `size` sub-bloques (nextDouble por sub-bloque), la PODA de esferas contenidas
//             y el recorrido del elipsoide en orden (x, y, z) con el `BitSet` de celdas ya vistas.
//   canPlaceOre -> `target.test` + `shouldSkipAirCheck` (que CONSUME un float si 0 < chance < 1).
//
// EL ORDEN DEL PRNG ES EL CONTRATO: el walk consume `nextFloat()` CONDICIONADO al resultado del
// test de target, asi que la secuencia depende de los datos. Por eso el oraculo aplica sus
// escrituras a una capa propia MIENTRAS recorre (vanilla escribe y luego lee vecinos ya escritos
// por la misma vena: el `isAdjacentToAir` de una celda ve lo que escribio la anterior).
//
// ETIQUETA DE LA PUERTA: `difs=0` contra vanilla. Mientras eso no este, no hay Fase 2.
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;

/**
 * [DELTA] (2026-11-12) El port CPU de `OreFeature`: mismas cuentas, mismas cotas, mismo orden de
 * PRNG. Devuelve las ESCRITURAS en vez de tocar el mundo, para que el mismo codigo sirva de
 * oraculo (comparar contra vanilla), de respaldo (aplicar) y de referencia del kernel.
 */
public final class MenaGenerador {

    /**
     * [DELTA] (2026-11-12) LO QUE EL ORACULO NECESITA DEL MUNDO, y nada mas. Son exactamente las
     * cinco cosas que usa `OreFeature`: leer un bloque, el heightmap OCEAN_FLOOR_WG, si una Y cae
     * fuera del mundo, y si se puede escribir. Todo lo demas (`BulkSectionAccess`, secciones,
     * refcounts) es la IMPLEMENTACION de vanilla, no su semantica. (o_-)
     */
    public interface Nivel {
        /** El bloque en esa posicion. */
        BlockState bloque(int x, int y, int z);

        /** `WorldGenRegion.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z)`. */
        int alturaOceano(int x, int z);

        /** `isOutsideBuildHeight(y)`. */
        boolean fueraDeAltura(int y);

        /** `ensureCanWrite(pos)`. */
        boolean puedoEscribir(int x, int y, int z);
    }

    /** [DELTA] Una escritura del filon: la celda y el estado que vanilla pondria. (o_-) */
    public record Escritura(int x, int y, int z, BlockState estado) {
    }

    // ------------------------------------------------------------------ grabadores (diagnostico)

    /**
     * [DELTA] (2026-11-12) GRABADOR DE DECISIONES: con esto puesto, el oraculo apunta, por cada
     * celda que somete al predicado y EN ORDEN, `(x, y, z, veredicto)`.
     *
     * <p><b>POR QUE EL VEREDICTO Y NO LAS ESCRITURAS</b>: comparar los estados que CAMBIAN en el
     * mundo es una puerta ROTA para las venas grandes. Diorita/granito/andesita/toba llevan
     * `size=64` y varias venas de la misma feature se pisan: vanilla escribe `diorite` sobre
     * `diorite`, que en el mundo es un no-op invisible, y el diff lo leia como "vanilla NADA".
     * Ese fue el residuo de 404 (0,82 %) que costo tres corridas. La decision, en cambio, es
     * exacta y es lo que gobierna el PRNG cuando `discard > 0`. (x_x)</p>
     */
    public static final ThreadLocal<List<int[]>> GRABAR = new ThreadLocal<>();

    private MenaGenerador() {
    }

    /**
     * [DELTA] (2026-11-12) Las escrituras de UNA colocacion de mena, o lista vacia si no planta.
     *
     * <p>Los sorteos se consumen en el MISMO orden que vanilla: en `place` un `nextFloat` y dos
     * `nextInt(3)`; en `doPlace` un `nextDouble` por sub-bloque; y en cada celda candidata que pasa
     * el test de target, un `nextFloat` si `0 < discardChanceOnAirExposure < 1`. Si el llamador
     * reutiliza el `rng` para la siguiente colocacion, la secuencia sigue cuadrando. (^o^)</p>
     */
    public static List<Escritura> place(OreConfiguration cfg, RandomSource rng, BlockPos origen,
                                        Nivel nivel) {
        if (cfg == null || cfg.targetStates.isEmpty()) {
            return List.of();
        }
        float f = rng.nextFloat() * (float) Math.PI;
        float f1 = (float) cfg.size / 8.0F;
        int i = Mth.ceil(((float) cfg.size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double d0 = (double) origen.getX() + Math.sin((double) f) * (double) f1;
        double d1 = (double) origen.getX() - Math.sin((double) f) * (double) f1;
        double d2 = (double) origen.getZ() + Math.cos((double) f) * (double) f1;
        double d3 = (double) origen.getZ() - Math.cos((double) f) * (double) f1;
        double d4 = (double) (origen.getY() + rng.nextInt(3) - 2);
        double d5 = (double) (origen.getY() + rng.nextInt(3) - 2);
        int k = origen.getX() - Mth.ceil(f1) - i;
        int l = origen.getY() - 2 - i;
        int i1 = origen.getZ() - Mth.ceil(f1) - i;
        int j1 = 2 * (Mth.ceil(f1) + i);
        int k1 = 2 * (2 + i);

        // [DELTA] El bucle de `getHeight`: si NINGUNA columna del cuadrado llega a la altura del
        // filon, vanilla devuelve false SIN tocar el PRNG del walk. Es el unico consumidor del
        // heightmap y por eso `alturaOceano` esta en la interfaz. (o_-)
        for (int l1 = k; l1 <= k + j1; l1++) {
            for (int i2 = i1; i2 <= i1 + j1; i2++) {
                if (l <= nivel.alturaOceano(l1, i2)) {
                    return doPlace(nivel, rng, cfg, d0, d1, d2, d3, d4, d5, k, l, i1, j1, k1);
                }
            }
        }
        return List.of();
    }

    /**
     * [DELTA] El port de `OreFeature.doPlace`. <b>Public a proposito</b>: el BISECT de la sombra
     * lo llama con los mismos argumentos que vanilla ya calculo, para separar un fallo de la
     * cabecera de `place` (3 sorteos + bucle de `getHeight`) de un fallo del walk. (o_-)
     */
    public static List<Escritura> doPlace(Nivel nivel, RandomSource rng, OreConfiguration cfg,
                                          double x0, double x1, double z0, double z1,
                                          double y0, double y1,
                                          int xMin, int yMin, int zMin, int xSpan, int ySpan) {
        int j = cfg.size;
        double[] a = new double[j * 4];
        for (int k = 0; k < j; k++) {
            float f = (float) k / (float) j;
            double ax = Mth.lerp((double) f, x0, x1);
            double ay = Mth.lerp((double) f, y0, y1);
            double az = Mth.lerp((double) f, z0, z1);
            double r = rng.nextDouble() * (double) j / 16.0;
            double rad = ((double) (Mth.sin((float) Math.PI * f) + 1.0F) * r + 1.0) / 2.0;
            a[k * 4] = ax;
            a[k * 4 + 1] = ay;
            a[k * 4 + 2] = az;
            a[k * 4 + 3] = rad;
        }
        // [DELTA] La PODA: si una esfera contiene a otra, la contenida se marca con radio -1 y no
        // se recorre. Toca el array, no el PRNG, pero se porta igual: cambia QUE celdas se visitan
        // (y por tanto cuantas veces se consume el float del air-check). (x_x)
        for (int l3 = 0; l3 < j - 1; l3++) {
            if (a[l3 * 4 + 3] > 0.0) {
                for (int i4 = l3 + 1; i4 < j; i4++) {
                    if (a[i4 * 4 + 3] > 0.0) {
                        double dx = a[l3 * 4] - a[i4 * 4];
                        double dy = a[l3 * 4 + 1] - a[i4 * 4 + 1];
                        double dz = a[l3 * 4 + 2] - a[i4 * 4 + 2];
                        double dr = a[l3 * 4 + 3] - a[i4 * 4 + 3];
                        if (dr * dr > dx * dx + dy * dy + dz * dz) {
                            if (dr > 0.0) {
                                a[i4 * 4 + 3] = -1.0;
                            } else {
                                a[l3 * 4 + 3] = -1.0;
                            }
                        }
                    }
                }
            }
        }

        List<Escritura> salida = new ArrayList<>(8);
        // [DELTA] LA CAPA PROPIA: vanilla escribe y luego LEE lo escrito por la misma vena
        // (`isAdjacentToAir` mira los 6 vecinos). Sin este overlay el oraculo divergiria en las
        // celdas contiguas. Clave = posicion empaquetada, valor = estado puesto. (o_O)
        Map<Long, BlockState> puestos = new HashMap<>(16);
        java.util.BitSet vistas = new java.util.BitSet(xSpan * ySpan * xSpan);
        int puestas = 0;

        for (int j4 = 0; j4 < j; j4++) {
            double d9 = a[j4 * 4 + 3];
            if (d9 < 0.0) {
                continue;
            }
            double ax = a[j4 * 4];
            double ay = a[j4 * 4 + 1];
            double az = a[j4 * 4 + 2];
            int xLo = Math.max(Mth.floor(ax - d9), xMin);
            int yLo = Math.max(Mth.floor(ay - d9), yMin);
            int zLo = Math.max(Mth.floor(az - d9), zMin);
            int xHi = Math.max(Mth.floor(ax + d9), xLo);
            int yHi = Math.max(Mth.floor(ay + d9), yLo);
            int zHi = Math.max(Mth.floor(az + d9), zLo);

            for (int x = xLo; x <= xHi; x++) {
                double dx = ((double) x + 0.5 - ax) / d9;
                if (dx * dx >= 1.0) {
                    continue;
                }
                for (int y = yLo; y <= yHi; y++) {
                    double dy = ((double) y + 0.5 - ay) / d9;
                    if (dx * dx + dy * dy >= 1.0) {
                        continue;
                    }
                    for (int z = zLo; z <= zHi; z++) {
                        double dz = ((double) z + 0.5 - az) / d9;
                        if (dx * dx + dy * dy + dz * dz >= 1.0 || nivel.fueraDeAltura(y)) {
                            continue;
                        }
                        int idx = x - xMin + (y - yMin) * xSpan + (z - zMin) * xSpan * ySpan;
                        if (vistas.get(idx)) {
                            continue;
                        }
                        vistas.set(idx);
                        // [DELTA] El ORDEN de vanilla: `ensureCanWrite` ANTES de mirar la seccion y
                        // el bloque. Importa para no pedir bloques de secciones que no se pueden
                        // escribir (fuera de la region). (o_-)
                        if (!nivel.puedoEscribir(x, y, z)) {
                            continue;
                        }
                        long clave = BlockPos.asLong(x, y, z);
                        BlockState actual = puestos.containsKey(clave)
                                ? puestos.get(clave) : nivel.bloque(x, y, z);
                        for (OreConfiguration.TargetBlockState objetivo : cfg.targetStates) {
                            if (canPlaceOre(actual, puestos, nivel, rng, cfg, objetivo, x, y, z)) {
                                puestos.put(clave, objetivo.state);
                                salida.add(new Escritura(x, y, z, objetivo.state));
                                puestas++;
                                break;
                            }
                        }
                    }
                }
            }
        }
        return puestas > 0 ? salida : List.of();
    }

    /**
     * [DELTA] El port de `OreFeature.canPlaceOre`. El `Function<BlockPos, BlockState>` de vanilla se
     * sustituye por (overlay de esta vena + mundo), que es exactamente lo que ve alli. (o_-)
     */
    private static boolean canPlaceOre(BlockState actual, Map<Long, BlockState> puestos, Nivel nivel,
                                       RandomSource rng, OreConfiguration cfg,
                                       OreConfiguration.TargetBlockState objetivo,
                                       int x, int y, int z) {
        boolean veredicto = decidir(actual, puestos, nivel, rng, cfg, objetivo, x, y, z);
        // [DELTA] Grabacion SIMETRICA con vanilla (`OreFeatureRepartoMixin` engancha la MISMA
        // llamada): las dos secuencias son comparables indice a indice. (o_-)
        List<int[]> grabador = GRABAR.get();
        if (grabador != null) {
            grabador.add(new int[]{x, y, z, veredicto ? 1 : 0});
        }
        return veredicto;
    }

    /** [DELTA] El cuerpo de `canPlaceOre`, separado para poder grabar el veredicto en un solo sitio. (o_-) */
    private static boolean decidir(BlockState actual, Map<Long, BlockState> puestos, Nivel nivel,
                                   RandomSource rng, OreConfiguration cfg,
                                   OreConfiguration.TargetBlockState objetivo,
                                   int x, int y, int z) {
        if (!objetivo.target.test(actual, rng)) {
            return false;
        }
        // [DELTA] `shouldSkipAirCheck`, literal: con chance <= 0 NO se comprueba el aire (es el
        // caso de casi todas las menas); con chance >= 1 SIEMPRE se comprueba; en medio se sortea,
        // y ESE sorteo consume un float (por eso el orden del PRNG depende de los datos). (x_x)
        float azar = cfg.discardChanceOnAirExposure;
        boolean saltar;
        if (azar <= 0.0F) {
            saltar = true;
        } else if (azar >= 1.0F) {
            saltar = false;
        } else {
            saltar = rng.nextFloat() >= azar;
        }
        if (saltar) {
            return true;
        }
        // `Feature.isAdjacentToAir` es public static: se llama, no se porta (misma semantica, cero
        // riesgo de desviarse si Mojang la cambia). El getter mira primero lo que ya escribio esta
        // vena. (^o^)
        return !Feature.isAdjacentToAir(
                p -> {
                    long k = BlockPos.asLong(p.getX(), p.getY(), p.getZ());
                    BlockState s = puestos.get(k);
                    return s != null ? s : nivel.bloque(p.getX(), p.getY(), p.getZ());
                },
                new BlockPos(x, y, z));
    }

    /**
     * [DELTA] (2026-11-12) Aplica las escrituras a un nivel MUTABLE (el respaldo cuando no hay
     * device). Vive aqui para que el oraculo y el respaldo compartan camino. (o_-)
     */
    public interface NivelEscribible extends Nivel {
        void escribir(int x, int y, int z, BlockState estado);
    }

    public static int aplicar(List<Escritura> escrituras, NivelEscribible nivel) {
        int n = 0;
        for (Escritura e : escrituras) {
            nivel.escribir(e.x(), e.y(), e.z(), e.estado());
            n++;
        }
        return n;
    }
}
