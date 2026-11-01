// [DELTA] (2026-10-31) - Module: neoforge
//
// EL CONTEXTO DEL MOD: el bus de mods y el contenedor, para las clases que solo existen en el
// cliente.
//
// POR QUE EXISTE: con el mod cargado en los DOS LADOS (hace falta para la red del LOD), las
// clases que FML carga SOLO en el cliente (las del render) no se pueden enlazar desde la clase
// del mod: el VERIFICADOR de la clase del mod resolveria la referencia y la cargaria, y al
// verificar la lambda del config screen cargaria `net.minecraft.client.gui.screens.Screen`, que en
// el servidor no existe -> "Attempted to load class ... for invalid dist DEDICATED_SERVER"
// (MEDIDO 31-10 arrancando un servidor dedicado de verdad).
//
// LA SOLUCION: la clase del mod deja aqui el bus y el contenedor (una clase TRIVIAL, sin ninguna
// referencia de cliente) y las clases cliente los leen de aqui. La clase del mod no menciona
// ninguna clase de cliente: ni en las firmas, ni en el cuerpo de los metodos. (o_O)
package team.visceral.organellium;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;

/** El bus de mods y el contenedor del mod, para las clases que solo se cargan en el cliente. (o_-) */
public final class OrganelliumContexto {

    private static volatile IEventBus bus;
    private static volatile ModContainer contenedor;

    private OrganelliumContexto() {
    }

    /** [DELTA] (2026-10-31) Lo guarda la clase del mod al construirse. (o_-) */
    public static void set(IEventBus busDelMod, ModContainer contenedorDelMod) {
        bus = busDelMod;
        contenedor = contenedorDelMod;
    }

    /** [DELTA] (2026-10-31) El bus de mods (null si el mod no se ha construido). (o_-) */
    public static IEventBus bus() {
        return bus;
    }

    /** [DELTA] (2026-10-31) El contenedor del mod (null si el mod no se ha construido). (o_-) */
    public static ModContainer contenedor() {
        return contenedor;
    }
}
