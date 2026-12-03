// [DELTA] (2026-12-01) - Module: neoforge
//
// LA PUERTA DE LA AUTORIDAD DEL FAR TIER (`field_splat.csh`): LA COLA NO HABLA DONDE EL NUCLEO ES
// UNA DUDA.
//
// POR QUE EXISTE (landmine 257, medido el 2026-11-30): el General reporto "al alejarme se ilumina
// alrededor de las fuentes de luz". El anillo de 50-60 de luma en r=13..21 (fondo 32) que se ve en la
// foto `planicie` estaba SOLO en la corrida con el horneado a medias (`tilesValidos` 3857 contra 4751
// en la misma escena, mismo far tier y los mismos 16 emisores), y empezaba en el BORDE DE SECCION.
//
// La causa es UNA linea: `farAllowed = (baked.a == 0u)`, y un tile sin hornear se lee como cobertura
// cero. "Esta seccion no tiene ningun emisor que la alcance" y "esta seccion todavia no se ha
// horneado" son HECHOS DISTINTOS y la cola solo tiene derecho al primero. Sin la segunda condicion,
// la duda del nucleo se interpretaba como "aqui no hay emisor" y la cola pintaba su ley con sus
// celdas de 8.
//
// Es la landmine 209 al reves: alli una duda no dejaba pasar luz (opacidad por defecto), aqui una
// duda DEJABA PINTAR. La regla de R2 -"una seccion sin hornear da cobertura 0 => manda vanilla, y asi
// no hay agujeros negros mientras el horneado alcanza"- ya lo decia; esta puerta lo fija.
//
// Es un gate de TEXTO a proposito: el shader no se puede ejecutar en JUnit (hace falta device) y lo
// que se rompe aqui es una condicion booleana que el compilador acepta encantado.
//
// ASCII puro. (???)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class FarAutoridadDudaTest {

    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    private static String fuente() throws Exception {
        return Files.readString(SPLAT);
    }

    /**
     * **LA COLA EXIGE COBERTURA CERO *Y* DATO.** El `tileConDato` es la diferencia entre "no hay luz"
     * y "no lo se": sin el, la seccion que aun no se ha horneado (cobertura 0 por defecto) le da
     * permiso de pintar al far tier y aparece el anillo alrededor de cada fuente.
     */
    @Test
    void laColaExigeQueLaSeccionTengaDato() throws Exception {
        String src = fuente();
        assertTrue(src.contains("float farAllowed = (max(baked.r, max(baked.g, baked.b)) == 0u && tileConDato) ? 1.0 : 0.0;"),
                "`farAllowed` tiene que exigir las DOS condiciones: que el near tier NO TENGA LUZ "
                        + "(max(rgb) == 0; el alfa ya es la COBERTURA desde 2026-12-03) Y `tileConDato` "
                        + "(la seccion esta horneada, o sea que sabemos que de verdad no hay emisor). Con "
                        + "solo la primera, una seccion sin hornear da permiso y el far tier pinta su ley "
                        + "encima (landmine 257)");
        assertFalse(src.contains("float farAllowed = (baked.a == 0u && tileConDato) ? 1.0 : 0.0;"),
                "`baked.a` ya no significa 'sin luz': es la cobertura (255 en todo tile horneado)");
        assertFalse(src.contains("float farAllowed = (baked.a == 0u) ? 1.0 : 0.0;"),
                "esa es la forma que deja pintar a la cola donde el nucleo es una DUDA: no puede "
                        + "volver");
    }

    /** **`tileConDato` SALE DE LA MASCARA DE TILES VALIDOS, no de un contador local.** */
    @Test
    void elDatoDelTileVieneDeLaMascara() throws Exception {
        String src = fuente();
        assertTrue(src.contains("bool tileConDato = tileValido(int(slot));"),
                "la señal de 'esta horneada' es `tileValido`, el mismo bit que decide si el tile se "
                        + "lee (si se inventara otra fuente, la lectura y la autoridad podrian discrepar)");
        // Regex y no `contains` con salto de linea: el fichero puede estar en LF o en CRLF segun el
        // checkout (autocrlf), y una puerta que depende del fin de linea falla por el motivo
        // equivocado (landmine 239).
        assertTrue(src.matches("(?s).*if \\(tileConDato\\) \\{\\s*baked = imageLoad\\(fieldA, texel\\);.*"),
                "la lectura del tile tiene que seguir guardada por la MISMA variable: el arreglo es "
                        + "una sola verdad, no dos comprobaciones parecidas");
    }

    /** **LA AUTORIDAD SIGUE MULTIPLICANDO, Y EL ALFA SIGUE PEDIDA A LA LUZ DIRECTA.** */
    @Test
    void laPuertaSigueMandandoEnLasDosRamas() throws Exception {
        String src = fuente();
        assertTrue(src.contains("farVal *= pc.kFar * farAllowed;"),
                "la cola se multiplica por la puerta: si el `* farAllowed` desaparece, el defecto "
                        + "vuelve sin que nada lo diga");
        assertTrue(src.contains("* pc.pad0 * farAllowed;"),
                "el rebote grueso respeta la misma puerta (landmine 195: el rebote no cuela por la "
                        + "sombra del near tier)");
        assertTrue(src.contains("* float(pc.reboteFinoK) / (6.0 * 255.0) * farAllowed;"),
                "el rebote fino tambien");
        assertTrue(src.contains("if (max(baked.r, max(baked.g, baked.b)) == 0u"),
                "la autoridad se reclama por la luz DIRECTA y con el umbral de ruido (S4-sexies-quater): "
                        + "con la cola callada, `chosen` vale 0 y la muestra se queda en vanilla. La "
                        + "señal de 'el near tier no tiene luz' es max(rgb) == 0 (el alfa es cobertura)");
    }
}
