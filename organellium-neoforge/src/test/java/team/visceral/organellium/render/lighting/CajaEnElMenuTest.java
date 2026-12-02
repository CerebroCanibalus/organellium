// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE LA CAJA EN EL MENU.
//
// POR QUE EXISTE: la caja se puede elegir en el archivo, pero si el menu no la ofrece, el jugador no
// la encuentra; y si la ofreciera SIN avisar del reinicio, la cambiaria y no veria nada (los shaders
// se compilan con el numero y el atlas se dimensiona con el). Las tres piezas van juntas:
//   1. la pagina de opciones tiene la entrada y pide reinicio;
//   2. el binding escribe en el archivo del MOTOR (que es de donde lee el motor), no en otro;
//   3. las claves de idioma existen en ingles y en espanol (las variantes regionales se derivan).
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.glue.config.CajaCalidad;

class CajaEnElMenuTest {

    private static final Path PAGINA = Path.of(
            "src/main/java/team/visceral/organellium/render/gui/OrganelliumGameOptionPages.java");
    private static final Path LANG = Path.of("src/main/resources/assets/organellium/lang");

    /**
     * **EL MENU OFRECE LA CAJA Y AVISA DEL REINICIO.**
     *
     * <p>Y el binding escribe en el archivo del MOTOR: si escribiera en el de LUMINA, el menu ensenaria
     * "Larga" y el motor arrancaria con "Normal" (dos fuentes para el mismo numero). (x_x)</p>
     */
    @Test
    void laPaginaOfreceLaCajaConAvisoDeReinicio() throws Exception {
        String src = leer(PAGINA);
        int ini = src.indexOf("StandardOptions.Option.LUMINA_BOX");
        assertTrue(ini > 0, "la pagina de opciones no tiene la entrada de la caja (LUMINA_BOX)");
        String bloque = src.substring(ini, Math.min(src.length(), ini + 3000));
        assertTrue(bloque.contains("OptionFlag.REQUIRES_GAME_RESTART"),
                "la caja tiene que pedir reinicio: se compila en los shaders y el atlas se dimensiona con ella");
        assertTrue(bloque.contains("EngineAutoConfig.writeUserValue"),
                "el binding tiene que escribir el valor en el archivo del MOTOR");
        assertTrue(bloque.contains("VoxelOccupancyBuffer.CLAVE_CAJA"),
                "y en la MISMA clave que lee el motor (`VoxelOccupancyBuffer.CLAVE_CAJA`), no en otra");
        assertTrue(bloque.contains("CajaCalidad.de("),
                "el valor que muestra sale del archivo, normalizado con la misma regla que el motor");
    }

    /** **LOS TRES PASOS DEL MENU SON LOS TRES TAMANOS DEL MOTOR.** */
    @Test
    void losTresPasosSonLosTamanosDelMotor() {
        assertEquals(16, CajaCalidad.CORTA.secciones);
        assertEquals(20, CajaCalidad.NORMAL.secciones);
        assertEquals(24, CajaCalidad.LARGA.secciones);
        // Y el valor que se muestra coincide con lo que el motor va a hacer para cualquier numero.
        for (int n = 0; n <= 30; n++) {
            int normalizada = VoxelOccupancyBuffer.normalizarCaja(n);
            assertEquals(CajaCalidad.de(n).secciones, normalizada,
                    "el menu ensenaria un paso y el motor usaria otro para el valor " + n);
        }
    }

    /**
     * **LAS CLAVES DE IDIOMA ESTAN EN INGLES Y EN ESPANOL.**
     *
     * <p>Una clave sin traducir se ve como `organellium.options.lumina.box.name` en el menu: no es
     * "falta un texto", es una opcion que parece rota. Las seis variantes regionales se derivan de
     * `es_es` con el generador, asi que aqui basta comprobar las dos fuentes. (o_-)</p>
     */
    @Test
    void lasClavesDeIdiomaExisten() throws Exception {
        for (String locale : new String[]{"en_us", "es_es"}) {
            String json = leer(LANG.resolve(locale + ".json"));
            for (String clave : new String[]{
                    "organellium.options.lumina.box.name",
                    "organellium.options.lumina.box.tooltip",
                    "organellium.options.lumina.box.corta",
                    "organellium.options.lumina.box.normal",
                    "organellium.options.lumina.box.larga"}) {
                assertTrue(json.contains("\"" + clave + "\""),
                        locale + ".json: falta la clave " + clave);
            }
        }
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
