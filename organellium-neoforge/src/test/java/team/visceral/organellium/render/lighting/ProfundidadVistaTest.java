// [DELTA] S5-V3d (2026-11-23): LA PUERTA DE LA CONVENCION DEL DEPTH. (⌒‿⌒)
//
// POR QUE EXISTE: la oclusion del bloom se creyo viva tres veces mientras el halo seguia saliendo.
// La causa era esta conversion: con la convencion GL el depth del buffer esta en [0,1] y el clip z en
// [-1,1], asi que sin `2*d - 1` la distancia sale AL DOBLE y el test nunca culea. No da error, no da
// crash: da una foto igual que antes.
//
// Los numeros de la prueba son los del log REAL del cliente del General (23-11):
//   `[bloom] matriz de la oclusion: P22=-0.999999 P32=-0.09999996 projY=3.2608259`
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProfundidadVistaTest {

    /** Los valores MEDIDOS en el cliente (convencion GL, near 0.05, plano lejano infinito). */
    private static final double P22 = -0.999999;
    private static final double P32 = -0.09999996;

    /** El matrix real es de convencion GL: el near deducido tiene que salir 0.05. (o_-) */
    @Test
    void elMatrixDelClienteEsDeConvencionGl() {
        assertEquals(0.0, ProfundidadVista.zCeroAUno(P22, P32), 1e-9,
                "m23/(m22-1) = 0.05 => convencion GL => hay que convertir con 2d-1");
        double near = P32 / (P22 - 1.0);
        assertEquals(ProfundidadVista.NEAR_MC, Math.abs(near), 1e-4, "el near de MC es 0.05");
    }

    /** Y el near PLANO de la escena: un texel en el near vale `near`, no el doble. (x_x) */
    @Test
    void elTexelDelNearValeElNear() {
        // d01 = 0 es el near en la convencion GL (d_clip = -1).
        assertEquals(ProfundidadVista.NEAR_MC,
                ProfundidadVista.distancia(0.0, P22, P32, 0.0), 1e-4);
    }

    /**
     * LA PUERTA DEL DEFECTO: sin la conversion, la misma muestra da ~el DOBLE. Es la diferencia
     * entre "un muro a 20 bloques ocluye a un emisor a 21" y "no ocluye nada". (x_x)
     */
    @Test
    void sinLaConversionLaDistanciaSaleAlDoble() {
        double d01 = 0.99;                     // una superficie lejana
        double bien = ProfundidadVista.distancia(d01, P22, P32, 0.0);
        // El camino roto: usar el valor crudo como si ya estuviera en el clip.
        double roto = P32 / (d01 + P22);
        assertTrue(bien > 0.0 && roto > 0.0, "las dos dan un numero positivo: por eso no da error");
        assertEquals(2.0, roto / bien, 0.35, "el camino roto da ~el doble de distancia");
    }

    /** Un texel SIN geometria (plano lejano) no ocluye nada: distancia infinita. (o_-) */
    @Test
    void elPlanoLejanoNoOcluye() {
        assertEquals(Double.MAX_VALUE, ProfundidadVista.distancia(1.0, P22, P32, 0.0));
    }

    /** Y si algun dia la proyeccion es nativa de Vulkan, la conversion NO se aplica. (⌒‿⌒) */
    @Test
    void unaProyeccionNativaDeVulkanNoSeConvierte() {
        // zZeroToOne con near 0.05 y lejos infinito: m22 = -1, m23 = -near.
        double m22 = -1.0;
        double m23 = -0.05;
        assertEquals(1.0, ProfundidadVista.zCeroAUno(m22, m23), 1e-9,
                "m23/(m22-1) = 0.025 => Vulkan nativo => el buffer YA esta en el clip");
        assertEquals(ProfundidadVista.NEAR_MC,
                ProfundidadVista.distancia(0.0, m22, m23, 1.0), 1e-4);
    }
}
