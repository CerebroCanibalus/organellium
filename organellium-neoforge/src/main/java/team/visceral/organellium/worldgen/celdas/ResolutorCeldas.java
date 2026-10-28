// [DELTA] (2026-10-28) ADR-0024 RESOLUTOR DE CELDAS: el oraculo, en CPU y sin GPU.
//
// POR QUE EXISTE: Polisoma (features), Carvers (mascara) y Luz son el MISMO problema - muchas
// escrituras candidatas sobre las mismas celdas y una regla de quien gana. Hoy los tres aplican en
// CPU recorriendo en orden; esta clase resuelve el buffer por seccion con la MISMA semantica que
// hara el kernel, y sirve de ORACULO para probarlo despues (regla 18: el aislado acusa).
//
// Contrato:
//   - clave total y determinista por candidato; el valor es el estado (id de bloque) o el nivel.
//   - `ofrecerPrimero`  = atomic_min  (Carvers: la mascara salta lo ya tallado).
//   - `ofrecerUltimo`   = atomic_max  (Polisoma: el ultimo gana).
//   - `propagar`        = atomic_max sobre el valor (Luz: la propagacion es un max conmutativo).
//   - `resolver` produce paleta + indices por celda, en el formato que instala `memcpy`.
//
// COSTE (medido con `ResolutorCeldasBenchTest`, 28/10): la primera version usaba
// `HashMap<Integer,Integer>` y costaba 53-60 us por seccion (2573 celdas tocadas) por el BOXING.
// Ahora la paleta es primitiva y el indice de estado es una TABLA DIRECTA (`int[]` por id), con
// fallback a mapa solo si el id se sale del rango. El bitset de tocadas evita barrer 4096 celdas
// cuando la seccion esta dispersa (el caso real).
//
// La clase es PURA (sin vanilla, sin OpenCL): se prueba sin arrancar el juego y es el mismo codigo
// con el que se valida el kernel. (o_o)
package team.visceral.organellium.worldgen.celdas;

/**
 * Buffer de resolucion por seccion: (clave, valor) por celda y un atomico implicito decidido por
 * la operacion. (^o^)
 */
public final class ResolutorCeldas {

    /** Clave que marca "nadie ha escrito aqui". (mu_mu) */
    public static final int VACIA = Integer.MIN_VALUE;

    /**
     * Rango de ids con tabla directa. MC 1.21 sin mods ronda los 2-3 mil estados; con mods de
     * bloques puede crecer. Por encima, `resolver` cae a mapa (lento pero correcto). (o_-)
     */
    private static final int LIMITE_ID = 16384;

    /** Tope de estados distintos por seccion (una paleta de seccion no llega ni de lejos). (mu_mu) */
    private static final int PALETA_MAX = 512;

    private ResolutorCeldas() {
    }

    /** Resultado: paleta (estados distintos) + indice por celda (-1 = sin tocar). (o_-) */
    public record Resuelta(int[] paleta, short[] indices, int celdasTocadas) {
    }

    /**
     * Una seccion en resolucion. `celdas` = 4096 para una seccion de 16x16x16. (o_O)
     */
    public static final class Seccion {
        private final int[] clave;
        private final int[] valor;
        /**
         * [DELTA] 28/10: bitset de celdas tocadas. Sin esto `resolver` barre las 4096 celdas
         * siempre: 53 us por seccion medidos, ~0,9 ms por chunk de 24 secciones. (o_O)
         */
        private final long[] marca;

        // --- paleta primitiva (sin boxing) ---
        private final int[] indicePorEstado = new int[LIMITE_ID];
        private final int[] paleta = new int[PALETA_MAX];
        private final short[] indices;
        private int nPaleta;
        /** Estados fuera de LIMITE_ID (raro): se resuelven por mapa. (x_x) */
        private java.util.HashMap<Integer, Integer> fueraRango;

        public Seccion(int celdas) {
            this.clave = new int[celdas];
            this.valor = new int[celdas];
            this.marca = new long[(celdas + 63) >> 6];
            this.indices = new short[celdas];
            java.util.Arrays.fill(this.clave, VACIA);
            java.util.Arrays.fill(this.indicePorEstado, -1);
        }

        /** Gana la clave MENOR (primero gana). Carvers: mascara. (x_x) */
        public void ofrecerPrimero(int celda, int orden, int estado) {
            if (this.clave[celda] == VACIA || orden < this.clave[celda]) {
                this.clave[celda] = orden;
                this.valor[celda] = estado;
                this.marca[celda >> 6] |= 1L << (celda & 63);
            }
        }

        /** Gana la clave MAYOR (ultimo gana). Polisoma: features. (x_x) */
        public void ofrecerUltimo(int celda, int orden, int estado) {
            if (this.clave[celda] == VACIA || orden > this.clave[celda]) {
                this.clave[celda] = orden;
                this.valor[celda] = estado;
                this.marca[celda >> 6] |= 1L << (celda & 63);
            }
        }

        /**
         * Maximo sobre el VALOR (la clave no participa). Luz: la propagacion es un max
         * conmutativo, asi que el orden de las llamadas no cambia el resultado. (mu_mu)
         */
        public void propagar(int celda, int nivel) {
            if (this.clave[celda] == VACIA || nivel > this.valor[celda]) {
                this.clave[celda] = 0;
                this.valor[celda] = nivel;
                this.marca[celda >> 6] |= 1L << (celda & 63);
            }
        }

        /** true si la celda tiene un candidato. (o_-) */
        public boolean tocada(int celda) {
            return this.clave[celda] != VACIA;
        }

        /** Indice de paleta de un estado, creandolo si hace falta. O(1) por tabla directa. (^o^) */
        private int indiceDe(int estado) {
            if (estado >= 0 && estado < LIMITE_ID) {
                int idx = this.indicePorEstado[estado];
                if (idx >= 0) {
                    return idx;
                }
                idx = this.nPaleta++;
                this.indicePorEstado[estado] = idx;
                if (idx < PALETA_MAX) {
                    this.paleta[idx] = estado;
                }
                return idx;
            }
            if (this.fueraRango == null) {
                this.fueraRango = new java.util.HashMap<>();
            }
            Integer idx = this.fueraRango.get(estado);
            if (idx == null) {
                idx = this.nPaleta++;
                this.fueraRango.put(estado, idx);
            }
            return idx;
        }

        /**
         * Resuelve a paleta + indices. Recorre SOLO las celdas tocadas, en orden de celda
         * (determinista: dos ejecuciones con los mismos candidatos dan la misma paleta, se llamen
         * como se llamen). (^o^)
         */
        public Resuelta resolver() {
            // limpiar SOLO lo que uso la vez anterior (O(nPaleta), no O(LIMITE_ID))
            for (int i = 0; i < this.nPaleta; i++) {
                int estado = this.paleta[i];
                if (estado >= 0 && estado < LIMITE_ID) {
                    this.indicePorEstado[estado] = -1;
                }
            }
            if (this.fueraRango != null) {
                this.fueraRango.clear();
            }
            this.nPaleta = 0;

            java.util.Arrays.fill(this.indices, (short) -1);
            int tocadas = 0;
            for (int w = 0; w < this.marca.length; w++) {
                long bits = this.marca[w];
                while (bits != 0L) {
                    int c = (w << 6) + Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1L; // apaga el bit bajo: recorre en ORDEN DE CELDA (determinista)
                    tocadas++;
                    this.indices[c] = (short) indiceDe(this.valor[c]);
                }
            }
            int[] salida = java.util.Arrays.copyOf(this.paleta, this.nPaleta);
            return new Resuelta(salida, java.util.Arrays.copyOf(this.indices, this.indices.length),
                    tocadas);
        }
    }
}