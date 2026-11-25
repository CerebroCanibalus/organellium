// [DELTA] D0 (2026-11-24) LA PUERTA DEL ARBITRAJE POR DIMENSION.
//
// QUE VIGILA: que sin entrada se HEREDE el global (nunca un default cableado por dimension), que un
// override mande SOLO en su dimension, que cambiar de dimension no mezcle valores, y que una dimension
// de un MOD funcione sin tocar una lista.
//
// POR QUE: (b) del plan 9.7 -"cada dimension manda en su ambientacion"- y la landmine 152: un detector
// que cada pieza resuelve por su cuenta deja el Nether con el sello del Overworld. La clave es el
// `ResourceLocation` de la dimension, y un datapack anade dimensiones: una lista cableada miente en
// cuanto se instala un mod de dimensiones. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class OscuridadDimensionesTest {

    /** El global del preset `dura`: el que se hereda si la dimension no dice nada. (o_-) */
    private static final float[] DURA = {0.60f, 0.15f, 1.15f};

    /** Una clave de dimension se escribe como `<clave base>.<dimension>`. (o_-) */
    private static Map<String, String> con(String base, String dim, String valor) {
        Map<String, String> m = new HashMap<>();
        m.put(base + "." + dim, valor);
        return m;
    }

    /** **SIN ENTRADA SE HEREDA EL GLOBAL**, en las tres perillas y sin inventar ningun default. (o_-) */
    @Test
    void sinEntradaHeredaElGlobal() {
        float[] p = Oscuridad.resolver("minecraft:the_nether", new HashMap<>(), DURA.clone());
        assertEquals(DURA[0], p[0], 1e-6, "noche: hereda");
        assertEquals(DURA[1], p[1], 1e-6, "cuevas: hereda");
        assertEquals(DURA[2], p[2], 1e-6, "gamma: hereda");
        // Y sin nivel (dimension vacia: menu, arranque) tambien: solo el global. (o_-)
        float[] v = Oscuridad.resolver("", con(Oscuridad.KEY_NOCHE, "minecraft:overworld", "0.0"),
                DURA.clone());
        assertEquals(DURA[0], v[0], 1e-6, "sin dimension no se aplica ningun override");
    }

    /** **EL OVERRIDE MANDA SOLO EN SU DIMENSION.** (o_-) */
    @Test
    void elOverrideMandaSoloEnSuDimension() {
        Map<String, String> claves = new HashMap<>();
        claves.putAll(con(Oscuridad.KEY_CUEVAS, "minecraft:the_nether", "0.0"));
        claves.putAll(con(Oscuridad.KEY_GAMMA, "minecraft:the_nether", "1.4"));
        float[] nether = Oscuridad.resolver("minecraft:the_nether", claves, DURA.clone());
        float[] overworld = Oscuridad.resolver("minecraft:overworld", claves, DURA.clone());
        System.out.printf(Locale.ROOT,
                "[oscuridad-dim] nether=(%.2f, %.2f, %.2f) overworld=(%.2f, %.2f, %.2f)%n",
                nether[0], nether[1], nether[2], overworld[0], overworld[1], overworld[2]);
        assertEquals(0.0f, nether[1], 1e-6, "el Nether tiene SU cuevas (0 = lava manda)");
        assertEquals(1.4f, nether[2], 1e-6, "y SU gamma");
        assertEquals(DURA[0], nether[0], 1e-6, "lo que no overridea, hereda");
        assertEquals(DURA[1], overworld[1], 1e-6, "el Overworld NO puede recibir el valor del Nether");
        assertEquals(DURA[2], overworld[2], 1e-6, "ni su gamma");
    }

    /**
     * **CAMBIAR DE DIMENSION NO MEZCLA VALORES.** La resolucion es una funcion PURA: se le pasa el
     * global y las claves, no un estado acumulado. Se comprueba en el orden que duele (A, B, A) y con
     * un global distinto en medio: el segundo A tiene que salir igual que el primero. (o_-)
     */
    @Test
    void cambiarDeDimensionNoMezclaValores() {
        Map<String, String> claves = con(Oscuridad.KEY_CUEVAS, "minecraft:the_end", "0.9");
        float[] a1 = Oscuridad.resolver("minecraft:the_end", claves, DURA.clone());
        float[] b = Oscuridad.resolver("minecraft:overworld", claves, new float[] {1.0f, 0.5f, 0.9f});
        float[] a2 = Oscuridad.resolver("minecraft:the_end", claves, DURA.clone());
        assertEquals(a1[0], a2[0], 1e-9, "volver al End tiene que dar lo mismo: noche");
        assertEquals(a1[1], a2[1], 1e-9, "volver al End tiene que dar lo mismo: cuevas");
        assertEquals(a1[2], a2[2], 1e-9, "volver al End tiene que dar lo mismo: gamma");
        assertNotEquals(a1[1], b[1], "el Overworld no hereda la cuevas del End");
    }

    /**
     * **UNA DIMENSION DE UN MOD FUNCIONA SIN LISTA.** El id es un `ResourceLocation` cualquiera: si
     * esto exigiera una lista, el primer mod de dimensiones que instale el General dejaria su mundo con
     * la ambientacion de otro. (o_-)
     */
    @Test
    void unaDimensionDeUnModFuncionaSinLista() {
        Map<String, String> claves = con(Oscuridad.KEY_NOCHE, "mimod:luna", "0.0");
        float[] p = Oscuridad.resolver("mimod:luna", claves, DURA.clone());
        assertEquals(0.0f, p[0], 1e-6, "el override de una dimension de mod tiene que aplicarse");
        assertEquals(DURA[1], p[1], 1e-6, "y el resto hereda");
    }

    /** **EL RECORTE ES POR PERILLA**, con los limites del plan (0..1.5, 0..1, 0.7..1.6). (o_-) */
    @Test
    void elRecorteEsPorPerilla() {
        Map<String, String> claves = new HashMap<>();
        claves.putAll(con(Oscuridad.KEY_NOCHE, "minecraft:overworld", "9"));
        claves.putAll(con(Oscuridad.KEY_CUEVAS, "minecraft:overworld", "-3"));
        claves.putAll(con(Oscuridad.KEY_GAMMA, "minecraft:overworld", "99"));
        float[] p = Oscuridad.resolver("minecraft:overworld", claves, DURA.clone());
        assertEquals(Oscuridad.NOCHE_MAX, p[0], 1e-6, "noche se recorta a 1,5");
        assertEquals(Oscuridad.CUEVAS_MIN, p[1], 1e-6, "cuevas se recorta a 0");
        assertEquals(Oscuridad.GAMMA_MAX, p[2], 1e-6, "gamma se recorta a 1,6");
    }
}
