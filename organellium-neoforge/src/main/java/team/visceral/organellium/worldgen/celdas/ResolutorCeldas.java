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
// La clase es PURA (sin vanilla, sin OpenCL): se puede probar sin arrancar el juego y es el mismo
// codigo con el que se valida el kernel. (o_o)
package team.visceral.organellium.worldgen.celdas;

/**
 * Buffer de resolucion por seccion: (clave, valor) por celda y un atomico implicito decidido por
 * la operacion. (^o^)
 */
public final class ResolutorCeldas {

    /** Clave que marca "nadie ha escrito aqui". (mu_mu) */
    public static final int VACIA = Integer.MIN_VALUE;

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

        public Seccion(int celdas) {
            this.clave = new int[celdas];
            this.valor = new int[celdas];
            java.util.Arrays.fill(this.clave, VACIA);
            this.marca = new long[(celdas + 63) >> 6];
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

        /**
         * Resuelve a paleta + indices. La paleta se construye por ORDEN DE CELDA (determinista:
         * dos ejecuciones con los mismos candidatos dan la misma paleta, se llamen como se
         * llamen). (^o^)
         */
        public Resuelta resolver() {
            java.util.HashMap<Integer, Integer> indice = new java.util.HashMap<>();
            java.util.ArrayList<Integer> paleta = new java.util.ArrayList<>();
            short[] indices = new short[this.clave.length];
            java.util.Arrays.fill(indices, (short) -1);
            int tocadas = 0;
            for (int w = 0; w < this.marca.length; w++) {
                long bits = this.marca[w];
                while (bits != 0L) {
                    int c = (w << 6) + Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1L; // apaga el bit bajo: recorre en ORDEN DE CELDA (determinista)
                    tocadas++;
                    int estado = this.valor[c];
                    Integer idx = indice.get(estado);
                    if (idx == null) {
                        idx = paleta.size();
                        indice.put(estado, idx);
                        paleta.add(estado);
                    }
                    indices[c] = (short) (int) idx;
                }
            }
            int[] salida = new int[paleta.size()];
            for (int i = 0; i < salida.length; i++) {
                salida[i] = paleta.get(i);
            }
            return new Resuelta(salida, indices, tocadas);
        }
    }
}