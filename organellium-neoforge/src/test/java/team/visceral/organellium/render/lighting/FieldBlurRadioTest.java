// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL DIFUMINADO DEL COMPOSITO (`field_blur.csh`).
//
// POR QUE EXISTE: este pase es el unico que MODIFICA el composito en sitio (B -> T -> B), y es donde
// viven los dos fallos que ya han pasado o casi pasan:
//   1. si no respeta la mascara del splat, difumina tiles que el splat NO recompuso y el suavizado se
//      ACUMULA frame a frame (la luz se desparrama sola, sin un solo error);
//   2. si tocase el alfa, rompe la cobertura del near tier (que es la marca de autoridad del far tier).
//
// Y fija la politica nueva: el radio del difuminado sale de la ENERGIA de la muestra (contact
// hardening por energia; ver `docs/plans/luz-profundidad.md`). Un cambio de constantes que la deje en
// un radio fijo devuelve las sombras "de plastico" y nadie se entera mirando el codigo.
//
// Es un gate de TEXTO a proposito: el shader no se puede ejecutar en JUnit (hace falta device), y lo
// que se rompe aqui son cosas que un compilador acepta encantado.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FieldBlurRadioTest {

    private static final Path KERNEL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh");

    private static String kernel() throws Exception {
        assertTrue(Files.exists(KERNEL), "no existe " + KERNEL);
        return Files.readString(KERNEL);
    }

    @Test
    void respetaLoQueRecompusoElSplatParaNoAcumular() throws Exception {
        String k = kernel();
        // [DELTA] LUMINA PERF (2026-12-02): EL CONTRATO ES EL MISMO, LA FORMA ES OTRA.
        //
        // Antes el blur recorria TODO el atlas y se saltaba un tile mirando el bit de la mascara.
        // Eso costaba 1.024.000 grupos de trabajo por frame (64 x 8.000 x 2 pasadas) para trabajar en
        // 5-8 tiles (medido: `blurTiles=5`). Ahora el TILE SALE DE LA LISTA y el despacho solo cubre
        // los tiles que el splat recompuso: la garantia de "no difuminar dos veces el mismo tile" pasa
        // del `return` por texel al propio despacho. Si el shader volviera a la mascara, el despacho
        // por lista le daria coordenadas que no son las suyas.
        assertTrue(k.contains("tiles[pc.base + gl_WorkGroupID.y]"),
                "el tile del blur tiene que salir de la LISTA de tiles sucios (mas la base de la ola)");
        assertFalse(sinComentarios(k).contains("sucios["),
                "el shader volvio a leer la mascara de bits: el despacho por lista no la llena");
    }

    /** El fuente sin comentarios de linea (el arreglo se explica citando la mascara vieja). (o_-) */
    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    /**
     * **EL RADIO ES FIJO Y CONTIGUO** (y por que cambio).
     *
     * <p>[DELTA] (2026-11-17, noche 5) Esta puerta exigia el "contact hardening": radio 1 pegado a la
     * luz y hasta 3 en la penumbra. Estaba BENDICIENDO un defecto (landmine 85): con radio 2 o 3 los
     * taps caian en +-2/+-3, o sea que el kernel **se saltaba las muestras contiguas** -no era un
     * filtro, era "el promedio de un punto a 3 bloques en cada direccion"- y eso deja dientes y moteado
     * en la penumbra. Ademas el radio cambiaba A SALTOS por bandas de energia, y un radio que salta se
     * ve como anillos. Reporte del General: "es muy caotico, en los bordes tiene mas intensidad de
     * forma desorganizada".</p>
     *
     * <p>La puerta ahora exige lo contrario: radio 1 (todos los vecinos inmediatos, sin huecos) y NADA
     * de bandas de energia. (x_x)</p>
     */
    @Test
    void elRadioEsFijoYContiguo() throws Exception {
        String k = kernel();
        assertTrue(k.contains("int radio = 1;"),
                "el radio del difuminado tiene que ser FIJO: los taps a +-2/+-3 se saltan las muestras"
                        + " contiguas y dejan dientes en la penumbra");
        assertTrue(!k.contains("energia >= 200u"),
                "nada de bandas de energia: un radio que salta se ve como anillos");
        assertTrue(k.contains("max(lx - radio, 0)") && k.contains("min(lx + radio, LATTICE - 1)"),
                "la pasada horizontal usa el radio, recortado a la fila");
        assertTrue(k.contains("max(remY - radio, 0)") && k.contains("min(remY + radio, TILE_H - 1)"),
                "la pasada vertical usa el radio, recortado al tile");
    }

    @Test
    void elAlfaNoSeFiltra() throws Exception {
        String k = kernel();
        assertTrue(k.contains("uvec4(r, g, bch, centro.a)"),
                "el alfa (cobertura del near tier) se COPIA del centro: filtrarlo dejaria al far tier "
                        + "hablando donde no debe");
    }

    /**
     * **[DELTA] LUMINA (2026-11-30): EL KERNEL ES 1/4/6/4/1 Y LOS DOS ANILLOS ESTAN RECORTADOS.**
     *
     * <p>Pedido del General: "necesitan mucha mas difuminacion de los bordes, practicamente puedes
     * contar los bloques sobre los que iluminan". MEDIDO en `lagK-plan8-fabrica` (planicie con la
     * config del juego): el perfil radial cae 242 -> 78 en r=7 y 42 en r=8, o sea 35 de luma en UN
     * bloque; la rampa eran 2 bloques.</p>
     *
     * <p>Lo que esta puerta impide: (a) que el anillo exterior (+-2) NO se recorte, porque entonces
     * sangra 16 bloques de fila en fila (landmine 111 de nuevo) y se ve una barra de luz cruzando el
     * mundo; (b) que se vuelva a "promediar" sin `max`, que es lo que restaba el pico del charco
     * (el -56 % del 19-11); (c) que el kernel deje de ser CONTIGUO: saltarse el vecino inmediato y
     * promediar solo +-2 es lo que deja dientes (2026-11-17). (x_x)</p>
     */
    @Test
    void elKernelEsBinomialYLosDosAnillosSeRecortan() throws Exception {
        String k = kernel();
        assertTrue(k.contains("int radio2 = 2;"),
                "falta el segundo anillo: sin el la rampa del borde vuelve a ser de 2 bloques");
        assertTrue(k.contains("max(lx - radio2, 0)") && k.contains("min(lx + radio2, LATTICE - 1)"),
                "el anillo +-2 de la pasada horizontal tiene que recortarse a la FILA (si no, sangra"
                        + " 16 bloques y se ve una barra de luz)");
        assertTrue(k.contains("max(remY - radio2, 0)") && k.contains("min(remY + radio2, TILE_H - 1)"),
                "el anillo +-2 de la pasada vertical tiene que recortarse al TILE");
        assertTrue(k.contains("4u * va.r") && k.contains("6u * centro.r") && k.contains("va2.r")
                        && k.contains("vb2.r"),
                "los pesos tienen que ser 1/4/6/4/1 (CONTIGUOS): un kernel que se salta el vecino"
                        + " inmediato deja dientes en la penumbra");
        assertTrue(k.contains("max(centro.r, (va2.r") && k.contains("max(centro.g, (va2.g"),
                "el difuminado sigue siendo MONOTONO (max con el centro): solo puede subir un texel");
    }
}
