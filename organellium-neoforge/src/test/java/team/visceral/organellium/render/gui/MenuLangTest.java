// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DE IDIOMA DEL MENU: cada perilla que construimos y cada cabecera de bloque tiene que
// existir en INGLES, en ESPANOL (Espana) **y en las SEIS variantes regionales de espanol**.
//
// POR QUE EXISTE: el menu del vendor pinta `Component.translatable(clave).getString()` en las
// cabeceras y el propio texto en los widgets. Si una clave falta, Minecraft NO avisa: cae a `en_us`
// (el idioma base) => el jugador ve medio menu en ingles y nadie se entera hasta que alguien abre la
// pantalla en ese idioma. Y OJO: un `es_mx` NO hereda de `es_es`; hereda de `en_us`. Asi que una
// variante regional incompleta es una variante que ensena ingles, no castellano de Espana.
//
// LAS SIETE: `es_ar, es_cl, es_ec, es_es, es_mx, es_uy, es_ve` (lista oficial del indice de assets de
// Minecraft 1.21.1, `17.json`). Las seis regionales NO se escriben a mano: las DERIVA
// `scripts/gen_lang_es.py` desde `es_es` (fuente unica) con una tabla de diferencias corta. Aqui solo
// se comprueba que ninguna se quedo corta; que el texto este al dia lo dice el `--check` del script.
//
// ALCANCE A PROPOSITO: solo las perillas NUESTRAS que se pueden construir sin Minecraft ni
// `FMLPaths` (`WorldgenVendorOptions` y `NieblaOpciones`). LUMINA y el resto del vendor necesitan el
// arranque del juego y se verifican abriendo la pantalla (ver docs/plans/menu-auditoria-playtest.md).
//
// En un test no hay ResourceManager, asi que `getName().getString()` devuelve LA CLAVE: eso es justo
// lo que se compara contra los json.
package team.visceral.organellium.render.gui;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.Option;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.glue.config.EngineSettings;
import team.visceral.organellium.render.fog.NieblaOpciones;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

class MenuLangTest {

    /** El idioma base y la fuente de las variantes. (o_-) */
    private static final String[] IDIOMAS_BASE = { "en_us", "es_es" };

    /**
     * Las seis variantes regionales de espanol de Minecraft 1.21.1 (indice de assets `17.json`).
     * (`es_es` va aparte porque es la fuente, no una variante derivada.)
     */
    private static final String[] VARIANTES_ES = {
            "es_ar", "es_cl", "es_ec", "es_mx", "es_uy", "es_ve"
    };

    private static JsonObject idioma(String codigo) {
        String ruta = "/assets/organellium/lang/" + codigo + ".json";
        InputStream in = MenuLangTest.class.getResourceAsStream(ruta);

        assertNotNull(in, "no encuentro " + ruta + " en el classpath (¿se perdio el lang?)");

        return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    /** [clave, origen] que el menu va a pedir (el origen dice DONDE mirar si falla). (o_-) */
    private static List<String[]> clavesDelMenu() {
        List<String[]> claves = new ArrayList<>();

        OptionBlock[] worldgen = WorldgenVendorOptions.engineBlocks(new EngineSettings());
        for (OptionBlock bloque : worldgen) {
            claves.add(new String[] { bloque.title(), "worldgen/cabecera" });
            for (Option<?> opcion : bloque.options()) {
                claves.add(new String[] { opcion.getName().getString(), "worldgen" });
            }
        }

        for (OptionBlock bloque : NieblaOpciones.bloques()) {
            claves.add(new String[] { bloque.title(), "niebla/cabecera" });
            for (Option<?> opcion : bloque.options()) {
                claves.add(new String[] { opcion.getName().getString(), "niebla" });
            }
        }

        // [DELTA] MODULOS EN EL MENU (2026-12-19): los bloques de los modulos propios.
        for (OptionBlock[] grupo : new OptionBlock[][] {
                ModulosVendorOptions.granoBloques(), ModulosVendorOptions.vitrinaBloques(),
                ModulosVendorOptions.calmaBloques(), ModulosVendorOptions.ligeroBloques(),
                ModulosVendorOptions.ritmoBloques(), ModulosVendorOptions.pulsoBloques(),
                ModulosVendorOptions.mateBloques(), ModulosVendorOptions.brujulaBloques() }) {
            for (OptionBlock bloque : grupo) {
                claves.add(new String[] { bloque.title(), "modulos/cabecera" });
                for (Option<?> opcion : bloque.options()) {
                    claves.add(new String[] { opcion.getName().getString(), "modulos" });
                }
            }
        }
        claves.add(new String[] { ModulosVendorOptions.CLAVE_REINICIO, "modulos/reinicio" });
        claves.add(new String[] { "organellium.options.valor.auto", "modulos/auto" });
        // [DELTA] VANILLA EN EL MENU (2026-12-19): cabeceras de los bloques de vanilla.
        for (String clave : new String[] {
                "organellium.options.blocks.vision", "organellium.options.blocks.hud",
                "organellium.options.blocks.chat", "organellium.options.blocks.chat_extra" }) {
            claves.add(new String[] { clave, "vanilla/cabecera" });
        }

        // [DELTA] MERMA (2026-12-23) OPCIONES: bloque "Distancias" (degradado + vision).
        for (String clave : new String[] {
                MermaVendorOptions.CLAVE_BLOQUE, MermaVendorOptions.CLAVE_NOMBRE_DEGRADADO,
                MermaVendorOptions.CLAVE_TOOLTIP_DEGRADADO, MermaVendorOptions.CLAVE_NOMBRE_VISION,
                MermaVendorOptions.CLAVE_TOOLTIP_VISION, MermaVendorOptions.CLAVE_VALOR_ALTO,
                MermaVendorOptions.CLAVE_AVISO_VISION }) {
            claves.add(new String[] { clave, "merma" });
        }

        return claves;
    }

    /** La clave del widget, sin el ": valor" que anaden los deslizadores. (o_-) */
    private static String claveLimpia(String nombre) {
        int dosPuntos = nombre.indexOf(':');
        return dosPuntos > 0 ? nombre.substring(0, dosPuntos) : nombre;
    }

    @Test
    void cadaPerillaNuestraExisteEnInglesYEnLasSieteVariantesDeEspanol() {
        List<String[]> claves = clavesDelMenu();

        assertTrue(claves.size() >= 15,
                "esperaba las perillas de worldgen y niebla, encontre " + claves.size());

        List<String> idiomas = new ArrayList<>(List.of(IDIOMAS_BASE));
        idiomas.addAll(List.of(VARIANTES_ES));

        for (String codigo : idiomas) {
            JsonObject lang = idioma(codigo);

            for (String[] par : claves) {
                String clave = claveLimpia(par[0]);
                String origen = par[1];

                assertTrue(lang.has(clave),
                        "falta '" + clave + "' en " + codigo + ".json (lo pide " + origen + ")");
            }
        }
    }

    @Test
    void losDosIdiomasBaseTienenLasMismasClavesNuestras() {
        JsonObject en = idioma("en_us");
        JsonObject es = idioma("es_es");

        List<String> faltanEnEs = new ArrayList<>();
        for (String clave : en.keySet()) {
            if (clave.startsWith("organellium.") && !es.has(clave)) {
                faltanEnEs.add(clave);
            }
        }

        assertTrue(faltanEnEs.isEmpty(),
                "claves organellium.* que estan en en_us y no en es_es: " + faltanEnEs);
    }

    /**
     * [DELTA] (2026-11-15) NINGUNA VARIANTE REGIONAL PUEDE QUEDARSE CORTA.
     *
     * <p>Las seis se derivan de {@code es_es} con {@code scripts/gen_lang_es.py}. Si alguien anade una
     * clave a `es_es` y no regenera, la variante no hereda NADA (Minecraft cae a `en_us`, no a
     * `es_es`) y ese jugador ve esa perilla en ingles. Esto lo caza en el acto. (x_x)</p>
     */
    @Test
    void cadaVarianteRegionalTieneLasMismasClavesQueEspanolDeEspana() {
        JsonObject es = idioma("es_es");

        for (String variante : VARIANTES_ES) {
            JsonObject regional = idioma(variante);

            List<String> faltan = new ArrayList<>();
            for (String clave : es.keySet()) {
                if (!regional.has(clave)) {
                    faltan.add(clave);
                }
            }

            List<String> sobran = new ArrayList<>();
            for (String clave : regional.keySet()) {
                if (!es.has(clave)) {
                    sobran.add(clave);
                }
            }

            assertTrue(faltan.isEmpty(),
                    variante + ".json NO tiene " + faltan.size() + " claves de es_es: " + faltan
                            + " (regenera con: python scripts/gen_lang_es.py)");
            assertTrue(sobran.isEmpty(),
                    variante + ".json tiene claves que es_es no tiene (¿edicion a mano?): " + sobran);
        }
    }
}