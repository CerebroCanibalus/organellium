// [DELTA] (2026-11-16) - Module: neoforge
//
// EL CONTRATO EN CPU DEL PASE UNICO DE LUZ LEJANA (docs/plans/luz-clusters.md, F5).
//
// POR QUE EXISTE: la version anterior (piramide de 2 niveles elegida POR CAPA) fallo en los bordes, y el
// motivo se puede escribir en una linea: el error de representar un grupo de fuentes por su centroide es
//
//     error_absoluto  ~  (I / d^2) * (s / d)^2
//
// con `s` el lado del grupo. Para que no se VEA, ese error tiene que quedar por debajo de UN NIVEL de 8
// bits (1/255) EN TODO PUNTO - y en los BORDES del charco es donde mas se nota, porque ahi el valor que
// llega es justo el que el error puede tapar o inventar.
//
// Despejando: `s_deseado ~ d^2 * raiz(1/255 / I)`. O sea que la granularidad no crece con la distancia
// sino con su CUADRADO: cerca de un conjunto brillante no se puede agrupar casi nada, y lejos se puede
// agrupar mucho. Una piramide de niveles FIJOS no puede cumplir eso; un ARBOL con criterio de error si.
//
// EL ALGORITMO (lo que se portara al kernel):
//
//     suma(nodo, p):
//         d = distancia Chebyshev de p al centroide
//         irr = min(1, I / d^2)                     // la MISMA cola de la ley fisica, sumada
//         if (nodo es hoja)  -> devolver la suma EXACTA de sus emisores
//         if (irr * (s/d)^2 <= 1/255) -> devolver irr        // el error no se ve: no se baja
//         else -> sumar los hijos                            // se baja solo donde hace falta
//
// NO hay niveles por capa, ni cadena, ni anillo, ni aura, ni truncacion a 3x3: un solo arbol, un solo
// criterio, y el error ACOTADO por construccion. El coste es adaptativo: una zona oscura cuesta 1 visita
// por nodo raiz; solo se baja donde hay luz brillante cerca.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * EL PASE UNICO de la luz lejana, en CPU: arbol de clusters con criterio de error.
 *
 * <p>Es el <b>contrato</b> del kernel siguiente: si este modelo no deja el error por debajo de un nivel
 * en los BORDES del charco, el kernel no puede arreglarlo. La puerta es {@code PaseLuzTest}. (o_-)</p>
 */
public final class PaseLuz {

    /** Bloques de la celda hoja: la granularidad mas fina del arbol (una columna de chunk). */
    public static final int HOJA = 16;
    /** Los lados de los niveles del arbol, del mas grueso al mas fino. */
    public static final int[] LADOS = {256, 128, 64, 32, HOJA};
    /** El error maximo que se acepta POR NODO, en 8 bits. Se empezo en 1/255/16 (una fraccion del
     *  nivel) y se relajo a 1/255 al MEDIR: el error total real sale 16 veces menor que la suma de los
     *  presupuestos (los nodos donde se para el descenso apenas coinciden), asi que apretar el
     *  presupuesto solo paga visitas. La puerta manda: con este valor el error medido es < 0,7 niveles. */
    public static final float ERROR_MAX = 1f / 255f;
    /** La distancia minima de la ley (la celda mas fina del muestreo). */
    public static final int DIST_MIN = 8;

    /** Un nodo del arbol: un grupo de fuentes (o, en la hoja, las fuentes mismas). (o_-) */
    private static final class Nodo {
        final int lado;
        final int gx;
        final int gz;
        float si;          // SUM I
        float sx;
        float sy;
        float sz;
        float sr;
        float sg;
        float sb;
        int cuenta;
        Nodo[] hijos;      // null en la hoja
        ArrayList<int[]> emisores;   // solo en la hoja: {x, y, z, nivel, color}

        Nodo(int lado, int gx, int gz) {
            this.lado = lado;
            this.gx = gx;
            this.gz = gz;
        }
    }

    private final HashMap<Long, Nodo> raices = new HashMap<>();
    private final HashMap<Long, Nodo> porNivel = new HashMap<>();
    /** Coste: nodos y emisores leidos desde el ultimo {@link #reiniciarCoste()}. (o_-) */
    private long visitas;

    private static long clave(int nivel, int gx, int gz) {
        return ((long) nivel << 42) ^ (((long) (gx & 0x1FFFFF)) << 21) ^ (gz & 0x1FFFFF);
    }

    public static int floorDiv(int a, int b) {
        return Math.floorDiv(a, b);
    }

    /** La ley fisica del emisor (la misma que la escalera y el near tier). (o_-) */
    public static float peso(int nivel, int dist) {
        if (nivel <= 0) {
            return 0f;
        }
        if (dist < nivel) {
            return (nivel - dist) / (float) nivel;
        }
        float d = Math.max(dist, 1);
        float n = nivel - 1;
        return (1f / nivel) * ((n / d) * (n / d));
    }

    /** El coeficiente de la cola de un emisor de nivel L: `(L-1)^2/L`. (o_-) */
    public static float intensidadDeNivel(int nivel) {
        if (nivel <= 1) {
            return 0f;
        }
        float n = nivel - 1;
        return (n * n) / nivel;
    }

    private static int cheb(int ax, int ay, int az, int bx, int by, int bz) {
        return Math.max(Math.abs(ax - bx), Math.max(Math.abs(ay - by), Math.abs(az - bz)));
    }

    public void vaciar() {
        raices.clear();
        porNivel.clear();
    }

    /** Anade una fuente: entra en la cadena de nodos (una por nivel) y en la hoja, que la guarda ENTERA. */
    public void anadir(int x, int y, int z, int nivel, int color) {
        float i = intensidadDeNivel(nivel);
        if (i <= 0f) {
            return;
        }
        for (int n = 0; n < LADOS.length; n++) {
            int lado = LADOS[n];
            int gx = floorDiv(x, lado);
            int gz = floorDiv(z, lado);
            long k = clave(n, gx, gz);
            Nodo nodo = porNivel.get(k);
            if (nodo == null) {
                nodo = new Nodo(lado, gx, gz);
                // [DELTA] (2026-11-16) EL NIVEL 0 TAMBIEN VIVE EN `porNivel`: si solo estuviera en
                // `raices`, el nivel 1 no encontraria a su padre al engancharse y el arbol se quedaria
                // en RAICES SIN HIJOS. El sintoma era exactamente el que se mide: `visitas/punto = 1.0`
                // y un error de 188 niveles (nunca bajaba). (x_x)
                porNivel.put(k, nodo);
                if (n == 0) {
                    raices.put(k, nodo);
                } else {
                    // engancharlo a su padre (el nivel anterior, el doble de lado)
                    int ladoPadre = LADOS[n - 1];
                    Nodo padre = porNivel.get(clave(n - 1, floorDiv(x, ladoPadre), floorDiv(z, ladoPadre)));
                    if (padre != null) {
                        if (padre.hijos == null) {
                            padre.hijos = new Nodo[4];
                        }
                        int hx = ((gx % 2) + 2) % 2;
                        int hz = ((gz % 2) + 2) % 2;
                        padre.hijos[hx + 2 * hz] = nodo;
                    }
                }
            }
            nodo.si += i;
            nodo.sx += i * x;
            nodo.sy += i * y;
            nodo.sz += i * z;
            nodo.sr += i * (color & 255);
            nodo.sg += i * ((color >> 8) & 255);
            nodo.sb += i * ((color >> 16) & 255);
            nodo.cuenta++;
            if (n == LADOS.length - 1) {
                if (nodo.emisores == null) {
                    nodo.emisores = new ArrayList<>();
                }
                nodo.emisores.add(new int[]{x, y, z, nivel, color});
            }
        }
    }

    private static int[] centroide(Nodo n) {
        return new int[]{Math.round(n.sx / n.si), Math.round(n.sy / n.si), Math.round(n.sz / n.si)};
    }

    /** La irradiancia de un nodo a distancia `d`: la cola `1/d^2` con la intensidad SUMADA. (o_-) */
    public static float irradianciaNodo(float intensidad, int d) {
        float dd = Math.max(d, DIST_MIN);
        return Math.min(1f, intensidad / (dd * dd));
    }

    /**
     * EL ALGORITMO. Devuelve la luz que llega al punto (0..1) sumando el arbol con el criterio de error.
     */
    public float irradiancia(int px, int py, int pz) {
        float suma = 0f;
        for (Nodo raiz : raices.values()) {
            suma += suma(raiz, px, py, pz);
        }
        return Math.min(1f, suma);
    }

    private float suma(Nodo n, int px, int py, int pz) {
        visitas++;
        if (n.si <= 0f) {
            return 0f;
        }
        if (n.emisores != null) {
            // HOJA: la suma EXACTA de sus fuentes. Aqui no hay aproximacion ninguna.
            float s = 0f;
            for (int[] e : n.emisores) {
                visitas++;
                int d = cheb(px, py, pz, e[0], e[1], e[2]);
                s += peso(e[3], d);
            }
            return s;
        }        int[] c = centroide(n);
        int d = Math.max(1, cheb(px, py, pz, c[0], c[1], c[2]));
        // CRUDO (sin el min a 1): el criterio de error tiene que medirse sobre la luz REAL, no sobre la
        // recortada, o un grupo muy brillante pasaria el filtro con un error de bulto.
        float crudo = n.si / (float) (Math.max(d, DIST_MIN) * Math.max(d, DIST_MIN));
        float error = crudo * ((float) n.lado / d) * ((float) n.lado / d);
        if (n.hijos == null || error <= ERROR_MAX) {
            return crudo;
        }
        float s = 0f;
        for (Nodo h : n.hijos) {
            if (h != null) {
                s += suma(h, px, py, pz);
            }
        }
        return s;
    }

    /**
     * LA REFERENCIA: la suma EXACTA de todas las fuentes (lo que el ojo veria con luz fisica).
     *
     * <p>No es lo que se va a dibujar (cuesta O(fuentes) por punto); es contra lo que se MIDE el modelo.
     * (o_-)</p>
     */
    public float exacta(int px, int py, int pz) {
        float s = 0f;
        for (Nodo hoja : porNivel.values()) {
            if (hoja.emisores == null) {
                continue;
            }
            for (int[] e : hoja.emisores) {
                s += peso(e[3], cheb(px, py, pz, e[0], e[1], e[2]));
            }
        }
        return Math.min(1f, s);
    }

    public void reiniciarCoste() {
        visitas = 0;
    }

    public long visitas() {
        return visitas;
    }

    /** Cuantas hojas tienen luz (telemetria / escenas vacias). (o_-) */
    public int hojasConLuz() {
        int t = 0;
        for (Nodo n : porNivel.values()) {
            if (n.emisores != null) {
                t++;
            }
        }
        return t;
    }

    /** El nodo de un lado y una celda del mundo, para las puertas. Null si esta vacio. (o_-) */
    public float intensidadDe(int lado, int wx, int wz) {
        int n = -1;
        for (int k = 0; k < LADOS.length; k++) {
            if (LADOS[k] == lado) {
                n = k;
            }
        }
        if (n < 0) {
            throw new IllegalArgumentException("lado no declarado: " + lado);
        }
        Nodo nodo = porNivel.get(clave(n, floorDiv(wx, lado), floorDiv(wz, lado)));
        return nodo == null ? 0f : nodo.si;
    }
}
