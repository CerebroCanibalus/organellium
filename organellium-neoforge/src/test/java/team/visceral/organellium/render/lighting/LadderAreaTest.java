// [DELTA] LUMINA 2.0 (2026-11-18) - puerta de L2-P8: LA COLA DE UN GRUPO ES UN AREA LIGHT, NO UN PUNTO.
//
// La ley de 4.6(b) del plan: la irradiancia de una superficie emisiva de radio r vista desde d es
//     E / (d^2 + r^2)
// y no `E / d^2`. Los dos defectos del modelo de punto son concretos y medibles: de CERCA explota
// (d -> 0) y de LEJOS se apaga como una cerilla, asi que una lava de 30x30 deja de tener tamano angular.
//
// QUE FIJA ESTA PUERTA (y ninguna otra): que el shader hace lo que dice `PaseLuz.colaDeArea` en el nodo
// del arbol, en el RESTO de la columna y -lo que mas se olvida- NO en la HOJA, donde las fuentes se suman
// una a una y el radio es 0 por construccion.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.junit.jupiter.api.Test;

class LadderAreaTest {

    private static final Path SHADER = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");

    /**
     * **EL AREA NO CAMBIA EL CAMPO LEJANO Y SI TAPA EL AGUJERO DE CERCA.**
     *
     * <p>Con `lado = 16` (el bucket de la escalera) el radio es 8: a 300 bloques la diferencia con el
     * modelo de punto es del 0,07 % (nada: G1 intacta) y a 16 bloques vale el 80 % (no explota).</p>
     */
    @Test
    void elAreaTapaElAgujeroCercanoSinTocarElCampoLejano() {
        // Un emisor de nivel 15 (lava): su intensidad es 1,0 en las unidades de la cola.
        float energia = PaseLuz.intensidadDeNivel(15);
        int lado = LadderEmitters.PASO;
        double cerca = PaseLuz.colaDeArea(energia, 16, lado) / PaseLuz.cola(15, 16);
        double medio = PaseLuz.colaDeArea(energia, 64, lado) / PaseLuz.cola(15, 64);
        double lejos = PaseLuz.colaDeArea(energia, 300, lado) / PaseLuz.cola(15, 300);
        System.out.printf(Locale.ROOT,
                "[area] lado=%d : a 16 bloques el area da %.3f del punto ; a 64 %.4f ; a 300 %.5f%n",
                lado, cerca, medio, lejos);
        assertTrue(cerca < 0.85, "de cerca TIENE que valer menos (el punto explota): " + cerca);
        assertTrue(cerca > 0.60, "y no tanto como para apagar la cola de al lado: " + cerca);
        assertTrue(lejos > 0.995, "a 300 bloques el campo lejano no puede moverse: " + lejos);
        // El lado 0 es EXACTAMENTE la ley de punto (contrato de la hoja).
        assertEquals(PaseLuz.cola(15, 40), PaseLuz.colaDeArea(energia, 40, 0), 1.0e-6,
                "con lado 0 la funcion tiene que ser la ley de punto, al bit");
    }

    /**
     * **DONDE SE APLICA.** El nodo del arbol y el RESTO de la columna son GRUPOS (area); la hoja son
     * fuentes sueltas (punto). Si alguien mete el area en la hoja, el charco de una antorcha sola se
     * apaga sin motivo; si la quita del nodo, vuelve el `1/d^2` que explota.
     */
    @Test
    void elAreaSeAplicaEnElNodoYEnElRestoPeroNoEnLaHoja() throws Exception {
        String s = Files.readString(SHADER);
        assertTrue(s.contains("int ladoNodo = int(nodos[o + 5]);"),
                "el nodo tiene que leer su LADO del arbol (no un radio inventado)");
        assertTrue(s.contains("float crudo = inten / float(dm * dm + int(radio * radio));"),
                "el nodo del arbol tiene que ser un AREA LIGHT (d^2 + r^2)");
        assertTrue(s.contains("const int RESTO_R2 = (BUCK_PASO / 2) * (BUCK_PASO / 2);"),
                "el RESTO de la columna es la columna entera: su radio es el del bucket");
        assertTrue(s.contains("float vr = resto / float(drm * drm + RESTO_R2);"),
                "y tiene que aplicarse con el mismo denominador");
        // La HOJA suma sus fuentes exactas: su `orgEmitterCola` es la ley de punto y eso es correcto.
        assertTrue(s.contains("float orgEmitterCola(int level, int dist)"),
                "la hoja conserva la ley de punto (radio 0: son fuentes sueltas)");
        assertTrue(s.contains("return (n * n) / (d * d);"),
                "y esa ley de punto no puede llevar radio: el bloque mide 1");
    }
}
