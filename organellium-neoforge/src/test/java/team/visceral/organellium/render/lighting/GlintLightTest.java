// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DE LA LUZ DEL ENCANTAMIENTO.
//
// POR QUE EXISTE: el General pidio que "al llevar armaduras o armas encantadas suelten luz con el
// color de la textura del encantamiento (para que sea compatible con resourcepacks), tanto entidades
// como jugadores". Son cuatro contratos y este test los fija por TEXTO (no hay forma barata de
// levantar un cliente para probar la luz):
//
//   1. El color se lee de las texturas `enchanted_glint_*.png` (no de una constante) => un pack lo
//      cambia.
//   2. Se engancha en el camino del JUGADOR (que el bucle de entidades se salta).
//   3. Se engancha en el camino de las ENTIDADES.
//   4. El color se invalida al recargar recursos (F3+T / cambio de pack).
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;

class GlintLightTest {

    @Test
    void elColorSaleDeLasTexturasDelGlintDelPack() throws Exception {
        String glint = leer(buscar("GlintLight.java"));
        assertTrue(glint.contains("enchanted_glint_item.png"),
                "tiene que leer la textura del glint del item (asi un resourcepack cambia el color)");
        assertTrue(glint.contains("enchanted_glint_armor.png"),
                "y la de la armadura (el glint de armadura es otra textura en 1.21.1)");
        assertTrue(glint.contains("getResourceManager()"),
                "el color sale del ResourceManager (el pack activo), no de una constante");
    }

    @Test
    void elJugadorYLasEntidadesSuelenLaLuz() throws Exception {
        String dyn = leer(buscar("DynLightSource.java"));
        assertTrue(dyn.contains("GlintLight.nivel(mc.player)"),
                "el JUGADOR tiene que emitir: su camino va aparte porque el bucle de entidades lo salta");
        assertTrue(dyn.contains("ent instanceof LivingEntity livGlint")
                        && dyn.contains("GlintLight.nivel(livGlint)"),
                "y las ENTIDADES (mobs, aldeanos, otros jugadores) tambien");
    }

    @Test
    void laIntensidadEscalaConLasPiezas() throws Exception {
        String glint = leer(buscar("GlintLight.java"));
        assertTrue(glint.contains("public static float nivel(int piezas)"),
                "la intensidad es una funcion del numero de piezas, no un nivel fijo");
        assertTrue(glint.contains("Math.min(10.0f"),
                "con tope, para que un set completo no compita con una antorcha");
        assertTrue(glint.contains("public static int piezasBrillo(LivingEntity liv)"),
                "se cuenta el numero de piezas con brillo (manos + 4 de armadura)");
    }

    @Test
    void elColorSeReleeAlRecargarRecursos() throws Exception {
        String cliente = leer(buscar("OrganelliumCliente.java"));
        assertTrue(cliente.contains("RegisterClientReloadListenersEvent"),
                "hay que registrar un listener de recarga de recursos");
        assertTrue(cliente.contains("GlintLight.invalidar()"),
                "y en la recarga tirar la cache del color (pack nuevo => color nuevo sin reiniciar)");
    }

    private static Path buscar(String nombre) throws Exception {
        // El working dir del test es el modulo `organellium-neoforge`. Se busca por nombre en src/main.
        Path raiz = Paths.get("src", "main", "java");
        try (var stream = Files.walk(raiz)) {
            return stream.filter(p -> p.getFileName().toString().equals(nombre)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("no encontrado: " + nombre));
        }
    }

    private static String leer(Path p) throws Exception {
        return Files.readString(p);
    }
}
