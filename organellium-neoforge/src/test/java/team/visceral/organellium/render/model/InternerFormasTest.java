// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA PUERTA DEL INTERNADO DE FORMAS.
//
// Lo que puede romperse en silencio: compartir dos formas que NO son iguales (una colision mas fina o
// mas gruesa en un estado) - se veria como un bloque que deja pasar o frena donde no toca. Se fija
// que la igualdad compara las CAJAS EXACTAS (no la instancia) y que cada diferencia separa.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.model;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class InternerFormasTest {

    @BeforeEach
    void limpio() {
        InternerFormas.reiniciar();
    }

    @Test
    void elMismoContenidoEsLaMismaForma() {
        VoxelShape a = Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 1.0);
        VoxelShape b = Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 1.0);
        assertNotSame(a, b, "Shapes.box fabrica una instancia nueva cada vez");
        assertSame(InternerFormas.de(a), InternerFormas.de(b));
        assertSame(1, InternerFormas.unicas());
    }

    @Test
    void contenidosDistintosNoSeComparten() {
        VoxelShape base = InternerFormas.de(Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 1.0));
        assertNotSame(base, InternerFormas.de(Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 0.5)));
        assertNotSame(base, InternerFormas.de(Shapes.box(0.0, 0.0, 0.5, 0.5, 1.0, 1.0)));
        assertSame(3, InternerFormas.unicas());
    }

    @Test
    void elArrayYLosBooleanosTambienSeComparten() {
        VoxelShape[] a = {Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 1.0), Shapes.box(0.5, 0.0, 0.0, 1.0, 1.0, 1.0)};
        VoxelShape[] b = {Shapes.box(0.0, 0.0, 0.0, 0.5, 1.0, 1.0), Shapes.box(0.5, 0.0, 0.0, 1.0, 1.0, 1.0)};
        assertSame(InternerFormas.de(a), InternerFormas.de(b));
        boolean[] x = {true, false, true};
        boolean[] y = {true, false, true};
        assertSame(InternerFormas.de(x), InternerFormas.de(y));
        assertNotSame(InternerFormas.de(x), InternerFormas.de(new boolean[]{true, false, false}));
    }
}
