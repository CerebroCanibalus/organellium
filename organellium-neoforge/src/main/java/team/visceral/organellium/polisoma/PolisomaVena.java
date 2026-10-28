// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: la FORMA de una vena y su CLAVE DE ORDEN.
//
// QUE ES (ADR-0023 s1). Una colocacion de `OreFeature` produce una vena = `size` ESFERAS
// (OreFeature.doPlace L75-108). Polisoma-P0 parte el problema en dos, y esta clase es la primera
// mitad: los DESCRIPTORES (centro y radio de cada esfera, con el MERGE de vanilla) y la
// ENUMERACION de las celdas de dentro, en el orden de vanilla (esfera ascendente y, dentro de
// cada una, x ASC, y ASC, z ASC).
//
// LO QUE NO DEVUELVE: una lista de posiciones. ADR-0023 s1-bis y ADR-0024 mandan **secciones
// resueltas**: cada celda del buffer guarda `(clave de orden, estadoId)` y gana la clave MAYOR.
// Por eso lo que sale de aqui son OFERTAS a un {@link PolisomaBuffer}, no una lista ordenada. La
// diferencia no es cosmetica: una lista obliga a aplicar en orden (trabajo secuencial, que es
// justo lo que se quiere quitar de encima); un buffer con clave resuelve el orden sin ejecutarlo.
//
// LA CLAVE DE ORDEN (ADR-0023 s1-bis.1) tiene que ser TOTAL y DETERMINISTA y ademas DERIVABLE por
// quien emita cada feature por separado (manana, un work-item de GPU): se compone de
// `(paso, featureIdx, subOrden)` y NO de un contador global, porque un contador global obligaria a
// emitir en secuencia - el mismo error de siempre, un piso mas abajo.
//
// POR QUE LOS DESCRIPTORES SE QUEDAN EN CPU: el merge es O(size^2) SECUENCIAL (cada par puede
// anular uno de los dos que usa otro par) y `Mth.sin(float)` es una TABLA de 65536 floats. Eso son
// decenas de operaciones por vena, frente a MILES de celdas que si son paralelas. Se lleva la
// GEOMETRIA, no el sorteo. (o_o)
package team.visceral.organellium.polisoma;

import java.util.Arrays;
import net.minecraft.util.Mth;

public final class PolisomaVena {

    /** Pasos del contador CBRNG de una vena (espacio de indices por colocacion). (mu_mu) */
    public static final int PASO_ANGULO = 0;
    public static final int PASO_Y0 = 1;
    public static final int PASO_Y1 = 2;
    public static final int PASO_ESFERAS = 3;

    /** Campos por esfera en el array plano: cx, cy, cz, radio. (o_-) */
    public static final int CAMPOS = 4;

    /** Bits de `subOrden` en la clave de orden. 65536 ofertas por feature es de sobra: la caja de
     * la vena mas grande soportada (size 64) son 26x26x14 = 9.464 celdas. (mu_mu) */
    public static final int BITS_SUBORDEN = 16;
    /** Bits de `featureIdx`. 1024 features por paso. (o_-) */
    public static final int BITS_FEATURE = 10;
    /** Techo de `paso` (GenerationStep.Decoration tiene 11 valores; 32 deja aire). (o_-) */
    public static final int MAX_PASO = 1 << (31 - BITS_SUBORDEN - BITS_FEATURE);

    private PolisomaVena() {
    }

    /**
     * Clave de orden TOTAL y determinista: `(paso, featureIdx, subOrden)`. Gana la mayor = "ultimo
     * gana" de vanilla, sin ejecutar en orden (ADR-0024 s1).
     *
     * @return la clave, o {@code -1} si algun campo se sale de rango (el llamador DECLINA; nunca se
     *         emite una clave deformada, porque deformarla no da error: da orden equivocado). (x_x)
     */
    public static int claveDeOrden(int paso, int featureIdx, int subOrden) {
        if (paso < 0 || paso > MAX_PASO - 1) {
            return -1;
        }
        if (featureIdx < 0 || featureIdx >= (1 << BITS_FEATURE)) {
            return -1;
        }
        if (subOrden < 0 || subOrden >= (1 << BITS_SUBORDEN)) {
            return -1;
        }
        int clave = (paso << (BITS_SUBORDEN + BITS_FEATURE))
                | (featureIdx << BITS_SUBORDEN)
                | subOrden;
        return clave >= 0 ? clave : -1;
    }

    /**
     * Clave estable de UNA colocacion: `hash(semilla, origen, size, numeroDeTargets)`.
     *
     * <p>ADR-0023 pide `hash(seed, chunkX, chunkZ, featureIdx, paso)`. Dentro de `OreFeature.place`
     * el chunk y el feature NO estan disponibles (el contexto solo lleva origen, nivel, RNG y
     * config) y el RNG entrante no expone su semilla. Lo que SI hay es el ORIGEN, que es funcion de
     * (seed, chunk, featureIdx, step) a traves de los modifiers de colocacion. Asi que la
     * coordenada hace de indice de feature: se cumple "mismo seed => mismo mundo" y "contenido =
     * f(x,z,seed)", y ademas con una propiedad MAS fuerte que la pedida (dos chunks que compartan
     * origen comparten vena), que es lo que necesitan las celdas direccionadas por coordenadas del
     * coral.
     *
     * <p>Colision asumida y documentada: dos colocaciones con el MISMO origen, el MISMO size y el
     * MISMO numero de targets comparten forma. Solo pueden diferir en que bloques aceptan, y eso lo
     * decide el predicado con el estado real. (mu_mu)
     */
    public static long clave(long semilla, int origenX, int origenY, int origenZ, int size,
                             int targets) {
        return PolisomaCbrng.hash(semilla, origenX, origenY, origenZ, size ^ (targets << 16));
    }

    /** Descriptor de la colocacion: los 6 extremos del "tubo" y la caja de clamp de `place`. (o_-) */
    public record Vena(double d0, double d1, double d2, double d3, double d4, double d5,
                       int k, int l, int i1, int j1, int k1, int size) {
    }

    /**
     * Cabecera de `OreFeature.place` (L28-42) con el azar del CBRNG en vez del `RandomSource`.
     *
     * <p>Los valores se piden POR INDICE (paso 0,1,2), nunca "el siguiente": es lo que hace que el
     * resultado no dependa del orden ni del hilo. (o_O)
     */
    public static Vena describir(long clave, int origenX, int origenY, int origenZ, int size) {
        float f = PolisomaCbrng.aFloat(PolisomaCbrng.paso(clave, PASO_ANGULO)) * (float) Math.PI;
        float f1 = (float) size / 8.0F;
        int i = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double d0 = (double) origenX + Math.sin((double) f) * (double) f1;
        double d1 = (double) origenX - Math.sin((double) f) * (double) f1;
        double d2 = (double) origenZ + Math.cos((double) f) * (double) f1;
        double d3 = (double) origenZ - Math.cos((double) f) * (double) f1;
        double d4 = (double) (origenY
                + PolisomaCbrng.aInt(PolisomaCbrng.paso(clave, PASO_Y0), 3) - 2);
        double d5 = (double) (origenY
                + PolisomaCbrng.aInt(PolisomaCbrng.paso(clave, PASO_Y1), 3) - 2);
        int k = origenX - Mth.ceil(f1) - i;
        int l = origenY - 2 - i;
        int i1 = origenZ - Mth.ceil(f1) - i;
        int j1 = 2 * (Mth.ceil(f1) + i);
        int k1 = 2 * (2 + i);
        return new Vena(d0, d1, d2, d3, d4, d5, k, l, i1, j1, k1, size);
    }

    /**
     * Las esferas que SOBREVIVEN al merge de vanilla (L90-108), en el orden de su indice.
     *
     * <p>Vanilla marca las anuladas con radio -1.0 y las salta; aqui se descartan al final, lo que
     * conserva el orden relativo y quita el centinela del contrato. (o_-)
     */
    public static double[] esferas(Vena vena, long clave) {
        int j = vena.size();
        double[] ad = new double[j * CAMPOS];
        for (int k = 0; k < j; k++) {
            float f = (float) k / (float) j;
            double e0 = Mth.lerp((double) f, vena.d0(), vena.d1());
            double e1 = Mth.lerp((double) f, vena.d4(), vena.d5());
            double e2 = Mth.lerp((double) f, vena.d2(), vena.d3());
            double d3 = PolisomaCbrng.aDouble(
                    PolisomaCbrng.paso(clave, PASO_ESFERAS + k)) * (double) j / 16.0;
            double e3 = ((double) (Mth.sin((float) Math.PI * f) + 1.0F) * d3 + 1.0) / 2.0;
            ad[k * CAMPOS] = e0;
            ad[k * CAMPOS + 1] = e1;
            ad[k * CAMPOS + 2] = e2;
            ad[k * CAMPOS + 3] = e3;
        }
        // --- merge de vanilla, par a par (SECUENCIAL: por eso vive en CPU) --- (x_x)
        for (int l3 = 0; l3 < j - 1; l3++) {
            if (!(ad[l3 * CAMPOS + 3] <= 0.0)) {
                for (int i4 = l3 + 1; i4 < j; i4++) {
                    if (!(ad[i4 * CAMPOS + 3] <= 0.0)) {
                        double d8 = ad[l3 * CAMPOS] - ad[i4 * CAMPOS];
                        double d10 = ad[l3 * CAMPOS + 1] - ad[i4 * CAMPOS + 1];
                        double d12 = ad[l3 * CAMPOS + 2] - ad[i4 * CAMPOS + 2];
                        double d14 = ad[l3 * CAMPOS + 3] - ad[i4 * CAMPOS + 3];
                        if (d14 * d14 > d8 * d8 + d10 * d10 + d12 * d12) {
                            if (d14 > 0.0) {
                                ad[i4 * CAMPOS + 3] = -1.0;
                            } else {
                                ad[l3 * CAMPOS + 3] = -1.0;
                            }
                        }
                    }
                }
            }
        }
        int vivos = 0;
        for (int k = 0; k < j; k++) {
            if (!(ad[k * CAMPOS + 3] < 0.0)) {
                vivos++;
            }
        }
        double[] salida = new double[vivos * CAMPOS];
        int p = 0;
        for (int k = 0; k < j; k++) {
            if (!(ad[k * CAMPOS + 3] < 0.0)) {
                System.arraycopy(ad, k * CAMPOS, salida, p, CAMPOS);
                p += CAMPOS;
            }
        }
        return salida;
    }

    /** Celdas maximas que puede ofrecer una vena: el volumen de su caja de clamp. (mu_mu) */
    public static int celdasMaximas(Vena vena) {
        return (vena.j1() + 1) * (vena.j1() + 1) * Math.max(1, vena.k1() + 1);
    }

    /**
     * OFERTA de una vena: recorre sus esferas en el orden de vanilla y llama a `ofrecer` por celda.
     *
     * <p>Se ofrecen TODAS las celdas de dentro de cada esfera, sin dedupe (el dedupe es la
     * resolucion por clave: si dos esferas cubren la misma celda, gana la de `subOrden` mayor, que
     * es la ultima en el orden de vanilla). Vanilla usa un `BitSet` por colocacion y se queda con
     * la PRIMERA; como las dos escriben el MISMO estado (misma config), el bloque final coincide y
     * lo unico que cambia es cuantas veces se evalua el predicado. Queda escrito aqui para que
     * nadie lo "arregle" sin saber que no cambia el mundo. (o_-)
     *
     * @return numero de ofertas, o {@code -1} si la clave de orden se sale de rango (DECLINAR). (x_x)
     */
    public static int ofrecer(Vena vena, double[] esferas, int minY, int maxY, int paso,
                              int featureIdx, Oferta ofrecer) {
        int subOrden = 0;
        for (int b = 0; b + CAMPOS <= esferas.length; b += CAMPOS) {
            double cx = esferas[b];
            double cy = esferas[b + 1];
            double cz = esferas[b + 2];
            double r = esferas[b + 3];
            int k4 = Math.max(Mth.floor(cx - r), vena.k());
            int l = Math.max(Mth.floor(cy - r), vena.l());
            int i1 = Math.max(Mth.floor(cz - r), vena.i1());
            int j1 = Math.max(Mth.floor(cx + r), k4);
            int k1 = Math.max(Mth.floor(cy + r), l);
            int l1 = Math.max(Mth.floor(cz + r), i1);
            for (int x = k4; x <= j1; x++) {
                double dx = ((double) x + 0.5 - cx) / r;
                double dx2 = dx * dx;
                if (!(dx2 < 1.0)) {
                    continue;
                }
                for (int y = l; y <= k1; y++) {
                    double dy = ((double) y + 0.5 - cy) / r;
                    double horiz = dx2 + dy * dy;
                    if (!(horiz < 1.0)) {
                        continue;
                    }
                    for (int z = i1; z <= l1; z++) {
                        double dz = ((double) z + 0.5 - cz) / r;
                        if (!(horiz + dz * dz < 1.0)) {
                            continue;
                        }
                        if (y < minY || y >= maxY) {
                            continue;
                        }
                        int clave = claveDeOrden(paso, featureIdx, subOrden);
                        if (clave < 0) {
                            return -1;
                        }
                        ofrecer.ofrecer(x, y, z, clave);
                        subOrden++;
                    }
                }
            }
        }
        return subOrden;
    }

    /** Receptor de una celda candidata; el estado lo decide quien tiene el mundo. (o_-) */
    @FunctionalInterface
    public interface Oferta {
        /** La celda (x,y,z) es candidata con la clave de orden dada. (mu_mu) */
        void ofrecer(int x, int y, int z, int claveOrden);
    }

    /** Copia defensiva del array de esferas (para tests que lo comparan). (o_-) */
    public static double[] copia(double[] esferas) {
        return Arrays.copyOf(esferas, esferas.length);
    }
}