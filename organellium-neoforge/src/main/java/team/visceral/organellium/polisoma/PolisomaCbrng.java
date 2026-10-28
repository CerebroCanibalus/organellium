// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: CBRNG determinista (Philox4x32-10).
//
// EL CONTRATO (ADR-0023 s2, antes plan `gpu-carvers-features-noise.md` s7.2) y POR QUE no vale un
// RNG "libre":
//   (a) mismo seed => mismo mundo (protocolo `--regen` y repeticion de A/B);
//   (b) servidor y cliente generan el mismo chunk;
//   (c) las celdas del coral estan DIRECCIONADAS POR COORDENADAS (`productoListo(x,z)`): si el
//       contenido no es funcion de (x,z,seed), el producto deja de servir.
// Un contador-RNG (Philox) cumple las tres por construccion: cada valor es `hash(clave, indice)`,
// sin estado y sin depender del ORDEN en que se piden. Es lo contrario de un LCG secuencial.
//
// POR QUE PHILOX Y NO THREEFFRY: Philox solo necesita multiplicacion 32x32->64, que es EXACTA en
// los dos lados (Java `(long)a * (long)b` y OpenCL `(ulong)a * (ulong)b`). Threefry necesita
// rotaciones de 64 bits y su version de referencia cambia de forma entre anchos. Menos superficie
// de divergencia = menos `NoSuch*` a la hora de portar el kernel. (o_o)
//
// ESTA IMPLEMENTACION ES LA DE REFERENCIA (Random123 `philox4x32_R`), ronda por ronda:
//   mulhilo32(key[0], c[0]) -> hi0,lo0 ; mulhilo32(key[1], c[2]) -> hi1,lo1
//   c[0] = hi1 ^ c[1] ^ key[0] ; c[1] = lo1 ; c[2] = hi0 ^ c[3] ^ key[1] ; c[3] = lo0
//   key[0] += 0x9E3779B9 ; key[1] += 0xBB67AE85        (DESPUES de cada ronda)
// y la salida son las `c[0..3]` finales SIN ninguna suma extra.
//
// OJO CON LA SUMA FINAL: la version de Twofish/Threefry si hace `ctr += key` al terminar; la de
// Philox4x32 NO, y equivocarse aqui deja un generador que parece correcto y no es Philox. Este
// fue exactamente el error que cazo el vector de Random123 al escribir esta clase (daba
// 0x9452aa0f donde la referencia dice 0x6627e8d5: la diferencia era 10*0x9E3779B9). Que nadie
// "arregle" el codigo anadiendola. (x_x)
//
// OJO: esto NO es bit-identico al `WorldgenRandom` de vanilla y NO tiene que serlo (ley L11-12:
// el criterio es determinismo + fronteras + contratos, no igualdad con Mojang). CONSECUENCIA
// DECLARADA: **el mundo cambia respecto a vanilla/Ribosoma cuando Polisoma esta encendido**. Por
// eso la bandera nace OFF y Polisoma no puede ser default sin una decision de producto (ADR-0023
// s2). La puerta es `PolisomaCbrngTest` (mismos enteros para las mismas entradas, en cualquier
// orden y en cualquier hilo). (x_x)
package team.visceral.organellium.polisoma;

public final class PolisomaCbrng {

    /** Constantes de la ronda (Random123). (mu_mu) */
    private static final int M0 = 0xD2511F53;
    private static final int M1 = 0xCD9E8D57;
    private static final int W0 = 0x9E3779B9;
    private static final int W1 = 0xBB67AE85;

    /** Rondas de Philox4x32-10. (o_-) */
    public static final int RONDAS = 10;

    private PolisomaCbrng() {
    }

    /**
     * 64 bits de salida (las palabras 0 y 1). `clave` es la key (64 b) y (c0..c3) el contador
     * (128 b).
     *
     * <p>Todo entero: mismo resultado en cualquier JVM, en cualquier orden, en cualquier hilo y
     * (espejado literalmente) en el kernel. No hay `Math.random`, ni `System.nanoTime`, ni
     * `identityHashCode` en ningun punto de la cadena. (o_O)
     */
    public static long hash(long clave, int c0, int c1, int c2, int c3) {
        int[] out = new int[4];
        hash4(clave, c0, c1, c2, c3, out);
        return ((long) out[0] & 0xFFFFFFFFL) | (((long) out[1] & 0xFFFFFFFFL) << 32);
    }

    /**
     * Los 128 bits completos (ctr[0..3] tras las rondas). Es la UNIDAD de Philox: partirla en dos
     * llamadas no daria lo mismo, asi que la puerta de la casa compara los cuatro enteros contra
     * los vectores publicados de Random123 (`OreVeinCbrngTest`). (x_x)
     */
    public static void hash4(long clave, int c0, int c1, int c2, int c3, int[] out) {
        int k0 = (int) clave;
        int k1 = (int) (clave >>> 32);
        int x0 = c0;
        int x1 = c1;
        int x2 = c2;
        int x3 = c3;
        for (int r = 0; r < RONDAS; r++) {
            long p0 = ((long) x0 & 0xFFFFFFFFL) * ((long) M0 & 0xFFFFFFFFL);
            long p1 = ((long) x2 & 0xFFFFFFFFL) * ((long) M1 & 0xFFFFFFFFL);
            int hi0 = (int) (p0 >>> 32);
            int lo0 = (int) p0;
            int hi1 = (int) (p1 >>> 32);
            int lo1 = (int) p1;
            int n0 = hi1 ^ x1 ^ k0;
            int n1 = lo1;
            int n2 = hi0 ^ x3 ^ k1;
            int n3 = lo0;
            x0 = n0;
            x1 = n1;
            x2 = n2;
            x3 = n3;
            k0 += W0;
            k1 += W1;
        }
        out[0] = x0;
        out[1] = x1;
        out[2] = x2;
        out[3] = x3;
    }

    /**
     * Float uniforme en [0,1) con 24 bits de mantisa - mismo camino que `nextFloat`. Se usa
     * `(bits >>> 40) * 2^-24`, que es EXACTO (el entero es &lt; 2^24 y 2^-24 es representable). (o_-)
     */
    public static float aFloat(long bits) {
        return (bits >>> 40) * 0x1.0p-24f;
    }

    /**
     * Double uniforme en [0,1) con 53 bits - mismo camino que `nextDouble`. `(bits >>> 11) * 2^-53`
     * es exacto por la misma razon. (mu_mu)
     */
    public static double aDouble(long bits) {
        return (bits >>> 11) * 0x1.0p-53;
    }

    /**
     * Entero en [0, limite). Modulo sobre 31 bits: la version de vanilla rechaza para quitar el
     * sesgo; aqui el sesgo maximo es `limite/2^31` (3e-8 para limite 64), tres ordenes de
     * magnitud por debajo de cualquier efecto observable, y a cambio `%` es EXACTO e identico en
     * OpenCL sin bucles ni rechazo (que en un kernel obliga a divergencia). Se documenta en vez
     * de esconderse. (o_O)
     */
    public static int aInt(long bits, int limite) {
        if (limite <= 0) {
            throw new IllegalArgumentException("limite debe ser positivo: " + limite);
        }
        int v = (int) ((bits >>> 33) & 0x7FFFFFFFL);
        return v % limite;
    }

    /** Los 4 enteros del contador a partir de una clave y un paso (azucar para el kernel). (o_-) */
    public static long paso(long clave, int indice) {
        return hash(clave, indice, 0, 0, 0);
    }
}
