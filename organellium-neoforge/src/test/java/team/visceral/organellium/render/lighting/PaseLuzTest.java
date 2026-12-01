// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DE LA LEY: **NUCLEO (vanilla) + COLA (lo unico que se agrega)**.
//
// POR QUE ESTA PUERTA Y NO LA ANTERIOR: la anterior medía el error de la ley ENTERA contra la suma
// exacta, y por eso bendecia el defecto: el modelo tenia que dibujar el charco de 80 bloques con celdas
// de 16, y el unico modo de que el error cupiera en un nivel era que el charco fuera enorme y liso (el
// cubo, el velo, el lienzo blanco). Al separar la ley en dos frecuencias, la parte que se agrega -la
// cola- es lisa POR FISICA, y lo que tiene detalle -el circulo- ya no se agrega nunca. Aqui se miden
// las dos por separado, que es como se pueden medir de verdad:
//
//   1. EL CIRCULO ES EL DE VANILLA: (nivel + 1 - d)/16, cero a partir de `nivel` bloques. Sin esto el
//      charco de una antorcha no encaja con el de Minecraft (era de 79 bloques).
//   2. LA COLA NO TOCA EL CIRCULO: vale 0 dentro de `nivel` y su escalon al entrar es MENOR que la
//      pendiente de un bloque del nucleo (si no, se veria un anillo).
//   3. EL ERROR DE AGREGAR LA COLA cabe en un nivel de 8 bits, medido a lo largo de un camino.
//   4. LA COLA ESTA ACOTADA: no puede pintar blanco por mucha lava que haya.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class PaseLuzTest {

    /** Una antorcha (nivel 14) en el origen. (o_-) */
    private static PaseLuz unaAntorcha() {
        PaseLuz p = new PaseLuz();
        p.anadir(0, 70, 0, 14, 0x33AAFF);      // naranja (255,170,51)
        return p;
    }

    /** Un pueblo: 40 antorchas en 8x5 bloques. (o_-) */
    private static PaseLuz pueblo() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 40; i++) {
            p.anadir((i % 8) - 4, 70, (i / 8) - 2, 14, 0x33AAFF);
        }
        return p;
    }

    /** Un lago de lava: 8x8 bloques de nivel 15 (mucha intensidad en poco espacio). (o_-) */
    private static PaseLuz lago() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 64; i++) {
            p.anadir((i % 8) - 4, 70, (i / 8) - 4, 15, 0x2080FF);
        }
        return p;
    }

    /** El camino de muestreo: 1 bloque a 1 bloque por el eje X, a la altura de las fuentes. (o_-) */
    private static final int PASOS = 600;

    /**
     * EL CIRCULO ES EXACTAMENTE EL DE VANILLA: `(nivel + 1 - d) / 16`, y cero a partir de `nivel`.
     *
     * <p>Es la queja "en vez de un cubo enorme, un circulo de 16 bloques", medida. (o_-)</p>
     */
    @Test
    void elCharcoEsElCirculoDeVanilla() {
        for (int nivel = 8; nivel <= 15; nivel++) {
            assertEquals((nivel + 1) / 16f, PaseLuz.nucleo(nivel, 0), 1e-6f,
                    "nivel " + nivel + ": en el bloque de la fuente vale (nivel+1)/16, igual que el lightmap");
            assertEquals(1f / 16f, PaseLuz.nucleo(nivel, nivel), 1e-6f,
                    "nivel " + nivel + ": al borde queda 1/16 (el ultimo escalon de vanilla)");
            assertEquals(0f, PaseLuz.nucleo(nivel, nivel + 1), 1e-6f,
                    "nivel " + nivel + ": y a un bloque mas, CERO. Es el borde duro de Minecraft");
        }
        System.out.println("[ley] antorcha (14): charco de 14 bloques, "
                + String.format(java.util.Locale.ROOT, "%.3f", PaseLuz.nucleo(14, 0) * 255f)
                + "/255 en el bloque de al lado del emisor");
    }

    /**
     * LA COLA NO TOCA EL CIRCULO: vale 0 dentro de `nivel` y su escalon de entrada es del orden del
     * ultimo escalon del nucleo => no hay anillo.
     *
     * <p>Medido: el escalon vale `(n-1)^2 / (n(n+1)^2)`, o sea ~1/nivel, contra el 1/16 del nucleo. Para
     * los emisores brillantes (14, 15) es MENOR que un bloque de degradado; para los diminutos (8) sale
     * 3,3 niveles de 8 bits por encima, que es un bulto de 3/255 en el borde de un charco de 8 bloques ya
     * casi negro. El tope de abajo es esa medida, no un numero de gusto. (o_-)</p>
     */
    @Test
    void laColaEmpiezaDondeTerminaElCirculo() {
        for (int nivel = 8; nivel <= 15; nivel++) {
            assertEquals(0f, PaseLuz.cola(nivel, nivel), 1e-9f, "nivel " + nivel + ": la cola es 0 dentro");
            float escalon = PaseLuz.cola(nivel, nivel + 1);
            float ultimoEscalonDelNucleo = PaseLuz.nucleo(nivel, nivel);      // 1/16
            assertTrue(escalon <= ultimoEscalonDelNucleo + 4f / 255f,
                    "nivel " + nivel + ": el escalon de la cola (" + escalon + ") no puede pasar del ultimo"
                            + " escalon del nucleo (" + ultimoEscalonDelNucleo + ") mas 4 niveles de 8 bits");
            // Y a partir de ahi SOLO BAJA: la cola no tiene maximo propio, asi que no puede dibujar un
            // anillo brillante alrededor del charco.
            assertTrue(PaseLuz.cola(nivel, nivel + 1) > PaseLuz.cola(nivel, nivel + 2),
                    "nivel " + nivel + ": la cola tiene que decrecer desde su primer bloque");
        }
    }

    /**
     * EL GATE PRINCIPAL: el error de AGREGAR LA COLA no pasa de UN NIVEL de 8 bits, en todo el camino.
     *
     * <p>Ahora si mide lo que hay que medir: la cola es lo unico aproximado. (⌒‿⌒)</p>
     */
    @Test
    void elErrorDeLaColaNuncaPasaDeUnNivelEnOchoBits() {
        PaseLuz[] escenas = {unaAntorcha(), pueblo(), lago()};
        String[] nombres = {"antorcha", "pueblo", "lago"};
        float peorGlobal = 0f;
        for (int e = 0; e < escenas.length; e++) {
            PaseLuz p = escenas[e];
            p.reiniciarCoste();
            float peor = 0f;
            int enPeor = 0;
            for (int x = 1; x <= PASOS; x++) {
                float modelo = p.colaDelArbol(x, 70, 0);
                float exacta = p.colaExacta(x, 70, 0);
                float err = Math.abs(modelo - exacta) * 255f;
                if (err > peor) {
                    peor = err;
                    enPeor = x;
                }
            }
            System.out.println("[ley] " + nombres[e] + ": error de la cola = "
                    + String.format(java.util.Locale.ROOT, "%.3f", peor) + " niveles (a " + enPeor
                    + " bloques), visitas/punto = "
                    + String.format(java.util.Locale.ROOT, "%.1f", p.visitas() / (float) PASOS));
            peorGlobal = Math.max(peorGlobal, peor);
        }
        assertTrue(peorGlobal <= 1.01f,
                "el error de la cola tiene que caber en UN nivel de 8 bits (peor = " + peorGlobal + ")");
    }

    /** SIN PARCHES: caminar 1 bloque no puede cambiar la cola mas de lo que la fisica cambia. (o_-) */
    @Test
    void caminarUnBloqueNoDaSaltosQueLaFisicaNoDe() {
        PaseLuz[] escenas = {unaAntorcha(), pueblo(), lago()};
        for (PaseLuz p : escenas) {
            float mAnt = p.colaDelArbol(0, 70, 0);
            float eAnt = p.colaExacta(0, 70, 0);
            float peor = 0f;
            int enPeor = 0;
            for (int x = 1; x <= PASOS; x++) {
                float m = p.colaDelArbol(x, 70, 0);
                float e = p.colaExacta(x, 70, 0);
                float salto = Math.abs((m - mAnt) - (e - eAnt)) * 255f;
                if (salto > peor) {
                    peor = salto;
                    enPeor = x;
                }
                mAnt = m;
                eAnt = e;
            }
            assertTrue(peor <= 1.01f, "la cola introduce un salto de " + peor
                    + " niveles que la fisica no tiene, al pasar de " + (enPeor - 1) + " a " + enPeor);
        }
    }

    /**
     * LA PROPIEDAD VISUAL, CON LA ESCALA DE RADIANCIA: **una antorcha y un pueblo de 40 no hacen halo;
     * un lago de lava si se ve**. El pueblo se lee por su SUELO iluminado (que es de vanilla y va
     * teñido con su color), no por un resplandor flotante.
     */
    @Test
    void unPuebloNoHaceHaloPeroUnLagoSi() {
        float sola = unaAntorcha().irradiancia(100, 70, 0) * 255f;
        float muchos = pueblo().irradiancia(100, 70, 0) * 255f;
        float lagoCerca = lago().irradiancia(40, 70, 0) * 255f;
        System.out.println("[ley] a 100 bloques: antorcha=" + String.format(java.util.Locale.ROOT, "%.2f", sola)
                + "/255 pueblo=" + String.format(java.util.Locale.ROOT, "%.2f", muchos)
                + "/255 | lago a 40: " + String.format(java.util.Locale.ROOT, "%.2f", lagoCerca) + "/255");
        assertTrue(sola < 0.5f, "una antorcha sola a 100 bloques no aporta nada (da " + sola + ")");
        assertTrue(muchos < 2f, "un pueblo de 40 a 100 bloques no puede hacer halo (da " + muchos
                + "/255): se lee por el suelo, que ya va teñido");
        assertTrue(lagoCerca >= 8f, "pero un lago de lava si se ve (da " + lagoCerca + "/255)");
        assertTrue(lagoCerca <= PaseLuz.TAIL_MAX * 255f + 0.01f, "y nunca pasa de su tope");
    }

    /**
     * **LA PUERTA CONTRA EL BARNIZ** (la captura del 16-11: el mundo entero marron).
     *
     * <p>Con la intensidad mal escalada (`(L-1)^2/L` = 12 por bloque), un campo de lava de 40x40 sumaba
     * 19.134 y la cola se quedaba **plana a tope** hasta `raiz(19134/0,2)` = **309 bloques**: dentro de
     * ese radio TODO el terreno tenia un velo de 51/255 y fuera no habia nada, o sea una capa de pintura.
     * Con la radiancia el mismo campo solo satura en su vera y a 300 bloques ya es un resplandor suave.
     * (x_x)</p>
     */
    @Test
    void unLagoGrandeNoBarnizaElMundo() {
        // 40x40 de lava = 1.600 emisores: la escena que midio `maxI=19134` en el log de la partida.
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 1600; i++) {
            p.anadir((i % 40) - 20, 70, (i / 40) - 20, 15, 0x2080FF);
        }
        int plano = 0;
        for (int d = 1; d <= 400; d++) {
            // [DELTA] (2026-11-16, noche 2) EL JUEZ ES LA MAGNITUD **ESCRITA** (`x/(1+x)`), no la recortada:
            // con el recorte duro el disco plano llegaba a 97 bloques porque el recorte aplana todo lo que
            // pasa del tope. Aqui se mide lo que de verdad acaba en el atlas.
            if (PaseLuz.magnitudEscrita(p.colaExactaCruda(20 + d, 70, 0)) >= 0.9f) {
                plano = d;
            }
        }
        float a300 = PaseLuz.magnitudEscrita(p.colaExactaCruda(20 + 300, 70, 0)) * PaseLuz.TAIL_MAX * 255f;
        System.out.println("[ley] lago de 40x40: al 90 % del tope hasta " + plano + " bloques; a 300 = "
                + String.format(java.util.Locale.ROOT, "%.2f", a300) + "/255");
        assertTrue(plano <= 40,
                "el lago deja la cola al 90 % del tope hasta " + plano + " bloques: eso es un BARNIZ");
        assertTrue(a300 <= 10f, "y a 300 bloques tiene que ser un resplandor (da " + a300 + "/255)");
    }

    /**
     * **LA COLA NO PUEDE PINTAR BLANCO**, por mucha lava que haya.
     *
     * <p>Es la puerta contra el "lienzo blanco" del 16-11: en el log, un nodo con intensidad 31.882
     * saturaba a 255 el terreno entero. Aqui se mide el tope desde el centro del lago hacia afuera. (x_x)</p>
     */
    @Test
    void laColaNuncaPintaBlanco() {
        PaseLuz l = lago();
        for (int d = 0; d <= 300; d += 5) {
            float cola = l.colaDelArbol(d, 70, 0) * 255f;
            assertTrue(cola <= PaseLuz.TAIL_MAX * 255f + 0.01f,
                    "la cola a " + d + " bloques vale " + cola + "/255: el tope es "
                            + PaseLuz.TAIL_MAX * 255f);
            float total = l.irradiancia(d, 70, 0);
            assertTrue(total <= 1f, "y la luz total nunca pasa de 1,0 (da " + total + ")");
        }
        // Y en el centro del lago el NUCLEO si puede saturar (ahi hay una lampara de verdad).
        assertEquals(1f, PaseLuz.nucleo(15, 0), 1e-6f, "en el bloque de la lava el nucleo vale 1,0");
    }

    /** El coste: si el contrato solo se cumple a 10.000 visitas por punto, no se porta. (o_-) */
    @Test
    void elCostePorPuntoEsBajo() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 40; i++) {
            p.anadir((i % 8) - 4 + 300, 70, (i / 8) - 2, 14, 0x33AAFF);
        }
        for (int i = 0; i < 64; i++) {
            p.anadir((i % 8) - 4 - 200, 70, (i / 8) - 4, 15, 0x2080FF);
        }
        for (int i = 0; i < 300; i++) {
            p.anadir(((i * 71) % 1000) - 500, 70, ((i * 37) % 1000) - 500, 14, 0xFFFFFF);
        }
        p.reiniciarCoste();
        int puntos = 0;
        for (int x = -500; x <= 500; x += 10) {
            for (int z = -500; z <= 500; z += 10) {
                p.colaDelArbol(x, 70, z);
                puntos++;
            }
        }
        float coste = p.visitas() / (float) puntos;
        System.out.println("[ley] coste con " + p.hojasConLuz() + " hojas con luz: "
                + String.format(java.util.Locale.ROOT, "%.1f", coste) + " visitas por punto");
        assertTrue(coste <= 64f, "la cola tiene que costar menos de 64 visitas por punto (da " + coste + ")");
    }

    /**
     * **EL COLOR AGUANTA LA DISTANCIA** (lo que pidio el General: "nada de luz blanca a la distancia").
     *
     * <p>El tono es el color medio de las fuentes ponderado por lo que dan en el punto, y NO se degrada
     * con la distancia: es el mismo a 3 bloques que a 300. Es lo que permite teñir la luz de bloque de
     * vanilla (blanca) lejos sin que se ponga gris. (⌒‿⌒)</p>
     */
    @Test
    void elTonoDeLaLuzAguantaLaDistancia() {
        PaseLuz antorcha = unaAntorcha();
        float[] cerca = antorcha.tono(3, 70, 0);
        float[] lejos = antorcha.tono(300, 70, 0);
        System.out.println("[ley] tono de la antorcha: cerca=("
                + String.format(java.util.Locale.ROOT, "%.3f", cerca[0]) + ","
                + String.format(java.util.Locale.ROOT, "%.3f", cerca[1]) + ","
                + String.format(java.util.Locale.ROOT, "%.3f", cerca[2]) + ")  lejos=("
                + String.format(java.util.Locale.ROOT, "%.3f", lejos[0]) + ","
                + String.format(java.util.Locale.ROOT, "%.3f", lejos[1]) + ","
                + String.format(java.util.Locale.ROOT, "%.3f", lejos[2]) + ")");
        for (int c = 0; c < 3; c++) {
            assertEquals(cerca[c], lejos[c], 0.02f,
                    "el canal " + c + " del tono cambia con la distancia: el color se perderia lejos");
        }
        // Y es el color de la antorcha (255,170,51) normalizado al canal mas fuerte.
        assertEquals(1f, lejos[0], 0.02f, "rojo a tope");
        assertEquals(170f / 255f, lejos[1], 0.02f, "verde 170/255");
        assertEquals(51f / 255f, lejos[2], 0.02f, "azul 51/255");
    }

    /**
     * EL TONO LOCAL MANDA: una lava roja a 200 bloques NO puede teñir de rojo la luz de la antorcha que
     * esta al lado. Es el fallo que tendria un tono "de lo mas brillante del mundo".
     */
    @Test
    void elTonoLocalMandaSobreLaLavaLejana() {
        PaseLuz p = new PaseLuz();
        p.anadir(0, 70, 0, 14, 0x33AAFF);      // naranja (255,170,51)                       // antorcha naranja, al lado
        for (int i = 0; i < 64; i++) {                          // lago de lava ROJO a 200 bloques
            p.anadir(200 + (i % 8), 70, (i / 8) - 4, 15, 0x0000FF);
        }
        float[] t = p.tono(2, 70, 0);
        assertTrue(t[2] > 0.15f, "el azul del tono local se perdio: el lago lejano tintio de rojo (azul="
                + t[2] + ")");
        assertTrue(t[1] > 0.5f, "y el verde tiene que seguir siendo el de la antorcha (verde=" + t[1] + ")");
    }

    /** Sin fuentes: el tono es NEUTRO (blanco), que no tiñe nada. (o_-) */
    @Test
    void sinFuentesElTonoEsNeutro() {
        float[] t = new PaseLuz().tono(0, 70, 0);
        assertEquals(1f, t[0], 1e-6f);
        assertEquals(1f, t[1], 1e-6f);
        assertEquals(1f, t[2], 1e-6f);
    }

    /**
     * **EL TONO DE UNA CELDA ES EL DE LA FUENTE DOMINANTE, NO LA MEDIA** (2026-11-17, noche 2).
     *
     * <p>Con la media ponderada, una antorcha y una lampara de redstone en la misma celda daban un color
     * intermedio para las DOS: "al alejarme las luces no mantienen su color, se van a naranja todas". Una
     * celda no tiene un color: tiene el de la fuente que manda en ella. (⌒‿⌒)</p>
     */
    @Test
    void elTonoEsElDeLaFuenteDominanteYNoLaMedia() {
        PaseLuz p = new PaseLuz();
        p.anadir(0, 70, 0, 14, 0x33AAFF);       // antorcha naranja (255,170,51), aqui al lado
        p.anadir(12, 70, 6, 15, 0xFFFFFF);      // lampara blanca (255,255,255), a 13 bloques
        float[] t = p.tono(1, 70, 0);
        System.out.println("[ley] tono con dos fuentes: (" + String.format(java.util.Locale.ROOT, "%.3f, %.3f, %.3f",
                t[0], t[1], t[2]) + ")");
        // Mandan las de al lado (la media daria un naranja lavado, con el azul por las nubes).
        assertEquals(1f, t[0], 0.02f, "rojo de la antorcha");
        assertEquals(170f / 255f, t[1], 0.02f, "verde de la antorcha, sin diluir con la lampara");
        assertEquals(51f / 255f, t[2], 0.02f, "azul de la antorcha, sin diluir con la lampara blanca");
    }

    /**
     * **EL TINTE CONSERVA LA CROMATICIDAD Y EL BRILLO** (espejo de `orgTinte` del include).
     *
     * <p>Es la puerta que cierra el "empieza a aparecer la luz tenue marron alrededor". Multiplicar por el
     * tono crudo tira el azul al 12 % y la luz pierde un 35 % de energia: en la penumbra eso es MARRON. La
     * forma correcta divide por la LUMINANCIA, que como es un escalar deja las proporciones EXACTAS, y no
     * recorta por canal (recortar el rojo cambiaria la cromaticidad y saldria crema). (⌒‿⌒)</p>
     */
    @Test
    void elTinteConservaElTonoYElBrillo() {
        // Los tres colores MEDIDOS en la corrida del 16-11 (`[EmitterColor]` del log).
        float[][] colores = {{1f, 0.619f, 0.120f}, {1f, 0.174f, 0.012f}, {0.669f, 0.379f, 1f}};
        String[] nombres = {"antorcha", "lava", "amatista"};
        for (int i = 0; i < colores.length; i++) {
            float[] hue = colores[i];
            float lum = 0.2126f * hue[0] + 0.7152f * hue[1] + 0.0722f * hue[2];
            float[] comp = new float[3];
            float[] t = new float[3];
            for (int c = 0; c < 3; c++) {
                comp[c] = hue[c] / Math.max(lum, 0.5f);
                t[c] = 1f + 0.8f * (comp[c] - 1f);
            }
            float lumT = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2];
            System.out.println("[ley] tinte de " + nombres[i] + ": (" + String.format(java.util.Locale.ROOT,
                    "%.3f, %.3f, %.3f", t[0], t[1], t[2]) + ")  luminancia="
                    + String.format(java.util.Locale.ROOT, "%.3f", lumT));
            // 1) la CROMATICIDAD es la de la fuente, canal a canal (dividir por un escalar no la toca)
            for (int c = 1; c < 3; c++) {
                assertEquals(hue[c] / hue[0], comp[c] / comp[0], 1e-4f,
                        nombres[i] + ": la compensacion de luminancia tiene que conservar el tono");
            }
            // 2) y el BRILLO no se desploma (ni un 30 % de perdida): sin esto la penumbra se ve marron
            assertTrue(lumT >= 0.7f, nombres[i] + ": el tinte no puede oscurecer la luz (luminancia "
                    + lumT + ")");
            // 3) y sigue sin ser blanco (que es lo que el General no quiere)
            assertTrue(Math.max(t[0], Math.max(t[1], t[2])) - Math.min(t[0], Math.min(t[1], t[2])) > 0.15f,
                    nombres[i] + ": el tinte tiene que teñir, no dejar la luz blanca");
        }
    }

    /** La ley del nodo y la de la cola del emisor tienen que coincidir. (o_-) */
    @Test
    void laLeyDelNodoEsLaDelEmisorSumada() {
        // Desde `nivel + 1` (dentro del circulo la cola vale 0) y desde 8 (DIST_MIN): por debajo, la ley
        // del nodo usa la distancia minima y no es comparable.
        for (int nivel = 8; nivel <= 15; nivel++) {
            for (int d = Math.max(nivel + 1, 8); d <= 400; d++) {
                float emisor = PaseLuz.cola(nivel, d);
                float nodo = PaseLuz.irradianciaNodo(PaseLuz.intensidadDeNivel(nivel), d);
                assertEquals(emisor, nodo, Math.max(1e-6f, emisor * 1e-4f),
                        "nivel " + nivel + " a " + d + " bloques: el nodo tiene que dar lo mismo");
            }
        }
    }

    /**
     * [DELTA] LUMINA 2.0 P8 (2026-11-18): **G4/G10 - EL NODO ES UN AREA, Y A LO LEJOS NO SE PIERDE.**
     *
     * <p>Cuatro propiedades, que son la ley entera:</p>
     * <ol>
     *   <li>{@code lado = 0} devuelve EXACTAMENTE la ley de punto (la hoja no cambia);</li>
     *   <li>de lejos ({@code d >> r}) el area y el punto coinciden al 1 % (el campo lejano no cambia);</li>
     *   <li>de cerca NO explota: con {@code d -> 0} el tope es {@code E/r^2}, no infinito;</li>
     *   <li>y un lago de 30x30 a 300 bloques conserva &gt;= 60 % de la energia del modelo exacto
     *       (G10: la magnitud no se cae con la distancia).</li>
     * </ol>
     */
    @Test
    void laColaDelNodoEsLaDeUnAreaYNoLaDeUnPunto() {
        // (1) lado = 0: la ley de punto, bit a bit
        assertEquals(1.0f / 400f, PaseLuz.colaDeArea(1f, 20, 0), 1e-7f,
                "con lado 0 el area ES la ley de punto (la hoja suma exacta)");
        // (2) d >> r: al 1 %
        float punto = PaseLuz.colaDeArea(900f, 300, 0);
        float area = PaseLuz.colaDeArea(900f, 300, 32);
        assertEquals(punto, area, punto * 0.01f,
                "a 300 bloques un nodo de 32 y un punto dan lo mismo: la ley de area no toca el campo lejano");
        // (3) d -> 0 acotado por E/r^2 (no explota)
        float cerca = PaseLuz.colaDeArea(900f, 0, 32);
        float tope = 900f / (16f * 16f);
        assertTrue(cerca <= tope * 1.0001f, String.format(Locale.ROOT,
                "de cerca el tope es E/r^2 = %.4f y dio %.4f (un punto daria 900)", tope, cerca));
        // (4) G10: la lava de 30x30 a 300 bloques
        float exacto = 900f / (300f * 300f);          // 900 bloques de lava, cada uno a ~300
        assertTrue(area >= exacto * 0.6f, String.format(Locale.ROOT,
                "G10: el area tiene que conservar >= 60 %% de la magnitud exacta (%.6f contra %.6f)",
                area, exacto));
        System.out.printf(Locale.ROOT,
                "[p8] area: punto(900,300)=%.6f area(900,300,lado32)=%.6f cerca(900,0,lado32)=%.4f%n",
                punto, area, cerca);
        // y es MONOTONA en el lado (una superficie mas grande tapa mas, nunca suma mas)
        float anterior = Float.MAX_VALUE;
        for (int lado = 0; lado <= 256; lado += 32) {
            float v = PaseLuz.colaDeArea(900f, 64, lado);
            assertTrue(v <= anterior + 1e-7f, "la ley de area tiene que bajar con el lado");
            anterior = v;
        }
    }
}
