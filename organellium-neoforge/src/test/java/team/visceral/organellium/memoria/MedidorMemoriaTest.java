// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA PUERTA DEL MEDIDOR EN VIVO: que el informe salga completo y que reiniciar olvide la ventana.
//
// POR QUE EXISTE: el medidor lee MXBeans reales; un smoke que solo mire que "no reviente" nunca
// falla. Aqui se fija lo que SI es contrato: que las secciones que el JVM siempre publica esten
// (heap y buffer pools), y que la numeracion de muestras se pueda reiniciar (lo que el banco usa).
//
// ASCII puro. (o_-)
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class MedidorMemoriaTest {

    /** El informe trae heap y los pools de buffers: lo que un HotSpot publica siempre. (o_-) */
    @Test
    void elInformeTraeLasSeccionesDeLaJvm() {
        String todo = String.join("\n", MedidorMemoria.informe());
        assertTrue(todo.contains("[ram] "), "falta la cabecera");
        assertTrue(todo.contains("heap uso="), "falta el heap");
        assertTrue(todo.contains("direct="), "faltan los buffers directos");
        assertTrue(todo.contains("picos:"), "falta el cierre con picos");
    }

    /** Reiniciar olvida ventana y picos: la siguiente muestra vuelve a ser la primera. (o_-) */
    @Test
    void reiniciarOlvidaLaVentana() {
        MedidorMemoria.reiniciar();
        MedidorMemoria.informe();
        MedidorMemoria.reiniciar();
        List<String> ls = MedidorMemoria.informe();
        assertTrue(ls.get(ls.size() - 1).contains("muestras=1"),
                "tras reiniciar, la muestra siguiente tiene que ser la 1");
    }
}
