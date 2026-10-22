package team.visceral.organellium.gpu;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralReglas;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] EL ENGANCHE, PUERTA DE LO QUE SE PUEDE PROBAR SIN EL JUEGO.
 *
 * <p>EL ENGANCHE (`CoralFillMixin` + `OrganelliumCoralEnganche`) no se puede probar en un JUnit:
 * necesita el mundo generandose. Lo que SI se prueba aqui son las dos cosas que lo hacen
 * correcto y que se rompen en silencio:
 * <ol>
 *   <li><b>la paleta del mundo cubre TODOS los bloques de las reglas</b>: un estado que no este
 *       en la paleta no se puede emitir y la superficie saldria generica en los biomas que lo usan
 *       (sin error, sin warning visible) =&gt; la paleta se siembra con el arbol de reglas;</li>
 *   <li><b>el enganche esta APAGADO por defecto</b>: con el flag ausente, `fillFromNoise` y
 *       `buildSurface` son los de vanilla (la regla del proyecto: todo lo nuevo entra apagado).</li>
 * </ol>
 * La primera vuelta real (el smoke en el juego) es el test del mixin: un mixin gateado no se
 * valida hasta que se enciende. (o_O)
 */
class EngancheTest {

    @Test
    void laPaletaDelMundoCubreTodosLosBloquesDeLasReglas() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        Object reglas = net.minecraft.data.worldgen.SurfaceRuleData.overworld();
        List<BlockState> estados = OrganelliumCoralReglas.estadosDeLasReglas(reglas);
        System.out.println("[EngancheTest] las reglas del overworld usan " + estados.size()
                + " estados distintos");

        assertTrue(estados.size() > 10,
                "el arbol real del overworld deberia usar muchos bloques (usa " + estados.size()
                        + ")");
        assertTrue(estados.contains(Blocks.GRASS_BLOCK.defaultBlockState()),
                "la hierba tiene que estar entre los bloques de las reglas");
        assertTrue(estados.contains(Blocks.DIRT.defaultBlockState()), "la tierra tambien");
        assertTrue(estados.contains(Blocks.GRAVEL.defaultBlockState()),
                "la grava del fondo marino tambien");

        var paleta = OrganelliumCoralEscritura.paletaDeMundo(reglas);
        assertTrue(paleta.tamano() <= 256,
                "la paleta del cuadro es de UN byte: no puede pasar de 256 estados (tiene "
                        + paleta.tamano() + ")");
        int faltan = 0;
        for (BlockState estado : estados) {
            if (paleta.buscar(estado) < 0) {
                faltan++;
            }
        }
        assertTrue(faltan == 0, "hay " + faltan + " bloques de las reglas SIN id en la paleta: "
                + "esos biomas saldrian con la superficie generica (o_O)");
        // Los base del coral tambien estan.
        assertTrue(paleta.buscar(Blocks.AIR.defaultBlockState()) >= 0, "el aire");
        assertTrue(paleta.buscar(Blocks.STONE.defaultBlockState()) >= 0, "la piedra");
        assertTrue(paleta.buscar(Blocks.WATER.defaultBlockState()) >= 0, "el agua");
        assertTrue(paleta.buscar(Blocks.LAVA.defaultBlockState()) >= 0, "la lava");
    }

    @Test
    void elEngancheEstaApagadoPorDefecto() {
        // La regla del proyecto: todo lo nuevo entra apagado y se enciende con su flag.
        String valor = System.getProperty("organellium.coral.enabled");
        if (valor == null) {
            assertFalse(team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche.ACTIVO,
                    "sin el flag, el enganche NO puede tocar el pipeline (ausente = false)");
        }
    }
}
